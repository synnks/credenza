package synnks.credenza

import cats.effect.{ Clock, ExitCode, IO, IOApp, Resource }
import cats.effect.std.Console
import synnks.credenza.broker.{ BrokerProtocol, LocalBroker }
import synnks.credenza.broker.BrokerProtocol.Reply
import synnks.credenza.cli.{ BrokerMessages, CliCommand }
import synnks.credenza.credentials.CredentialError
import synnks.credenza.model.SsoApiError.SetupFailure
import synnks.credenza.settings.BrokerSettings

import java.time.Instant

object CredenzaApp extends IOApp {
  def run(args: List[String]): IO[ExitCode] =
    runCommand(args, line => Console[IO].println(line), line => Console[IO].errorln(line))

  private[credenza] def runCommand(
    args: List[String],
    output: String => IO[Unit],
    errorOutput: String => IO[Unit],
    loadSettings: IO[Either[BrokerSettings.Failure, BrokerSettings]] = BrokerSettings.load,
    currentTime: IO[Instant] = Clock[IO].realTimeInstant
  ): IO[ExitCode] = IO
    .defer {
      CliCommand.parse(args) match {
        case Left(help) if help.errors.isEmpty => output(help.toString).as(ExitCode.Success)
        case Left(help)                        => errorOutput(help.toString).as(ExitCode(2))
        case Right(command)                    =>
          loadSettings.flatMap {
            case Left(failure)   => errorOutput(failure.message).as(ExitCode(2))
            case Right(settings) => execute(command, settings, output, errorOutput, currentTime)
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
    val settings                            = command.socket.fold(loadedSettings)(path => loadedSettings.copy(socket = path.toAbsolutePath))
    def fail(message: String): IO[ExitCode] = errorOutput(message).as(ExitCode.Error)

    command match {
      case CliCommand.CredentialProcess(_, profile) =>
        LocalBroker.request(settings, profile).flatMap {
          case Left(failure)                     => fail(BrokerMessages.client(failure))
          case Right(Reply.Refused(error))       => fail(BrokerMessages.rejection(error))
          case Right(Reply.Granted(credentials)) =>
            val json = BrokerProtocol.processCredentialJson(credentials).noSpaces
            currentTime.flatMap { now =>
              if (credentials.isValidAt(now)) output(json).as(ExitCode.Success)
              else fail(CredentialError.ExpiredCredentials.message)
            }
        }
      case CliCommand.Serve(_)                      =>
        server(settings)
          .use {
            case Left(error) => fail(error.message)
            case Right(run)  => run.as(ExitCode.Success)
          }
          .handleErrorWith(error => fail(BrokerMessages.serve(LocalBroker.serveFailure(error))))
    }
  }

  private def server(settings: BrokerSettings): Resource[IO, Either[SetupFailure, IO[Unit]]] =
    CredentialResolution.resource(timeout = settings.timeouts.sdk).flatMap {
      case Left(error)     => Resource.pure(Left(error))
      case Right(resolver) => LocalBroker.serve(settings, resolver).map(Right(_))
    }
}
