package synnks.credenza.broker

import cats.effect.{ IO, Resource }
import cats.syntax.all.*
import fs2.Chunk
import munit.CatsEffectSuite
import synnks.credenza.TestFixtures.{ roleCredentials, roleSource }
import synnks.credenza.broker.BrokerProtocol.{ Rejection, Reply }
import synnks.credenza.cache.CaffeineRoleCredentialCache
import synnks.credenza.credentials.{ CredentialLoader, CredentialResolver, ProfileSource }
import synnks.credenza.model.ConfigNames.ProfileName

import java.io.IOException
import java.net.BindException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path }
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import scala.concurrent.duration.*

class LocalBrokerTests extends CatsEffectSuite {
  private val profile       = ProfileName("staging")
  private val alias         = ProfileName("alias")
  private val requestText   = BrokerProtocol.encodeRequest(profile)
  private val maxFrameBytes = 64 * 1024
  private val deadline      = 5.seconds

  test("profile aliases share a single credential load") {
    BrokerFixture.resource.use { fixture =>
      for {
        now        <- IO.realTimeInstant
        credentials = roleCredentials(now.plusSeconds(3600))
        lookups    <- IO.ref[List[ProfileName]](Nil)
        loads      <- IO.ref(0)
        resolver    = cachedResolver(
                        name => lookups.update(_ :+ name).as(Right(roleSource)),
                        _ => loads.update(_ + 1).as(Right(credentials))
                      )
        replies    <- resolver.use(r =>
                        fixture.withServer(r) {
                          List(profile, alias).traverse(LocalBroker.request(fixture.settings, _))
                        }
                      )
        selected   <- lookups.get
        acquired   <- loads.get
      } yield {
        assertEquals(replies, List.fill(2)(Right(Reply.Granted(credentials))))
        assertEquals(selected, List(profile, alias))
        assertEquals(acquired, 1)
      }
    }
  }

  test("a server deadline leaves the shared credential load available to an alias") {
    BrokerFixture.resource.use { fixture =>
      for {
        now        <- IO.realTimeInstant
        credentials = roleCredentials(now.plusSeconds(3600))
        release    <- IO.deferred[Unit]
        loads      <- IO.ref(0)
        resolver    = cachedResolver(
                        _ => IO.pure(Right(roleSource)),
                        _ => loads.update(_ + 1) *> release.get.as(Right(credentials))
                      )
        requests    = for {
                        first  <- LocalBroker.request(fixture.settings, profile)
                        _       = assertEquals(first, Right(Reply.Refused(Rejection.TimedOut)))
                        _      <- assertIO(loads.get, 1)
                        _      <- release.complete(())
                        result <- LocalBroker.request(fixture.settings, alias)
                      } yield result
        second     <- resolver.use(r => fixture.withServer(r, 1.second)(requests)).timeout(deadline)
        total      <- loads.get
      } yield {
        assertEquals(second, Right(Reply.Granted(credentials)))
        assertEquals(total, 1)
      }
    }
  }

  test("a client timeout cannot cancel a load shared with a waiting alias") {
    BrokerFixture.resource.use { fixture =>
      val settings  = fixture.settings
      val impatient = settings.copy(timeouts = settings.timeouts.copy(client = 1.second))
      for {
        started        <- IO.deferred[Unit]
        aliasRequested <- IO.deferred[Unit]
        release        <- IO.deferred[Unit]
        loads          <- IO.ref(0)
        now            <- IO.realTimeInstant
        credentials     = roleCredentials(now.plusSeconds(3600))
        resolver        = cachedResolver(
                            name => aliasRequested.complete(()).whenA(name == alias).as(Right(roleSource)),
                            _ => loads.update(_ + 1) *> started.complete(()) *> release.get.as(Right(credentials))
                          )
        first           = LocalBroker.request(impatient, profile)
        second          = started.get *> LocalBroker.request(settings, alias)
        requests        = IO.both(first.flatTap(_ => aliasRequested.get *> release.complete(())), second)
        replies        <- resolver.use(r => fixture.withServer(r)(requests)).timeout(deadline)
        _              <- assertIO(loads.get, 1)
      } yield assertEquals(replies, (Left(LocalBroker.ClientFailure.TimedOut), Right(Reply.Granted(credentials))))
    }
  }

