package synnks.credenza.credentials

import cats.effect.IO
import synnks.credenza.config.model.ProfileError
import synnks.credenza.model.SsoRoleSource
import synnks.credenza.model.ConfigNames.ProfileName

/** A mapping from AWS profile names to SSO roles. */
trait ProfileSource {

  /** Looks up `profile` in the broker's configuration. No SSO login is required. */
  def resolve(profile: ProfileName): IO[Either[ProfileError, SsoRoleSource]]
}
