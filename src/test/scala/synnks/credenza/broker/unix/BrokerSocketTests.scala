package synnks.credenza.broker.unix

import cats.effect.{ IO, Outcome, ResourceIO }
import cats.effect.Resource.ExitCase
import cats.syntax.all.*
import com.comcast.ip4s.UnixSocketAddress
import fs2.Stream
import fs2.io.file.{ FileKey, Files, Path, PosixPermissions }
import fs2.io.file.PosixPermission.{ GroupExecute, OwnerExecute, OwnerRead, OwnerWrite }
import fs2.io.net.{ Network, ServerSocket, SocketOption }
import munit.{ CatsEffectSuite, Location }
import synnks.credenza.TestFixtures.brokerDirectory
import synnks.credenza.broker.{ BrokerDirectoryPath, BrokerFailure }
import synnks.credenza.broker.BrokerFailure.*
import synnks.credenza.broker.unix.BrokerFixture.success

import java.io.IOException
import java.net.ConnectException

class BrokerSocketTests extends CatsEffectSuite {
  private val privateMode = PosixPermissions(OwnerRead, OwnerWrite, OwnerExecute)
  private val lockMode    = PosixPermissions(OwnerRead, OwnerWrite)

  private def outcome[A](resource: ResourceIO[Either[BrokerFailure, A]]): IO[Either[BrokerFailure, Unit]] =
    resource.use(result => IO.pure(result.void))

  test("only the server creates the directory, with owner-only permissions") {
    withHome { home =>
      val path = brokerDirectory(home.resolve("run"))
      assertIO(outcome(LocalBroker.connect(path)), Left(Unavailable)) *>
        assertIO(Files[IO].exists(path.path), false) *>
        success(BrokerSocket.listen(path)).use(_ => assertIO(Files[IO].getPosixPermissions(path.path), privateMode))
    }
  }

  private def unsafe(name: String)(create: (Path, Path) => IO[Unit])(using Location): Unit =
    test(s"reject $name as the broker directory") {
      withHome { home =>
        val root = home.resolve("run")
        val path = brokerDirectory(root)
        create(root, home) *> assertIO(outcome(LocalBroker.connect(path)), Left(InvalidDirectory)) *>
          assertIO(outcome(BrokerSocket.listen(path)), Left(InvalidDirectory))
      }
    }

  unsafe("a file")((root, _) => Files[IO].createFile(root))
  unsafe("a symbolic link")((root, home) => Files[IO].createSymbolicLink(root, home))
  unsafe("a directory accessible to other users") { (root, _) =>
    Files[IO].createDirectory(root) *> Files[IO].setPosixPermissions(root, privateMode.add(GroupExecute))
  }

  test("a parent component after a symlink selects the target's parent for both the lock and socket") {
    withHome { home =>
      val target  = home.resolve("parent/child")
      val direct  = brokerDirectory(home.resolve("parent/run"))
      val viaLink = BrokerDirectoryPath.resolve("link/../run", home).getOrElse(fail("Invalid test directory"))
      for {
        _ <- Files[IO].createDirectories(target)
        _ <- Files[IO].createSymbolicLink(home.resolve("link"), target)
        _ <- success(BrokerSocket.listen(viaLink)).use { _ =>
               success(LocalBroker.connect(direct)).use_ *> success(LocalBroker.connect(viaLink)).use_
             }
        _ <- assertIO(Files[IO].exists(home.resolve("run")), false)
        _ <- assertIO(Files[IO].list(direct.path).compile.toList, List(direct.path.resolve("lock")))
      } yield ()
    }
  }

  test("simultaneous cold starts through parent aliases elect one reachable broker") {
    withHome { home =>
      val alias  = home.resolve("alias")
      val path   = brokerDirectory(home.resolve("run"))
      val first  = BrokerSocket.listen(path)
      val second = BrokerSocket.listen(brokerDirectory(alias.resolve("run")))
      Files[IO].createSymbolicLink(alias, home) *> (first, second).parTupled.use { (a, b) =>
        val failures = List(a, b).collect { case Left(error) => error }
        assertEquals(failures, List(AlreadyRunning))
        success(LocalBroker.connect(path)).use_
      } *> success(BrokerSocket.listen(path)).use_
    }
  }

  directoryTest("independent directories can serve concurrently and shut down separately") { env =>
    val other = brokerDirectory(env.home.resolve("other"))
    env.listen.use { _ =>
      success(BrokerSocket.listen(other)).use(_ =>
        success(LocalBroker.connect(other)).use_ *> env.connect
      ) *> env.connect
    }
  }

