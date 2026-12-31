package synnks.credenza.broker.unix

import cats.effect.{ IO, Resource }
import cats.syntax.all.*
import fs2.Chunk
import munit.CatsEffectSuite
import synnks.credenza.TestFixtures.{ roleCredentials, roleSource }
import synnks.credenza.aws.config.ConfigNames.ProfileName
import synnks.credenza.broker.{ BrokerApp, BrokerFailure }
import synnks.credenza.broker.BrokerSettings.Timeouts
import synnks.credenza.broker.protocol.BrokerProtocol
import synnks.credenza.broker.protocol.BrokerProtocol.{ Rejection, Reply }
import synnks.credenza.credentials.{ CredentialLoader, CredentialResolver, ProfileSource }
import synnks.credenza.credentials.cache.CaffeineRoleCredentialCache.cached

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import scala.concurrent.duration.*

class LocalBrokerTests extends CatsEffectSuite {
  private val profile       = ProfileName("staging")
  private val alias         = ProfileName("alias")
  private val requestText   = BrokerProtocol.requestJson.encode(profile)
  private val maxFrameBytes = 64 * 1024
  private val deadline      = 5.seconds
  private val shortRequest  = Timeouts.default.copy(request = 1.second)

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
                        fixture.withServer(BrokerApp(r)) {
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
        second     <- resolver.use(r => fixture.withServer(BrokerApp(r), shortRequest)(requests)).timeout(deadline)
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
        replies        <- resolver.use(r => fixture.withServer(BrokerApp(r))(requests)).timeout(deadline)
        _              <- assertIO(loads.get, 1)
      } yield assertEquals(replies, (Left(BrokerFailure.TimedOut), Right(Reply.Granted(credentials))))
    }
  }

  test("a partial frame can finish after a second connection is served") {
    BrokerFixture.resource.use { fixture =>
      val credentials = roleCredentials(Instant.parse("2035-01-01T00:00:00Z"))
      val request     = Chunk.array(requestText.getBytes(UTF_8))
      fixture
        .withServer(_ => IO.pure(Reply.Granted(credentials))) {
          fixture.connect.use { peer =>
            for {
              _     <- peer.write(request)
              other <- LocalBroker.request(fixture.settings, alias)
              _     <- peer.write(Chunk.singleton('\n'.toByte))
              reply <- BrokerProtocol.replies.read(peer.reads)
            } yield {
              assertEquals(other, Right(Reply.Granted(credentials)))
              assertEquals(reply, Some(Reply.Granted(credentials)))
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
        replies    <- fixture.withServer(_ => lookups.update(_ + 1).as(Reply.Granted(credentials))) {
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
        .withServer(BrokerApp(resolver)) {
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
        _       <- fixture
                     .withServer(_ => lookups.update(_ + 1).as(Reply.Granted(credentials)), shortRequest) {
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

  private def cachedResolver(profiles: ProfileSource, loader: CredentialLoader): Resource[IO, CredentialResolver] =
    loader.cached().map(CredentialResolver(profiles, _))

  private def exchange(fixture: BrokerFixture, frame: Chunk[Byte]): IO[Reply] =
    fixture.connect
      .use { peer =>
        // Linux can reset the connection after the reply when an oversized request leaves unread bytes.
        (peer.write(frame) *> BrokerProtocol.replies.read(peer.reads)).map { reply =>
          reply.getOrElse(fail("Expected a complete broker reply"))
        }
      }
      .timeout(deadline)
}
