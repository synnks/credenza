package synnks.credenza.credentials

import synnks.credenza.config.model.ProfileError
import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }

enum CredentialFailure {
  case Configuration(profile: ProfileName, error: ProfileError)
  case Resolution(profile: ProfileName, session: SessionName, error: CredentialError)
}
