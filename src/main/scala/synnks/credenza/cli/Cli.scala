package synnks.credenza.cli

import cats.data.OptionT
import cats.effect.{ ExitCode, IO }
import cats.effect.std.Console
import com.monovore.decline.Help
import synnks.credenza.aws.RoleCredentials
import synnks.credenza.aws.config.ConfigNames.ProfileName
import synnks.credenza.aws.sso.SsoApiError.SetupFailure
import synnks.credenza.broker.{ BrokerFailure, BrokerSettings }
import synnks.credenza.broker.protocol.BrokerProtocol
import synnks.credenza.broker.protocol.BrokerProtocol.Reply
import synnks.credenza.credentials.CredentialError

import java.time.Instant

final private[credenza] class Cli(console: Console[IO], currentTime: IO[Instant] = IO.realTimeInstant) {
  def run(args: List[String], loadSettings: IO[Option[BrokerSettings]])(
    request: (BrokerSettings, ProfileName) => IO[Either[BrokerFailure, Reply]],
    serve: BrokerSettings => IO[Either[SetupFailure | BrokerFailure, Unit]]
  ): IO[ExitCode] = IO
    .defer {
      def execute(command: CliCommand): IO[ExitCode] =
        OptionT(loadSettings).foldF(usageError("Cannot locate the home directory for the broker.")) { defaults =>
          val settings = command.directory.fold(defaults)(directory => defaults.copy(directory = directory))
          command match {
            case CliCommand.CredentialProcess(_, profile) => request(settings, profile).flatMap(credentialProcess)
            case CliCommand.Serve(_)                      => serve(settings).flatMap(serverExit)
          }
        }

      CliCommand.parse(args).fold(usage, execute)
    }
    .handleErrorWith(_ => fail("Credenza failed unexpectedly."))

  private def usage(help: Help): IO[ExitCode] =
    if (help.errors.isEmpty) console.println(help.toString).as(ExitCode.Success)
    else usageError(help.toString)

  private def usageError(message: String): IO[ExitCode] = console.errorln(message).as(ExitCode(2))

  private def serverExit(result: Either[SetupFailure | BrokerFailure, Unit]): IO[ExitCode] = result match {
    case Left(error: SetupFailure)  => fail(error.message)
    case Left(error: BrokerFailure) => fail(BrokerMessages.failure(error))
    case Right(())                  => IO.pure(ExitCode.Success)
  }

  private def credentialProcess(response: Either[BrokerFailure, Reply]): IO[ExitCode] =
    response match {
      case Left(failure)                     => fail(BrokerMessages.failure(failure))
      case Right(Reply.Refused(error))       => fail(BrokerMessages.rejection(error))
      case Right(Reply.Granted(credentials)) => write(credentials)
    }

  private def write(credentials: RoleCredentials): IO[ExitCode] = {
    val json = BrokerProtocol.processCredentials.encode(credentials)
    currentTime.flatMap { now =>
      if (credentials.isValidAt(now)) console.println(json).as(ExitCode.Success)
      else fail(CredentialError.ExpiredCredentials.message)
    }
  }

  private def fail(message: String): IO[ExitCode] = console.errorln(message).as(ExitCode.Error)
}
