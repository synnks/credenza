package synnks.credenza.aws.sso.sdk

import sttp.model.Uri

final private[sdk] case class HttpsTestConnection(
  baseUri: Uri,
  wrongHostUri: Uri,
  adminHost: String,
  adminPort: Int,
  caPem: String
)
