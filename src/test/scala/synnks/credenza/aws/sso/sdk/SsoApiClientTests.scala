package synnks.credenza.aws.sso.sdk

import cats.effect.{ IO, Resource }
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import munit.CatsEffectSuite
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.http.async.{ AsyncExecuteRequest, SdkAsyncHttpClient }
import software.amazon.awssdk.services.sso.SsoAsyncClient
import software.amazon.awssdk.services.sso.model.{
  GetRoleCredentialsRequest,
  GetRoleCredentialsResponse,
  RoleCredentials as SdkRoleCredentials
}
import software.amazon.awssdk.services.ssooidc.SsoOidcAsyncClient
import software.amazon.awssdk.services.ssooidc.model.{ CreateTokenRequest, CreateTokenResponse }
import synnks.credenza.TestFixtures.{ roleCredentials, roleSource, secret, session }
import synnks.credenza.aws.{ Region, RoleName }
import synnks.credenza.aws.sso.{ RoleRequest, SsoApiError as Error, SsoLogin }
import synnks.credenza.aws.sso.SsoApiError.{ Operation, ResponseFailure, SetupFailure }
import synnks.credenza.aws.sso.SsoLogin.RefreshMaterial
import synnks.credenza.aws.sso.sdk.SsoApiClient.RefreshRequest
import synnks.credenza.credentials.{ CredentialCachePolicy, CredentialError, SsoCredentialLoader }
import synnks.credenza.credentials.cache.CaffeineRoleCredentialCache.cached

