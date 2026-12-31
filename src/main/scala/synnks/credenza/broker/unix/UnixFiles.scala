package synnks.credenza.broker.unix

import cats.data.EitherT
import cats.effect.{ IO, ResourceIO }
import cats.syntax.all.*
import fs2.io.file.{ FileKey, Files, Flag, Flags, Path, PosixPermissions }
import fs2.io.file.PosixPermission.{ OwnerRead, OwnerWrite }
import synnks.credenza.broker.BrokerFailure
import synnks.credenza.broker.BrokerFailure.*

import java.io.IOException
import java.nio.channels.OverlappingFileLockException
import java.nio.file.{ FileAlreadyExistsException, Files as JFiles, LinkOption, NoSuchFileException }

private[unix] object UnixFiles {
  private val noLinks  = LinkOption.NOFOLLOW_LINKS
  private val lockMode = PosixPermissions(OwnerRead, OwnerWrite)

  private def singleLink(path: Path): IO[Boolean] =
    IO.blocking(JFiles.getAttribute(path.toNioPath, "unix:nlink", noLinks)).map {
      case count: Number => count.longValue == 1L
      case _             => false
    }

  def exclusive(path: Path): ResourceIO[Either[BrokerFailure, Unit]] = {
    val prepare = for {
      _      <- Files[IO].createFile(path, Some(lockMode)).attemptNarrow[FileAlreadyExistsException]
      attrs  <- Files[IO].getPosixFileAttributes(path, followLinks = false)
      single <- singleLink(path)
    } yield attrs.isRegularFile && attrs.permissions == lockMode && single

    val locked = Files[IO].open(path, Flags(Flag.Write, Flag.fromOpenOption(noLinks))).evalMap { file =>
      file.tryLock.attemptNarrow[OverlappingFileLockException].map(_.exists(_.isDefined))
    }
    val result = for {
      _ <- EitherT(attempt(InvalidDirectory)(prepare).toResource).ensure(InvalidDirectory)(identity)
      _ <- EitherT(attempt(InvalidDirectory)(locked)).ensure(AlreadyRunning)(identity)
    } yield ()
    result.value
  }

  def socketKey(path: Path): IO[Option[FileKey]] =
    Files[IO]
      .getBasicFileAttributes(path, followLinks = false)
      .attemptNarrow[NoSuchFileException]
      .map(_.toOption.filter(_.isOther).flatMap(_.fileKey))

  // FS2's isOther also matches FIFOs and devices, so recovery needs the Unix file type.
  private val S_IFMT   = 0xf000
  private val S_IFSOCK = 0xc000

  def socketAt(path: Path, failure: BrokerFailure): IO[Either[BrokerFailure, Option[Path]]] =
    IO.blocking(JFiles.getAttribute(path.toNioPath, "unix:mode", noLinks))
      .attemptNarrow[IOException]
      .map {
        case Left(_: NoSuchFileException)                                 => Right(None)
        case Left(_)                                                      => Left(failure)
        case Right(mode: Integer) if (mode.intValue & S_IFMT) == S_IFSOCK => Right(Some(path))
        case _                                                            => Left(InvalidDirectory)
      }
}
