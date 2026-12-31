package synnks.credenza.aws.sso.sdk

import cats.effect.{ IO, Resource }
import cats.syntax.all.*
import io.netty.handler.ssl.SslProvider
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.http.async.SdkAsyncHttpClient
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient
import software.amazon.awssdk.regions.Region as AwsRegion
import software.amazon.awssdk.services.sso.SsoAsyncClient
import software.amazon.awssdk.services.sso.model.{ GetRoleCredentialsRequest, GetRoleCredentialsResponse }
import software.amazon.awssdk.services.ssooidc.SsoOidcAsyncClient
import software.amazon.awssdk.services.ssooidc.model.{ CreateTokenRequest, CreateTokenResponse }
import synnks.credenza.Secret
import synnks.credenza.aws.{ AccountId, Region, RoleCredentials, RoleName }
import synnks.credenza.aws.sso.{ RoleRequest, SsoApiError as Error }
import synnks.credenza.aws.sso.SsoApiError.{ Operation, ResponseFailure, SetupFailure }
import synnks.credenza.aws.sso.SsoLogin.RefreshMaterial

import java.net.URI
import java.time.Instant
import java.util.concurrent.{ CancellationException, CompletableFuture }
import scala.concurrent.duration.*

/** Unsigned AWS SDK clients for IAM Identity Center and OIDC. */
object SsoApiClient {
  private[sdk] inline val MaxResponseBytes = 1024 * 1024
  private val invalidFields                = Error.InvalidResponse(ResponseFailure.InvalidFields)

  /** Opens a shared HTTP transport and returns a factory for regional role clients.
    * Each client must be released before the factory goes out of scope.
    * SDK retries are disabled.
    */
  def roleClients(timeout: FiniteDuration): Resource[IO, Either[SetupFailure, RoleRequest.ForRegion]] =
    roleClientsWithTransport(
      Resource.fromAutoCloseable(IO.blocking(NettyNioAsyncHttpClient.builder().sslProvider(SslProvider.JDK).build())),
      timeout
    )

  private[credenza] def roleClientsWithTransport(
    transport: Resource[IO, SdkAsyncHttpClient],
    timeout: FiniteDuration
  ): Resource[IO, Either[SetupFailure, RoleRequest.ForRegion]] =
    connectionWithTransport(transport, timeout).map(_.map(shared => region => shared.role(region)))

  private def typedSetup[A](resource: Resource[IO, A]): Resource[IO, Either[SetupFailure, A]] =
    resource.map(_.asRight[SetupFailure]).recover(SsoSdkErrors.setupFailure.andThen(Left(_)))

  private[sdk] def connectionWithTransport(
    transport: Resource[IO, SdkAsyncHttpClient],
    timeout: FiniteDuration
  ): Resource[IO, Either[SetupFailure, Connection]] =
    typedSetup(for {
      responseLimit <- SsoResponseLimit.resource
      configuration <- IO.delay {
                         ClientOverrideConfiguration
                           .builder()
                           .apiCallTimeout(java.time.Duration.ofNanos(timeout.toNanos))
                           .retryStrategy(AwsRetryStrategy.doNotRetry())
                           .addExecutionInterceptor(responseLimit)
                           .build()
                       }.toResource
      http          <- transport
    } yield new Connection(http, configuration))

  final private[sdk] class Connection private[SsoApiClient] (
    http: SdkAsyncHttpClient,
    configuration: ClientOverrideConfiguration
  ) {
    def role(region: Region, endpoint: Option[URI] = None): Resource[IO, Either[SetupFailure, RoleRequest]] =
      typedSetup(
        Resource
          .fromAutoCloseable(IO.blocking {
            val builder = SsoAsyncClient
              .builder()
              .region(AwsRegion.of(region.value))
              .credentialsProvider(AnonymousCredentialsProvider.create())
              .httpClient(http)
              .overrideConfiguration(configuration)
            endpoint.foreach(builder.endpointOverride)
            builder.build()
          })
          .map(requestRole)
      )

    def refresh(region: Region, endpoint: Option[URI] = None): Resource[IO, Either[SetupFailure, RefreshRequest]] =
      typedSetup(
        Resource
          .fromAutoCloseable(IO.blocking {
            val builder = SsoOidcAsyncClient
              .builder()
              .region(AwsRegion.of(region.value))
              .credentialsProvider(AnonymousCredentialsProvider.create())
              .httpClient(http)
              .overrideConfiguration(configuration)
            endpoint.foreach(builder.endpointOverride)
            builder.build()
          })
          .map(requestRefresh)
      )
  }

  private[sdk] def requestRole(sso: SsoAsyncClient): RoleRequest = (accountId, roleName, accessToken) =>
    execute(Operation.GetRoleCredentials) {
      sso.getRoleCredentials(
        GetRoleCredentialsRequest
          .builder()
          .accountId(accountId.value)
          .roleName(roleName.value)
          .accessToken(accessToken.value)
          .build()
      )
    }(roleCredentials)

  private[sdk] type RefreshRequest = RefreshMaterial => IO[Either[Error, RefreshedToken]]

  private[sdk] def requestRefresh(oidc: SsoOidcAsyncClient): RefreshRequest = material =>
    execute(Operation.RefreshToken) {
      oidc.createToken(
        CreateTokenRequest
          .builder()
          .clientId(material.clientId.value)
          .clientSecret(material.clientSecret.value)
          .grantType("refresh_token")
          .refreshToken(material.refreshToken.value)
          .build()
      )
    }(refreshedToken)

  private def execute[A, B](
    operation: Operation
  )(call: => CompletableFuture[A])(validate: A => Either[Error, B]): IO[Either[Error, B]] =
    IO.fromCompletableFuture(IO.delay(call))
      .recoverWith { case _: CancellationException =>
        IO.canceled *> IO.raiseError(new CancellationException("SSO request was canceled."))
      }
      .map(_.asRight[Error])
      .recover(SsoSdkErrors.requestFailure(operation).andThen(Left(_)))
      .map(_.flatMap(validate))

  final case class RefreshedToken private[sdk] (
    accessToken: Secret,
    expiresIn: FiniteDuration,
    refreshToken: Option[Secret]
  )

  private def secret(value: String): Either[Error, Secret] =
    Secret.from(value).toRight(invalidFields)

  private def roleCredentials(response: GetRoleCredentialsResponse): Either[Error, RoleCredentials] = for {
    credentials  <- Option(response.roleCredentials()).toRight(invalidFields)
    accessKey    <- secret(credentials.accessKeyId())
    secretKey    <- secret(credentials.secretAccessKey())
    sessionToken <- secret(credentials.sessionToken())
    expiration   <- Option(credentials.expiration()).filter(_.longValue > 0L).toRight(invalidFields)
  } yield RoleCredentials(
    accessKeyId = accessKey,
    secretAccessKey = secretKey,
    sessionToken = sessionToken,
    expiration = Instant.ofEpochMilli(expiration.longValue)
  )

  private def refreshedToken(response: CreateTokenResponse): Either[Error, RefreshedToken] = for {
    accessToken  <- secret(response.accessToken())
    expiresIn    <- Option(response.expiresIn()).filter(_.intValue > 0).toRight(invalidFields)
    refreshToken <- Option(response.refreshToken()).traverse(secret)
  } yield RefreshedToken(accessToken, expiresIn.longValue.seconds, refreshToken)

}