import java.io.IOException
import java.net.URI
import java.time.Instant
import java.util.concurrent.{
  CancellationException,
  CompletableFuture,
  ConcurrentLinkedQueue,
  CountDownLatch,
  TimeUnit
}
import java.util.concurrent.atomic.{ AtomicBoolean, AtomicInteger }
import javax.net.ssl.SSLHandshakeException
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class SsoApiClientTests extends CatsEffectSuite {
  private val apiTimeout = 30.seconds
  private val region     = session.region
  private val account    = roleSource.accountId
  private val roleName   = RoleName("Admin+ReadOnly")
  private val material   = RefreshMaterial(
    clientId = secret("synthetic-client-id"),
    clientSecret = secret("synthetic-client-secret"),
    refreshToken = secret("synthetic-refresh-token"),
    registrationExpiresAt = Instant.parse("2030-06-01T00:00:00Z")
  )
  private val role       = SdkRoleCredentials
    .builder()
    .accessKeyId("synthetic-key-id")
    .secretAccessKey("synthetic-secret-key")
    .sessionToken("synthetic-session-token")
    .expiration(1893456000000L)
    .build()
  private val token      = CreateTokenResponse
    .builder()
    .accessToken("synthetic-new-token")
    .expiresIn(3600)
    .refreshToken("synthetic-new-refresh")
    .build()

  private def roleClient(
    getRole: GetRoleCredentialsRequest => CompletableFuture[GetRoleCredentialsResponse]
  ): RoleRequest =
    SsoApiClient.requestRole(
      new SsoAsyncClient {
        override def serviceName(): String               = "sso"
        override def close(): Unit                       = ()
        override def getRoleCredentials(
          request: GetRoleCredentialsRequest
        ): CompletableFuture[GetRoleCredentialsResponse] = getRole(request)
      }
    )

  private def refreshClient(
    tokenCall: CreateTokenRequest => CompletableFuture[CreateTokenResponse]
  ): RefreshRequest =
    SsoApiClient.requestRefresh(
      new SsoOidcAsyncClient {
        override def serviceName(): String                                                            = "ssooidc"
        override def close(): Unit                                                                    = ()
        override def createToken(request: CreateTokenRequest): CompletableFuture[CreateTokenResponse] = tokenCall(
          request
        )
      }
    )

  private def acquired[A](result: Either[SetupFailure, A]): A = result.fold(error => fail(error.message), identity)

  test("reject missing or empty SDK role fields and non-positive expiration") {
    val responses = List(
      GetRoleCredentialsResponse.builder().build(),
      GetRoleCredentialsResponse.builder().roleCredentials(role.toBuilder.accessKeyId("").build()).build(),
      GetRoleCredentialsResponse.builder().roleCredentials(role.toBuilder.secretAccessKey(null).build()).build(),
      GetRoleCredentialsResponse.builder().roleCredentials(role.toBuilder.sessionToken("").build()).build(),
      GetRoleCredentialsResponse.builder().roleCredentials(role.toBuilder.expiration(0L).build()).build()
    )
    responses.traverse_ { response =>
      roleClient(_ => CompletableFuture.completedFuture(response))
        .getRoleCredentials(account, roleName, secret("access"))
        .map(result => assertEquals(result, Left(Error.InvalidResponse(ResponseFailure.InvalidFields))))
    }
  }

  test("reject invalid token fields and accept an omitted replacement refresh token") {
    val invalid = List(
      CreateTokenResponse.builder().build(),
      token.toBuilder.accessToken("").build(),
      token.toBuilder.expiresIn(0).build(),
      token.toBuilder.refreshToken("").build()
    )
    invalid.traverse_ { response =>
      refreshClient(_ => CompletableFuture.completedFuture(response))(material)
        .map(result => assertEquals(result, Left(Error.InvalidResponse(ResponseFailure.InvalidFields))))
    } *> refreshClient(_ => CompletableFuture.completedFuture(token.toBuilder.refreshToken(null).build()))(material)
      .map(result => assertEquals(result.toOption.map(_.refreshToken), Some(None)))
  }

  test("defer SDK invocation and classify synchronous SDK exceptions") {
    val calls = new AtomicInteger
    val api   = refreshClient { _ =>
      calls.incrementAndGet()
      throw SdkClientException.create("synthetic-secret-value")
    }
    val load  = api(material)
    assertEquals(calls.get(), 0)
    load.map { result =>
      assertEquals(calls.get(), 1)
      assertEquals(result, Left(Error.UnexpectedSdkFailure))
    }
  }

  test("classify synchronous transport failures and preserve unrelated request defects") {
    val tls    = new SSLHandshakeException("synthetic-secret")
    val defect = new IllegalStateException("synthetic defect", tls)
    val broken = refreshClient(_ => CompletableFuture.failedFuture(defect))
    for {
      _ <- assertIO(refreshClient(_ => throw new IOException(tls))(material), Left(Error.TlsRejected))
      _ <- assertIO(broken(material).attempt, Left(defect))
    } yield ()
  }

  List(false, true).foreach { wrapped =>
    val kind = if (wrapped) "SDK-wrapped" else "direct"
    test(s"$kind connection failures use cached credentials during cooldown; TLS failures invalidate them") {
      TestControl.executeEmbed {
        def failed(cause: IOException): CompletableFuture[GetRoleCredentialsResponse] =
          CompletableFuture.failedFuture(if (wrapped) SdkClientException.create("synthetic failure", cause) else cause)

        val policy  = CredentialCachePolicy.default
        val expiry  = Instant.EPOCH.plusNanos(policy.renewBefore.toNanos)
        val initial = GetRoleCredentialsResponse
          .builder()
          .roleCredentials(role.toBuilder.expiration(expiry.toEpochMilli).build())
          .build()
        val calls   = new AtomicInteger
        val api     = roleClient { _ =>
          calls.incrementAndGet() match {
            case 1 => CompletableFuture.completedFuture(initial)
            case 2 => failed(new IOException("synthetic failure"))
            case _ => failed(new SSLHandshakeException("synthetic failure"))
          }
        }
        val login   = SsoLogin(session.startUrl, session.region, secret("synthetic-access"), expiry, None)
        val loader  =
          SsoCredentialLoader(_ => IO.pure(Right(login)), _ => Resource.pure(Right(api)))
        loader.cached(policy).use { cache =>
          val load     = cache.load(roleSource)
          val expected = Right(roleCredentials(expiry))
          for {
            _ <- assertIO(load, expected)
            _ <- assertIO(load, expected)
            _ <- IO.sleep(policy.retryDelay - 1.nano)
            _ <- assertIO(load, expected)
            _  = assertEquals(calls.get(), 2)
            _ <- IO.sleep(1.nano)
            _ <- assertIO(load, Left(CredentialError.Api(Operation.GetRoleCredentials, Error.TlsRejected)))
          } yield assertEquals(calls.get(), 3)
        }
      }
    }
  }

  test("cancel the SDK future when the Cats Effect caller is canceled") {
    val started = new CountDownLatch(1)
    val pending = new CompletableFuture[CreateTokenResponse]
    val api     = refreshClient { _ => started.countDown(); pending }
    for {
      fiber   <- api(material).start
      _       <- IO.blocking(assert(started.await(3, TimeUnit.SECONDS), "SDK call did not start"))
      _       <- fiber.cancel
      outcome <- fiber.join
    } yield {
      assert(outcome.isCanceled)
      assert(pending.isCancelled)
    }
  }

  test("an SDK-canceled future remains cancellation rather than a service error") {
    val canceled = new CompletableFuture[CreateTokenResponse]
    canceled.cancel(false)
    refreshClient(_ => canceled)(material).start
      .flatMap(_.join)
      .map(outcome => assert(outcome.isCanceled))
  }

  test("an SDK-canceled future terminates even in a cancellation-masked scope") {
    TestControl.executeEmbed {
      val canceled = new CompletableFuture[CreateTokenResponse]
      canceled.cancel(false)
      for {
        handled   <- IO.ref(false)
        check      = interceptIO[CancellationException](refreshClient(_ => canceled)(material)) *> handled.set(true)
        _         <- check.uncancelable.start.flatMap(_.join)
        completed <- handled.get
      } yield assert(completed)
    }
  }

  private def transport(
    opened: AtomicInteger,
    closed: AtomicInteger,
    record: URI => Unit = _ => (),
    identify: () => String = () => "synthetic-transport"
  ): Resource[IO, SdkAsyncHttpClient] = Resource.fromAutoCloseable(IO.delay {
    opened.incrementAndGet()
    new SdkAsyncHttpClient {
      override def clientName(): String                                           = identify()
      override def execute(request: AsyncExecuteRequest): CompletableFuture[Void] = {
        record(request.request().getUri)
        val error = new IOException("synthetic transport failure")
        request.responseHandler().onError(error)
        CompletableFuture.failedFuture(error)
      }
      override def close(): Unit                                                  = { closed.incrementAndGet(); () }
    }
  })

  test("acquire one shared transport lazily and resolve service endpoints for overlapping regional clients") {
    val opened   = new AtomicInteger
    val closed   = new AtomicInteger
    val requests = new ConcurrentLinkedQueue[URI]
    val resource = SsoApiClient.connectionWithTransport(
      transport(opened, closed, uri => { requests.add(uri); () }),
      apiTimeout
    )
    assertEquals(opened.get(), 0)
    resource
      .use { result =>
        val connection = acquired(result)
        (connection.role(region), connection.refresh(region)).tupled.use { (role, refresh) =>
          for {
            credentials <- acquired(role).getRoleCredentials(account, roleName, secret("synthetic-access-token"))
            refreshed   <- acquired(refresh)(material)
          } yield {
            assertEquals(credentials, Left(Error.ConnectionFailed))
            assertEquals(refreshed, Left(Error.ConnectionFailed))
          }
        } *> connection.role(Region("us-east-1")).use { client =>
          acquired(client)
            .getRoleCredentials(account, roleName, secret("synthetic-access-token"))
            .map(result => assertEquals(result, Left(Error.ConnectionFailed)))
        } *> IO {
          assertEquals(opened.get(), 1)
          assertEquals(closed.get(), 0)
          assertEquals(
            requests.iterator().asScala.map(uri => uri.getHost -> uri.getPath).toList,
            List(
              "portal.sso.eu-central-1.amazonaws.com" -> "/federation/credentials",
              "oidc.eu-central-1.amazonaws.com"       -> "/token",
              "portal.sso.us-east-1.amazonaws.com"    -> "/federation/credentials"
            )
          )
        }
      }
      .map(_ => assertEquals(closed.get(), 1))
  }

  test("release the owned transport when the client resource scope is canceled") {
    val opened = new AtomicInteger
    val closed = new AtomicInteger
    for {
      ready   <- IO.deferred[Unit]
      fiber   <-
        SsoApiClient
          .connectionWithTransport(transport(opened, closed), apiTimeout)
          .use(result =>
            acquired(result).role(region).use(client => IO(acquired(client)) *> ready.complete(()) *> IO.never[Unit])
          )
          .start
      _       <- ready.get
      _       <- fiber.cancel
      outcome <- fiber.join
    } yield {
      assert(outcome.isCanceled)
      assertEquals(opened.get(), 1)
      assertEquals(closed.get(), 1)
    }
  }

  test("typed regional acquisition failures leave the shared transport usable until release") {
    val opened      = new AtomicInteger
    val closed      = new AtomicInteger
    val rejectSetup = new AtomicBoolean
    val http        = transport(
      opened,
      closed,
      identify = () =>
        if (rejectSetup.get()) throw SdkClientException.create("synthetic client setup failure")
        else "synthetic-transport"
    )
    SsoApiClient
      .connectionWithTransport(http, apiTimeout)
      .use { result =>
        val connection = acquired(result)
        connection.role(region).use { role =>
          for {
            _           <- IO(rejectSetup.set(true))
            _           <-
              connection.role(region).use(result => IO(assertEquals(result, Left(SetupFailure.InitializationFailed))))
            _           <- connection
                             .refresh(region)
                             .use(result => IO(assertEquals(result, Left(SetupFailure.InitializationFailed))))
            _           <- IO(rejectSetup.set(false))
            credentials <- acquired(role).getRoleCredentials(account, roleName, secret("synthetic-access-token"))
            refreshed   <- connection.refresh(region).use(client => acquired(client)(material))
          } yield {
            assertEquals(credentials, Left(Error.ConnectionFailed))
            assertEquals(refreshed, Left(Error.ConnectionFailed))
            assertEquals(opened.get(), 1)
            assertEquals(closed.get(), 0)
          }
        }
      }
      .map(_ => assertEquals(closed.get(), 1))
  }

  test("translate expected setup failures and release partially acquired resources") {
    List(
      new IllegalArgumentException("synthetic-secret") -> SetupFailure.InvalidConfiguration,
      SdkClientException.create("synthetic-secret")    -> SetupFailure.InitializationFailed,
      new IOException("synthetic-secret")              -> SetupFailure.InitializationFailed
    ).traverse_ { (failure, expected) =>
      val closed = new AtomicInteger
      val broken = Resource
        .make(IO.unit)(_ => IO(closed.incrementAndGet()).void)
        .evalMap(_ => IO.raiseError[SdkAsyncHttpClient](failure))
      SsoApiClient.roleClientsWithTransport(broken, apiTimeout).use { result =>
        IO {
          assertEquals(result.swap.toOption, Some(expected))
          assertEquals(closed.get(), 1)
        }
      }
    }
  }

  test("unexpected setup defects stay failed effects") {
    val defect = new UnsupportedOperationException("synthetic-secret")
    val broken = IO.raiseError[SdkAsyncHttpClient](defect).toResource
    interceptIO[UnsupportedOperationException](
      SsoApiClient.roleClientsWithTransport(broken, apiTimeout).use(_ => IO.unit)
    ).map(error => assert(error eq defect))
  }
}
