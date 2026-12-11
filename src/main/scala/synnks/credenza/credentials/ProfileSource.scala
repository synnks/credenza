package synnks.credenza.credentials

import cats.effect.IO
import synnks.credenza.config.model.ProfileError
import synnks.credenza.model.SsoRoleSource
import synnks.credenza.model.ConfigNames.ProfileName

trait ProfileSource {
  def resolve(profile: ProfileName): IO[Either[ProfileError, SsoRoleSource]]
}
