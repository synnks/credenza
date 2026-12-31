package synnks.credenza.aws.config.model

import synnks.credenza.aws.{ AccountId, Region as DomainRegion, RoleName }
import synnks.credenza.aws.config.ConfigNames.SessionName
import synnks.credenza.aws.sso.SsoStartUrl as StartUrl

/** An AWS configuration key. Only `Field[A]` keys have a decoder. */
sealed abstract class ConfigField(val key: String)

object ConfigField {
  sealed abstract class Field[A](key: String, private[config] val decode: String => Either[String, A])
      extends ConfigField(key)

  case object SsoSession   extends Field[SessionName]("sso_session", SessionName.either)
  case object SsoAccountId extends Field[AccountId]("sso_account_id", AccountId.either)
  case object SsoRoleName  extends Field[RoleName]("sso_role_name", RoleName.either)
  case object Region       extends Field[DomainRegion]("region", DomainRegion.either)
  case object SsoStartUrl  extends Field[StartUrl]("sso_start_url", StartUrl.from)
  case object SsoRegion    extends Field[DomainRegion]("sso_region", DomainRegion.either)

  case object CredenzaSsoSession extends Field[SessionName]("credenza_sso_session", SessionName.either)
  case object CredenzaAccountId  extends Field[AccountId]("credenza_sso_account_id", AccountId.either)
  case object CredenzaRoleName   extends Field[RoleName]("credenza_sso_role_name", RoleName.either)

  case object AccessKeyId          extends ConfigField("aws_access_key_id")
  case object SecretAccessKey      extends ConfigField("aws_secret_access_key")
  case object SessionToken         extends ConfigField("aws_session_token")
  case object SecurityToken        extends ConfigField("aws_security_token")
  case object CredentialProcess    extends ConfigField("credential_process")
  case object CredentialSource     extends ConfigField("credential_source")
  case object SourceProfile        extends ConfigField("source_profile")
  case object RoleArn              extends ConfigField("role_arn")
  case object WebIdentityTokenFile extends ConfigField("web_identity_token_file")
  case object LoginSession         extends ConfigField("login_session")
}
