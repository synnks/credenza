package synnks.credenza.credentials

import synnks.credenza.aws.sso.{ LoginError, SsoApiError }
import synnks.credenza.aws.sso.SsoApiError.SetupFailure

/** The action to take after a failed credential request. */
enum CredentialRecovery {
  case RetryLater, ReloadLogin, CheckConfiguration, CheckTrust, Investigate
}

object CredentialRecovery {

  /** Returns the recovery action used by the cache and the broker for `error`. */
  def from(error: CredentialError): CredentialRecovery = error match {
    case CredentialError.Login(cause)       => fromLogin(cause)
    case CredentialError.Api(_, cause)      => fromApi(cause)
    case CredentialError.ClientSetup(cause) => fromSetup(cause)
    case CredentialError.ExpiredCredentials => RetryLater
  }

  private def fromLogin(error: LoginError): CredentialRecovery = {
    import LoginError.*
    error match {
      case SessionMismatch                                      => CheckConfiguration
      case NotFound | Unreadable | ExpiredToken | InvalidRecord => ReloadLogin
    }
  }

  private def fromApi(error: SsoApiError): CredentialRecovery = {
    import SsoApiError.*
    error match {
      case AccessTokenRejected        => ReloadLogin
      case ClientRegistrationRejected => ReloadLogin
      case RefreshGrantRejected       => ReloadLogin
      case AccessDenied               => CheckConfiguration
      case ResourceNotFound           => CheckConfiguration
      case InvalidRequest             => CheckConfiguration
      case Throttled                  => RetryLater
      case TimedOut                   => RetryLater
      case ConnectionFailed           => RetryLater
      case ServiceUnavailable(_)      => RetryLater
      case TlsRejected                => CheckTrust
      case UnexpectedSdkFailure       => Investigate
      case InvalidResponse(_)         => Investigate
      case UnexpectedStatus(_)        => Investigate
    }
  }

  private def fromSetup(error: SetupFailure): CredentialRecovery = error match {
    case SetupFailure.InvalidConfiguration => CheckConfiguration
    case SetupFailure.InitializationFailed => Investigate
  }
}
