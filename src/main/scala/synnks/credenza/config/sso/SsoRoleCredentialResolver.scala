package synnks.credenza.config.sso

import cats.data.{ EitherNec, EitherT }
import cats.effect.{ Clock, IO, Resource }
import cats.syntax.all.*
import synnks.credenza.credentials.RoleRequest
import synnks.credenza.model.{ RoleCredentials, SsoApiError }
import synnks.credenza.model.ConfigNames.ProfileName
import synnks.credenza.model.SsoApiError.SetupFailure
import synnks.credenza.sso.SsoApiClient

import java.time.Instant
import scala.concurrent.duration.*

object SsoRoleCredentialResolver {
  enum Error {
    case Source(error: SsoSource.Error)
    case Api(error: SsoApiError)
    case ClientSetup(error: SetupFailure)
    case ExpiredCredentials

    def message: String = this match {
      case Source(error)      => error.message
      case Api(error)         => error.message
      case ClientSetup(error) => error.message
      case ExpiredCredentials => "The resolved role credentials have expired."
    }
  }

  def resolveHost(
    name: ProfileName,
    timeout: FiniteDuration = 30.seconds
  ): IO[EitherNec[Error, RoleCredentials]] =
    resolveSource(SsoSource.loadHost(name), clients(timeout))

  def resolve(
    location: SsoSource.Locations,
    name: ProfileName,
    timeout: FiniteDuration = 30.seconds
  ): IO[EitherNec[Error, RoleCredentials]] =
    resolveSource(
      Clock[IO].realTimeInstant.flatMap(now => SsoSource.load(location, name, now)),
      clients(timeout)
    )

  private[sso] def resolveSource(
    source: IO[EitherNec[SsoSource.Error, SsoSource.Loaded]],
    client: RoleRequest.ForRegion,
    now: IO[Instant] = Clock[IO].realTimeInstant
  ): IO[EitherNec[Error, RoleCredentials]] =
    source.flatMap {
      case Left(errors)  => IO.pure(Left(errors.map(error => Error.Source(error): Error)))
      case Right(loaded) =>
        val result = for {
          credentials <- EitherT(client(loaded.profile.session.region).use { acquired =>
                           val request = for {
                             api    <- EitherT.fromEither[IO](acquired).leftMap[Error](Error.ClientSetup.apply)
                             before <- EitherT.liftF[IO, Error, Instant](now)
                             token  <- EitherT.fromEither[IO](
                                         loaded.cached.token
                                           .validAccessToken(before)
                                           .leftMap(error => Error.Source(SsoSource.Error.Cache(error)): Error)
                                       )
                             value  <-
                               EitherT(api.getRoleCredentials(loaded.profile.accountId, loaded.profile.roleName, token))
                                 .leftMap(error => Error.Api(error): Error)
                           } yield value
                           request.value
                         })
          after       <- EitherT.liftF[IO, Error, Instant](now)
          _           <- EitherT.cond[IO](credentials.isValidAt(after), (), Error.ExpiredCredentials: Error)
        } yield credentials
        result.value.map(_.toEitherNec)
    }

  private def clients(timeout: FiniteDuration): RoleRequest.ForRegion = region =>
    SsoApiClient.roleClients(timeout).flatMap {
      case Left(error)    => Resource.pure(Left(error))
      case Right(acquire) => acquire(region)
    }
}
