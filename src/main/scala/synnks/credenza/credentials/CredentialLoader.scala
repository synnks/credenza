package synnks.credenza.credentials

import cats.effect.IO
import synnks.credenza.model.{ RoleCredentials, SsoRoleSource }

trait CredentialLoader {
  def load(source: SsoRoleSource): IO[Either[CredentialError, RoleCredentials]]
}
