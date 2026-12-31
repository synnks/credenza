package synnks.credenza.aws.cli

import cats.data.EitherT
import cats.effect.IO
import cats.effect.std.{ Env, SystemProperties }
import cats.syntax.all.*
import software.amazon.awssdk.profiles.ProfileFileLocation
import synnks.credenza.aws.config.AwsConfig
import synnks.credenza.aws.config.ConfigNames.ProfileName
import synnks.credenza.aws.config.model.ProfileError
import synnks.credenza.aws.sso.SsoRoleSource
import synnks.credenza.credentials.ProfileSource

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, InvalidPathException, NoSuchFileException, Path }

/** A `ProfileSource` backed by the AWS CLI configuration file. */
final class AwsCliProfileSource private (locations: IO[Either[ProfileError, AwsCliProfileSource.Locations]])
    extends ProfileSource {
  import AwsCliProfileSource.*

  /** Rereads the configuration and resolves `name` to a role and an absolute login cache directory. */
  def resolve(name: ProfileName): IO[Either[ProfileError, SsoRoleSource]] = {
    val selected = for {
      location <- EitherT(locations)
      text     <- EitherT(readConfig(location.configFile))
      profile  <-
        EitherT.fromEither[IO](AwsConfig.resolveSsoProfile(text, name).leftMap(ProfileError.InvalidConfiguration.apply))
    } yield SsoRoleSource(location.cacheDirectory.toAbsolutePath, profile.session, profile.accountId, profile.roleName)
    selected.value
  }
}

object AwsCliProfileSource {
  final case class Locations(configFile: Path, cacheDirectory: Path)

  /** Uses the SDK's configuration file lookup, including `AWS_CONFIG_FILE`.
    * The cache directory is relative to `HOME`, falling back to `user.home`.
    */
  def host: ProfileSource = new AwsCliProfileSource(hostLocations)

  /** Uses `locations` regardless of the broker's environment. */
  def apply(locations: Locations): ProfileSource = new AwsCliProfileSource(IO.pure(Right(locations)))

  private def hostLocations: IO[Either[ProfileError, Locations]] =
    Env[IO]
      .get("HOME")
      .flatMap {
        case Some(home) if home.nonEmpty => IO.pure(Some(home))
        case _                           => SystemProperties[IO].get("user.home")
      }
      .flatMap {
        case Some(home) if home.nonEmpty =>
          IO.delay(
            Locations(ProfileFileLocation.configurationFilePath(), SsoTokenStore.defaultDirectory(Path.of(home)))
          ).map(_.asRight[ProfileError])
            .recover { case _: InvalidPathException => Left(ProfileError.InvalidLocation) }
        case _                           => IO.pure(Left(ProfileError.InvalidLocation))
      }

  private def readConfig(path: Path): IO[Either[ProfileError, String]] =
    IO.blocking(Files.readString(path, StandardCharsets.UTF_8))
      .map(_.asRight[ProfileError])
      .recover {
        case _: NoSuchFileException                => Left(ProfileError.ConfigMissing)
        case _: IOException | _: SecurityException => Left(ProfileError.ConfigUnreadable)
      }
}
