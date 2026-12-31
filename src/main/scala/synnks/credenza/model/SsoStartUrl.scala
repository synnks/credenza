package synnks.credenza.model

import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.any.{ DescribedAs, Not }
import io.github.iltotore.iron.constraint.string.Blank

/** An SSO start URL. The login cache must match the configured text exactly. */
opaque type SsoStartUrl = SsoStartUrl.Text

object SsoStartUrl {
  private[model] type StartUrl = DescribedAs[Not[Blank], "a nonblank SSO start URL"]

  final private[model] case class Text(value: String :| StartUrl) {
    override def toString: String = "<redacted>"
  }

  /** Accepts any nonblank string and preserves its spelling. */
  def from(value: String): Either[String, SsoStartUrl] =
    Option(value).getOrElse("").refineEither[StartUrl].map(Text.apply)

  extension (url: SsoStartUrl)
    /** The original, unredacted start URL. */
    def value: String = url.value
}
