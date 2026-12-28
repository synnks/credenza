package synnks.credenza.broker

import cats.effect.{ ExitCode, IO, ResourceIO }
import cats.effect.std.Env
import cats.syntax.all.*
import fs2.io.file.{ Files, Path }
import munit.{ CatsEffectSuite, Location }
import synnks.credenza.broker.BrokerProtocol.{ Rejection, Reply }
import synnks.credenza.broker.ManagedChild.Shutdown
import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }
import synnks.credenza.settings.{ BrokerDirectoryPath, BrokerSettings }

import scala.concurrent.duration.*

class NativeExecutableIntegrationTests extends CatsEffectSuite {
  override val munitIOTimeout: FiniteDuration = 2.minutes

  private val profile = ProfileName("default")
  private val session = SessionName("Work")
  private val busy    = "A Credenza broker is already running in this directory."

  native("a rejected JVM contender using a parent alias leaves the operating-system lock held") { env =>
    val path            = env.home.resolve("other")
    val alias           = env.home.resolve("alias")
    val directory       = BrokerDirectoryPath.resolve(path.toString, env.home).getOrElse(fail("Invalid test directory"))
    val throughAlias    = BrokerDirectoryPath.resolve("alias/other", env.home).getOrElse(fail("Invalid alias"))
    val contender       = env.server("--broker-dir", path.toString)
    val contenderResult = BrokerSocket.listen(throughAlias).use(result => IO.pure(result.void))
    val connect         = LocalBroker.connect(directory).use(result => IO.pure(result.void))
    Files[IO].createSymbolicLink(alias, env.home) *> BrokerSocket.listen(directory).use { incumbent =>
      for {
        _ <- IO(assertEquals(incumbent.void, Right(())))
        _ <- assertIO(contenderResult, Left(BrokerFailure.AlreadyRunning)).replicateA_(2)
        _ <- assertIO(connect, Right(()))
        _ <- env.assertFailure(contender, busy)
        _ <- assertIO(connect, Right(()))
      } yield ()
    }
  }

  native("repeated hard kills recover at one address without accumulating files") { env =>
    val root    = env.settings.directory.path
    val lock    = root.resolve("lock")
    val socket  = root.resolve("broker.sock")
    val entries = Files[IO].list(root).compile.toList.map(_.toSet)
    val running = assertIO(entries, Set(lock, socket)) *> assertIO(Files[IO].size(lock), 0L)
    val crash   = env.start(Shutdown.Forced).use(_ => env.assertLoginRequired *> running) *> running
    for {
      _        <- env.start(Shutdown.Forced).use(_ => env.assertFailure(env.server(), busy) *> env.assertLoginRequired)
      _        <- running
      original <- Files[IO].getBasicFileAttributes(lock)
      _        <- crash.replicateA_(2)
      _        <- env.start(Shutdown.Graceful).use(_ => env.assertLoginRequired *> running)
      _        <- assertIO(entries, Set(lock))
      _        <- assertIO(Files[IO].size(lock), 0L)
      _        <- assertIO(Files[IO].getBasicFileAttributes(lock).map(_.fileKey), original.fileKey)
    } yield ()
  }

  private def native(name: String)(exercise: Fixture => IO[Unit]): Unit =
    test(name) {
      Env[IO].get("CREDENZA_NATIVE_EXECUTABLE").flatMap {
        case None             => IO(assume(false, "Set CREDENZA_NATIVE_EXECUTABLE to test a built executable."))
        case Some(executable) => fixture(Path(executable).absolute).use(exercise)
      }
    }

  private def fixture(executable: Path): ResourceIO[Fixture] =
    for {
      // The macOS per-user temp path can exceed the Unix socket limit with the default nested directory.
      home     <- Files[IO].tempDirectory(Some(Path("/tmp")), "cd-", None)
      settings <- BrokerSettings.load(home).map(_.fold(e => fail(e.message), identity)).toResource
    } yield new Fixture(executable, home, settings)

  final private class Fixture(executable: Path, val home: Path, val settings: BrokerSettings) {
    private def command(awsConfig: Path, args: List[String]): ManagedChild =
      new ManagedChild(
        executable.toString :: s"-Duser.home=$home" :: args,
        Map("HOME" -> home.toString, "AWS_CONFIG_FILE" -> awsConfig.toString)
      )

    def server(args: String*): ManagedChild =
      command(Path("src/test/resources/aws-config").absolute, "serve" :: args.toList)

    private val client = command(home.resolve("unused-config"), List("credential-process", "--profile", profile.value))

    def start(shutdown: Shutdown): ResourceIO[Unit] =
      server().running(shutdown).evalMap { exit =>
        val reply = (IO.sleep(50.millis) *> LocalBroker.request(settings, profile))
          .iterateUntil(_ != Left(BrokerFailure.Unavailable))
        IO.race(exit, reply).timeout(10.seconds).flatMap {
          case Left(code)                                                         => fail(s"The broker exited before replying (code $code).")
          case Right(Right(Reply.Refused(Rejection.LoginRequired(`session`, _)))) => IO.unit
          case Right(_)                                                           => fail("Expected the broker to require SSO login for the configured session.")
        }
      }

    def assertLoginRequired(using Location): IO[Unit] =
      assertFailure(
        client,
        "AWS profile 'default', SSO session 'Work': No cached SSO login was found for this session. Run `aws sso login --sso-session=Work` and try again."
      )

    def assertFailure(command: ManagedChild, diagnostic: String)(using Location): IO[Unit] =
      command.run(home).map { result =>
        assertEquals(result.exit, ExitCode.Error.code)
        assert(result.stdoutEmpty, "A failed command wrote to stdout")
        val messages = result.diagnostics.filterNot(_.startsWith("SLF4J(W):"))
        assert(messages == List(diagnostic), "Unexpected command diagnostics")
      }
  }
}
