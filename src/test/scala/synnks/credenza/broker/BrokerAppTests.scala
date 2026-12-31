package synnks.credenza.broker

import cats.effect.IO
import munit.CatsEffectSuite
import synnks.credenza.TestFixtures.{ roleCredentials, roleSource, session }
import synnks.credenza.aws.config.ConfigNames.ProfileName
import synnks.credenza.aws.config.model.ProfileError
import synnks.credenza.aws.sso.{ LoginError, SsoApiError }
import synnks.credenza.aws.sso.SsoApiError.Operation
import synnks.credenza.broker.protocol.BrokerProtocol.{ Rejection, Reply }
import synnks.credenza.credentials.{ CredentialError, CredentialRecovery, CredentialResolver }

import java.time.Instant

class BrokerAppTests extends CatsEffectSuite {
  private val profile = ProfileName("staging")

  test("a profile lookup failure has no session and never loads credentials") {
    val app       = BrokerApp(
      CredentialResolver(
        _ => IO.pure(Left(ProfileError.ConfigMissing)),
        _ => IO(fail("Unexpected credential load"))
      )
    )
    val rejection = Rejection.ResolutionFailed(
      CredentialRecovery.CheckConfiguration,
      "AWS profile 'staging': The AWS configuration file was not found."
    )
    assertIO(app(profile), Reply.Refused(rejection))
  }

  test("only login failures that need a new login request one for the resolved session") {
    val context                                   = "AWS profile 'staging', SSO session 'Work': "
    def handle(error: CredentialError): IO[Reply] =
      BrokerApp(CredentialResolver(_ => IO.pure(Right(roleSource)), _ => IO.pure(Left(error))))(profile)

    val expired   = Rejection.LoginRequired(session.name, context + "The cached SSO login has expired.")
    val mismatch  = Rejection.ResolutionFailed(
      CredentialRecovery.CheckConfiguration,
      context + "The cached SSO login does not match the selected session."
    )
    val throttled = Rejection.ResolutionFailed(
      CredentialRecovery.RetryLater,
      context + "GetRoleCredentials: The SSO service is throttling requests."
    )
    for {
      _ <- assertIO(handle(CredentialError.Login(LoginError.ExpiredToken)), Reply.Refused(expired))
      _ <- assertIO(handle(CredentialError.Login(LoginError.SessionMismatch)), Reply.Refused(mismatch))
      _ <- assertIO(
             handle(CredentialError.Api(Operation.GetRoleCredentials, SsoApiError.Throttled)),
             Reply.Refused(throttled)
           )
    } yield ()
  }

  test("a credential load defect stays private and the same handler can serve another request") {
    val credentials = roleCredentials(Instant.parse("2035-01-01T00:00:00Z"))
    for {
      failed <- IO.ref(false)
      app     = BrokerApp(
                  CredentialResolver(
                    _ => IO.pure(Right(roleSource)),
                    _ =>
                      failed.getAndSet(true).flatMap {
                        case false => IO.raiseError(new IllegalStateException("synthetic private detail"))
                        case true  => IO.pure(Right(credentials))
                      }
                  )
                )
      _      <- assertIO(app(profile), Reply.Refused(Rejection.ResolutionUnavailable))
      _      <- assertIO(app(profile), Reply.Granted(credentials))
    } yield ()
  }
}
