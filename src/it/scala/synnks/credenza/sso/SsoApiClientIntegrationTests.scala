package synnks.credenza.sso

import cats.effect.{ IO, Outcome, Resource }
import cats.syntax.all.*
import com.github.tomakehurst.wiremock.client.WireMock
import com.github.tomakehurst.wiremock.client.WireMock.*
import com.github.tomakehurst.wiremock.client.{ MappingBuilder, ResponseDefinitionBuilder }
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder
import io.circe.{ Encoder, Json }
import io.circe.derivation.{ Configuration, ConfiguredDecoder, ConfiguredEncoder }
import io.circe.syntax.*
import munit.{ AnyFixture, Assertions, CatsEffectSuite, Location }
import sttp.model.{ HeaderNames, MediaType, Uri }
import synnks.credenza.model.*
import synnks.credenza.model.SsoApiError as Error
import synnks.credenza.model.SsoApiError.ResponseFailure
import synnks.credenza.sso.HttpsTestTls.{ TransportFailure, Trust }
import synnks.credenza.sso.SsoApiClient.RefreshRequest
import synnks.credenza.sso.SsoApiClientIntegrationTests.*
import synnks.credenza.model.SsoLogin.RefreshMaterial

import java.time.Instant
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class SsoApiClientIntegrationTests extends CatsEffectSuite {

  override val munitIOTimeout: FiniteDuration = 2.minutes

  private val connection = ResourceSuiteLocalFixture("https", HttpsTestContainers.resource)

  override def munitFixtures: Seq[AnyFixture[?]] = List(connection)

  private def integration(name: String)(body: => IO[Unit])(using Location): Unit =
    test(name)(body.timeout(scenarioTimeout))

  integration("GetRoleCredentials sends the exact unsigned request over verified HTTPS") {
    val base = connection().baseUri.addPath("role")
    HttpsTestTls.client(connection(), apiTimeout)(_.role(region, Some(base.toJavaUri))).use { (api, _) =>
      val path = urlPathEqualTo(base.addPath("federation", "credentials").pathToString)
      for {
        _        <- stub(get(path).willReturn(okJson(roleResponse.noSpaces)))
        result   <- api.getRoleCredentials(account, roleName, secret("synthetic-access-token"))
        _        <- verifyUnsignedRequest(
                      getRequestedFor(path).withHeader(SsoBearerTokenHeader, equalTo("synthetic-access-token"))
                    )
        requests <- recordedRoleRequests(getRequestedFor(path))
      } yield {
        val credentials = success(result)
        val expected    = RoleQuery(account.value, roleName.value)
        assertEquals(requests, List(RecordedRequest(bodyIsEmpty = true, Some(expected))))
        assertEquals(credentials.accessKeyId.value, "synthetic-key-id")
        assertEquals(credentials.secretAccessKey.value, "synthetic-key")
        assertEquals(credentials.sessionToken.value, "synthetic-session")
        assertEquals(credentials.expiration, Instant.parse("2030-01-01T00:00:00Z"))
      }
    }
  }

  integration("CreateToken sends the exact unsigned JSON grant over verified HTTPS") {
    withClient("refresh") { (base, api) =>
      val path = urlPathEqualTo(base.addPath("token").pathToString)
      for {
        _      <- stub(post(path).willReturn(okJson(tokenResponse.noSpaces)))
        result <- api(material)
        _      <- verifyUnsignedRequest(
                    postRequestedFor(path)
                      .withHeader(HeaderNames.ContentType, equalTo(MediaType.ApplicationJson.toString))
                      .withRequestBody(equalToJson(refreshGrant.noSpaces))
                  )
      } yield {
        val token = success(result)
        assertEquals(token.accessToken.value, "synthetic-new-token")
        assertEquals(token.expiresIn, 1.hour)
        assertEquals(token.refreshToken.map(_.value), Some("synthetic-new-refresh"))
      }
    }
  }

  checkServiceError(
    scenario = "oauth-error",
    source = "an OAuth error body",
    response = jsonResponse(errorResponse.noSpaces, 400)
  )

  checkServiceError(
    scenario = "aws-exception",
    source = "AWS exception metadata",
    response = jsonResponse(errorResponse.noSpaces, 400).withHeader(AmznErrorTypeHeader, "InvalidGrantException")
  )

  integration("HTTPS reports malformed successful response JSON as an invalid response") {
    withClient("malformed") { (base, api) =>
      val malformed = tokenResponse.noSpaces.dropRight(1)
      for {
        _      <- stub(post(urlPathEqualTo(base.addPath("token").pathToString)).willReturn(okJson(malformed)))
        result <- api(material)
      } yield assertEquals(result, Left(Error.InvalidResponse(ResponseFailure.Malformed)))
    }
  }

  integration("a delayed HTTPS response returns a typed timeout") {
    withClient("timeout") { (base, api) =>
      for {
        _      <- stub(
                    post(urlPathEqualTo(base.addPath("token").pathToString))
                      .willReturn(okJson(tokenResponse.noSpaces).withFixedDelay(delayedResponse.toMillis.toInt))
                  )
        result <- api(material)
      } yield assertEquals(result, Left(Error.TimedOut))
    }
  }

  checkOversizedResponse(kind = "successful", status = 200, body = tokenResponse)
  checkOversizedResponse(kind = "service-error", status = 400, body = errorResponse)

  integration("HTTPS rejects an untrusted CA and redacts the TLS failure") {
    rejected(Trust.System, connection().baseUri)
  }

  integration("canceling an SDK request releases the connection for a subsequent request") {
    withClient("cancellation") { (base, api) =>
      val path = urlPathEqualTo(base.addPath("token").pathToString)
      for {
        _       <- stub(
                     post(path)
                       .atPriority(2)
                       .willReturn(okJson(tokenResponse.noSpaces).withFixedDelay(delayedResponse.toMillis.toInt))
                   )
        outcome <- cancelAfterRequest(api(material), postRequestedFor(path))
        _       <- stub(post(path).atPriority(1).willReturn(okJson(tokenResponse.noSpaces)))
        next    <- api(material).timeout(connectionRecoveryTimeout)
      } yield {
        assert(outcome.isCanceled)
        assertEquals(success(next).accessToken.value, "synthetic-new-token")
      }
    }
  }

  integration("HTTPS rejects a trusted certificate for the wrong hostname") {
    rejected(Trust.TestCa, connection().wrongHostUri)
  }

  private def checkServiceError(
    scenario: String,
    source: String,
    response: => ResponseDefinitionBuilder
  )(using Location): Unit =
    integration(s"HTTPS decodes and redacts a service error from $source") {
      withClient(scenario) { (base, api) =>
        for {
          _      <- stub(post(urlPathEqualTo(base.addPath("token").pathToString)).willReturn(response))
          result <- api(material)
        } yield {
          val error = result.swap.getOrElse(fail("Expected an invalid refresh grant"))
          assertEquals(error, Error.RefreshGrantRejected)
          assert(!error.message.contains("synthetic-secret"))
        }
      }
    }

  private def checkOversizedResponse(kind: String, status: Int, body: Json)(using Location): Unit =
    integration(s"HTTPS rejects an oversized $kind response and permits a subsequent request") {
      withClient(s"oversized-$kind") { (base, api) =>
        val path = urlPathEqualTo(base.addPath("token").pathToString)
        for {
          _      <- stub(
                      post(path)
                        .atPriority(2)
                        .willReturn(jsonResponse(body.noSpaces + " " * SsoApiClient.MaxResponseBytes, status))
                    )
          result <- api(material)
          _      <- stub(post(path).atPriority(1).willReturn(okJson(tokenResponse.noSpaces)))
          next   <- api(material).timeout(connectionRecoveryTimeout)
        } yield {
          assertEquals(result, Left(Error.InvalidResponse(ResponseFailure.TooLarge)))
          assertEquals(success(next).accessToken.value, "synthetic-new-token")
        }
      }
    }

  private def withClient[A](scenario: String)(run: (Uri, RefreshRequest) => IO[A]): IO[A] = {
    val base = connection().baseUri.addPath(scenario)
    HttpsTestTls
      .client(connection(), apiTimeout)(_.refresh(region, Some(base.toJavaUri)))
      .use((api, _) => run(base, api))
  }

  private def wireMock: WireMock = new WireMock(connection().adminHost, connection().adminPort)

  private def stub(mapping: MappingBuilder): IO[Unit] = IO.blocking(wireMock.register(mapping)).void

  private def verifyUnsignedRequest(request: RequestPatternBuilder): IO[Unit] = IO.blocking {
    wireMock.verifyThat(1, request.withHeader(HeaderNames.Authorization, absent()).withHeader(AmzDateHeader, absent()))
  }

  private def recordedRoleRequests(request: RequestPatternBuilder): IO[List[RecordedRequest]] = IO.blocking {
    wireMock
      .find(request)
      .asScala
      .iterator
      .map { logged =>
        val query = logged.getQueryParams.asScala.toMap
          .unorderedTraverse(param => Option.when(param.isSingleValued)(param.firstValue()))
          .flatMap(_.asJson.as[RoleQuery].toOption)
        RecordedRequest(Option(logged.getBodyAsString).forall(_.isEmpty), query)
      }
      .toList
  }

  private def awaitRequest(request: RequestPatternBuilder): IO[Unit] =
    (IO.sleep(requestPollInterval) *> IO.blocking(!wireMock.find(request).isEmpty))
      .iterateUntil(identity)
      .void
      .timeoutTo(observationTimeout, IO(fail("WireMock did not receive the request before cancellation")))

  private def cancelAfterRequest[A](request: IO[A], matcher: RequestPatternBuilder): IO[Outcome[IO, Throwable, A]] =
    Resource.make(request.start)(_.cancel).use { fiber =>
      awaitRequest(matcher) *> fiber.cancel *> fiber.join
    }

  private def rejected(trust: Trust, base: Uri): IO[Unit] =
    HttpsTestTls.client(connection(), apiTimeout, trust)(_.refresh(region, Some(base.toJavaUri))).use { (api, failure) =>
      for {
        result <- api(material)
        cause  <- failure.timeout(observationTimeout)
      } yield {
        val error = result.swap.getOrElse(fail("Expected a TLS failure"))
        assertEquals(error, Error.TlsRejected)
        assertEquals(cause, TransportFailure.Tls)
      }
    }

}

