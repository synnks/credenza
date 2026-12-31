package synnks.credenza.aws.config

import cats.data.EitherNec
import cats.syntax.all.*
import synnks.credenza.aws.config.ConfigNames.{ ProfileName, SessionName }
import synnks.credenza.aws.config.decoding.{ SectionDecoder, SsoDecoders }
import synnks.credenza.aws.config.model.*
import synnks.credenza.aws.config.reader.AwsProfileReader
import synnks.credenza.aws.sso.SsoSession

/** Profile lookup in an AWS shared config file. */
object AwsConfig {
  import AwsConfigError.*
  import AwsConfigError.Section
  import SectionDecoder.{ Input, Validation }

  /** Looks up a profile and its named SSO session in the contents of an AWS config file.
    *
    * `name` is case-sensitive. A missing profile never falls back to `default`.
    * Independent validation errors are returned together in field order.
    */
  def resolveSsoProfile(text: String, name: ProfileName): EitherNec[AwsConfigError, SsoProfile] =
    for {
      config     <- AwsProfileReader.read(text).toEitherNec
      properties <- config.profiles.get(name.value).toRight(ProfileNotFound(name)).toEitherNec
      profile    <- SsoDecoders
                      .profile(name, resolveSession(config, name, _))
                      .run(Input(Section.Profile(name), properties))
                      .toEither
    } yield profile

  private def resolveSession(
    config: AwsProfileReader.Sections,
    profile: ProfileName,
    name: SessionName
  ): Validation[SsoSession] =
    config.sessions
      .get(name.value)
      .toValidNec(SessionNotFound(profile, name))
      .andThen { properties =>
        SsoDecoders.session(name).run(Input(Section.Session(name), properties))
      }
}
