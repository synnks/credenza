package synnks.credenza.broker.protocol

import cats.effect.IO
import cats.syntax.all.*
import fs2.{ Chunk, Stream }
import io.circe.Codec
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite
import synnks.credenza.broker.protocol.BrokerProtocol.{ replies, replyJson, Rejection, Reply }
import synnks.credenza.credentials.CredentialRecovery

import java.nio.charset.StandardCharsets.UTF_8

class LineCodecTests extends CatsEffectSuite {
  private val reply          = Reply.Refused(Rejection.ResolutionFailed(CredentialRecovery.RetryLater, "synthetic ☃\nmessage"))
  private val text           = replyJson.encode(reply)
  private val frame          = Chunk.array((text + "\n").getBytes(UTF_8))
  private val unexpectedRead = Stream.raiseError[IO](new AssertionError("Read past the frame boundary"))

  test("nonpositive frame limits fail to compile") {
    assert(compileErrors("LineCodec(replyJson, 0)").nonEmpty)
    assert(compileErrors("LineCodec(replyJson, -1)").nonEmpty)
  }

  test("the limit counts UTF-8 bytes including LF in both directions") {
    final case class Message(text: String) derives Codec.AsObject
    val message = Message("☃")
    val json    = MessageCodec.json[Message]
    val bytes   = Chunk.array((json.encode(message) + "\n").getBytes(UTF_8))
    val exact   = LineCodec(json, 15)
    val short   = LineCodec(json, 14)
    assertEquals(bytes.size, 15)
    assertEquals(exact.encode(message), Some(bytes))
    assertEquals(short.encode(message), None)
    for {
      _ <- assertIO(exact.read(Stream.chunk(bytes)), Some(message))
      _ <- assertIO(short.read(Stream.chunk(bytes.dropRight(1)) ++ unexpectedRead), None)
    } yield ()
  }

  test("every split of a multibyte message decodes without waiting for EOF") {
    (0 to frame.size).toList.traverse_ { split =>
      val bytes = Stream.chunk(frame.take(split)) ++ Stream.chunk(frame.drop(split)) ++ unexpectedRead
      assertIO(replies.read(bytes), Some(reply))
    }
  }

  test("only the first frame is considered, even if it is invalid") {
    val malformed = Chunk.array(Array(0xc3.toByte, 0x28.toByte, '\n'.toByte))
    val valid     = Stream.chunk(frame).covary[IO]
    for {
      _ <- assertIO((valid ++ valid).through(replies.decode).compile.toList, List(reply))
      _ <- assertIO(replies.read(Stream.chunk(malformed) ++ valid), None)
      _ <- assertIO(replies.read(Stream.chunk(frame.dropRight(1))), None)
      _ <- assertIO(replies.read(Stream.empty), None)
    } yield ()
  }
}