  directoryTest("a missing or stale socket is unavailable to clients until the server starts") { env =>
    val unavailable = assertIO(outcome(LocalBroker.connect(env.path)), Left(Unavailable))
    unavailable *> env.listener.use_ *> unavailable *> env.listen.use(_ => env.connect)
  }

  directoryTest("a contender cannot open the lease while a listener is starting") { env =>
    val server = BrokerSocket.bindOwned(env.path, env.listener, env.reject(AlreadyRunning) *> env.capture)
    success(server).use(_ => env.reject(AlreadyRunning) *> env.connect)
  }

  List(
    "missing"    -> IO.pure(Option.empty[FileKey]),
    "unreadable" -> IO.raiseError[Option[FileKey]](new IOException("Synthetic read failure"))
  ).foreach { (reason, reading) =>
    directoryTest(s"a $reason file key closes the listener and the next start recovers") { env =>
      val server = BrokerSocket.bindOwned(env.path, env.listener, reading)
      for {
        _ <- assertIO(outcome(server), Left(CannotBind))
        _ <- interceptIO[ConnectException](Network[IO].connect(env.address).use_)
        _ <- env.assertRecoverable
      } yield ()
    }
  }

  directoryTest("a failed close leaves the socket unclaimed and releases the lease") { env =>
    val failed = new IOException("Synthetic close failure")
    val server = BrokerSocket.bindOwned(env.path, env.listener.onFinalize(IO.raiseError(failed)), env.capture)
    assertIO(interceptIO[IOException](success(server).use_), failed) *> env.assertRecoverable
  }

  directoryTest("listener I/O failures return CannotBind, while defects propagate and release the lock") { env =>
    def failed(error: Throwable) =
      outcome(BrokerSocket.bindOwned(env.path, IO.raiseError[ServerSocket[IO]](error).toResource, IO.never))
    val defect                   = new IllegalStateException("Synthetic listener defect")
    assertIO(failed(new IOException("Synthetic bind failure")), Left(CannotBind)) *>
      assertIO(interceptIO[IllegalStateException](failed(defect)), defect) *>
      env.listen.use(_ => env.connect)
  }

  directoryTest("a defect during capture closes the listener without claiming the socket") { env =>
    val defect = new IllegalStateException("Synthetic capture defect")
    val server = BrokerSocket.bindOwned(env.path, env.listener, IO.raiseError(defect))
    assertIO(interceptIO[IllegalStateException](outcome(server)), defect) *>
      interceptIO[ConnectException](Network[IO].connect(env.address).use_) *>
      env.assertRecoverable
  }

  directoryTest("cancellation during file-key capture closes the listener without claiming the socket") { env =>
    val server = BrokerSocket.bindOwned(env.path, env.listener, IO.canceled *> env.capture)
    for {
      fiber <- success(server).use_.start
      _     <- assertIO(fiber.join, Outcome.canceled[IO, Throwable, Unit])
      _     <- interceptIO[ConnectException](Network[IO].connect(env.address).use_)
      _     <- env.assertRecoverable
    } yield ()
  }

  directoryTest("cancellation reaches the listener finalizer, removes the socket and releases the lease") { env =>
    for {
      exit    <- IO.deferred[ExitCase]
      listener = env.listener.onFinalizeCase(exit.complete(_).void)
      server   = BrokerSocket.bindOwned(env.path, listener, env.capture)
      fiber   <- success(server).use(_ => IO.canceled).start
      _       <- assertIO(fiber.join, Outcome.canceled[IO, Throwable, Unit])
      _       <- assertIO(exit.tryGet, Some(ExitCase.Canceled))
      _       <- env.assertStopped
      _       <- env.listen.use(_ => env.connect)
    } yield ()
  }

  directoryTest("recovery needs only the directory lock, even after an interrupted bind") { env =>
    (env.listen.use_ *> env.listener.use_ *> env.assertRecoverable).replicateA_(3)
  }

  directoryTest("shutdown preserves another Unix socket moved into the same path") { env =>
    val replacement = env.root.resolve("replacement")
    Network[IO].bind(UnixSocketAddress(replacement.toString), List(SocketOption.unixSocketDeleteOnClose(false))).use {
      _ =>
        env.listen.use { _ =>
          Files[IO].move(env.socket, env.home.resolve("original")) *> Files[IO].move(replacement, env.socket)
        } *> env.connect
    }
  }

