package synnks.credenza.broker

import cats.data.NonEmptyList
import cats.effect.{ Clock, Deferred, ExitCode, IO, Ref, Resource }
import cats.syntax.all.*
import com.comcast.ip4s.UnixSocketAddress
import fs2.Chunk
import fs2.io.net.Network
import io.circe.Json
import io.circe.parser.parse
import munit.CatsEffectSuite
import synnks.credenza.CredenzaApp
import synnks.credenza.TestFixtures.{ roleCredentials, roleSource, tempDirectory }
import synnks.credenza.cache.CaffeineRoleCredentialCache
import synnks.credenza.credentials.{ CredentialError, CredentialResolver }
import synnks.credenza.model.{ LoginError, Secret }
import synnks.credenza.settings.BrokerSettings

import java.io.IOException
import java.net.BindException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path }
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import scala.concurrent.duration.*

class LocalBrokerTests extends CatsEffectSuite {
  private val socket        = tempDirectory("cd-").map(_.resolve("broker.sock").toAbsolutePath)
  private val maxFrameBytes = 64 * 1024

  private case class Invocation(exit: ExitCode, stdout: List[String], stderr: List[String])

  private def invoke(
    settings: IO[Either[BrokerSettings.Failure, BrokerSettings]],
    args: List[String],
    currentTime: IO[Instant] = Clock[IO].realTimeInstant
  ): IO[Invocation] =
    for {
      out    <- Ref.of[IO, List[String]](Nil)
      err    <- Ref.of[IO, List[String]](Nil)
      exit   <-
        CredenzaApp.runCommand(
          args,
          line => out.update(_ :+ line),
          line => err.update(_ :+ line),
          settings,
          currentTime
        )
      stdout <- out.get
      stderr <- err.get
    } yield Invocation(exit, stdout, stderr)

  private def process(
    path: Path,
    name: String = "staging",
    currentTime: IO[Instant] = Clock[IO].realTimeInstant
  ): IO[Invocation] =
    invoke(
      BrokerSettings.load(path.getParent),
      List("credential-process", "--profile", name, "--socket", path.toString),
      currentTime
    )

  private def broker(
    path: Path,
    resolver: CredentialResolver,
    requestBudget: Option[FiniteDuration] = None
  ): Resource[IO, IO[Unit]] =
    Resource.eval(BrokerSettings.load(path.getParent).map(_.fold(error => fail(error.message), identity))).flatMap {
      settings =>
        val timeouts = requestBudget.fold(settings.timeouts)(request => settings.timeouts.copy(request = request))
        LocalBroker.serve(settings.copy(socket = path, timeouts = timeouts), resolver)
    }

  private def serving(
    path: Path,
    resolver: CredentialResolver,
    requestBudget: Option[FiniteDuration] = None
  ): Resource[IO, Unit] =
    broker(path, resolver, requestBudget).flatMap(run => Resource.make(run.start)(_.cancel)).void

  test("resolve requested profile aliases on demand and share one credential acquisition") {
    socket.use { path =>
      for {
        now      <- Clock[IO].realTimeInstant
        expiry    = now.plusSeconds(3600)
        lookups  <- Ref.of[IO, List[String]](Nil)
        loads    <- Ref.of[IO, Int](0)
        roleCache = CaffeineRoleCredentialCache.resource(_ => loads.update(_ + 1).as(Right(roleCredentials(expiry))))
        _        <- roleCache.use { cache =>
                      val resolver =
                        new CredentialResolver(name => lookups.update(_ :+ name.value).as(Right(roleSource)), cache)
                      serving(path, resolver).use { _ =>
                        for {
                          first    <- process(path)
                          second   <- process(path, "alias")
                          selected <- lookups.get
                          acquired <- loads.get
                        } yield {
                          val expected = Json.obj(
                            "Version"         -> Json.fromInt(1),
                            "AccessKeyId"     -> Json.fromString("synthetic-key-id"),
                            "SecretAccessKey" -> Json.fromString("synthetic-secret-key"),
                            "SessionToken"    -> Json.fromString("synthetic-session-token"),
                            "Expiration"      -> Json.fromString(expiry.toString)
                          )
                          assertEquals(first.exit, ExitCode.Success)
                          assertEquals(first.stdout.map(parse), List(Right(expected)))
                          assertEquals(first.stderr, Nil)
                          assertEquals(second, first)
                          assertEquals(selected, List("staging", "alias"))
                          assertEquals(acquired, 1)
                        }
                      }
                    }
      } yield ()
    }
  }

