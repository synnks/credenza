package synnks.credenza

import cats.effect.{ ExitCode, IO }
import cats.syntax.all.*
import fs2.Chunk
import io.circe.Encoder
import io.circe.parser.parse
import io.circe.syntax.*
import munit.{ CatsEffectSuite, Location }
import synnks.credenza.TestFixtures.{ processDocument, roleCredentials, roleSource, secret }
import synnks.credenza.broker.{ BrokerFixture, BrokerProtocol }
import synnks.credenza.broker.BrokerProtocol.{ Rejection, Reply }
import synnks.credenza.credentials.{ CredentialError, CredentialResolver }
import synnks.credenza.model.{ LoginError, RoleCredentials }
import synnks.credenza.model.ConfigNames.ProfileName
import synnks.credenza.settings.BrokerSettings

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.time.Instant

class CredenzaAppTests extends CatsEffectSuite {
  private val expiry      = Instant.parse("2035-01-01T00:00:00Z")
  private val process     = List("credential-process", "--profile", "staging")
  private val unavailable =
    "Cannot contact the Credenza broker. Start it with `credenza serve` and check the socket path."

  test("credential-process writes AWS JSON only before the exact expiration instant") {
    val expected = processDocument(expiry).asJson
    BrokerFixture.resource.use { fixture =>
      val before = expiry.minusNanos(1)
      for {
        clock    <- IO.ref(before)
        received <- IO.ref[List[ProfileName]](Nil)
        resolve   = new CredentialResolver(
                      name => received.update(_ :+ name).as(Right(roleSource)),
                      _ => clock.set(expiry).as(Right(roleCredentials(expiry)))
                    )
        args      = List("credential-process", "--profile", "Dev-Alias")
        results  <- fixture.withServer(resolve) {
                      for {
                        success <- run(fixture.loadSettings, args, IO.pure(before))
                        _       <- clock.set(before)
                        expired <- run(fixture.loadSettings, args, clock.get)
                      } yield (success, expired)
                    }
        profiles <- received.get
      } yield {
        val (success, expired) = results
        assertEquals(profiles, List.fill(2)(ProfileName("Dev-Alias")))
        assertEquals(success.exit, ExitCode.Success)
        assertEquals(success.stderr, Nil)
        assert(success.stdout.map(parse) == List(Right(expected)), "Expected one AWS process credential document")
        assertFailure(expired, "The resolved role credentials have expired.")
      }
    }
  }

  test("distinguish expired and invalid SSO logins from an unavailable broker") {
    val cases = List(
      LoginError.ExpiredToken  -> "The cached SSO login has expired.",
      LoginError.InvalidRecord -> "The cached SSO login is incomplete or invalid."
    )
    BrokerFixture.resource.use { fixture =>
      val request = run(fixture.loadSettings)
      cases.traverse_ { (error, detail) =>
        val message =
          s"AWS profile 'staging', SSO session 'Work': $detail Run `aws sso login --sso-session=Work` and try again."
        fixture.withServer(resolver(Left(CredentialError.Login(error))))(request).map(assertFailure(_, message))
      } *> request.map(assertFailure(_, unavailable))
    }
  }

  test("oversized requests and replies fail without writing credentials") {
    val oversized   = "x" * (64 * 1024)
    val credentials = roleCredentials(expiry).copy(sessionToken = secret(oversized))
    BrokerFixture.resource.use { fixture =>
      for {
        request <- run(fixture.loadSettings, List("credential-process", "--profile", oversized))
        reply   <- fixture.withServer(resolver(Right(credentials)))(run(fixture.loadSettings))
      } yield {
        assertFailure(request, "The credential request exceeds the broker's size limit.")
        assertFailure(reply, "The credential response exceeds the broker's size limit.")
      }
    }
  }

