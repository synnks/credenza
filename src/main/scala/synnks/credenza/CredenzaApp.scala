package synnks.credenza

import cats.data.EitherT
import cats.effect.{ ExitCode, IO, IOApp }
import cats.effect.std.Console
import cats.syntax.all.*
import synnks.credenza.aws.sso.SsoApiError.SetupFailure
import synnks.credenza.broker.{ BrokerApp, BrokerFailure, BrokerSettings }
import synnks.credenza.broker.unix.LocalBroker
import synnks.credenza.cli.Cli

/** Entry point for the `credenza` command. */
object CredenzaApp extends IOApp {

  /** Runs `serve` or `credential-process`. Returns exit code 2 for usage errors and 1 for command failures. */
  def run(args: List[String]): IO[ExitCode] =
    Cli(Console[IO]).run(args, BrokerSettings.load)(LocalBroker.request, serve)

  private[credenza] def serve(settings: BrokerSettings): IO[Either[SetupFailure | BrokerFailure, Unit]] = {
    val server = EitherT(CredentialResolution.resource(timeout = settings.timeouts.sdk))
      .map(BrokerApp.apply)
      .flatMapF(LocalBroker.serve(settings))
    server.value.use(_.sequence)
  }
}
