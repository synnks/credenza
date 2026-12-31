package synnks.credenza.awscli

import cats.effect.IO
import cats.syntax.all.*
import synnks.credenza.model.{ LoginError, SsoLogin, SsoRoleSource, SsoSession }
import synnks.credenza.model.ConfigNames.SessionName

import java.nio.ByteBuffer
import java.nio.charset.{ CharacterCodingException, CodingErrorAction }
import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, NoSuchFileException, Path }
import java.io.IOException
import java.security.MessageDigest

/** Access to the AWS CLI's on-disk SSO login cache. */
object SsoTokenStore {
  final private[awscli] case class Snapshot(path: Path, sha256: String)

  final private[awscli] case class Stored(token: SsoLogin, snapshot: Snapshot)

  private def hex(bytes: Array[Byte]): String = bytes.iterator.map(b => f"${b & 0xff}%02x").mkString

  /** The `.aws/sso/cache` directory under `home`. */
  def defaultDirectory(home: Path): Path = home.resolve(".aws").resolve("sso").resolve("cache")

  /** Returns the cache path the AWS CLI derives from the exact spelling of `name`. */
  def pathFor(directory: Path, name: SessionName): Path = {
    val bytes = MessageDigest.getInstance("SHA-1").digest(name.value.getBytes(StandardCharsets.UTF_8))
    directory.resolve(hex(bytes) + ".json")
  }

  /** Reads the login for the named session in `source`.
    *
    * The start URL and region must match the session. A successful read can
    * return an expired login; check `isValidAt` before using the token.
    */
  def read(source: SsoRoleSource): IO[Either[LoginError, SsoLogin]] =
    readStored(source.cacheDirectory, source.session).map(_.map(_.token))

  private[awscli] def readStored(directory: Path, session: SsoSession): IO[Either[LoginError, Stored]] =
    IO.defer {
      val path = pathFor(directory, session.name)
      readBytes(path).map(_.flatMap(bytes => decode(bytes, session, path)))
    }

  private def readBytes(path: Path): IO[Either[LoginError, Array[Byte]]] =
    IO.blocking(Files.readAllBytes(path))
      .map(_.asRight[LoginError])
      .recover {
        case _: NoSuchFileException                => Left(LoginError.NotFound)
        case _: IOException | _: SecurityException => Left(LoginError.Unreadable)
      }

  private def decode(bytes: Array[Byte], session: SsoSession, path: Path): Either[LoginError, Stored] =
    for {
      text  <- Either
                 .catchOnly[CharacterCodingException] {
                   StandardCharsets.UTF_8
                     .newDecoder()
                     .onMalformedInput(CodingErrorAction.REPORT)
                     .onUnmappableCharacter(CodingErrorAction.REPORT)
                     .decode(ByteBuffer.wrap(bytes))
                     .toString
                 }
                 .leftMap(_ => LoginError.Unreadable)
      token <- SsoTokenDecoder.decode(text, session)
    } yield Stored(token, Snapshot(path, hex(MessageDigest.getInstance("SHA-256").digest(bytes))))
}
