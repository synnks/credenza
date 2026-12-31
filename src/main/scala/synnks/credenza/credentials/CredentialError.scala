package synnks.credenza.credentials

import synnks.credenza.aws.sso.{ LoginError, SsoApiError }
import synnks.credenza.aws.sso.SsoApiError.{ Operation, SetupFailure }

/** A failure to load credentials for a role, independent of the requesting profile. */
enum CredentialError {
  case Login(error: LoginError)
  case Api(operation: Operation, error: SsoApiError)
  case ClientSetup(error: SetupFailure)
  case ExpiredCredentials

  /** The diagnostic for this load, including the AWS operation for API failures. */
  def message: String = this match {
    case Login(error)          => error.message
    case Api(operation, error) => s"$operation: ${error.message}"
    case ClientSetup(error)    => error.message
    case ExpiredCredentials    => "The resolved role credentials have expired."
  }
}
