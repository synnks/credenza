package synnks.credenza.model

import java.time.Instant

/** Temporary AWS role credentials. They may outlive the SSO access token used to obtain them. */
final case class RoleCredentials private[credenza] (
  accessKeyId: Secret,
  secretAccessKey: Secret,
  sessionToken: Secret,
  expiration: Instant
) {

  /** Returns `true` strictly before `expiration`. */
  def isValidAt(now: Instant): Boolean = now.isBefore(expiration)
}
