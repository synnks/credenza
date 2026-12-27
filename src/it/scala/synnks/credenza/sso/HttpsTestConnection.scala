package synnks.credenza.sso

import sttp.model.Uri

final private[sso] case class HttpsTestConnection(
  baseUri: Uri,
  wrongHostUri: Uri,
  adminHost: String,
  adminPort: Int,
  caPem: String
)
