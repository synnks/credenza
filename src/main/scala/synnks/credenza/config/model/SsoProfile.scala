package synnks.credenza.config.model

import synnks.credenza.model.{ AccountId, Region, RoleName, SsoSession }
import synnks.credenza.model.ConfigNames.ProfileName

final case class SsoProfile(
  name: ProfileName,
  session: SsoSession,
  accountId: AccountId,
  roleName: RoleName,
  region: Option[Region]
)
