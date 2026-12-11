package synnks.credenza.model

import java.time.Instant

final case class RoleCredentials private[credenza] (
  accessKeyId: Secret,
  secretAccessKey: Secret,
  sessionToken: Secret,
  expiration: Instant
) {
  def isValidAt(now: Instant): Boolean = now.isBefore(expiration)
}
