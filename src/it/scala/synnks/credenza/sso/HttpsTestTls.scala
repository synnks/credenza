package synnks.credenza.sso

import cats.effect.{ Deferred, IO, Resource }
import cats.effect.std.Dispatcher
import cats.syntax.all.*
import com.typesafe.sslconfig.ssl.StringBasedKeyStoreBuilder
import io.netty.handler.ssl.SslProvider
import munit.Assertions
import software.amazon.awssdk.http.async.{ AsyncExecuteRequest, SdkAsyncHttpClient }
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient
import synnks.credenza.model.SsoApiError.SetupFailure

import java.util.concurrent.CompletableFuture
import javax.net.ssl.{ SSLException, TrustManager, TrustManagerFactory }
import scala.concurrent.duration.FiniteDuration

private[sso] object HttpsTestTls extends Assertions {
  enum Trust {
    case TestCa, System
  }

  enum TransportFailure {
    case Tls, Other
  }

  def client[A](
    connection: HttpsTestConnection,
    timeout: FiniteDuration,
    trust: Trust = Trust.TestCa
  )(
    acquire: SsoApiClient.Connection => Resource[IO, Either[SetupFailure, A]]
  ): Resource[IO, (A, IO[TransportFailure])] =
    for {
      failure    <- Resource.eval(Deferred[IO, TransportFailure])
      dispatcher <- Dispatcher.sequential[IO]
      shared     <- SsoApiClient
                      .connectionWithTransport(
                        http(
                          connection.caPem,
                          trust,
                          error => dispatcher.unsafeRunAndForget(failure.complete(transportFailure(error)).void)
                        ),
                        timeout
                      )
                      .evalMap(result => IO(result.fold(error => fail(error.message), identity)))
      api        <- acquire(shared).evalMap(result => IO(result.fold(error => fail(error.message), identity)))
    } yield (api, failure.get)

  private def http(caPem: String, trust: Trust, onFailure: Throwable => Unit): Resource[IO, SdkAsyncHttpClient] =
    for {
      managers   <- Resource.eval(trust match {
                      case Trust.TestCa => trustManagers(caPem).map(Some(_))
                      case Trust.System => IO.pure(None)
                    })
      underlying <- Resource.fromAutoCloseable(IO.blocking {
                      val builder = NettyNioAsyncHttpClient.builder().sslProvider(SslProvider.JDK).maxConcurrency(1)
                      managers.foreach(values => builder.tlsTrustManagersProvider(() => values))
                      builder.build()
                    })
    } yield new SdkAsyncHttpClient {
      override def execute(request: AsyncExecuteRequest): CompletableFuture[Void] = {
        val future = underlying.execute(request)
        future.whenComplete((_, error) => Option(error).foreach(onFailure))
        future
      }
      override def close(): Unit                                                  = ()
    }

  private def transportFailure(error: Throwable): TransportFailure =
    if (
      SsoSdkErrors.causes(error).exists {
        case _: SSLException => true
        case _               => false
      }
    ) TransportFailure.Tls
    else TransportFailure.Other

  private def trustManagers(pem: String): IO[Array[TrustManager]] = IO.blocking {
    val store = new StringBasedKeyStoreBuilder(pem).build()
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    trust.init(store)
    trust.getTrustManagers
  }
}
