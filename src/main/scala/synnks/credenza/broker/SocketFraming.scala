package synnks.credenza.broker

import cats.effect.IO
import cats.syntax.all.*
import fs2.Chunk
import fs2.io.net.Socket

import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8

private[broker] object SocketFraming {
  private val MaxFrameBytes = 64 * 1024
  private val Newline       = '\n'.toByte

  def encode(text: String): Option[Chunk[Byte]] = {
    val frame = (text + "\n").getBytes(UTF_8)
    Option.when(frame.length <= MaxFrameBytes)(Chunk.array(frame))
  }

  def read(socket: Socket[IO]): IO[Option[String]] =
    socket.reads
      .take(MaxFrameBytes.toLong)
      .takeThrough(_ != Newline)
      .compile
      .to(Chunk)
      .map { frame =>
        Option.when(frame.last.contains(Newline))(frame.dropRight(1)).flatMap(decodeUtf8)
      }

  private def decodeUtf8(bytes: Chunk[Byte]): Option[String] =
    Either.catchOnly[CharacterCodingException](UTF_8.newDecoder().decode(bytes.toByteBuffer)).toOption.map(_.toString)
}
