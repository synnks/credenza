package synnks.credenza

import cats.data.EitherT
import cats.effect.{ Clock, ExitCode, IO, IOApp, ResourceIO }
import cats.effect.std.Console
import synnks.credenza.broker.{ BrokerApp, BrokerFailure, BrokerProtocol, LocalBroker }
import synnks.credenza.broker.BrokerProtocol.Reply
import synnks.credenza.cli.{ BrokerMessages, CliCommand }
import synnks.credenza.credentials.CredentialError
import synnks.credenza.model.SsoApiError.SetupFailure
import synnks.credenza.settings.BrokerSettings

import java.time.Instant

object CredenzaApp extends IOApp {
  def run(args: List[String]): IO[ExitCode] =
    runCommand(args, Console[IO].println(_), Console[IO].errorln(_))

  private[credenza] def runCommand(
    args: List[String],
    output: String => IO[Unit],
    errorOutput: String => IO[Unit],
    loadSettings: IO[Option[BrokerSettings]] = BrokerSettings.load,
    currentTime: IO[Instant] = Clock[IO].realTimeInstant
  ): IO[ExitCode] = IO
    .defer {
      CliCommand.parse(args) match {
        case Left(help) if help.errors.isEmpty => output(help.toString).as(ExitCode.Success)
        case Left(help)                        => errorOutput(help.toString).as(ExitCode(2))
        case Right(command)                    =>
          loadSettings.flatMap {
            case None           => errorOutput("Cannot locate the home directory for the broker.").as(ExitCode(2))
            case Some(settings) => execute(command, settings, output, errorOutput, currentTime)
          }
      }
    }
    .handleErrorWith(_ => errorOutput("Credenza failed unexpectedly.").as(ExitCode.Error))

  private def execute(
    command: CliCommand,
    loadedSettings: BrokerSettings,
    output: String => IO[Unit],
    errorOutput: String => IO[Unit],
    currentTime: IO[Instant]
  ): IO[ExitCode] = {
    val settings                            = command.directory.fold(loadedSettings)(directory => loadedSettings.copy(directory = directory))
    def fail(message: String): IO[ExitCode] = errorOutput(message).as(ExitCode.Error)

    command match {
      case CliCommand.CredentialProcess(_, profile) =>
        LocalBroker.request(settings, profile).flatMap {
          case Left(failure)                     => fail(BrokerMessages.failure(failure))
          case Right(Reply.Refused(error))       => fail(BrokerMessages.rejection(error))
          case Right(Reply.Granted(credentials)) =>
            val json = BrokerProtocol.processCredentials.encode(credentials)
            currentTime.flatMap { now =>
              if (credentials.isValidAt(now)) output(json).as(ExitCode.Success)
              else fail(CredentialError.ExpiredCredentials.message)
            }
        }
      case CliCommand.Serve(_)                      =>
        server(settings).use {
          case Left(error: SetupFailure)  => fail(error.message)
          case Left(error: BrokerFailure) => fail(BrokerMessages.failure(error))
          case Right(run)                 => run.as(ExitCode.Success)
        }
    }
  }

  private def server(settings: BrokerSettings): ResourceIO[Either[SetupFailure | BrokerFailure, IO[Unit]]] =
    EitherT(CredentialResolution.resource(timeout = settings.timeouts.sdk))
      .map(BrokerApp.apply)
      .flatMapF(LocalBroker.serve(settings))
      .value
}
