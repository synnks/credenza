package synnks.credenza.aws.sso.sdk

import io.circe.Decoder
import io.circe.parser.decode
import io.netty.channel.ConnectTimeoutException
import io.netty.handler.ssl.SslHandshakeTimeoutException
import io.netty.handler.timeout.TimeoutException as NettyTimeoutException
import software.amazon.awssdk.awscore.exception.{ AwsErrorDetails, AwsServiceException }
import software.amazon.awssdk.core.exception.{ ApiCallAttemptTimeoutException, ApiCallTimeoutException, SdkException }
import software.amazon.awssdk.thirdparty.jackson.core.JsonProcessingException
import synnks.credenza.aws.sso.SsoApiError as Error
import synnks.credenza.aws.sso.SsoApiError.{ Operation, ResponseFailure, SetupFailure }

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException

private[sdk] object SsoSdkErrors {
  private val causePrecedence = List(
    Error.InvalidResponse(ResponseFailure.TooLarge),
    Error.InvalidResponse(ResponseFailure.Malformed),
    Error.TimedOut,
    Error.TlsRejected,
    Error.ConnectionFailed
  )

  private val causeFailure: PartialFunction[Throwable, Error] = {
    case _: SsoResponseLimit.Exceeded => Error.InvalidResponse(ResponseFailure.TooLarge)
    case _: JsonProcessingException   => Error.InvalidResponse(ResponseFailure.Malformed)
    case _: ApiCallTimeoutException | _: ApiCallAttemptTimeoutException | _: TimeoutException |
        _: SocketTimeoutException | _: NettyTimeoutException | _: ConnectTimeoutException |
        _: SslHandshakeTimeoutException =>
      Error.TimedOut
    case _: SSLException              => Error.TlsRejected
    case _: IOException               => Error.ConnectionFailed
  }

  val setupFailure: PartialFunction[Throwable, SetupFailure] = {
    case _: IllegalArgumentException      => SetupFailure.InvalidConfiguration
    case _: SdkException | _: IOException => SetupFailure.InitializationFailed
  }

  def requestFailure(operation: Operation): PartialFunction[Throwable, Error] =
    Function.unlift {
      case error: SdkException                      => Some(fromSdk(error, operation))
      case error if causeFailure.isDefinedAt(error) => fromCauses(error)
      case _                                        => None
    }

  def fromSdk(error: SdkException, operation: Operation): Error =
    fromCauses(error).getOrElse(sdkFailure(error, operation))

  private def fromCauses(error: Throwable): Option[Error] = {
    val detected = causes(error).flatMap(causeFailure.lift).toSet
    causePrecedence.find(detected.contains)
  }

  def causes(error: Throwable): Iterator[Throwable] =
    Iterator.unfold(Option(error))(_.map(cause => cause -> Option(cause.getCause)))

  private def sdkFailure(error: SdkException, operation: Operation): Error = error match {
    case service: AwsServiceException => serviceFailure(service.statusCode(), serviceCode(service), operation)
    case _                            => Error.UnexpectedSdkFailure
  }

  private def serviceFailure(status: Int, code: Option[String], operation: Operation): Error =
    if (status >= 500 && status <= 599) Error.ServiceUnavailable(status)
    else if (status == 429 || code.contains("SlowDownException") || code.contains("slow_down")) Error.Throttled
    else
      (operation, code) match {
        case (Operation.RefreshToken, Some("invalid_client" | "InvalidClientException")) =>
          Error.ClientRegistrationRejected
        case (
              Operation.RefreshToken,
              Some("invalid_grant" | "InvalidGrantException" | "expired_token" | "ExpiredTokenException")
            ) =>
          Error.RefreshGrantRejected
        case _                                                                           =>
          status match {
            case 401 if operation == Operation.GetRoleCredentials => Error.AccessTokenRejected
            case 401 | 403                                        => Error.AccessDenied
            case 404                                              => Error.ResourceNotFound
            case 400                                              => Error.InvalidRequest
            case _                                                => Error.UnexpectedStatus(status)
          }
      }

  private def serviceCode(error: AwsServiceException): Option[String] =
    Option(error.awsErrorDetails()).flatMap(details => Option(details.errorCode()).orElse(oauthCode(details)))

  final private case class OAuthError(error: String) derives Decoder

  private def oauthCode(details: AwsErrorDetails): Option[String] =
    Option(details.rawResponse()).flatMap(body => decode[OAuthError](body.asUtf8String()).toOption.map(_.error))
}
