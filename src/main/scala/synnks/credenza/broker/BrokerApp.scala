package synnks.credenza.broker

import cats.effect.IO
import synnks.credenza.aws.config.ConfigNames.ProfileName
import synnks.credenza.broker.protocol.BrokerProtocol.{ Rejection, Reply }
import synnks.credenza.credentials.{ CredentialFailure, CredentialRecovery, CredentialResolver }

final private[credenza] class BrokerApp(resolver: CredentialResolver) extends Function1[ProfileName, IO[Reply]] {
  override def apply(profile: ProfileName): IO[Reply] =
    resolver
      .resolve(profile)
      .map {
        case Left(failure)      => Reply.Refused(rejection(failure))
        case Right(credentials) => Reply.Granted(credentials)
      }
      .handleError(_ => Reply.Refused(Rejection.ResolutionUnavailable))

  private def rejection(failure: CredentialFailure): Rejection = failure match {
    case CredentialFailure.Configuration(profile, error)       =>
      Rejection.ResolutionFailed(
        CredentialRecovery.CheckConfiguration,
        s"AWS profile '${profile.value}': ${error.message}"
      )
    case CredentialFailure.Resolution(profile, session, error) =>
      val detail = s"AWS profile '${profile.value}', SSO session '${session.value}': ${error.message}"
      CredentialRecovery.from(error) match {
        case CredentialRecovery.ReloadLogin => Rejection.LoginRequired(session, detail)
        case recovery                       => Rejection.ResolutionFailed(recovery, detail)
      }
  }
}
