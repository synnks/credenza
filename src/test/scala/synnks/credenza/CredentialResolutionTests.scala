package synnks.credenza

import cats.effect.{ Clock, IO, Resource }
import cats.syntax.all.*
import fs2.Stream
import fs2.interop.reactivestreams.*
import io.circe.Encoder
import io.circe.derivation.{ Configuration, ConfiguredDecoder }
import io.circe.syntax.*
import io.netty.handler.codec.http.{ HttpHeaderNames, HttpHeaderValues }
import munit.CatsEffectSuite
import software.amazon.awssdk.http.SdkHttpResponse
import software.amazon.awssdk.http.async.{ AsyncExecuteRequest, SdkAsyncHttpClient }
import synnks.credenza.TestFixtures.{ resourceText, roleSource, tempDirectory, valid }
import synnks.credenza.awscli.{ AwsCliProfileSource, SsoTokenFixture, SsoTokenStore }
import synnks.credenza.credentials.CredentialCachePolicy
import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }
import synnks.credenza.model.SsoApiError.SetupFailure
import synnks.credenza.sso.SsoApiClient

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class CredentialResolutionTests extends CatsEffectSuite {
  private val SsoBearerTokenHeader = "x-amz-sso_bearer_token"
  private val fixture              = tempDirectory("credenza-resolution-")

  private def prepare(root: Path, expiry: Instant): IO[AwsCliProfileSource.Locations] = IO.blocking {
    val config    = resourceText("aws-config")
    val token     = SsoTokenFixture.example.copy(expiresAt = Some(expiry.toString))
    val aliases   =
      "\n[profile alias]\nsso_session = Work\nsso_account_id = 000011112222\nsso_role_name = DeveloperAccess\n"
    val locations = AwsCliProfileSource.Locations(root.resolve("config"), root.resolve("cache"))
    Files.writeString(locations.configFile, config + aliases)
    Files.createDirectories(locations.cacheDirectory)
    val session   = valid(SessionName.from("Work"))
    Files.writeString(SsoTokenStore.pathFor(locations.cacheDirectory, session), token.json.noSpaces)
    locations
  }

  private given Configuration = Configuration.default.withSnakeCaseMemberNames.withStrictDecoding
  final private case class RoleQuery(accountId: String, roleName: String) derives ConfiguredDecoder
  final private case class Credentials(
    accessKeyId: String,
    secretAccessKey: String,
    sessionToken: String,
    expiration: Long
  ) derives Encoder.AsObject
  final private case class RoleResponse(roleCredentials: Credentials) derives Encoder.AsObject

  private def transport(
    expiry: Instant,
    calls: AtomicInteger,
    closed: AtomicInteger
  ): Resource[IO, SdkAsyncHttpClient] = {
    val role = Credentials("synthetic-key-id", "synthetic-secret-key", "synthetic-session", expiry.toEpochMilli)
    val body = RoleResponse(role).asJson.noSpaces.getBytes(StandardCharsets.UTF_8)
    Stream
      .emit(ByteBuffer.wrap(body))
      .covary[IO]
      .toUnicastPublisher
      .map { publisher =>
        new SdkAsyncHttpClient {
          override def execute(request: AsyncExecuteRequest): CompletableFuture[Void] = {
            calls.incrementAndGet()
            val http     = request.request()
            val query    = http
              .rawQueryParameters()
              .asScala
              .toMap
              .unorderedTraverse(values => Option.when(values.size() == 1)(values.getFirst))
              .flatMap(_.asJson.as[RoleQuery].toOption)
            val expected = RoleQuery(roleSource.accountId.value, roleSource.roleName.value)
            assertEquals(http.getUri.getHost, "portal.sso.eu-central-1.amazonaws.com")
            assertEquals(http.firstMatchingHeader(SsoBearerTokenHeader).orElse(""), "synthetic-access-token")
            assertEquals(query, Some(expected))
            request
              .responseHandler()
              .onHeaders(
                SdkHttpResponse
                  .builder()
                  .statusCode(200)
                  .putHeader(HttpHeaderNames.CONTENT_TYPE.toString, HttpHeaderValues.APPLICATION_JSON.toString)
                  .build()
              )
            request.responseHandler().onStream(publisher)
            CompletableFuture.completedFuture[Void](null)
          }
          override def close(): Unit                                                  = { closed.incrementAndGet(); () }
        }
      }
      .flatMap(client => Resource.fromAutoCloseable(IO.pure(client)))
  }

  test("compose actual profile selection, token loading, SDK request and shared caching with owned transport") {
    fixture.use { root =>
      val calls  = new AtomicInteger
      val closed = new AtomicInteger
      for {
        now       <- Clock[IO].realTimeInstant
        expiry     = Instant.ofEpochMilli(now.plusSeconds(3600).toEpochMilli)
        locations <- prepare(root, expiry)
        _         <- CredentialResolution
                       .resourceWithClients(
                         AwsCliProfileSource(locations),
                         CredentialCachePolicy.default,
                         SsoApiClient.roleClientsWithTransport(transport(expiry, calls, closed), 5.seconds)
                       )
                       .use { result =>
                         val resolver = result.toOption.getOrElse(fail("Expected resolver"))
                         val staging  = valid(ProfileName.from("staging"))
                         val alias    = valid(ProfileName.from("alias"))
                         for {
                           first  <- resolver.resolve(staging)
                           second <- resolver.resolve(alias)
                         } yield {
                           assertEquals(first.map(_.expiration), Right(expiry))
                           assertEquals(first.map(_.accessKeyId.value), Right("synthetic-key-id"))
                           assertEquals(second, first)
                           assertEquals(calls.get(), 1)
                           assertEquals(closed.get(), 0)
                         }
                       }
      } yield assertEquals(closed.get(), 1)
    }
  }

  test("resolver initialization exposes only the typed setup failure") {
    CredentialResolution
      .resourceWithClients(
        _ => IO(fail("Profile selection must not run during initialization")),
        CredentialCachePolicy.default,
        Resource.pure(Left(SetupFailure.InitializationFailed))
      )
      .use(result => IO(assertEquals(result, Left(SetupFailure.InitializationFailed))))
  }
}
