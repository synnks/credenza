package synnks.credenza.broker.unix

import cats.effect.{ IO, ResourceIO }
import cats.syntax.all.*
import fs2.Chunk
import fs2.io.file.{ Files, Path }
import fs2.io.net.Socket
import munit.{ Assertions, Location }
import synnks.credenza.TestFixtures.brokerDirectory
import synnks.credenza.aws.config.ConfigNames.ProfileName
import synnks.credenza.broker.{ BrokerFailure, BrokerSettings }
import synnks.credenza.broker.protocol.BrokerProtocol
import synnks.credenza.broker.protocol.BrokerProtocol.Reply

final private[credenza] class BrokerFixture private (val home: Path, val settings: BrokerSettings) {
  val loadSettings: IO[Option[BrokerSettings]] = IO.pure(Some(settings))

  def connect: ResourceIO[Socket[IO]] = BrokerFixture.success(LocalBroker.connect(settings.directory))

  def withServer[A](
    handle: ProfileName => IO[Reply],
    timeouts: BrokerSettings.Timeouts = settings.timeouts
  )(exercise: IO[A]): IO[A] =
    BrokerFixture.success(LocalBroker.serve(settings.copy(timeouts = timeouts))(handle)).use { run =>
      IO.race(run, exercise).flatMap {
        case Left(_)       => IO.raiseError(new AssertionError("Broker stopped before the test completed"))
        case Right(result) => IO.pure(result)
      }
    }

  def withReply[A](frame: Chunk[Byte])(exercise: IO[A]): IO[A] =
    BrokerFixture.success(BrokerSocket.listen(settings.directory)).use { listener =>
      val respond = listener.accept
        .take(1)
        .evalMap { peer =>
          BrokerProtocol.requests.read(peer.reads) *> peer.write(frame)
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
    Files[IO].tempDirectory(None, "cd-", None).map { home =>
      new BrokerFixture(home, BrokerSettings(brokerDirectory(home.resolve("run"))))
    }
}
