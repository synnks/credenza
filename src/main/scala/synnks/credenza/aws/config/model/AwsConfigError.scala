package synnks.credenza.aws.config.model

import synnks.credenza.aws.config.ConfigNames.{ ProfileName, SessionName }
import AwsConfigError.Section

/** A syntax error, missing section or invalid setting in the AWS config file. */
enum AwsConfigError {
  case InvalidSyntax
  case ProfileNotFound(name: ProfileName)
  case SessionNotFound(profile: ProfileName, session: SessionName)
  case MissingSetting(section: Section, setting: ConfigField)
  case InvalidSetting(section: Section, setting: ConfigField, expected: String)
  case UnsupportedProfile(profile: ProfileName, setting: ConfigField)

  /** A diagnostic that identifies the offending section or key without quoting the rejected value. */
  def message: String = this match {
    case InvalidSyntax                              => "Invalid AWS config syntax; check section headers and key=value entries."
    case ProfileNotFound(name)                      => s"AWS profile '${name.value}' was not found."
    case SessionNotFound(profile, session)          =>
      s"AWS profile '${profile.value}' references missing SSO session '${session.value}'."
    case MissingSetting(section, setting)           => s"Missing '${setting.key}' in ${section.label}."
    case InvalidSetting(section, setting, expected) =>
      s"Invalid '${setting.key}' in ${section.label}: expected $expected."
    case UnsupportedProfile(profile, setting)       =>
      s"AWS profile '${profile.value}' uses unsupported setting '${setting.key}'; use standard SSO fields or Credenza role fields, without competing credential providers."
  }
}

object AwsConfigError {
  enum Section {
    case Profile(name: ProfileName)
    case Session(name: SessionName)

    /** The section header, e.g. `[profile staging]` or `[default]`. */
    def label: String = this match {
      case Profile(name) if name.value == "default" => "[default]"
      case Profile(name)                            => s"[profile ${name.value}]"
      case Session(name)                            => s"[sso-session ${name.value}]"
    }
  }
}
