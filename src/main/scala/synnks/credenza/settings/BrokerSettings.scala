package synnks.credenza.settings

import cats.data.EitherT
import cats.effect.IO
import cats.effect.std.SystemProperties
import cats.syntax.all.*
import com.typesafe.config.{ ConfigException, ConfigValue }
import com.typesafe.config.ConfigValueType.STRING
import fs2.io.file.{ Files, Path as Fs2Path }
import pureconfig.{ ConfigReader, ConfigSource, FluentConfigCursor }
import pureconfig.error.{ CannotParse, CannotReadFile, ConfigReaderException, ThrowableFailure, WrongType }
import pureconfig.generic.ProductHint
import pureconfig.generic.semiauto.deriveReader
import pureconfig.module.catseffect.loadF

import java.nio.file.{ InvalidPathException, NoSuchFileException, Path }
import scala.concurrent.duration.*

final private[credenza] case class BrokerSettings(
  socket: Path,
  maxConcurrentHandlers: Int,
  timeouts: BrokerSettings.Timeouts
)

private[credenza] object BrokerSettings {
  final case class Timeouts(sdk: FiniteDuration, request: FiniteDuration, write: FiniteDuration, client: FiniteDuration)

  private given ConfigReader[Timeouts]       = deriveReader[Timeouts]
  private given ConfigReader[BrokerSettings] = {
    val brokerReader = deriveReader[BrokerSettings]
    ConfigReader.fromCursor { cursor =>
      FluentConfigCursor(Right(cursor)).at("credenza", "broker").cursor.flatMap(brokerReader.from)
    }
  }

  final private case class UserSettings(socket: Option[String] = None)

  private object UserSettings {
    private given ProductHint[UserSettings] = ProductHint(allowUnknownKeys = false)

    // A missing socket uses the case-class default. A present value must be a JSON string.
    private given ConfigReader[Option[String]] = ConfigReader[ConfigValue].emap { value =>
      value.unwrapped() match {
        case text: String => Right(Some(text))
        case _            => Left(WrongType(value.valueType(), Set(STRING)))
      }
    }

    given ConfigReader[UserSettings] = deriveReader[UserSettings]
  }

  enum Failure(val message: String) {
    case InvalidHome          extends Failure("Cannot locate the home directory for Credenza settings.")
    case Unreadable           extends Failure("Could not read Credenza settings. Check ~/.credenza/config.json.")
    case InvalidJson          extends Failure("Credenza settings must be a JSON object in ~/.credenza/config.json.")
    case InvalidFields        extends Failure("Invalid settings in ~/.credenza/config.json. Only socket is supported.")
    case InvalidSocket        extends Failure("The configured broker socket path is invalid.")
    case InvalidBundledConfig extends Failure("Credenza's bundled application configuration is missing or invalid.")
  }

  def load: IO[Either[Failure, BrokerSettings]] =
    SystemProperties[IO].get("user.home").flatMap { home =>
      home.flatMap(path(_).toOption) match {
        case Some(directory) => load(directory.toAbsolutePath)
        case None            => IO.pure(Left(Failure.InvalidHome))
      }
    }

  private[credenza] def load(home: Path): IO[Either[Failure, BrokerSettings]] =
    (for {
      bundled <- EitherT(loadBundled)
      socket  <- EitherT(loadSocketOverride(home))
    } yield bundled.copy(socket = home.resolve(socket.getOrElse(bundled.socket)))).value

  private def loadBundled: IO[Either[Failure, BrokerSettings]] =
    loadF[IO, BrokerSettings](ConfigSource.defaultReferenceUnresolved)
      .map { settings =>
        val Timeouts(sdk, request, write, client) = settings.timeouts
        val validTimeouts                         = sdk > Duration.Zero && sdk < request && write > Duration.Zero && request + write < client
        Either.cond(
          !settings.socket.toString.isBlank && settings.maxConcurrentHandlers > 0 && validTimeouts,
          settings,
          Failure.InvalidBundledConfig
        )
      }
      .handleError(_ => Left(Failure.InvalidBundledConfig))

  private def loadSocketOverride(home: Path): IO[Either[Failure, Option[Path]]] = {
    val file = home.resolve(".credenza/config.json")
    loadF[IO, UserSettings](ConfigSource.file(file))
      .map(_.socket.traverse(path))
      .recoverWith { case error: ConfigReaderException[?] =>
        error.failures.head match {
          case _: CannotReadFile                                                  =>
            // PureConfig reports missing and unreadable files as the same failure.
            Files[IO].getBasicFileAttributes(Fs2Path.fromNioPath(file), followLinks = true).attempt.map {
              case Left(_: NoSuchFileException) => Right(None)
              case _                            => Left(Failure.Unreadable)
            }
          case _: CannotParse | ThrowableFailure(_: ConfigException.WrongType, _) =>
            IO.pure(Left(Failure.InvalidJson))
          case _                                                                  => IO.pure(Left(Failure.InvalidFields))
        }
      }
  }

  private def path(value: String): Either[Failure, Path] =
    Either
      .catchOnly[InvalidPathException](Path.of(value))
      .toOption
      .filter(_ => !value.isBlank)
      .toRight(Failure.InvalidSocket)
}
