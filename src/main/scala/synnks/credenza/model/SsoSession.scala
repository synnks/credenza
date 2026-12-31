package synnks.credenza.model

import ConfigNames.SessionName

/** A named `sso-session` from the AWS config file. */
final case class SsoSession(name: SessionName, startUrl: SsoStartUrl, region: Region)
