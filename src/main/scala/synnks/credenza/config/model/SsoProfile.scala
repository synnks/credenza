package synnks.credenza.config.model

import synnks.credenza.model.{ AccountId, Region, RoleName, SsoSession }
import synnks.credenza.model.ConfigNames.ProfileName

/** An AWS profile with its SSO session resolved. The service region may differ from `session.region`. */
final case class SsoProfile(
  name: ProfileName,
  session: SsoSession,
  accountId: AccountId,
  roleName: RoleName,
  region: Option[Region]
)
