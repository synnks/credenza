package synnks.credenza.model

import java.net.URI
import scala.util.Try

opaque type SsoStartUrl = SsoStartUrl.Text

object SsoStartUrl {
  // Exact text equality matches the CLI cache record, including URI spelling.
  final private[model] case class Text(value: String) {
    override def toString: String = "<redacted>"
  }

  def from(value: String): Either[ValueError, SsoStartUrl] =
    Try(new URI(value)).toEither.left.map(_ => ValueError.InvalidStartUrl).flatMap { uri =>
      Either.cond(
        "https".equalsIgnoreCase(uri.getScheme) && uri.getHost != null && uri.getUserInfo == null,
        Text(value),
        ValueError.InvalidStartUrl
      )
    }

  extension (url: SsoStartUrl) def value: String = url.value
}
