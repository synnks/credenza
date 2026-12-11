package synnks.credenza

import cats.effect.{ Clock, IO, Resource }
import synnks.credenza.awscli.{ AwsCliProfileSource, SsoTokenStore }
import synnks.credenza.cache.CaffeineRoleCredentialCache
import synnks.credenza.credentials.*
import synnks.credenza.model.SsoApiError.SetupFailure
import synnks.credenza.sso.SsoApiClient

import scala.concurrent.duration.*

object CredentialResolution {
  def resource(
    profiles: ProfileSource = AwsCliProfileSource.host,
    policy: CredentialCachePolicy = CredentialCachePolicy.default,
    timeout: FiniteDuration = 30.seconds
  ): Resource[IO, Either[SetupFailure, CredentialResolver]] =
    resourceWithClients(profiles, policy, SsoApiClient.roleClients(timeout))

  private[credenza] def resourceWithClients(
    profiles: ProfileSource,
    policy: CredentialCachePolicy,
    clients: Resource[IO, Either[SetupFailure, RoleRequest.ForRegion]]
  ): Resource[IO, Either[SetupFailure, CredentialResolver]] =
    clients.flatMap {
      case Left(error)    => Resource.pure(Left(error))
      case Right(clients) =>
        val loader = new SsoCredentialLoader(SsoTokenStore.read, clients, Clock[IO].realTimeInstant)
        CaffeineRoleCredentialCache
          .resource(loader, policy)
          .map(cache => Right(new CredentialResolver(profiles, cache)))
    }
}
