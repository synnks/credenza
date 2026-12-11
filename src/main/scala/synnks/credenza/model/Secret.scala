package synnks.credenza.model

opaque type Secret = Secret.Text

object Secret {
  final private[model] case class Text(value: String) {
    override def toString: String = "<redacted>"
  }

  def from(value: String): Option[Secret] =
    Option(value).filter(_.nonEmpty).map(Text.apply)

  extension (secret: Secret) def value: String = secret.value
}
