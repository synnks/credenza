package synnks.credenza.credentials

import cats.effect.IO
import synnks.credenza.aws.config.ConfigNames.ProfileName
import synnks.credenza.aws.config.model.ProfileError
import synnks.credenza.aws.sso.SsoRoleSource

/** A mapping from AWS profile names to SSO roles. */
trait ProfileSource {

  /** Looks up `profile` in the broker's configuration. No SSO login is required. */
  def resolve(profile: ProfileName): IO[Either[ProfileError, SsoRoleSource]]
}
