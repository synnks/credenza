package synnks.credenza

import cats.effect.{ ExitCode, IO }
import cats.effect.testkit.TestConsole
import cats.syntax.all.*
import fs2.Chunk
import fs2.io.file.{ Files, Path }
import io.circe.parser.parse
import io.circe.syntax.*
import munit.{ CatsEffectSuite, Location }
import synnks.credenza.TestFixtures.{ processDocument, roleCredentials, roleSource, secret }
import synnks.credenza.aws.config.ConfigNames.ProfileName
import synnks.credenza.aws.sso.LoginError
import synnks.credenza.broker.{ BrokerApp, BrokerFailure, BrokerSettings }
import synnks.credenza.broker.protocol.BrokerProtocol
import synnks.credenza.broker.protocol.BrokerProtocol.{ Rejection, Reply }
import synnks.credenza.broker.unix.{ BrokerFixture, LocalBroker }
import synnks.credenza.cli.Cli
import synnks.credenza.credentials.{ CredentialError, CredentialResolver }

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant

class CredenzaAppTests extends CatsEffectSuite {
  private val expiry      = Instant.parse("2035-01-01T00:00:00Z")
  private val process     = List("credential-process", "--profile", "staging")
  private val unavailable =
    "Cannot contact the Credenza broker. Start it with `credenza serve` and check the broker directory."

  test("credential-process writes AWS JSON only before the exact expiration instant") {
    val expected = processDocument(expiry).asJson
    BrokerFixture.resource.use { fixture =>
      val before = expiry.minusNanos(1)
      for {
        clock    <- IO.ref(before)
        received <- IO.ref[List[ProfileName]](Nil)
        reply     = Reply.Granted(roleCredentials(expiry))
        args      = List("credential-process", "--profile", "Dev-Alias")
        results  <- fixture.withServer(name => received.update(_ :+ name) *> clock.set(expiry).as(reply)) {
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
        val message  =
          s"AWS profile 'staging', SSO session 'Work': $detail Run `aws sso login --sso-session=Work` and try again."
        val resolver =
          CredentialResolver(_ => IO.pure(Right(roleSource)), _ => IO.pure(Left(CredentialError.Login(error))))
        fixture.withServer(BrokerApp(resolver))(request).map(assertFailure(_, message))
      } *> request.map(assertFailure(_, unavailable))
    }
  }

  test("oversized requests and replies fail without writing credentials") {
    val oversized   = "x" * (64 * 1024)
    val credentials = roleCredentials(expiry).copy(sessionToken = secret(oversized))
    BrokerFixture.resource.use { fixture =>
      for {
        request <- run(fixture.loadSettings, List("credential-process", "--profile", oversized))
        reply   <- fixture.withServer(_ => IO.pure(Reply.Granted(credentials)))(run(fixture.loadSettings))
      } yield {
        assertFailure(request, "The credential request exceeds the broker's size limit.")
        assertFailure(reply, "The credential response exceeds the broker's size limit.")
      }
    }
  }

  test("client and resolution timeouts produce distinct diagnostics without writing credentials") {
    val settings = IO.pure(Some(BrokerSettings.default(Path("synthetic-home"))))
    for {
      client <- run(settings, request = (_, _) => IO.pure(Left(BrokerFailure.TimedOut)))
      broker <- run(settings, request = (_, _) => IO.pure(Right(Reply.Refused(Rejection.TimedOut))))
    } yield {
      assertFailure(client, "The Credenza broker request timed out.")
      assertFailure(broker, "Credential resolution timed out.")
    }
  }

  test("malformed replies report one diagnostic and leave stdout empty") {
    val credentials = roleCredentials(expiry)
    val granted     = BrokerProtocol.replyJson.encode(Reply.Granted(credentials))
    val invalid     = "The Credenza broker returned an invalid response."
    val index       = granted.indexOf(credentials.accessKeyId.value)
    assert(index >= 0)
    val cases       = List(
      Chunk.array(s"$granted\n".getBytes(UTF_8).updated(index, 0xff.toByte)),
      Chunk.array(granted.getBytes(UTF_8))
    )
    BrokerFixture.resource.use { fixture =>
      cases.traverse_ { frame =>
        fixture.withReply(frame)(run(fixture.loadSettings)).map(assertFailure(_, invalid))
      }
    }
  }

  test("--broker-dir selects a broker outside the default directory") {
    BrokerFixture.resource.use { fixture =>
      val defaults = IO.pure(Some(BrokerSettings.default(fixture.home)))
      val args     = process ++ List("--broker-dir", fixture.settings.directory.path.toString)
      fixture.withServer(_ => IO.pure(Reply.Granted(roleCredentials(expiry)))) {
        for {
          default  <- run(defaults)
          fromFlag <- run(defaults, args)
        } yield {
          assertFailure(default, unavailable)
          assertEquals(fromFlag.exit, ExitCode.Success)
          assertEquals(fromFlag.stderr, Nil)
        }
      }
    }
  }

  test("both commands report an invalid broker directory once and leave stdout empty") {
    BrokerFixture.resource.use { fixture =>
      val message = "Cannot use the broker directory. Choose a dedicated directory with permissions 0700."
      Files[IO].createFile(fixture.settings.directory.path) *>
        List(process, List("serve")).traverse_ { args =>
          run(fixture.loadSettings, args).map(assertFailure(_, message))
        }
    }
  }

  test("help goes to stdout and usage errors go to stderr before loading settings") {
    val unread =
      IO.raiseError[Option[BrokerSettings]](new AssertionError("Unexpected settings load"))
    for {
      help    <- run(unread, List("serve", "--help"))
      invalid <- run(unread, List("credential-process", "--profiel", "staging"))
    } yield {
      assertEquals(help.exit, ExitCode.Success)
      assert(help.stdout.exists(_.contains("--broker-dir")))
      assertEquals(help.stderr, Nil)
      assertEquals(invalid.exit, ExitCode(2))
      assert(invalid.stdout.isEmpty)
      assert(invalid.stderr.exists(_.contains("Unexpected option: --profiel")))
      assert(invalid.stderr.exists(_.contains("Usage: credenza credential-process")))
    }
  }

  test("an unavailable home directory stops dispatch and preserves the usage exit code") {
    run(IO.pure(None), request = (_, _) => IO(fail("Unexpected broker request"))).map { result =>
      assertEquals(result, Invocation(ExitCode(2), Nil, List("Cannot locate the home directory for the broker.")))
    }
  }

  private case class Invocation(exit: ExitCode, stdout: List[String], stderr: List[String])

  private def run(
    settings: IO[Option[BrokerSettings]],
    args: List[String] = process,
    now: IO[Instant] = IO.pure(expiry.minusSeconds(1)),
    request: (BrokerSettings, ProfileName) => IO[Either[BrokerFailure, Reply]] = LocalBroker.request
  ): IO[Invocation] =
    TestConsole.resource[IO].use { (console, _, inspector) =>
      for {
        exit   <- Cli(console, now).run(args, settings)(request, CredenzaApp.serve)
        stdout <- inspector.stdOut
        stderr <- inspector.stdErr
      } yield Invocation(exit, stdout.linesIterator.toList, stderr.linesIterator.toList)
    }

  private def assertFailure(result: Invocation, message: String)(using Location): Unit = {
    assertEquals(result.exit, ExitCode.Error)
    assert(result.stdout.isEmpty, "A failed command wrote to stdout")
    assert(result.stderr == List(message), "Expected only the specified diagnostic on stderr")
  }
}
