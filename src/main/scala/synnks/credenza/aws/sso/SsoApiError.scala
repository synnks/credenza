package synnks.credenza.aws.sso

/** An SSO or OIDC request failure. */
enum SsoApiError {
  case AccessTokenRejected, ClientRegistrationRejected, RefreshGrantRejected
  case AccessDenied, ResourceNotFound, InvalidRequest
  case Throttled, TimedOut, ConnectionFailed, TlsRejected, UnexpectedSdkFailure
  case InvalidResponse(reason: SsoApiError.ResponseFailure)
  case ServiceUnavailable(status: Int)
  case UnexpectedStatus(status: Int)

  /** A diagnostic suitable for the broker reply. It omits the SDK exception and response body. */
  def message: String = this match {
    case AccessTokenRejected        => "The SSO service rejected the access token."
    case ClientRegistrationRejected => "The OIDC service rejected the client registration."
    case RefreshGrantRejected       => "The OIDC service rejected the refresh grant."
    case AccessDenied               => "The SSO service denied the request."
    case ResourceNotFound           => "The requested SSO resource was not found."
    case InvalidRequest             => "The SSO service rejected the request parameters."
    case Throttled                  => "The SSO service is throttling requests."
    case TimedOut                   => "The SSO request timed out."
    case ConnectionFailed           => "Could not connect to the SSO service."
    case TlsRejected                => "TLS verification or negotiation with the SSO service failed."
    case UnexpectedSdkFailure       => "The AWS SDK failed without a recognized operational cause."
    case InvalidResponse(reason)    =>
      reason match {
        case SsoApiError.ResponseFailure.TooLarge      => "The SSO response exceeded the byte limit."
        case SsoApiError.ResponseFailure.Malformed     => "The SSO response could not be decoded."
        case SsoApiError.ResponseFailure.InvalidFields => "The SSO response contained invalid or missing fields."
      }
    case ServiceUnavailable(status) => s"The SSO service failed with HTTP $status."
    case UnexpectedStatus(status)   => s"The SSO service returned unexpected HTTP $status."
  }
}

object SsoApiError {
  enum Operation {
    case GetRoleCredentials, RefreshToken
  }

  enum ResponseFailure {
    case TooLarge, Malformed, InvalidFields
  }

  enum SetupFailure(val message: String) {
    case InvalidConfiguration extends SetupFailure("The SSO client configuration is invalid.")
    case InitializationFailed extends SetupFailure("The SSO clients could not be initialized.")
  }
}