  test("a partial frame can finish after a second connection is served") {
    BrokerFixture.resource.use { fixture =>
      val credentials = roleCredentials(Instant.parse("2035-01-01T00:00:00Z"))
      val resolver    = new CredentialResolver(_ => IO.pure(Right(roleSource)), _ => IO.pure(Right(credentials)))
      val request     = Chunk.array(requestText.getBytes(UTF_8))
      fixture
        .withServer(resolver) {
          fixture.connect.use { peer =>
            for {
              _     <- peer.write(request)
              other <- LocalBroker.request(fixture.settings, alias)
              _     <- peer.write(Chunk.singleton('\n'.toByte))
              reply <- SocketFraming.read(peer)
            } yield {
              assertEquals(other, Right(Reply.Granted(credentials)))
              assertEquals(reply.flatMap(BrokerProtocol.decodeReply), Some(Reply.Granted(credentials)))
            }
          }
        }
        .timeout(deadline)
    }
  }

  test("require LF within 64 KiB and reject full unterminated or malformed frames before resolution") {
    val padded       = requestText.padTo(maxFrameBytes - 1, ' ')
    val complete     = Chunk.array(s"$padded\n".getBytes(UTF_8))
    val oversized    = Chunk.array(s"$padded \n".getBytes(UTF_8))
    val unterminated = oversized.dropRight(1)
    val invalidUtf8  = Chunk.array(Array(0xc3.toByte, 0x28.toByte, '\n'.toByte))

    BrokerFixture.resource.use { fixture =>
      for {
        now        <- IO.realTimeInstant
        credentials = roleCredentials(now.plusSeconds(3600))
        lookups    <- IO.ref(0)
        resolver    = new CredentialResolver(
                        _ => lookups.update(_ + 1).as(Right(roleSource)),
                        _ => IO.pure(Right(credentials))
                      )
        replies    <- fixture.withServer(resolver) {
                        List(complete, oversized, unterminated, invalidUtf8).traverse(exchange(fixture, _))
                      }
        selected   <- lookups.get
      } yield {
        val refused = Reply.Refused(Rejection.InvalidRequest)
        assertEquals(replies, List(Reply.Granted(credentials), refused, refused, refused))
        assertEquals(selected, 1)
      }
    }
  }

  test("a resolver defect produces a sanitized refusal and the next request can succeed") {
    BrokerFixture.resource.use { fixture =>
      val credentials = roleCredentials(Instant.parse("2035-01-01T00:00:00Z"))
      val resolver    = new CredentialResolver(
        name =>
          if (name == profile) IO.raiseError(new IllegalStateException("synthetic private detail"))
          else IO.pure(Right(roleSource)),
        _ => IO.pure(Right(credentials))
      )
      fixture
        .withServer(resolver) {
          assertIO(
            LocalBroker.request(fixture.settings, profile),
            Right(Reply.Refused(Rejection.ResolutionUnavailable))
          ) *>
            assertIO(LocalBroker.request(fixture.settings, alias), Right(Reply.Granted(credentials)))
        }
        .timeout(deadline)
    }
  }

  test("a read deadline closes only the incomplete request without resolving it") {
    val incomplete  = Chunk.array(requestText.getBytes(UTF_8))
    val credentials = roleCredentials(Instant.parse("2035-01-01T00:00:00Z"))
    BrokerFixture.resource.use { fixture =>
      for {
        lookups <- IO.ref(0)
        resolver =
          new CredentialResolver(_ => lookups.update(_ + 1).as(Right(roleSource)), _ => IO.pure(Right(credentials)))
        _       <- fixture
                     .withServer(resolver, 1.second) {
                       for {
                         reply <- fixture.connect.use(peer => peer.write(incomplete) *> peer.read(1))
                         _      = assertEquals(reply, None)
                         _     <- assertIO(lookups.get, 0)
                         _     <- assertIO(LocalBroker.request(fixture.settings, alias), Right(Reply.Granted(credentials)))
                       } yield ()
                     }
                     .timeout(deadline)
      } yield ()
    }
  }