  directoryTest("shutdown leaves a replacement entry untouched") { env =>
    env.listen.use { _ =>
      Files[IO].move(env.socket, env.home.resolve("original")) *> Files[IO].createFile(env.socket)
    } *> assertIO(Files[IO].isRegularFile(env.socket, followLinks = false), true) *> env.assertPreserved
  }

  directoryTest("a socket symlink cannot redirect a client or be removed on restart") { env =>
    val other = brokerDirectory(env.home.resolve("other"))
    env.listen.use_ *> success(BrokerSocket.listen(other)).use { _ =>
      for {
        _ <- Files[IO].createSymbolicLink(env.socket, other.path.resolve("broker.sock"))
        _ <- assertIO(outcome(LocalBroker.connect(env.path)), Left(InvalidDirectory))
        _ <- env.assertPreserved
      } yield ()
    }
  }

  directoryTest("reject a lock shared across directories through a hard link") { env =>
    val other = env.home.resolve("other")
    env.listen.use_ *> Files[IO].createLink(other, env.lock) *> env.reject(InvalidDirectory)
  }

  directoryTest("startup and recovery ignore unrelated directory entries") { env =>
    val unrelated = env.root.resolve("unrelated")
    Files[IO].createFile(unrelated) *> env.listener.use_ *> env.listen.use(_ => env.connect) *>
      assertIO(env.entries, Set(unrelated, env.lock))
  }

  directoryTest("the broker ignores the contents of the lock and never rewrites it") { env =>
    val contents = "synthetic previous contents"
    Files[IO].createFile(env.lock, Some(lockMode)) *>
      Stream.emit(contents).through(Files[IO].writeUtf8(env.lock)).compile.drain *>
      env.listener.use_ *> env.listen.use(_ => env.connect) *> assertIO(
        Files[IO].readUtf8(env.lock).compile.string,
        contents
      )
  }

  test("a path longer than the Unix socket limit fails without creating an endpoint") {
    withHome { home =>
      val path = brokerDirectory(home.resolve("a" * 150))
      assertIO(outcome(BrokerSocket.listen(path)), Left(CannotBind)) *>
        assertIO(Files[IO].list(path.path).compile.toList, List(path.path.resolve("lock")))
    }
  }

  private def withHome(body: Path => IO[Unit]): IO[Unit] = Files[IO].tempDirectory(None, "cd-", None).use(body)

  private def directoryTest(name: String)(body: Fixture => IO[Unit])(using Location): Unit =
    test(name) {
      withHome { home =>
        val env = new Fixture(home)
        Files[IO].createDirectory(env.root, Some(privateMode)) *> body(env)
      }
    }

  final private class Fixture(val home: Path) {
    val root: Path                             = home.resolve("run")
    val path: BrokerDirectoryPath              = brokerDirectory(root)
    val lock: Path                             = root.resolve("lock")
    val socket: Path                           = root.resolve("broker.sock")
    val address: UnixSocketAddress             = UnixSocketAddress(socket.toString)
    val listen: ResourceIO[ServerSocket[IO]]   = success(BrokerSocket.listen(path))
    val connect: IO[Unit]                      = success(LocalBroker.connect(path)).use_
    val entries: IO[Set[Path]]                 = Files[IO].list(root).compile.toList.map(_.toSet)
    val capture: IO[Option[FileKey]]           = Files[IO].getBasicFileAttributes(socket).map(_.fileKey)
    val listener: ResourceIO[ServerSocket[IO]] =
      Network[IO].bind(address, List(SocketOption.unixSocketDeleteOnClose(false)))

    def assertRecoverable(using Location): IO[Unit] =
      assertIO(entries, Set(lock, socket)) *> assertIO(Files[IO].size(lock), 0L) *>
        listen.use(_ => connect *> assertIO(Files[IO].size(lock), 0L)) *> assertStopped

    def assertStopped(using Location): IO[Unit] =
      assertIO(entries, Set(lock)) *> assertIO(Files[IO].size(lock), 0L)

    def reject(expected: BrokerFailure)(using Location): IO[Unit] =
      assertIO(outcome(BrokerSocket.listen(path)), Left(expected))

    def assertPreserved(using Location): IO[Unit] =
      capture.flatMap(before => reject(InvalidDirectory) *> assertIO(capture, before))
  }
}
