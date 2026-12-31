package synnks.credenza.settings

import cats.effect.IO
import cats.effect.std.SystemProperties
import cats.syntax.all.*
import fs2.io.file.Path

import java.nio.file.InvalidPathException
import scala.concurrent.duration.*

final private[credenza] case class BrokerSettings(
  directory: BrokerDirectoryPath,
  timeouts: BrokerSettings.Timeouts = BrokerSettings.Timeouts.default
)

private[credenza] object BrokerSettings {
  final case class Timeouts(sdk: FiniteDuration, request: FiniteDuration, write: FiniteDuration, client: FiniteDuration)

  object Timeouts {
    val default: Timeouts = {
      val sdk     = 15.seconds
      val request = sdk + 5.seconds
      val write   = 2.seconds
      Timeouts(sdk, request, write, client = request + write + 3.seconds)
    }
  }

  def load: IO[Option[BrokerSettings]] =
    SystemProperties[IO].get("user.home").map(fromHome)

  private[settings] def fromHome(home: Option[String]): Option[BrokerSettings] =
    home
      .filterNot(_.isBlank)
      .flatMap(name => Either.catchOnly[InvalidPathException](Path(name)).toOption)
      .map(default)

  def default(home: Path): BrokerSettings = BrokerSettings(BrokerDirectoryPath.default(home))
}
