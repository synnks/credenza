package synnks.credenza

import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.any.Not
import io.github.iltotore.iron.constraint.collection.Empty

/** A nonempty string whose `toString` is redacted. Equality compares the underlying text. */
opaque type Secret = Secret.Text

object Secret {
  final private[credenza] case class Text private[Secret] (value: String :| Not[Empty]) {
    override def toString: String = "<redacted>"
  }

  /** Returns `None` for a null or empty string. Whitespace is significant. */
  def from(value: String): Option[Secret] =
    Option(value).flatMap(_.refineOption[Not[Empty]]).map(Text.apply)

  extension (secret: Secret)
    /** Returns the unredacted secret. */
    def value: String = secret.value
}
