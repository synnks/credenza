package synnks.credenza.broker

import cats.effect.{ IO, ResourceIO }
import cats.syntax.all.*
import fs2.Chunk
import fs2.io.file.{ Files, Path }
import fs2.io.net.Socket
import munit.{ Assertions, Location }
import synnks.credenza.TestFixtures.brokerDirectory
import synnks.credenza.credentials.CredentialResolver
import synnks.credenza.settings.BrokerSettings

import scala.concurrent.duration.FiniteDuration

final private[credenza] class BrokerFixture private (val home: Path, val settings: BrokerSettings) {
  val loadSettings: IO[Either[BrokerSettings.Failure, BrokerSettings]] = IO.pure(Right(settings))

  def connect: ResourceIO[Socket[IO]] = BrokerFixture.success(LocalBroker.connect(settings.directory))

  def withServer[A](
    resolver: CredentialResolver,
    requestTimeout: FiniteDuration = settings.timeouts.request
  )(exercise: IO[A]): IO[A] = {
    val timeouts = settings.timeouts.copy(request = requestTimeout)
    BrokerFixture.success(LocalBroker.serve(settings.copy(timeouts = timeouts), resolver)).use { run =>
      IO.race(run, exercise).flatMap {
        case Left(_)       => IO.raiseError(new AssertionError("Broker stopped before the test completed"))
        case Right(result) => IO.pure(result)
      }
    }
  }

  def withReply[A](frame: Chunk[Byte])(exercise: IO[A]): IO[A] =
    BrokerFixture.success(BrokerSocket.listen(settings.directory)).use { listener =>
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
  def success[A](resource: ResourceIO[Either[BrokerFailure, A]])(using Location): ResourceIO[A] =
    resource.map(_.fold(error => fail(s"Unexpected broker failure: $error"), identity))

  def resource: ResourceIO[BrokerFixture] =
    for {
      home     <- Files[IO].tempDirectory(None, "cd-", None)
      defaults <- BrokerSettings.load(home).map(_.fold(e => fail(e.message), identity)).toResource
      settings  = defaults.copy(directory = brokerDirectory(home.resolve("run")))
    } yield new BrokerFixture(home, settings)
}
