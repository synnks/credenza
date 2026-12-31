package synnks.credenza.aws.config.decoding

import cats.data.{ Kleisli, NonEmptyList, Validated }
import cats.syntax.all.*
import synnks.credenza.aws.{ AccountId, RoleName }
import synnks.credenza.aws.config.ConfigNames.{ ProfileName, SessionName }
import synnks.credenza.aws.config.model.*
import synnks.credenza.aws.config.model.ConfigField.Field
import synnks.credenza.aws.sso.SsoSession

private[config] object SsoDecoders {
  import SectionDecoder.*

  final private case class RoleFields(
    session: Field[SessionName],
    accountId: Field[AccountId],
    roleName: Field[RoleName]
  ) {

    val all: NonEmptyList[ConfigField] = NonEmptyList.of(session, accountId, roleName)
  }

  private val awsFields      = RoleFields(ConfigField.SsoSession, ConfigField.SsoAccountId, ConfigField.SsoRoleName)
  private val credenzaFields =
    RoleFields(ConfigField.CredenzaSsoSession, ConfigField.CredenzaAccountId, ConfigField.CredenzaRoleName)

  def profile(name: ProfileName, resolveSession: SessionName => Validation[SsoSession]): Decoder[SsoProfile] =
    Kleisli { input =>
      val (fields, incompatible) =
        if (credenzaFields.all.exists(field => input.properties.contains(field.key)))
          (credenzaFields, incompatibleCredenzaFields)
        else (awsFields, incompatibleAwsFields)

      validateProvider(name, input, incompatible).andThen { _ =>
        (
          required(fields.session).mapF(_.andThen(resolveSession)),
          required(fields.accountId),
          required(fields.roleName),
          optional(ConfigField.Region)
        ).mapN(SsoProfile(name, _, _, _, _)).run(input)
      }
    }

  def session(name: SessionName): Decoder[SsoSession] =
    (
      required(ConfigField.SsoStartUrl),
      required(ConfigField.SsoRegion)
    ).mapN(SsoSession(name, _, _))

  private val incompatibleAwsFields = NonEmptyList.of[ConfigField](
    // SSO settings belong to the referenced session for this provider.
    ConfigField.SsoStartUrl,
    ConfigField.SsoRegion,
    // Competing credential sources are outside named-session resolution.
    ConfigField.AccessKeyId,
    ConfigField.SecretAccessKey,
    ConfigField.SessionToken,
    ConfigField.SecurityToken,
    ConfigField.CredentialProcess,
    ConfigField.CredentialSource,
    ConfigField.SourceProfile,
    ConfigField.RoleArn,
    ConfigField.WebIdentityTokenFile,
    ConfigField.LoginSession
  )

  // The tool runs credential_process; Credenza resolves only the configured SSO role.
  private val incompatibleCredenzaFields =
    awsFields.all.prependList(incompatibleAwsFields.filterNot(_ == ConfigField.CredentialProcess))

  private def validateProvider(
    name: ProfileName,
    input: Input,
    incompatible: NonEmptyList[ConfigField]
  ): Validation[Unit] =
    incompatible.traverse_ { field =>
      Validated.condNec(!input.properties.contains(field.key), (), AwsConfigError.UnsupportedProfile(name, field))
    }
}
