package synnks.credenza.broker

import cats.effect.{ IO, Resource }
import cats.effect.std.SystemProperties
import cats.syntax.all.*
import com.comcast.ip4s.UnixSocketAddress
import fs2.Stream
import fs2.io.file.{ Files as Fs2Files, Path as Fs2Path, PosixPermissions }
import fs2.io.file.PosixPermission.{ OwnerExecute, OwnerRead, OwnerWrite }
import fs2.io.net.{ Network, ServerSocket, Socket, SocketOption }
import synnks.credenza.broker.BrokerProtocol.{ Rejection, Reply, Request }
import synnks.credenza.credentials.CredentialResolver
import synnks.credenza.model.ConfigNames.ProfileName
import synnks.credenza.settings.BrokerSettings

import java.io.IOException
import java.net.BindException
import java.nio.file.{ FileAlreadyExistsException, Files, LinkOption, NoSuchFileException, Path }
import java.nio.file.attribute.{ BasicFileAttributes, PosixFileAttributes, PosixFilePermissions }
import java.util.concurrent.TimeoutException
import scala.concurrent.duration.{ Duration, FiniteDuration }

private[credenza] object LocalBroker {
  private val network               = Network.forIO
  private val privatePermissions    = PosixPermissions(OwnerRead, OwnerWrite, OwnerExecute)
  private val privateNioPermissions = PosixFilePermissions.fromString(privatePermissions.toString)

  enum ClientFailure {
    case UnsafeDirectory, Unavailable, TimedOut, InvalidResponse, RequestTooLarge
  }

  enum ServeFailure {
    case UnsafeDirectory, CannotBind, SocketIdentityUnavailable, Unexpected
  }

  final private class UnsafeSocketDirectory                     extends IOException
  final private class UnverifiedSocket(cause: Throwable = null) extends IOException(cause)

  def serve(
    settings: BrokerSettings,
    resolver: CredentialResolver
  ): Resource[IO, IO[Unit]] =
    bind(settings.socket).map { listener =>
      // parJoin keeps each accepted socket's resource scope open until its handler finishes.
      listener.accept
        .map(socket => Stream.eval(handle(socket, settings, resolver)))
        .parJoin(settings.maxConcurrentHandlers)
        .compile
        .drain
    }

  def request(settings: BrokerSettings, profile: ProfileName): IO[Either[ClientFailure, Reply]] =
    IO.defer {
      SocketFraming.encode(BrokerProtocol.encodeRequest(Request(profile))) match {
        case Left(_)      => IO.pure(Left(ClientFailure.RequestTooLarge))
        case Right(frame) =>
          checkDirectory(settings.socket, create = false) *>
            network.connect(UnixSocketAddress(settings.socket.toString)).use { socket =>
              socket.write(frame) *>
                SocketFraming
                  .read(socket)
                  .map(_.flatMap(BrokerProtocol.decodeReply).toRight(ClientFailure.InvalidResponse))
            }
      }
    }.timeout(settings.timeouts.client)
      .recover {
        case _: UnsafeSocketDirectory => Left(ClientFailure.UnsafeDirectory)
        case _: TimeoutException      => Left(ClientFailure.TimedOut)
        case _                        => Left(ClientFailure.Unavailable)
      }

  def serveFailure(error: Throwable): ServeFailure = error match {
    case _: UnsafeSocketDirectory => ServeFailure.UnsafeDirectory
    case _: BindException         => ServeFailure.CannotBind
    case _: UnverifiedSocket      => ServeFailure.SocketIdentityUnavailable
    case _                        => ServeFailure.Unexpected
  }

  private def handle(socket: Socket[IO], settings: BrokerSettings, resolver: CredentialResolver): IO[Unit] =
    (for {
      started <- IO.monotonic
      // FS2 closes the socket when a pending read is canceled.
      request <-
        SocketFraming.read(socket).timeout(settings.timeouts.request).map(_.flatMap(BrokerProtocol.decodeRequest))
      reply   <- request match {
                   case None                   => IO.pure(Reply.Refused(Rejection.InvalidRequest))
                   case Some(Request(profile)) =>
                     IO.monotonic.flatMap { now =>
                       resolveReply(profile, resolver, settings.timeouts.request - (now - started))
                     }
                 }
      _       <- writeReply(socket, reply).timeout(settings.timeouts.write)
    } yield ()).handleError(_ => ())

  private def resolveReply(
    profile: ProfileName,
    resolver: CredentialResolver,
    remaining: FiniteDuration
  ): IO[Reply] = {
    val timedOut = IO.pure(Reply.Refused(Rejection.TimedOut))
    if (remaining <= Duration.Zero) timedOut
    else
      resolver
        .resolve(profile)
        .map {
          case Right(credentials) => Reply.Granted(credentials)
          case Left(failure)      => Reply.Refused(Rejection.from(failure))
        }
        .timeoutTo(remaining, timedOut)
        .handleError(_ => Reply.Refused(Rejection.ResolutionUnavailable))
  }

  private def writeReply(socket: Socket[IO], reply: Reply): IO[Unit] = IO.defer {
    val frame = SocketFraming.encode(BrokerProtocol.encodeReply(reply)).orElse {
      SocketFraming.encode(BrokerProtocol.encodeReply(Reply.Refused(Rejection.ResponseTooLarge)))
    }
    IO.fromEither(frame).flatMap(socket.write)
  }

  private[broker] def bind(
    path: Path,
    readIdentity: Path => Option[AnyRef] = socketIdentity
  ): Resource[IO, ServerSocket[IO]] =
    Resource.eval(checkDirectory(path, create = true)) *> Resource
      .make(
        // Register pathname cleanup only after both binding and identity capture succeed.
        network
          .bind(UnixSocketAddress(path.toString), List(SocketOption.unixSocketDeleteOnClose(false)))
          .evalMap { listener =>
            IO.blocking(readIdentity(path))
              .adaptError { case cause => new UnverifiedSocket(cause) }
              .flatMap(IO.fromOption(_)(new UnverifiedSocket))
              .tupleLeft(listener)
          }
          .allocated
      ) { case ((_, identity), close) =>
        close.guarantee(removeOwnedSocket(path, identity))
      }
      .map(_._1._1)

  private def socketIdentity(path: Path): Option[AnyRef] =
    Option(Files.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS).fileKey())

  private def removeOwnedSocket(path: Path, identity: AnyRef): IO[Unit] =
    IO.blocking {
      if (socketIdentity(path).contains(identity)) Files.delete(path)
    }.recover { case _: NoSuchFileException => () }

  private def checkDirectory(path: Path, create: Boolean): IO[Unit] =
    for {
      directory <- IO.fromOption(Option(path.getParent))(new UnsafeSocketDirectory)
      _         <- Fs2Files[IO]
                     .createDirectory(Fs2Path.fromNioPath(directory), Some(privatePermissions))
                     .recover { case _: FileAlreadyExistsException => () }
                     .whenA(create)
      username  <- SystemProperties[IO].get("user.name").flatMap(IO.fromOption(_)(new UnsafeSocketDirectory))
      isPrivate <- isPrivateDirectory(directory, username)
      _         <- IO.raiseUnless(isPrivate)(new UnsafeSocketDirectory)
    } yield ()

  private def isPrivateDirectory(directory: Path, username: String): IO[Boolean] =
    IO.blocking {
      // FS2's POSIX attributes omit ownership; use one no-follow snapshot for all checks.
      val attrs = Files.readAttributes(directory, classOf[PosixFileAttributes], LinkOption.NOFOLLOW_LINKS)
      val owner = directory.getFileSystem.getUserPrincipalLookupService.lookupPrincipalByName(username)
      (attrs, owner)
    }.map { (attrs, expectedOwner) =>
      attrs.isDirectory && attrs.owner() == expectedOwner && attrs.permissions() == privateNioPermissions
    }
}
