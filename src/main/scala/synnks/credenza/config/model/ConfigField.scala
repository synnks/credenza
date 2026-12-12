package synnks.credenza.config.model

import synnks.credenza.model.{ AccountId, Region as DomainRegion, RoleName, SsoStartUrl as StartUrl, ValueError }
import synnks.credenza.model.ConfigNames.SessionName

sealed abstract class ConfigField(val key: String)

object ConfigField {
  sealed abstract class Field[A](key: String, private[config] val decode: String => Either[ValueError, A])
      extends ConfigField(key)

  case object SsoSession   extends Field[SessionName]("sso_session", SessionName.from)
  case object SsoAccountId extends Field[AccountId]("sso_account_id", AccountId.from)
  case object SsoRoleName  extends Field[RoleName]("sso_role_name", RoleName.from)
  case object Region       extends Field[DomainRegion]("region", DomainRegion.from)
  case object SsoStartUrl  extends Field[StartUrl]("sso_start_url", StartUrl.from)
  case object SsoRegion    extends Field[DomainRegion]("sso_region", DomainRegion.from)

  case object CredenzaSsoSession extends Field[SessionName]("credenza_sso_session", SessionName.from)
  case object CredenzaAccountId  extends Field[AccountId]("credenza_sso_account_id", AccountId.from)
  case object CredenzaRoleName   extends Field[RoleName]("credenza_sso_role_name", RoleName.from)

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