  test("a failed second bind preserves the active broker, and stopping it releases the socket") {
    socket.use { path =>
      val expired  = CredentialError.Login(LoginError.ExpiredToken)
      val resolver = new CredentialResolver(_ => IO.pure(Right(roleSource)), _ => IO.pure(Left(expired)))
      for {
        _       <- serving(path, resolver).use { _ =>
                     interceptIO[BindException](broker(path, resolver).use(_ => IO.unit)) *>
                       process(path, "tool-alias").map { result =>
                         assertEquals(result.exit, ExitCode.Error)
                         assertEquals(result.stdout, Nil)
                         assert(result.stderr.exists(_.contains("aws sso login --sso-session=Work")))
                       }
                   }
        removed <- IO.blocking(Files.notExists(path))
        stopped <- process(path)
      } yield {
        assert(removed)
        assertEquals(stopped.exit, ExitCode.Error)
        assertEquals(stopped.stdout, Nil)
        assert(stopped.stderr.exists(_.contains("`credenza serve`")))
      }
    }
  }

  test("credential-process rejects a granted reply at its exact expiration") {
    socket.use { path =>
      val expiry   = Instant.parse("2035-01-01T00:00:00Z")
      val resolver = new CredentialResolver(
        _ => IO.pure(Right(roleSource)),
        _ => IO.pure(Right(roleCredentials(expiry)))
      )
      serving(path, resolver).use { _ =>
        for {
          valid   <- process(path, currentTime = IO.pure(expiry.minusNanos(1)))
          expired <- process(path, currentTime = IO.pure(expiry))
        } yield {
          assertEquals(valid.exit, ExitCode.Success)
          assertEquals(valid.stdout.size, 1)
          assertEquals(valid.stderr, Nil)
          assertEquals(expired, Invocation(ExitCode.Error, Nil, List("The resolved role credentials have expired.")))
        }
      }
    }
  }

  test("a missing or unreadable socket identity closes the listener and leaves the path for recovery") {
    val readers = List[Path => Option[AnyRef]](_ => None, _ => throw new IOException("Synthetic read failure"))
    readers.traverse_ { readIdentity =>
      socket.use { path =>
        for {
          failure <- interceptIO[IOException](LocalBroker.bind(path, readIdentity).use(_ => IO.unit))
          _       <- interceptIO[IOException](Network.forIO.connect(UnixSocketAddress(path.toString)).use(_ => IO.unit))
          _       <- interceptIO[BindException](LocalBroker.bind(path).use(_ => IO.unit))
          _       <- IO.blocking(Files.delete(path))
          _       <- LocalBroker.bind(path).use(_ => IO.unit)
          removed <- IO.blocking(Files.notExists(path))
        } yield {
          assertEquals(LocalBroker.serveFailure(failure), LocalBroker.ServeFailure.SocketIdentityUnavailable)
          assert(removed)
        }
      }
    }
  }

