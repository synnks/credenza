package synnks.credenza.credentials

import synnks.credenza.aws.config.ConfigNames.{ ProfileName, SessionName }
import synnks.credenza.aws.config.model.ProfileError

/** A failed request for an AWS profile.
  *
  * `Configuration` means profile selection failed. `Resolution` includes the
  * selected session so the client can tell the user where to sign in.
  */
enum CredentialFailure {
  case Configuration(profile: ProfileName, error: ProfileError)
  case Resolution(profile: ProfileName, session: SessionName, error: CredentialError)
}
