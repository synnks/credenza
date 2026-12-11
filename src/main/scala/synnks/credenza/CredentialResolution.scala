package synnks.credenza

import cats.effect.{ Clock, IO, Resource }
import synnks.credenza.awscli.{ AwsCliProfileSource, SsoTokenStore }
import synnks.credenza.credentials.*
import synnks.credenza.model.SsoApiError.SetupFailure
import synnks.credenza.sso.SsoApiClient

import scala.concurrent.duration.*

object CredentialResolution {
  def resource(
    profiles: ProfileSource = AwsCliProfileSource.host,
    timeout: FiniteDuration = 30.seconds
  ): Resource[IO, Either[SetupFailure, CredentialResolver]] =
    resourceWithClients(profiles, SsoApiClient.roleClients(timeout))

  private[credenza] def resourceWithClients(
    profiles: ProfileSource,
    clients: Resource[IO, Either[SetupFailure, RoleRequest.ForRegion]]
  ): Resource[IO, Either[SetupFailure, CredentialResolver]] =
    clients.map(_.map { regional =>
      val loader = new SsoCredentialLoader(SsoTokenStore.read, regional, Clock[IO].realTimeInstant)
      new CredentialResolver(profiles, loader)
    })
}
