package synnks.credenza.aws.sso

import synnks.credenza.aws.Region
import synnks.credenza.aws.config.ConfigNames.SessionName

/** A named `sso-session` from the AWS config file. */
final case class SsoSession(name: SessionName, startUrl: SsoStartUrl, region: Region)