  test("a failed second bind preserves the active broker, and stopping it releases the socket") {
    BrokerFixture.resource.use { fixture =>
      val path        = fixture.settings.socket
      val credentials = roleCredentials(Instant.parse("2035-01-01T00:00:00Z"))
      val resolver    = new CredentialResolver(_ => IO.pure(Right(roleSource)), _ => IO.pure(Right(credentials)))
      for {
        _       <- fixture.withServer(resolver) {
                     interceptIO[BindException](LocalBroker.bind(path).use_) *>
                       assertIO(LocalBroker.request(fixture.settings, profile), Right(Reply.Granted(credentials)))
                   }
        removed <- IO.blocking(Files.notExists(path))
      } yield assert(removed)
    }
  }

  test("a missing or unreadable socket identity closes the listener and leaves the path for recovery") {
    val readers = List[Path => Option[AnyRef]](_ => None, _ => throw new IOException("Synthetic read failure"))
    readers.traverse_ { readIdentity =>
      BrokerFixture.resource.use { fixture =>
        val path = fixture.settings.socket
        for {
          failure <- interceptIO[IOException](LocalBroker.bind(path, readIdentity).use_)
          _       <- interceptIO[IOException](fixture.connect.use_)
          _       <- interceptIO[BindException](LocalBroker.bind(path).use_)
          _       <- IO.blocking(Files.delete(path))
          _       <- LocalBroker.bind(path).use_
          removed <- IO.blocking(Files.notExists(path))
        } yield {
          assertEquals(LocalBroker.serveFailure(failure), LocalBroker.ServeFailure.SocketIdentityUnavailable)
          assert(removed)
        }
      }
    }
  }

  test("require a private socket directory") {
    BrokerFixture.resource.use { fixture =>
      for {
        _      <- IO.blocking(Files.setPosixFilePermissions(fixture.home, PosixFilePermissions.fromString("rwxr-xr-x")))
        unsafe <- interceptIO[IOException](LocalBroker.bind(fixture.settings.socket).use_)
      } yield assertEquals(LocalBroker.serveFailure(unsafe), LocalBroker.ServeFailure.UnsafeDirectory)
    }
  }

  test("only the broker creates a missing socket directory, with owner-only permissions") {
    BrokerFixture.resource.use { fixture =>
      val directory = fixture.home.resolve("private")
      val settings  = fixture.settings.copy(socket = directory.resolve("broker.sock"))
      for {
        client  <- LocalBroker.request(settings, profile)
        missing <- IO.blocking(Files.notExists(directory))
        mode    <- LocalBroker.bind(settings.socket).use(_ => IO.blocking(Files.getPosixFilePermissions(directory)))
      } yield {
        assertEquals(client, Left(LocalBroker.ClientFailure.Unavailable))
        assert(missing)
        assertEquals(mode, PosixFilePermissions.fromString("rwx------"))
      }
    }
  }

  private def cachedResolver(profiles: ProfileSource, loader: CredentialLoader): Resource[IO, CredentialResolver] =
    CaffeineRoleCredentialCache.resource(loader).map(new CredentialResolver(profiles, _))

  private def exchange(fixture: BrokerFixture, frame: Chunk[Byte]): IO[Reply] =
    fixture.connect
      .use { peer =>
        // Linux can reset the connection after the reply when an oversized request leaves unread bytes.
        (peer.write(frame) *> SocketFraming.read(peer)).map { line =>
          line.flatMap(BrokerProtocol.decodeReply).getOrElse(fail("Expected a complete broker reply"))
        }
      }
      .timeout(deadline)
}
