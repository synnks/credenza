package synnks.credenza.aws.sso

import synnks.credenza.aws.{ AccountId, RoleName }

import java.nio.file.Path

/** Cache key for an SSO role.
  *
  * Two profiles share credentials when their cache directory, session, account
  * and role match. The profile name and service region play no part in equality.
  */
final case class SsoRoleSource(cacheDirectory: Path, session: SsoSession, accountId: AccountId, roleName: RoleName)
