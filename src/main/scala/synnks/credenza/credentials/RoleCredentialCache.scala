package synnks.credenza.credentials

import cats.effect.IO
import synnks.credenza.model.{ RoleCredentials, SsoRoleSource }

trait RoleCredentialCache {
  def get(source: SsoRoleSource): IO[Either[CredentialError, RoleCredentials]]
}
