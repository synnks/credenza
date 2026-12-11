package synnks.credenza.model

import java.time.Instant
import SsoLogin.RefreshMaterial

final case class SsoLogin private[credenza] (
  startUrl: SsoStartUrl,
  region: Region,
  accessToken: Secret,
  expiresAt: Instant,
  refresh: Option[RefreshMaterial]
) {
  def isValidAt(now: Instant): Boolean = now.isBefore(expiresAt)
}

object SsoLogin {
  final case class RefreshMaterial private[credenza] (
    clientId: Secret,
    clientSecret: Secret,
    refreshToken: Secret,
    registrationExpiresAt: Instant
  )
}
