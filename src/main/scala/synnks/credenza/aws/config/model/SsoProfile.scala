package synnks.credenza.aws.config.model

import synnks.credenza.aws.{ AccountId, Region, RoleName }
import synnks.credenza.aws.config.ConfigNames.ProfileName
import synnks.credenza.aws.sso.SsoSession

/** An AWS profile with its SSO session resolved. The service region may differ from `session.region`. */
final case class SsoProfile(
  name: ProfileName,
  session: SsoSession,
  accountId: AccountId,
  roleName: RoleName,
  region: Option[Region]
)
