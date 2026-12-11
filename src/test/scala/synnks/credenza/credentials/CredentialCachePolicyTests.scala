package synnks.credenza.credentials

import cats.data.NonEmptyChain
import munit.FunSuite
import synnks.credenza.TestFixtures.roleCredentials
import synnks.credenza.config.model.ProfileError
import synnks.credenza.credentials.CredentialCachePolicy.Error
import synnks.credenza.credentials.CredentialRecovery.*
import synnks.credenza.model.{ LoginError, SsoApiError }
import synnks.credenza.model.SsoApiError.{ Operation, ResponseFailure, SetupFailure }

import java.time.Instant
import scala.concurrent.duration.*

class CredentialCachePolicyTests extends FunSuite {
  private val now         = Instant.EPOCH
  private val elapsed     = 1.hour
  private val credentials = roleCredentials(now.plusSeconds(3600))
  private val operation   = Operation.GetRoleCredentials
  private val policy      = CredentialCachePolicy.default
  private val initial     = policy.update(None, Right(credentials), now, elapsed)

  test("short-lived loads remain usable but expired loads enter retry policy") {
    val short   = policy.update(None, Right(credentials.copy(expiration = now.plusSeconds(60))), now, elapsed)
    assert(short.needsLoad(now, elapsed))
    assert(short.resultAt(now).isRight)
    val expired = policy.update(None, Right(credentials.copy(expiration = now)), now, elapsed)
    assertEquals(expired.resultAt(now), Left(CredentialError.ExpiredCredentials))
    assert(!expired.needsLoad(now, elapsed))
  }

  test("reject invalid policy settings with typed errors") {
    List(
      (Duration.Zero - 1.second, 30.seconds, Error.NegativeRenewalMargin),
      (5.minutes, Duration.Zero, Error.NonPositiveRetryDelay),
      (5.minutes, Duration.Zero - 1.second, Error.NonPositiveRetryDelay)
    ).foreach { (margin, retry, expected) =>
      assertEquals(CredentialCachePolicy.from(margin, retry), Left(expected))
    }
  }

  private def apiErrors(errors: SsoApiError*): List[CredentialError] =
    errors.toList.map(error => CredentialError.Api(operation, error))

  List(
    (
      RetryLater,
      elapsed + 30.seconds,
      Some(credentials),
      apiErrors(
        SsoApiError.Throttled,
        SsoApiError.TimedOut,
        SsoApiError.ConnectionFailed,
        SsoApiError.ServiceUnavailable(503)
      ) :+
        CredentialError.ExpiredCredentials
    ),
    (
      ReloadLogin,
      elapsed,
      Some(credentials),
      apiErrors(
        SsoApiError.AccessTokenRejected,
        SsoApiError.ClientRegistrationRejected,
        SsoApiError.RefreshGrantRejected
      ) ++
        List(
          CredentialError.Login(LoginError.ExpiredToken),
          CredentialError.Login(LoginError.NotFound),
          CredentialError.Login(LoginError.Unreadable),
          CredentialError.Login(LoginError.InvalidRecord(NonEmptyChain.one(LoginError.RecordError.MalformedJson)))
        )
    ),
    (
      CheckConfiguration,
      elapsed,
      None,
      apiErrors(SsoApiError.AccessDenied, SsoApiError.ResourceNotFound, SsoApiError.InvalidRequest) ++
        List(
          CredentialError.Login(LoginError.SessionMismatch),
          CredentialError.Configuration(ProfileError.ConfigMissing),
          CredentialError.ClientSetup(SetupFailure.InvalidConfiguration)
        )
    ),
    (CheckTrust, elapsed, None, apiErrors(SsoApiError.TlsRejected)),
    (
      Investigate,
      elapsed,
      None,
      apiErrors(
        SsoApiError.InvalidResponse(ResponseFailure.Malformed),
        SsoApiError.UnexpectedSdkFailure,
        SsoApiError.UnexpectedStatus(418)
      ) :+ CredentialError.ClientSetup(SetupFailure.InitializationFailed)
    )
  ).foreach { (recovery, retryAt, fallback, errors) =>
    test(s"$recovery determines cooldown and fallback") {
      errors.foreach { error =>
        val entry = policy.update(Some(initial), Left(error), now, elapsed)
        assertEquals(CredentialRecovery.from(error), recovery)
        assert(!entry.needsLoad(now, retryAt - 1.nano))
        assert(entry.needsLoad(now, retryAt))
        assertEquals(entry.resultAt(now), fallback.toRight(error))
      }
    }
  }

  test("setup failures render the same message at either boundary") {
    List(
      SetupFailure.InvalidConfiguration -> "The SSO client configuration is invalid.",
      SetupFailure.InitializationFailed -> "The SSO clients could not be initialized."
    ).foreach { (error, message) =>
      assertEquals(error.message, message)
      assertEquals(CredentialError.ClientSetup(error).message, message)
    }
  }
}
