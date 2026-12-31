package synnks.credenza.cli

import synnks.credenza.broker.BrokerFailure
import synnks.credenza.broker.protocol.BrokerProtocol.Rejection
import synnks.credenza.credentials.CredentialRecovery

private[cli] object BrokerMessages {
  def failure(error: BrokerFailure): String = error match {
    case BrokerFailure.InvalidDirectory =>
      "Cannot use the broker directory. Choose a dedicated directory with permissions 0700."
    case BrokerFailure.Unavailable      =>
      "Cannot contact the Credenza broker. Start it with `credenza serve` and check the broker directory."
    case BrokerFailure.TimedOut         => "The Credenza broker request timed out."
    case BrokerFailure.InvalidResponse  => "The Credenza broker returned an invalid response."
    case BrokerFailure.RequestTooLarge  => "The credential request exceeds the broker's size limit."
    case BrokerFailure.AlreadyRunning   => "A Credenza broker is already running in this directory."
    case BrokerFailure.CannotBind       =>
      "Could not bind the Credenza broker socket. Use a short broker directory path on a local filesystem."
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
