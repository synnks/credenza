package synnks.credenza.cli

import fs2.io.file.Path
import munit.FunSuite
import synnks.credenza.TestFixtures.brokerDirectory
import synnks.credenza.aws.config.ConfigNames.ProfileName

class CliCommandTests extends FunSuite {
  private val staging = ProfileName("staging")

  test("use the default broker directory when neither command overrides it") {
    assertEquals(CliCommand.parse(List("serve")), Right(CliCommand.Serve(None)))
    assertEquals(
      CliCommand.parse(List("credential-process", "--profile=staging")),
      Right(CliCommand.CredentialProcess(None, staging))
    )
  }

  test("both commands accept relative and absolute broker directories including parent components") {
    List("relative path/run", "../run", "/link/../run").foreach { value =>
      val directory = Some(brokerDirectory(Path(value).absolute))
      val flag      = List("--broker-dir", value)
      assertEquals(CliCommand.parse("serve" :: flag), Right(CliCommand.Serve(directory)))
      assertEquals(
        CliCommand.parse(List("credential-process", "--profile=staging") ++ flag),
        Right(CliCommand.CredentialProcess(directory, staging))
      )
    }
  }

  test("reject missing, invalid, and duplicate command options") {
    val cases = List(
      List("credential-process")                                                    -> "--profile",
      List("credential-process", "--profile")                                       -> "--profile",
      List("credential-process", "--profile", "not a profile")                      -> "Invalid AWS profile name.",
      List("serve", "--broker-dir", " ")                                            -> "nonempty broker directory",
      List("serve", "--broker-dir", "bad\u0000path")                                -> "nonempty broker directory",
      List("serve", "--socket", "old.sock")                                         -> "Unexpected option: --socket",
      List("credential-process", "--profile=staging", "--socket", "old.sock")       -> "Unexpected option: --socket",
      List("credential-process", "--profile", "staging", "--profile", "production") -> "Specify --profile only once.",
      List("serve", "--broker-dir", "one", "--broker-dir", "two")                   -> "Specify --broker-dir only once."
    )
    cases.foreach { (args, expected) =>
      val help = CliCommand.parse(args).swap.toOption.getOrElse(fail(s"Accepted $args"))
      assert(help.errors.exists(_.contains(expected)), help.toString)
    }
  }
}
