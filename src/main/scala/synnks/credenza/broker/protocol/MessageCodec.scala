package synnks.credenza.broker.protocol

import cats.Invariant
import io.circe.{ parser, Codec }
import io.circe.syntax.*

final private[credenza] class MessageCodec[A] private (
  val encode: A => String,
  val decode: String => Option[A]
) {

  def imapOption[B](read: A => Option[B])(write: B => A): MessageCodec[B] =
    new MessageCodec(write.andThen(encode), decode.andThen(_.flatMap(read)))
}

private[credenza] object MessageCodec {
  given Invariant[MessageCodec] with {
    def imap[A, B](codec: MessageCodec[A])(read: A => B)(write: B => A): MessageCodec[B] =
      new MessageCodec(write.andThen(codec.encode), codec.decode.andThen(_.map(read)))
  }

  def json[A: Codec]: MessageCodec[A] =
    new MessageCodec(_.asJson.noSpaces, parser.decode[A](_).toOption)
}
