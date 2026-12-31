package synnks.credenza

import cats.data.EitherT
import cats.effect.{ ExitCode, IO, IOApp }
import cats.effect.std.Console
import cats.syntax.all.*
import synnks.credenza.broker.{ BrokerApp, BrokerFailure, LocalBroker }
import synnks.credenza.cli.Cli
import synnks.credenza.model.SsoApiError.SetupFailure
import synnks.credenza.settings.BrokerSettings

object CredenzaApp extends IOApp {
  def run(args: List[String]): IO[ExitCode] =
    Cli(Console[IO]).run(args, BrokerSettings.load)(LocalBroker.request, serve)

  private[credenza] def serve(settings: BrokerSettings): IO[Either[SetupFailure | BrokerFailure, Unit]] = {
    val server = EitherT(CredentialResolution.resource(timeout = settings.timeouts.sdk))
      .map(BrokerApp.apply)
      .flatMapF(LocalBroker.serve(settings))
    server.value.use(_.sequence)
  }
}
