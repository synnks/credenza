package synnks.credenza.broker

import cats.data.NonEmptyList
import cats.effect.{ Clock, IO, Ref, Resource }
import cats.syntax.all.*
import com.comcast.ip4s.UnixSocketAddress
import fs2.Chunk
import fs2.io.net.Network
import munit.CatsEffectSuite
import synnks.credenza.TestFixtures.{ roleCredentials, roleSource, tempDirectory }
import synnks.credenza.credentials.CredentialResolver
import synnks.credenza.settings.BrokerSettings

import java.io.IOException
import java.net.BindException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ Files, Path }
import java.nio.file.attribute.PosixFilePermissions
import scala.concurrent.duration.*

class LocalBrokerTests extends CatsEffectSuite {
  private val socket        = tempDirectory("cd-").map(_.resolve("broker.sock").toAbsolutePath)
  private val maxFrameBytes = 64 * 1024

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

  test("require a private socket directory") {
    socket.use { path =>
      val resolver = new CredentialResolver(_ => IO.never, _ => IO.never)
      for {
        _      <- IO.blocking(Files.setPosixFilePermissions(path.getParent, PosixFilePermissions.fromString("rwxr-xr-x")))
        unsafe <- interceptIO[IOException](broker(path, resolver).use(_ => IO.unit))
      } yield assertEquals(LocalBroker.serveFailure(unsafe), LocalBroker.ServeFailure.UnsafeDirectory)
    }
  }
}
