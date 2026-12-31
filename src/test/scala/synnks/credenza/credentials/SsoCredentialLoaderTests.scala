package synnks.credenza.credentials

import cats.effect.{ IO, Resource }
import cats.syntax.all.*
import munit.CatsEffectSuite
import synnks.credenza.TestFixtures.{ roleCredentials, roleSource, secret, session }
import synnks.credenza.aws.sso.{ LoginError, RoleRequest, SsoApiError, SsoLogin }
import synnks.credenza.aws.sso.RoleRequest.ForRegion
import synnks.credenza.aws.sso.SsoApiError.{ Operation, SetupFailure }

import java.time.Instant

class SsoCredentialLoaderTests extends CatsEffectSuite {
  private val now         = Instant.EPOCH
  private val expiry      = now.plusSeconds(3600)
  private val accessToken = secret("synthetic-token")
  private val source      = roleSource
  private val login       = SsoLogin(session.startUrl, session.region, accessToken, expiry, None)
  private val credentials = roleCredentials(expiry)

  List(
    ("success", now, now, Right(credentials), 1),
    ("login expires during acquisition", expiry, expiry, Left(CredentialError.Login(LoginError.ExpiredToken)), 0),
    ("credentials expire during release", now, expiry, Left(CredentialError.ExpiredCredentials), 1)
  ).foreach { (label, acquiredAt, releasedAt, expected, expectedCalls) =>
    test(s"load credentials: $label") {
      for {
        clock               <- IO.ref(now)
        calls               <- IO.ref(0)
        closed              <- IO.ref(false)
        request: RoleRequest = (account, role, token) =>
                                 IO {
                                   assertEquals(account, source.accountId)
                                   assertEquals(role, source.roleName)
                                   assertEquals(token, accessToken)
                                 } *> calls.update(_ + 1).as(Right(credentials))
        clients: ForRegion   = region =>
                                 Resource.make(
                                   IO(assertEquals(region, session.region)) *> clock
                                     .set(acquiredAt)
                                     .as(Right(request): Either[SetupFailure, RoleRequest])
                                 )(_ => closed.set(true) *> clock.set(releasedAt))
        result              <- new SsoCredentialLoader(_ => IO.pure(Right(login)), clients, clock.get).load(source)
        total               <- calls.get
        released            <- closed.get
      } yield {
        assertEquals(result, expected)
        assertEquals(total, expectedCalls)
        assert(released)
      }
    }
  }

  test("missing or expired login never acquires an API client") {
    val unused: ForRegion = _ => IO(fail("Unexpected client acquisition")).toResource
    List(
      Left(LoginError.NotFound)          -> LoginError.NotFound,
      Right(login.copy(expiresAt = now)) -> LoginError.ExpiredToken
    ).traverse_ { (value, expected) =>
      new SsoCredentialLoader(_ => IO.pure(value), unused, IO.pure(now))
        .load(source)
        .map(result => assertEquals(result, Left(CredentialError.Login(expected))))
    }
  }

  test("propagate typed client setup and API failures") {
    val request: RoleRequest = (_, _, _) => IO.pure(Left(SsoApiError.AccessTokenRejected))
    List(
      Left(SetupFailure.InitializationFailed) -> CredentialError.ClientSetup(SetupFailure.InitializationFailed),
      Right(request)                          -> CredentialError.Api(Operation.GetRoleCredentials, SsoApiError.AccessTokenRejected)
    ).traverse_ { (client, expected) =>
      val loader = new SsoCredentialLoader(_ => IO.pure(Right(login)), _ => Resource.pure(client), IO.pure(now))
      loader.load(source).map(result => assertEquals(result, Left(expected)))
    }
  }
}
