package synnks.credenza.credentials

import synnks.credenza.config.model.ProfileError
import synnks.credenza.model.{ LoginError, SsoApiError }
import synnks.credenza.model.SsoApiError.{ Operation, SetupFailure }

enum CredentialError {
  case Configuration(error: ProfileError)
  case Login(error: LoginError)
  case Api(operation: Operation, error: SsoApiError)
  case ClientSetup(error: SetupFailure)
  case ExpiredCredentials

  def message: String = this match {
    case Configuration(error)  => error.message
    case Login(error)          => error.message
    case Api(operation, error) => s"$operation: ${error.message}"
    case ClientSetup(error)    => error.message
    case ExpiredCredentials    => "The resolved role credentials have expired."
  }
}

object CredentialError {
  type Result[A] = Either[CredentialError, A]
}
