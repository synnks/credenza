package synnks.credenza

import cats.data.EitherT
import cats.effect.ResourceIO
import synnks.credenza.awscli.{ AwsCliProfileSource, SsoTokenStore }
import synnks.credenza.cache.CaffeineRoleCredentialCache.cached
import synnks.credenza.credentials.*
import synnks.credenza.model.SsoApiError.SetupFailure
import synnks.credenza.sso.SsoApiClient

import scala.concurrent.duration.FiniteDuration

/** Credential resolution through the AWS CLI login cache. */
object CredentialResolution {

  /** Allocates a resolver for the lifetime of a broker.
    *
    * All regional clients share one HTTP transport. Releasing the resolver
    * cancels pending loads before closing the transport.
    *
    * `timeout` applies to each SSO request and excludes local file reads.
    */
  def resource(
    timeout: FiniteDuration,
    profiles: ProfileSource = AwsCliProfileSource.host,
    policy: CredentialCachePolicy = CredentialCachePolicy.default
  ): ResourceIO[Either[SetupFailure, CredentialResolver]] =
    resourceWithClients(profiles, policy, SsoApiClient.roleClients(timeout))

  private[credenza] def resourceWithClients(
    profiles: ProfileSource,
    policy: CredentialCachePolicy,
    clients: ResourceIO[Either[SetupFailure, RoleRequest.ForRegion]]
  ): ResourceIO[Either[SetupFailure, CredentialResolver]] =
    EitherT(clients).semiflatMap { forRegion =>
      val loader = SsoCredentialLoader(SsoTokenStore.read, forRegion)
      loader.cached(policy).map(CredentialResolver(profiles, _))
    }.value
}
