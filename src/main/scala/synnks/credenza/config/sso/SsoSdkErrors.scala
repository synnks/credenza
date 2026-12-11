package synnks.credenza.config.sso

import io.circe.parser.parse
import io.netty.channel.ConnectTimeoutException
import io.netty.handler.ssl.SslHandshakeTimeoutException
import io.netty.handler.timeout.TimeoutException as NettyTimeoutException
import software.amazon.awssdk.awscore.exception.{ AwsErrorDetails, AwsServiceException }
import software.amazon.awssdk.core.exception.{ ApiCallAttemptTimeoutException, ApiCallTimeoutException, SdkException }
import software.amazon.awssdk.thirdparty.jackson.core.JsonProcessingException
import synnks.credenza.model.SsoApiError as Error
import synnks.credenza.model.SsoApiError.{ Operation, ResponseFailure }

import java.io.IOException
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException

private[sso] object SsoSdkErrors {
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
        _: NettyTimeoutException | _: ConnectTimeoutException | _: SslHandshakeTimeoutException =>
      Error.TimedOut
    case _: SSLException              => Error.TlsRejected
    case _: IOException               => Error.ConnectionFailed
  }

  def fromSdk(error: SdkException, operation: Operation): Error = {
    val detected = causes(error).flatMap(causeFailure.lift).toSet
    causePrecedence.find(detected.contains).getOrElse(sdkFailure(error, operation))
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

  private def oauthCode(details: AwsErrorDetails): Option[String] = for {
    body <- Option(details.rawResponse())
    json <- parse(body.asUtf8String()).toOption
    code <- json.hcursor.get[String]("error").toOption
  } yield code
}