  test("accept a 64 KiB frame including LF and reject malformed or larger frames") {
    socket.use { path =>
      val request = """{"profile":"staging"}"""
      val padded  = request + (" " * (maxFrameBytes - request.length - 1))
      val invalid = Chunk.array(Array(0xc3.toByte, 0x28.toByte, '\n'.toByte))
      val refused = BrokerProtocol.Reply.Refused(BrokerProtocol.Rejection.InvalidRequest)
      for {
        now        <- Clock[IO].realTimeInstant
        lookups    <- Ref.of[IO, Int](0)
        credentials = roleCredentials(now.plusSeconds(3600))
        resolver    = new CredentialResolver(
                        _ => lookups.update(_ + 1).as(Right(roleSource)),
                        _ => IO.pure(Right(credentials))
                      )
        cases       = NonEmptyList.of(
                        Chunk.array((padded + "\n").getBytes(UTF_8))  -> BrokerProtocol.Reply.Granted(credentials),
                        Chunk.array((padded + " \n").getBytes(UTF_8)) -> refused,
                        invalid                                       -> refused
                      )
        _          <- serving(path, resolver).use { _ =>
                        cases.traverse_ { (frame, expected) =>
                          Network.forIO.connect(UnixSocketAddress(path.toString)).use { peer =>
                            (peer.write(frame) *> peer.reads.take(1024).compile.to(Chunk)).timeout(5.seconds).map { reply =>
                              val text = new String(reply.toArray, UTF_8)
                              assert(text.endsWith("\n"))
                              assertEquals(BrokerProtocol.decodeReply(text), Some(expected))
                            }
                          }
                        }
                      }
        selected   <- lookups.get
      } yield assertEquals(selected, 1)
    }
  }

  test("report oversized outbound requests and replies without emitting credentials") {
    socket.use { path =>
      val oversized = "x" * maxFrameBytes
      val token     = Secret.from(oversized).getOrElse(fail("Expected a non-empty synthetic token"))
      for {
        now        <- Clock[IO].realTimeInstant
        credentials = roleCredentials(now.plusSeconds(3600)).copy(sessionToken = token)
        resolver    = new CredentialResolver(_ => IO.pure(Right(roleSource)), _ => IO.pure(Right(credentials)))
        request    <- process(path, oversized)
        reply      <- serving(path, resolver).use(_ => process(path))
      } yield {
        assertEquals(
          request,
          Invocation(ExitCode.Error, Nil, List("The credential request exceeds the broker's size limit."))
        )
        assertEquals(
          reply,
          Invocation(ExitCode.Error, Nil, List("The credential response exceeds the broker's size limit."))
        )
      }
    }
  }

  test("close an incomplete request when the read deadline expires") {
    socket.use { path =>
      val incomplete = Chunk.array("""{"profile":"staging"}""".getBytes(UTF_8))
      for {
        lookups  <- Ref.of[IO, Int](0)
        resolver  = new CredentialResolver(_ => lookups.update(_ + 1).as(Right(roleSource)), _ => IO.never)
        reply    <- serving(path, resolver, Some(1.second)).use { _ =>
                      Network.forIO.connect(UnixSocketAddress(path.toString)).use { peer =>
                        (peer.write(incomplete) *> peer.read(1)).timeout(5.seconds)
                      }
                    }
        selected <- lookups.get
      } yield {
        assertEquals(reply, None)
        assertEquals(selected, 0)
      }
    }
  }

  test("a resolution timeout leaves the shared acquisition available to a later profile alias") {
    socket.use { path =>
      for {
        now     <- Clock[IO].realTimeInstant
        release <- Deferred[IO, Unit]
        loads   <- Ref.of[IO, Int](0)
        _       <- CaffeineRoleCredentialCache
                     .resource(_ => (loads.update(_ + 1) *> release.get).as(Right(roleCredentials(now.plusSeconds(3600)))))
                     .use { cache =>
                       val resolver = new CredentialResolver(_ => IO.pure(Right(roleSource)), cache)
                       serving(path, resolver, Some(1.second)).use { _ =>
                         for {
                           first  <- process(path).timeout(5.seconds)
                           before <- loads.get
                           _      <- release.complete(())
                           second <- process(path, "alias").timeout(5.seconds)
                           after  <- loads.get
                         } yield {
                           assertEquals(first, Invocation(ExitCode.Error, Nil, List("Credential resolution timed out.")))
                           assertEquals(before, 1)
                           assertEquals(second.exit, ExitCode.Success)
                           assertEquals(second.stderr, Nil)
                           assertEquals(after, 1)
                         }
                       }
                     }
      } yield ()
    }
  }