private object SsoApiClientIntegrationTests extends Assertions {
  private val SsoBearerTokenHeader = "x-amz-sso_bearer_token"
  private val AmzDateHeader        = "X-Amz-Date"
  private val AmznErrorTypeHeader  = "x-amzn-ErrorType"

  private val apiTimeout                = 5.seconds
  private val scenarioTimeout           = 35.seconds
  private val delayedResponse           = 10.seconds
  private val observationTimeout        = 3.seconds
  private val requestPollInterval       = 20.millis
  private val connectionRecoveryTimeout = 2.seconds

  private def valid[A](value: Either[ValueError, A]): A = value.fold(e => fail(e.expected), identity)
  private def secret(value: String): Secret             = Secret.from(value).getOrElse(fail("Expected nonempty test secret"))
  private def success[A](result: Either[Error, A]): A   =
    result.fold(error => fail(s"Expected success, got ${error.message}"), identity)

  private given Configuration = Configuration.default.withSnakeCaseMemberNames.withStrictDecoding
  final private case class RoleQuery(accountId: String, roleName: String) derives ConfiguredDecoder
  final private case class RecordedRequest(bodyIsEmpty: Boolean, query: Option[RoleQuery])

  private val region   = valid(Region.from("eu-central-1"))
  private val account  = valid(AccountId.from("000011112222"))
  private val roleName = valid(RoleName.from("Admin+ReadOnly"))
  private val material = RefreshMaterial(
    secret("synthetic-client-id"),
    secret("synthetic-client-secret"),
    secret("synthetic-refresh-token"),
    Instant.parse("2030-06-01T00:00:00Z")
  )

  final private case class Credentials(
    accessKeyId: String,
    secretAccessKey: String,
    sessionToken: String,
    expiration: Long
  ) derives Encoder.AsObject
  final private case class RoleResponse(roleCredentials: Credentials) derives Encoder.AsObject
  final private case class OAuthResponse(error: String, errorDescription: String) derives ConfiguredEncoder
  final private case class TokenResponse(accessToken: String, expiresIn: Int, refreshToken: String)
      derives Encoder.AsObject
  final private case class RefreshGrant(clientId: String, clientSecret: String, refreshToken: String, grantType: String)
      derives Encoder.AsObject

  private val roleResponse  = RoleResponse(
    Credentials("synthetic-key-id", "synthetic-key", "synthetic-session", 1893456000000L)
  ).asJson
  private val tokenResponse = TokenResponse("synthetic-new-token", 3600, "synthetic-new-refresh").asJson
  private val refreshGrant  = RefreshGrant(
    material.clientId.value,
    material.clientSecret.value,
    material.refreshToken.value,
    "refresh_token"
  ).asJson
  private val errorResponse = OAuthResponse("invalid_grant", "synthetic-secret").asJson
}
