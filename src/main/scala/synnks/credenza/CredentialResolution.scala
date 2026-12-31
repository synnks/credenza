package synnks.credenza

import cats.data.EitherT
import cats.effect.ResourceIO
import synnks.credenza.aws.cli.{ AwsCliProfileSource, SsoTokenStore }
import synnks.credenza.aws.sso.RoleRequest
import synnks.credenza.aws.sso.SsoApiError.SetupFailure
import synnks.credenza.aws.sso.sdk.SsoApiClient
import synnks.credenza.credentials.*
import synnks.credenza.credentials.cache.CaffeineRoleCredentialCache.cached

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