  test("timeouts and malformed replies report one diagnostic and leave stdout empty") {
    val credentials = roleCredentials(expiry)
    val granted     = BrokerProtocol.encodeReply(Reply.Granted(credentials))
    val timedOut    = BrokerProtocol.encodeReply(Reply.Refused(Rejection.TimedOut))
    val invalid     = "The Credenza broker returned an invalid response."
    val index       = granted.indexOf(credentials.accessKeyId.value)
    assert(index >= 0)
    val cases       = List(
      Chunk.array(s"$timedOut\n".getBytes(UTF_8))                            -> "Credential resolution timed out.",
      Chunk.array(s"$granted\n".getBytes(UTF_8).updated(index, 0xff.toByte)) -> invalid,
      Chunk.array(granted.getBytes(UTF_8))                                   -> invalid
    )
    BrokerFixture.resource.use { fixture =>
      cases.traverse_ { (frame, message) =>
        fixture.withReply(frame)(run(fixture.loadSettings)).map(assertFailure(_, message))
      }
    }
  }

  test("--socket overrides the configured socket but still requires valid config.json") {
    final case class SocketOverride(socket: String) derives Encoder.AsObject
    BrokerFixture.resource.use { fixture =>
      val settings = BrokerSettings.load(fixture.home)
      val args     = process ++ List("--socket", fixture.settings.socket.toString)
      val config   = fixture.home.resolve(".credenza/config.json")
      fixture.withServer(resolver(Right(roleCredentials(expiry)))) {
        for {
          _        <- IO.blocking(Files.createDirectory(config.getParent))
          _        <- IO.blocking(Files.writeString(config, SocketOverride("other.sock").asJson.noSpaces))
          fromFile <- run(settings)
          fromFlag <- run(settings, args)
          _        <- IO.blocking(Files.writeString(config, "{"))
          invalid  <- run(settings, args)
        } yield {
          assertFailure(fromFile, unavailable)
          assertEquals(fromFlag.exit, ExitCode.Success)
          assertEquals(fromFlag.stderr, Nil)
          assertEquals(invalid, Invocation(ExitCode(2), Nil, List(BrokerSettings.Failure.InvalidJson.message)))
        }
      }
    }
  }

  test("help goes to stdout and usage errors go to stderr before loading settings") {
    val unread =
      IO.raiseError[Either[BrokerSettings.Failure, BrokerSettings]](new AssertionError("Unexpected settings load"))
    for {
      help    <- run(unread, List("serve", "--help"))
      invalid <- run(unread, List("credential-process", "--profiel", "staging"))
    } yield {
      assertEquals(help.exit, ExitCode.Success)
      assert(help.stdout.exists(_.contains("--socket")))
      assertEquals(help.stderr, Nil)
      assertEquals(invalid.exit, ExitCode(2))
      assert(invalid.stdout.isEmpty)
      assert(invalid.stderr.exists(_.contains("Unexpected option: --profiel")))
      assert(invalid.stderr.exists(_.contains("Usage: credenza credential-process")))
    }
  }

  private def resolver(result: Either[CredentialError, RoleCredentials]): CredentialResolver =
    new CredentialResolver(_ => IO.pure(Right(roleSource)), _ => IO.pure(result))

  private case class Invocation(exit: ExitCode, stdout: List[String], stderr: List[String])

  private def run(
    settings: IO[Either[BrokerSettings.Failure, BrokerSettings]],
    args: List[String] = process,
    now: IO[Instant] = IO.pure(expiry.minusSeconds(1))
  ): IO[Invocation] =
    for {
      out    <- IO.ref[List[String]](Nil)
      err    <- IO.ref[List[String]](Nil)
      exit   <- CredenzaApp.runCommand(
                  args,
                  line => out.update(_ :+ line),
                  line => err.update(_ :+ line),
                  settings,
                  now
                )
      stdout <- out.get
      stderr <- err.get
    } yield Invocation(exit, stdout, stderr)

  private def assertFailure(result: Invocation, message: String)(using Location): Unit = {
    assertEquals(result.exit, ExitCode.Error)
    assert(result.stdout.isEmpty, "A failed command wrote to stdout")
    assert(result.stderr == List(message), "Expected only the specified diagnostic on stderr")
  }
}
