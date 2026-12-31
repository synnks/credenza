package synnks.credenza.credentials

import cats.effect.IO
import synnks.credenza.aws.RoleCredentials
import synnks.credenza.aws.sso.SsoRoleSource

/** A source of temporary credentials for an SSO role. */
trait CredentialLoader {

  /** Returns credentials for `source` or the reason the load failed.
    *
    * Several profiles may share the result. The [[CredentialResolver]] adds the
    * requested profile name to any error.
    */
  def load(source: SsoRoleSource): IO[Either[CredentialError, RoleCredentials]]
}
