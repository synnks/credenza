package synnks.credenza.settings

import cats.effect.IO
import cats.effect.std.SystemProperties
import cats.syntax.all.*
import fs2.io.file.Path
import pureconfig.{ ConfigReader, ConfigSource }
import pureconfig.generic.semiauto.deriveReader
import pureconfig.module.catseffect.loadF

import java.nio.file.InvalidPathException
import scala.concurrent.duration.*

final private[credenza] case class BrokerSettings(
  directory: BrokerDirectoryPath,
  maxConcurrentHandlers: Int,
  timeouts: BrokerSettings.Timeouts
)

private[credenza] object BrokerSettings {
  final case class Timeouts(sdk: FiniteDuration, request: FiniteDuration, write: FiniteDuration, client: FiniteDuration)

  final private case class Reference(credenza: Credenza)
  final private case class Credenza(broker: BrokerSettings)

  enum Failure(val message: String) {
    case InvalidHome          extends Failure("Cannot locate the home directory for the broker.")
    case InvalidBundledConfig extends Failure("Credenza's bundled application configuration is missing or invalid.")
  }

  def load: IO[Either[Failure, BrokerSettings]] =
    SystemProperties[IO].get("user.home").flatMap { home =>
      home.filterNot(_.isBlank).flatMap(name => Either.catchOnly[InvalidPathException](Path(name)).toOption) match {
        case Some(path) => load(path)
        case None       => IO.pure(Left(Failure.InvalidHome))
      }
    }

  def load(home: Path): IO[Either[Failure, BrokerSettings]] = {
    given ConfigReader[BrokerDirectoryPath] = ConfigReader.fromStringOpt(BrokerDirectoryPath.resolve(_, home))
    given ConfigReader[Timeouts]            = deriveReader[Timeouts]
    given ConfigReader[BrokerSettings]      = deriveReader[BrokerSettings]
    given ConfigReader[Credenza]            = deriveReader[Credenza]
    given ConfigReader[Reference]           = deriveReader[Reference]
    loadF[IO, Reference](ConfigSource.defaultReferenceUnresolved)
      .map(_.credenza.broker)
      .map { settings =>
        val Timeouts(sdk, request, write, client) = settings.timeouts
        val valid                                 = sdk > Duration.Zero && sdk < request && write > Duration.Zero && request + write < client
        Either.cond(settings.maxConcurrentHandlers > 0 && valid, settings, Failure.InvalidBundledConfig)
      }
      .handleError(_ => Left(Failure.InvalidBundledConfig))
  }
}
