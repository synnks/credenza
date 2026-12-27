package synnks.credenza.broker

import cats.effect.{ IO, ResourceIO }
import cats.syntax.all.*
import com.comcast.ip4s.UnixSocketAddress
import fs2.Chunk
import fs2.io.net.{ Network, Socket }
import munit.Assertions
import synnks.credenza.TestFixtures.tempDirectory
import synnks.credenza.credentials.CredentialResolver
import synnks.credenza.settings.BrokerSettings

import java.nio.file.Path
import scala.concurrent.duration.FiniteDuration

final private[credenza] class BrokerFixture private (val home: Path, val settings: BrokerSettings) {
  val loadSettings: IO[Either[BrokerSettings.Failure, BrokerSettings]] = IO.pure(Right(settings))

  def connect: ResourceIO[Socket[IO]] = Network[IO].connect(UnixSocketAddress(settings.socket.toString))

  def withServer[A](
    resolver: CredentialResolver,
    requestTimeout: FiniteDuration = settings.timeouts.request
  )(exercise: IO[A]): IO[A] = {
    val timeouts = settings.timeouts.copy(request = requestTimeout)
    LocalBroker.serve(settings.copy(timeouts = timeouts), resolver).use { run =>
      IO.race(run, exercise).flatMap {
        case Left(_)       => IO.raiseError(new AssertionError("Broker stopped before the test completed"))
        case Right(result) => IO.pure(result)
      }
    }
  }

  def withReply[A](frame: Chunk[Byte])(exercise: IO[A]): IO[A] =
    LocalBroker.bind(settings.socket).use { listener =>
      val respond = listener.accept
        .take(1)
        .evalMap { peer =>
          SocketFraming.read(peer) *> peer.write(frame)
        }
        .compile
        .drain
      IO.both(respond, exercise).map(_._2)
    }
}

private[credenza] object BrokerFixture extends Assertions {
  def resource: ResourceIO[BrokerFixture] =
    for {
      home     <- tempDirectory("cd-")
      defaults <- BrokerSettings.load(home).map(_.fold(e => fail(e.message), identity)).toResource
      settings  = defaults.copy(socket = home.resolve("broker.sock"))
    } yield new BrokerFixture(home, settings)
}
