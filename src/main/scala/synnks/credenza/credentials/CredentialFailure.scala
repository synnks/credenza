package synnks.credenza.credentials

import synnks.credenza.config.model.ProfileError
import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }

/** A failed request for an AWS profile.
  *
  * `Configuration` means profile selection failed. `Resolution` includes the
  * selected session so the client can tell the user where to sign in.
  */
enum CredentialFailure {
  case Configuration(profile: ProfileName, error: ProfileError)
  case Resolution(profile: ProfileName, session: SessionName, error: CredentialError)
}
