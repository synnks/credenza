package synnks.credenza.model

import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.any.Not
import io.github.iltotore.iron.constraint.collection.Empty

opaque type Secret = Secret.Text

object Secret {
  final private[model] case class Text(value: String :| Not[Empty]) {
    override def toString: String = "<redacted>"
  }

  def from(value: String): Option[Secret] =
    Option(value).flatMap(_.refineOption[Not[Empty]]).map(Text.apply)

  extension (secret: Secret) def value: String = secret.value
}
