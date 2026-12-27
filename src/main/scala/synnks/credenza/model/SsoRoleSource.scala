package synnks.credenza.model

import java.nio.file.Path

/** Identifies the configured login slot and role independently of the requesting profile. */
final case class SsoRoleSource(cacheDirectory: Path, session: SsoSession, accountId: AccountId, roleName: RoleName)
