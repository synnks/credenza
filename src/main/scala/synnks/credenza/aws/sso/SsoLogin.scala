package synnks.credenza.aws.sso

import synnks.credenza.Secret
import synnks.credenza.aws.Region

import java.time.Instant
import SsoLogin.RefreshMaterial

/** An AWS CLI login for a named SSO session. */
final case class SsoLogin private[credenza] (
  startUrl: SsoStartUrl,
  region: Region,
  accessToken: Secret,
  expiresAt: Instant,
  refresh: Option[RefreshMaterial]
) {

  /** Returns `true` if the access token is still valid at `now`, regardless of registration expiry. */
  def isValidAt(now: Instant): Boolean = now.isBefore(expiresAt)
}

object SsoLogin {

  /** A refresh token and client registration from the same cache entry. */
  final case class RefreshMaterial private[credenza] (
    clientId: Secret,
    clientSecret: Secret,
    refreshToken: Secret,
    registrationExpiresAt: Instant
  )
}
