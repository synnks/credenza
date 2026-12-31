package synnks.credenza.broker.protocol

import cats.Invariant
import cats.effect.IO
import cats.syntax.all.*
import fs2.{ Chunk, Pipe, Stream }
import io.github.iltotore.iron.:|
import io.github.iltotore.iron.constraint.numeric.Positive

import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8

final private[broker] class LineCodec[A](private val message: MessageCodec[A], private val maxBytes: Int :| Positive) {
  private val Newline = '\n'.toByte

  def encode(value: A): Option[Chunk[Byte]] = {
    val frame = (message.encode(value) + "\n").getBytes(UTF_8)
    Option.when(frame.length <= maxBytes)(Chunk.array(frame))
  }

  def read(bytes: Stream[IO, Byte]): IO[Option[A]] =
    bytes.through(decode).compile.last

  def decode: Pipe[IO, Byte, A] =
    _.take(maxBytes.toLong)
      .takeThrough(_ != Newline)
      .chunkN(maxBytes, allowFewer = true)
      .map(decodeFrame)
      .unNone

  private def decodeFrame(frame: Chunk[Byte]): Option[A] =
    for {
      payload <- Option.when(frame.last.contains(Newline))(frame.dropRight(1))
      text    <- decodeUtf8(payload)
      value   <- message.decode(text)
    } yield value

  private def decodeUtf8(bytes: Chunk[Byte]): Option[String] =
    Either.catchOnly[CharacterCodingException](UTF_8.newDecoder().decode(bytes.toByteBuffer)).toOption.map(_.toString)
}

private[broker] object LineCodec {
  given Invariant[LineCodec] with {
    def imap[A, B](codec: LineCodec[A])(read: A => B)(write: B => A): LineCodec[B] =
      LineCodec(codec.message.imap(read)(write), codec.maxBytes)
  }
}
