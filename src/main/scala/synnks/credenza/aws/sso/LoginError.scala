package synnks.credenza.aws.sso

/** A problem reading or using the AWS CLI login for a named session. */
enum LoginError {
  case NotFound, Unreadable, SessionMismatch, ExpiredToken, InvalidRecord

  /** A diagnostic that omits the cache path and token contents. */
  def message: String = this match {
    case NotFound        => "No cached SSO login was found for this session."
    case Unreadable      => "Could not read the cached SSO login."
    case SessionMismatch => "The cached SSO login does not match the selected session."
    case ExpiredToken    => "The cached SSO login has expired."
    case InvalidRecord   => "The cached SSO login is incomplete or invalid."
  }
}
