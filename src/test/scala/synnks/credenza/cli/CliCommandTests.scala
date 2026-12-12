package synnks.credenza.cli

import munit.FunSuite
import synnks.credenza.TestFixtures.valid
import synnks.credenza.model.ConfigNames.ProfileName

import java.nio.file.Path

class CliCommandTests extends FunSuite {
  private val staging = valid(ProfileName.from("staging"))

  test("parse the foreground broker and the process client into their command-specific inputs") {
    val serve = List("serve", "--socket", "relative path/broker.sock")
    assertEquals(
      CliCommand.parse(serve),
      Right(CliCommand.Serve(Some(Path.of("relative path/broker.sock"))))
    )
    assertEquals(
      CliCommand.parse(List("credential-process", "--profile=staging")),
      Right(CliCommand.CredentialProcess(None, staging))
    )
    assertEquals(CliCommand.parse(List("serve")), Right(CliCommand.Serve(None)))
  }

  test("reject missing, invalid, and duplicate command options") {
    val cases = List(
      List("credential-process")                                                    -> "--profile",
      List("credential-process", "--profile")                                       -> "--profile",
      List("credential-process", "--profile", "not a profile")                      -> "Invalid AWS profile name.",
      List("serve", "--socket", " ")                                                -> "Invalid broker socket path.",
      List("credential-process", "--profile", "staging", "--profile", "production") -> "Specify --profile only once.",
      List("serve", "--socket", "one.sock", "--socket", "two.sock")                 -> "Specify --socket only once."
    )
    cases.foreach { (args, expected) =>
      val help = CliCommand.parse(args).swap.toOption.getOrElse(fail(s"Accepted $args"))
      assert(help.errors.exists(_.contains(expected)), help.toString)
    }
  }
}
