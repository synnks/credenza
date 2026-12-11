package synnks.credenza.credentials

import synnks.credenza.model.RoleCredentials
import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }

final case class CredentialFailure(profile: ProfileName, session: Option[SessionName], error: CredentialError) {
  def message: String = {
    val source = session.fold(s"AWS profile '${profile.value}'")(name =>
      s"AWS profile '${profile.value}', SSO session '${name.value}'"
    )
    s"$source: ${error.message}"
  }

  def recovery: CredentialRecovery = CredentialRecovery.from(error)
}

object CredentialFailure {
  type Result = Either[CredentialFailure, RoleCredentials]
}
