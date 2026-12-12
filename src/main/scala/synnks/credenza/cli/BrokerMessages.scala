package synnks.credenza.cli

import synnks.credenza.broker.BrokerProtocol.Rejection
import synnks.credenza.broker.LocalBroker.{ ClientFailure, ServeFailure }
import synnks.credenza.credentials.CredentialRecovery

private[credenza] object BrokerMessages {
  private val privateDirectory =
    "The broker socket must be in a directory owned by the current user with permissions 0700."

  private val staleSocketRecovery =
    "If a socket file remains, confirm no broker is using it before removing it and retrying."

  def client(failure: ClientFailure): String = failure match {
    case ClientFailure.UnsafeDirectory => privateDirectory
    case ClientFailure.Unavailable     =>
      "Cannot contact the Credenza broker. Start it with `credenza serve` and check the socket path."
    case ClientFailure.TimedOut        => "The Credenza broker request timed out."
    case ClientFailure.InvalidResponse => "The Credenza broker returned an invalid response."
    case ClientFailure.RequestTooLarge => "The credential request exceeds the broker's size limit."
  }

  def serve(failure: ServeFailure): String = failure match {
    case ServeFailure.UnsafeDirectory           => privateDirectory
    case ServeFailure.CannotBind                =>
      s"Could not bind the Credenza broker socket. Check the socket path and whether a broker is already running. $staleSocketRecovery"
    case ServeFailure.SocketIdentityUnavailable =>
      s"Could not verify ownership of the Credenza broker socket after binding. Use a local filesystem that supports socket file identities. $staleSocketRecovery"
    case ServeFailure.Unexpected                => "The Credenza broker could not start or stopped unexpectedly."
  }

  def rejection(error: Rejection): String = error match {
    case Rejection.InvalidRequest                                           => "Invalid credential request."
    case Rejection.TimedOut                                                 => "Credential resolution timed out."
    case Rejection.ResolutionUnavailable                                    => "The broker could not resolve role credentials."
    case Rejection.ResponseTooLarge                                         => "The credential response exceeds the broker's size limit."
    case Rejection.LoginRequired(session, detail)                           =>
      s"$detail Run `aws sso login --sso-session=${session.value}` and try again."
    case Rejection.ResolutionFailed(CredentialRecovery.ReloadLogin, detail) =>
      s"$detail Sign in to AWS IAM Identity Center and try again."
    case Rejection.ResolutionFailed(_, detail)                              => detail
  }
}
