package synnks.credenza.cli

import cats.syntax.all.*
import com.monovore.decline.{ Argument, Command, Help, Opts }
import synnks.credenza.model.ConfigNames.ProfileName
import synnks.credenza.settings.BrokerDirectoryPath

private[credenza] enum CliCommand {
  def directory: Option[BrokerDirectoryPath]

  case Serve(directory: Option[BrokerDirectoryPath])
  case CredentialProcess(directory: Option[BrokerDirectoryPath], profile: ProfileName)
}

private[credenza] object CliCommand {
  private given Argument[ProfileName] = Argument.from("profile") { value =>
    ProfileName.option(value).toValidNel("Invalid AWS profile name.")
  }

  private given Argument[BrokerDirectoryPath] = Argument.from("directory") { value =>
    BrokerDirectoryPath.resolve(value).toValidNel("Specify a valid, nonempty broker directory.")
  }

  // Decline's singular options otherwise take the last value when repeated.
  private def once[A: Argument](name: String, help: String): Opts[A] =
    Opts
      .options[A](name, s"$help Specify only once.")
      .validate(s"Specify --$name only once.")(_.tail.isEmpty)
      .map(_.head)

  private val directory = once[BrokerDirectoryPath]("broker-dir", "Override the default broker directory.").orNone

  private val parser = Command("credenza", "Broker temporary AWS role credentials for local tools.") {
    val serve = Opts.subcommand("serve", "Run the local broker in the foreground.") {
      directory.map(CliCommand.Serve.apply)
    }

    val process = Opts.subcommand("credential-process", "Request AWS process credentials from the running broker.") {
      (directory, once[ProfileName]("profile", "AWS profile to resolve.")).mapN(CliCommand.CredentialProcess.apply)
    }

    serve.orElse[CliCommand](process)
  }

  def parse(args: List[String]): Either[Help, CliCommand] = parser.parse(args)
}
