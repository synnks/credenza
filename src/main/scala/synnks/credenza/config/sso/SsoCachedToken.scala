package synnks.credenza.config.sso

import java.time.Instant
import synnks.credenza.model.{ Region, Secret, SsoStartUrl }

import SsoCachedToken.{ Error, RefreshMaterial }

final case class SsoCachedToken private[config] (
  startUrl: SsoStartUrl,
  region: Region,
  accessToken: Secret,
  expiresAt: Instant,
  refresh: Option[RefreshMaterial]
) {
  def validAccessToken(now: Instant): Either[Error, Secret] =
    Either.cond(now.isBefore(expiresAt), accessToken, Error.ExpiredToken)
}

object SsoCachedToken {
  final case class RefreshMaterial private[credenza] (
    clientId: Secret,
    clientSecret: Secret,
    refreshToken: Secret,
    registrationExpiresAt: Instant
  )

  enum Error {
    case NotFound
    case Unreadable
    case MalformedJson
    case MissingField(key: String)
    case InvalidField(key: String)
    case SessionMismatch
    case ExpiredToken

    def message: String = this match {
      case NotFound          => "No cached SSO login was found for this session."
      case Unreadable        => "Could not read the cached SSO login."
      case MalformedJson     => "The cached SSO login is not a valid SSO cache JSON object."
      case MissingField(key) => s"The cached SSO login is missing '$key'."
      case InvalidField(key) => s"The cached SSO login has an invalid '$key'."
      case SessionMismatch   => "The cached SSO login does not match the selected session."
      case ExpiredToken      => "The cached SSO login has expired; sign in again."
    }
  }
}