  test("a --socket argument overrides the socket value but still requires valid config.json") {
    socket.use { path =>
      Clock[IO].realTimeInstant.flatMap { now =>
        val resolver     = new CredentialResolver(
          _ => IO.pure(Right(roleSource)),
          _ => IO.pure(Right(roleCredentials(now.plusSeconds(3600))))
        )
        val home         = path.getParent
        val settings     = BrokerSettings.load(home)
        val settingsFile = home.resolve(".credenza/config.json")
        val configure    = IO.blocking {
          Files.createDirectory(settingsFile.getParent)
          Files.writeString(settingsFile, """{"socket":"other.sock"}""")
        }
        configure *> serving(path, resolver).use { _ =>
          for {
            fromFile <- invoke(settings, List("credential-process", "--profile", "staging"))
            fromFlag <- process(path)
            _        <- IO.blocking(Files.writeString(settingsFile, "{"))
            invalid  <- process(path)
          } yield {
            assertEquals(fromFile.exit, ExitCode.Error)
            assert(fromFile.stderr.exists(_.contains("Cannot contact the Credenza broker")))
            assertEquals(fromFlag.exit, ExitCode.Success)
            assertEquals(fromFlag.stderr, Nil)
            assertEquals(invalid, Invocation(ExitCode(2), Nil, List(BrokerSettings.Failure.InvalidJson.message)))
          }
        }
      }
    }
  }

  test("display command-specific help on stdout and Decline usage errors on stderr") {
    val settings =
      IO[Either[BrokerSettings.Failure, BrokerSettings]](fail("Help and invalid usage must not load settings"))
    for {
      help    <- invoke(settings, List("serve", "--help"))
      invalid <- invoke(settings, List("credential-process", "--profiel", "staging"))
    } yield {
      assertEquals(help.exit, ExitCode.Success)
      assert(help.stdout.exists(_.contains("--socket")))
      assertEquals(help.stderr, Nil)
      assertEquals(invalid.exit, ExitCode(2))
      assertEquals(invalid.stdout, Nil)
      assert(invalid.stderr.exists(_.contains("Usage: credenza credential-process")))
      assert(invalid.stderr.exists(_.contains("Unexpected option: --profiel")))
    }
  }

  test("require a private socket directory") {
    socket.use { path =>
      val resolver = new CredentialResolver(_ => IO.never, _ => IO.never)
      for {
        _      <- IO.blocking(Files.setPosixFilePermissions(path.getParent, PosixFilePermissions.fromString("rwxr-xr-x")))
        unsafe <- interceptIO[IOException](broker(path, resolver).use(_ => IO.unit))
      } yield assertEquals(LocalBroker.serveFailure(unsafe), LocalBroker.ServeFailure.UnsafeDirectory)
    }
  }

  test("only the broker creates a missing socket directory, with owner-only permissions") {
    tempDirectory("cd-").use { home =>
      val directory = home.resolve("private")
      val path      = directory.resolve("broker.sock")
      val resolver  = new CredentialResolver(_ => IO.never, _ => IO.never)
      for {
        client  <- process(path)
        missing <- IO.blocking(Files.notExists(directory))
        mode    <- broker(path, resolver).use(_ => IO.blocking(Files.getPosixFilePermissions(directory)))
      } yield {
        assertEquals(client.exit, ExitCode.Error)
        assert(missing)
        assertEquals(mode, PosixFilePermissions.fromString("rwx------"))
      }
    }
  }
}
