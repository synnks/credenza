package synnks.credenza.cli

import cats.syntax.all.*
import com.monovore.decline.{ Argument, Command, Help, Opts }
import synnks.credenza.model.ConfigNames.ProfileName

import java.nio.file.{ InvalidPathException, Path }

private[credenza] enum CliCommand {
  def socket: Option[Path]

  case Serve(socket: Option[Path])
  case CredentialProcess(socket: Option[Path], profile: ProfileName)
}

private[credenza] object CliCommand {
  private given Argument[ProfileName] = Argument.from("profile") { value =>
    ProfileName.from(value).leftMap(_ => "Invalid AWS profile name.").toValidatedNel
  }

  private given Argument[Path] = Argument.from("path") { value =>
    Either
      .catchOnly[InvalidPathException](Path.of(value))
      .toOption
      .filter(_ => !value.isBlank)
      .toValidNel("Invalid broker socket path.")
  }

  // Decline's singular options otherwise take the last value when repeated.
  private def once[A: Argument](name: String, help: String): Opts[A] =
    Opts
      .options[A](name, s"$help Specify only once.")
      .validate(s"Specify --$name only once.")(_.tail.isEmpty)
      .map(_.head)

  private val socket = once[Path]("socket", "Override the configured broker socket path.").orNone

  private val parser = Command("credenza", "Broker temporary AWS role credentials for local tools.") {
    val serve = Opts.subcommand("serve", "Run the local broker in the foreground.") {
      socket.map(CliCommand.Serve.apply)
    }

    val process = Opts.subcommand("credential-process", "Request AWS process credentials from the running broker.") {
      (socket, once[ProfileName]("profile", "AWS profile to resolve.")).mapN(CliCommand.CredentialProcess.apply)
    }

    serve.orElse[CliCommand](process)
  }

  def parse(args: List[String]): Either[Help, CliCommand] = parser.parse(args)
}
