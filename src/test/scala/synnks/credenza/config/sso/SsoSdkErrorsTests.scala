package synnks.credenza.config.sso

import io.circe.Json
import io.netty.channel.ConnectTimeoutException
import io.netty.handler.ssl.SslHandshakeTimeoutException
import io.netty.handler.timeout.ReadTimeoutException
import munit.FunSuite
import software.amazon.awssdk.awscore.exception.{ AwsErrorDetails, AwsServiceException }
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.ssooidc.model.SsoOidcException
import software.amazon.awssdk.thirdparty.jackson.core.JsonParseException
import synnks.credenza.model.SsoApiError as Error
import synnks.credenza.model.SsoApiError.{ Operation, ResponseFailure }

import java.io.IOException
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLHandshakeException

class SsoSdkErrorsTests extends FunSuite {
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

  test("preserve transport and response causes, with unknown SDK failures classified explicitly") {
    List(
      new IOException("synthetic-secret")                  -> Error.ConnectionFailed,
      new SSLHandshakeException("synthetic-secret")        -> Error.TlsRejected,
      new TimeoutException("synthetic-secret")             -> Error.TimedOut,
      new ConnectTimeoutException("synthetic-secret")      -> Error.TimedOut,
      new SslHandshakeTimeoutException("synthetic-secret") -> Error.TimedOut,
      ReadTimeoutException.INSTANCE                        -> Error.TimedOut,
      new SsoResponseLimit.Exceeded                        -> Error.InvalidResponse(ResponseFailure.TooLarge),
      new JsonParseException(null, "synthetic-secret")     -> Error.InvalidResponse(ResponseFailure.Malformed)
    ).foreach { (cause, expected) =>
      val error  = SdkClientException.builder().message("synthetic-secret").cause(cause).build()
      val result = SsoSdkErrors.fromSdk(error, Operation.GetRoleCredentials)
      assertEquals(result, expected)
      assert(!result.message.contains("synthetic-secret"))
    }
    assertEquals(
      SsoSdkErrors.fromSdk(SdkClientException.create("synthetic-secret"), Operation.RefreshToken),
      Error.UnexpectedSdkFailure
    )
  }

  test("local response and timeout causes outrank a service status") {
    val invalid = new SsoResponseLimit.Exceeded
    val timeout = new TimeoutException("synthetic-secret")
    timeout.initCause(invalid)
    val error   = SsoOidcException.builder().statusCode(429).cause(timeout).build()
    assertEquals(SsoSdkErrors.fromSdk(error, Operation.RefreshToken), Error.InvalidResponse(ResponseFailure.TooLarge))
  }

  test("use the OAuth body only when SDK metadata lacks an error code") {
    val body =
      Json.obj("error" -> Json.fromString("invalid_grant"), "error_description" -> Json.fromString("synthetic-secret"))
    List(Some("InvalidClientException") -> Error.ClientRegistrationRejected, None -> Error.RefreshGrantRejected)
      .foreach { (code, expected) =>
        val details = AwsErrorDetails.builder().rawResponse(SdkBytes.fromUtf8String(body.noSpaces))
        code.foreach(details.errorCode)
        val error   = SsoOidcException.builder().statusCode(400).awsErrorDetails(details.build()).build()
        assertEquals(SsoSdkErrors.fromSdk(error, Operation.RefreshToken), expected)
      }
  }
}
