package synnks.credenza.broker

import cats.effect.IO
import fs2.Chunk
import fs2.io.net.Socket

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import scala.util.Try

private[broker] object SocketFraming {
  private val MaxFrameBytes = 64 * 1024
  private val Newline       = '\n'.toByte

  final class FrameTooLarge extends IOException("The broker frame exceeds the size limit.")

  def encode(text: String): Either[FrameTooLarge, Chunk[Byte]] = {
    val frame = (text + "\n").getBytes(UTF_8)
    Either.cond(frame.length <= MaxFrameBytes, Chunk.array(frame), new FrameTooLarge)
  }

  def read(socket: Socket[IO]): IO[Option[String]] =
    socket.reads
      .take(MaxFrameBytes.toLong + 1)
      .takeWhile(_ != Newline, takeFailure = true)
      .compile
      .to(Chunk)
      .map { frame =>
        Option
          .when(frame.nonEmpty && frame.size <= MaxFrameBytes && frame(frame.size - 1) == Newline)(
            frame.take(frame.size - 1)
          )
          .flatMap(bytes => Try(UTF_8.newDecoder().decode(bytes.toByteBuffer).toString).toOption)
      }
}
