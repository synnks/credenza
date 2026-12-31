package synnks.credenza.broker.unix

import cats.data.EitherT
import cats.effect.{ IO, Resource, ResourceIO }
import cats.effect.kernel.Poll
import cats.syntax.all.*
import com.comcast.ip4s.UnixSocketAddress
import fs2.io.file.{ FileKey, Files, Path, PosixFileAttributes, PosixPermissions }
import fs2.io.file.PosixPermission.{ OwnerExecute, OwnerRead, OwnerWrite }
import fs2.io.net.{ Network, ServerSocket, SocketOption }
import synnks.credenza.broker.{ BrokerDirectoryPath, BrokerFailure }
import synnks.credenza.broker.BrokerFailure.*

import scala.collection.concurrent.TrieMap

private[unix] object BrokerSocket {
  private type Step[A] = EitherT[ResourceIO, BrokerFailure, A]

  private val directoryMode = PosixPermissions(OwnerRead, OwnerWrite, OwnerExecute)

  def clientAddress(directory: BrokerDirectoryPath): IO[Either[BrokerFailure, UnixSocketAddress]] = {
    val result = for {
      _      <- EitherT(checkDirectory(directory.path, Unavailable))
      socket <- EitherT(UnixFiles.socketAt(directory.socket, Unavailable)).subflatMap(_.toRight(Unavailable))
    } yield UnixSocketAddress(socket.toString)
    result.value
  }

  def listen(directory: BrokerDirectoryPath): ResourceIO[Either[BrokerFailure, ServerSocket[IO]]] = {
    val socket   = directory.socket
    val listener = Network[IO].bind(
      UnixSocketAddress(socket.toString),
      List(SocketOption.unixSocketDeleteIfExists(false), SocketOption.unixSocketDeleteOnClose(false))
    )
    bindOwned(directory, listener, UnixFiles.socketKey(socket))
  }

  def bindOwned(
    directory: BrokerDirectoryPath,
    listener: ResourceIO[ServerSocket[IO]],
    capture: IO[Option[FileKey]]
  ): ResourceIO[Either[BrokerFailure, ServerSocket[IO]]] = {
    val result = for {
      key    <- prepare(directory.path)
      _      <- reserve(key)
      _      <- EitherT(UnixFiles.exclusive(directory.lock))
      _      <- recover(directory.socket)
      server <- bind(directory.socket, listener, capture)
    } yield server
    result.value
  }

  private def eval[A](action: IO[Either[BrokerFailure, A]]): Step[A] = EitherT(action.toResource)

  private def bind(
    socket: Path,
    listener: ResourceIO[ServerSocket[IO]],
    capture: IO[Option[FileKey]]
  ): Step[ServerSocket[IO]] = {
    val binding = listener.evalMap(server => capture.map(_.tupleLeft(server)))
    // Resource.allocated would report success to the listener's finalizer even on cancellation.
    val owned   = Resource
      .makeCaseFull((poll: Poll[IO]) => poll(binding.allocatedCase)) { case ((bound, close), exit) =>
        close(exit) *> bound.traverse_ { case (_, key) => unlinkIfOwned(socket, key) }
      }
      .map { case (bound, _) => bound.map(_._1) }
    EitherT(attempt(CannotBind)(owned)).subflatMap(_.toRight(CannotBind))
  }

  private def unlinkIfOwned(socket: Path, key: FileKey): IO[Unit] =
    UnixFiles.socketKey(socket).flatMap(current => Files[IO].deleteIfExists(socket).void.whenA(current.contains(key)))

  private def recover(socket: Path): Step[Unit] =
    for {
      stale <- eval(UnixFiles.socketAt(socket, InvalidDirectory))
      _     <- eval(attempt(InvalidDirectory)(stale.traverse_(Files[IO].deleteIfExists)))
    } yield ()

  private def checkDirectory(root: Path, failure: BrokerFailure): IO[Either[BrokerFailure, PosixFileAttributes]] =
    attempt(failure)(Files[IO].getPosixFileAttributes(root, followLinks = false))
      .map(_.ensure(InvalidDirectory)(attrs => attrs.isDirectory && attrs.permissions == directoryMode))

  private def prepare(root: Path): Step[FileKey] =
    eval(attempt(InvalidDirectory)(Files[IO].createDirectories(root, Some(directoryMode)))) *>
      eval(checkDirectory(root, InvalidDirectory)).subflatMap(_.fileKey.toRight(InvalidDirectory))

  // Closing a second descriptor can release the process's POSIX lock.
  // Reserve by directory identity before touching the lock file, including when two paths alias the same directory.
  private val reserved = TrieMap.empty[FileKey, Unit]

  private def reserve(key: FileKey): Step[Unit] = {
    val claim = IO(reserved.putIfAbsent(key, ()).isEmpty)
    val held  = Resource.make(claim)(won => IO(reserved.remove(key)).void.whenA(won))
    EitherT(held.map(won => Either.cond(won, (), AlreadyRunning)))
  }
}
