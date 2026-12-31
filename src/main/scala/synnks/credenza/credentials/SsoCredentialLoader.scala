package synnks.credenza.credentials

import cats.data.EitherT
import cats.effect.IO
import synnks.credenza.Secret
import synnks.credenza.aws.RoleCredentials
import synnks.credenza.aws.sso.{ LoginError, RoleRequest, SsoLogin, SsoRoleSource }
import synnks.credenza.aws.sso.SsoApiError.{ Operation, SetupFailure }

import java.time.Instant

/** A [[CredentialLoader]] backed by the AWS CLI login cache and IAM Identity Center. */
final class SsoCredentialLoader(
  readLogin: SsoRoleSource => IO[Either[LoginError, SsoLogin]],
  clients: RoleRequest.ForRegion,
  now: IO[Instant] = IO.realTimeInstant
) extends CredentialLoader {

  /** Exchanges the cached access token for role credentials.
    *
    * Skips the request if the token expires while the client is opening.
    * The returned credentials must still be valid after the client closes.
    */
  def load(source: SsoRoleSource): IO[Either[CredentialError, RoleCredentials]] = {
    val result = for {
      login <- EitherT(readLogin(source)).leftMap[CredentialError](CredentialError.Login.apply)
      _     <- usableToken(login)
      role  <- EitherT(clients(source.session.region).use(client => request(source, login, client)))
      valid <- EitherT(now.map(at => Either.cond(role.isValidAt(at), role, CredentialError.ExpiredCredentials)))
    } yield valid
    result.value
  }

  private def usableToken(login: SsoLogin): EitherT[IO, CredentialError, Secret] =
    EitherT(
      now.map(at => Either.cond(login.isValidAt(at), login.accessToken, CredentialError.Login(LoginError.ExpiredToken)))
    )

  private def request(
    source: SsoRoleSource,
    login: SsoLogin,
    client: Either[SetupFailure, RoleRequest]
  ): IO[Either[CredentialError, RoleCredentials]] = {
    val result = for {
      api   <- EitherT.fromEither[IO](client).leftMap[CredentialError](CredentialError.ClientSetup.apply)
      token <- usableToken(login)
      role  <- EitherT(api.getRoleCredentials(source.accountId, source.roleName, token))
                 .leftMap[CredentialError](CredentialError.Api(Operation.GetRoleCredentials, _))
    } yield role
    result.value
  }
}
