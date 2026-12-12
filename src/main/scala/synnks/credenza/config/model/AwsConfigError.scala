package synnks.credenza.config.model

import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }
import synnks.credenza.model.ValueError
import AwsConfigError.Section

enum AwsConfigError {
  case InvalidSyntax
  case ReaderFailure
  case ProfileNotFound(name: ProfileName)
  case SessionNotFound(profile: ProfileName, session: SessionName)
  case MissingSetting(section: Section, setting: ConfigField)
  case InvalidSetting(section: Section, setting: ConfigField, reason: ValueError)
  case UnsupportedProfile(profile: ProfileName, setting: ConfigField)

  def message: String = this match {
    case InvalidSyntax                            => "Invalid AWS config syntax; check section headers and key=value entries."
    case ReaderFailure                            => "The AWS config reader failed unexpectedly."
    case ProfileNotFound(name)                    => s"AWS profile '${name.value}' was not found."
    case SessionNotFound(profile, session)        =>
      s"AWS profile '${profile.value}' references missing SSO session '${session.value}'."
    case MissingSetting(section, setting)         => s"Missing '${setting.key}' in ${section.label}."
    case InvalidSetting(section, setting, reason) =>
      s"Invalid '${setting.key}' in ${section.label}: expected ${reason.expected}."
    case UnsupportedProfile(profile, setting)     =>
      s"AWS profile '${profile.value}' uses unsupported setting '${setting.key}'; use standard SSO fields or Credenza role fields, without competing credential providers."
  }
}

object AwsConfigError {
  enum Section {
    case Profile(name: ProfileName)
    case Session(name: SessionName)

    def label: String = this match {
      case Profile(name) if name.value == "default" => "[default]"
      case Profile(name)                            => s"[profile ${name.value}]"
      case Session(name)                            => s"[sso-session ${name.value}]"
    }
  }
}
