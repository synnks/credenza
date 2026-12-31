package synnks.credenza.aws.sso.sdk

import io.circe.derivation.{ Configuration, ConfiguredEncoder }
import io.circe.syntax.*
import io.netty.channel.ConnectTimeoutException
import io.netty.handler.ssl.SslHandshakeTimeoutException
import io.netty.handler.timeout.ReadTimeoutException
import munit.FunSuite
import software.amazon.awssdk.awscore.exception.{ AwsErrorDetails, AwsServiceException }
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.ssooidc.model.SsoOidcException
import software.amazon.awssdk.thirdparty.jackson.core.JsonParseException
import synnks.credenza.aws.sso.SsoApiError as Error
import synnks.credenza.aws.sso.SsoApiError.{ Operation, ResponseFailure }

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLHandshakeException

class SsoSdkErrorsTests extends FunSuite {
  private given Configuration = Configuration.default.withSnakeCaseMemberNames
  final private case class OAuthResponse(error: String, errorDescription: String) derives ConfiguredEncoder

  private def service(status: Int, code: Option[String]): AwsServiceException = {
    val details = AwsErrorDetails.builder().errorMessage("synthetic-secret")
    code.foreach(details.errorCode)
    SsoOidcException.builder().statusCode(status).message("synthetic-secret").awsErrorDetails(details.build()).build()
  }

  test("classify service rejections by operation and recognized code, without mistaking client errors for outages") {
    List(
      (Operation.GetRoleCredentials, 401, "UnauthorizedException", Error.AccessTokenRejected),
      (Operation.RefreshToken, 401, "unknown", Error.AccessDenied),
      (Operation.RefreshToken, 400, "invalid_client", Error.ClientRegistrationRejected),
      (Operation.RefreshToken, 400, "InvalidClientException", Error.ClientRegistrationRejected),
      (Operation.RefreshToken, 400, "invalid_grant", Error.RefreshGrantRejected),
      (Operation.RefreshToken, 400, "ExpiredTokenException", Error.RefreshGrantRejected),
      (Operation.RefreshToken, 400, "SlowDownException", Error.Throttled),
      (Operation.GetRoleCredentials, 429, "unknown", Error.Throttled),
      (Operation.GetRoleCredentials, 403, "AccessDeniedException", Error.AccessDenied),
      (Operation.GetRoleCredentials, 404, "ResourceNotFoundException", Error.ResourceNotFound),
      (Operation.RefreshToken, 400, "UnsupportedGrantTypeException", Error.InvalidRequest),
      (Operation.RefreshToken, 503, "invalid_grant", Error.ServiceUnavailable(503)),
      (Operation.GetRoleCredentials, 418, "synthetic-secret", Error.UnexpectedStatus(418))
    ).foreach { (operation, status, code, expected) =>
      val result = SsoSdkErrors.fromSdk(service(status, Some(code)), operation)
      assertEquals(result, expected)
      assert(!result.message.contains("synthetic-secret"))
    }
  }

  test("classify direct and SDK-wrapped transport and response failures consistently") {
    val classify = SsoSdkErrors.requestFailure(Operation.GetRoleCredentials).lift
    List(
      new IOException("synthetic-secret")                  -> Error.ConnectionFailed,
      new SSLHandshakeException("synthetic-secret")        -> Error.TlsRejected,
      new TimeoutException("synthetic-secret")             -> Error.TimedOut,
      new SocketTimeoutException("synthetic-secret")       -> Error.TimedOut,
      new ConnectTimeoutException("synthetic-secret")      -> Error.TimedOut,
      new SslHandshakeTimeoutException("synthetic-secret") -> Error.TimedOut,
      ReadTimeoutException.INSTANCE                        -> Error.TimedOut,
      new SsoResponseLimit.Exceeded                        -> Error.InvalidResponse(ResponseFailure.TooLarge),
      new JsonParseException(null, "synthetic-secret")     -> Error.InvalidResponse(ResponseFailure.Malformed)
    ).foreach { (cause, expected) =>
      List(cause, SdkClientException.create("synthetic-secret", cause)).foreach { failure =>
        val result = classify(failure).getOrElse(fail("Unrecognized transport or response failure"))
        assertEquals(result, expected)
        assert(!result.message.contains("synthetic-secret"))
      }
    }
    assertEquals(classify(SdkClientException.create("synthetic-secret")), Some(Error.UnexpectedSdkFailure))
  }

  test("local response and timeout causes outrank a service status") {
    val invalid = new SsoResponseLimit.Exceeded
    val timeout = new TimeoutException("synthetic-secret")
    timeout.initCause(invalid)
    val error   = SsoOidcException.builder().statusCode(429).cause(timeout).build()
    assertEquals(SsoSdkErrors.fromSdk(error, Operation.RefreshToken), Error.InvalidResponse(ResponseFailure.TooLarge))
  }

  test("use the OAuth body only when SDK metadata lacks an error code") {
    val body = OAuthResponse("invalid_grant", "synthetic-secret").asJson.noSpaces
    List(Some("InvalidClientException") -> Error.ClientRegistrationRejected, None -> Error.RefreshGrantRejected)
      .foreach { (code, expected) =>
        val details = AwsErrorDetails.builder().rawResponse(SdkBytes.fromUtf8String(body))
        code.foreach(details.errorCode)
        val error   = SsoOidcException.builder().statusCode(400).awsErrorDetails(details.build()).build()
        assertEquals(SsoSdkErrors.fromSdk(error, Operation.RefreshToken), expected)
      }
  }

  test("an incomplete OAuth body falls back to the HTTP status without exposing the response") {
    val body    = OAuthResponse("invalid_grant", "synthetic-secret").asJson.noSpaces.dropRight(1)
    val details = AwsErrorDetails.builder().rawResponse(SdkBytes.fromUtf8String(body)).build()
    val error   = SsoOidcException.builder().statusCode(400).awsErrorDetails(details).build()
    assertEquals(SsoSdkErrors.fromSdk(error, Operation.RefreshToken), Error.InvalidRequest)
  }
}
