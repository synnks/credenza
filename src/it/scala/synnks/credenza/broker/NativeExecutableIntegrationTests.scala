package synnks.credenza.broker

import cats.effect.{ ExitCode, IO }
import cats.effect.std.Env
import cats.syntax.all.*
import fs2.io.file.{ Files, Path }
import fs2.io.process.{ Process, ProcessBuilder, Redirect }
import munit.CatsEffectSuite
import synnks.credenza.broker.BrokerProtocol.{ Rejection, Reply }
import synnks.credenza.broker.LocalBroker.ClientFailure.Unavailable
import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }
import synnks.credenza.settings.BrokerSettings

import scala.concurrent.duration.*

class NativeExecutableIntegrationTests extends CatsEffectSuite {
  private val profile = ProfileName.from("default").fold(error => fail(error.expected), identity)
  private val session = SessionName.from("Work").fold(error => fail(error.expected), identity)

  test("the native broker reports a missing login and removes its socket on shutdown") {
    Env[IO].get("CREDENZA_NATIVE_EXECUTABLE").flatMap {
      case Some(executable) => checkBroker(Path(executable).absolute)
      case None             => IO(assume(false, "Set CREDENZA_NATIVE_EXECUTABLE to test a built executable."))
    }
  }

  private def checkBroker(executable: Path): IO[Unit] =
    Files[IO].tempDirectory(None, "cd-", None).use { home =>
      val config     = Path("src/test/resources/aws-config").absolute
      val homeOption = s"-Duser.home=$home"
      val command    = ProcessBuilder(executable.toString)
        .withInheritEnv(false)
        .withExtraEnv(Map("HOME" -> home.toString, "AWS_CONFIG_FILE" -> config.toString))
        .withStdout(Redirect.Discard)
        .withStderr(Redirect.Inherit)
      val broker     = command.withArgs(List(homeOption, "serve"))
      val client     = command.withArgs(List(homeOption, "credential-process", "--profile", profile.value))

      for {
        settings <- BrokerSettings.load(home.toNioPath).map(_.fold(error => fail(error.message), identity))
        _        <- broker.spawn[IO].use { process =>
                      checkLoginRequired(settings, process) *>
                        client.spawn[IO].use(_.exitValue).timeout(10.seconds).map(assertEquals(_, ExitCode.Error.code))
                    }
        exists   <- Files[IO].exists(Path.fromNioPath(settings.socket), followLinks = false)
      } yield assert(!exists, "The broker left its socket behind.")
    }

  private def checkLoginRequired(settings: BrokerSettings, broker: Process[IO]): IO[Unit] = {
    val reply = (IO.sleep(50.millis) *> LocalBroker.request(settings, profile))
      .iterateUntil(_ != Left(Unavailable))

    IO.race(broker.exitValue, reply).timeout(10.seconds).map {
      case Left(exit)                                                      => fail(s"The broker exited before replying (code $exit).")
      case Right(Right(Reply.Refused(Rejection.LoginRequired(actual, _)))) => assertEquals(actual, session)
      case Right(Left(failure))                                            => fail(s"The broker request failed: $failure.")
      case Right(_)                                                        => fail("Expected the broker to require SSO login.")
    }
  }
}
