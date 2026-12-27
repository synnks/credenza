package synnks.credenza.model

enum LoginError {
  case NotFound, Unreadable, SessionMismatch, ExpiredToken, InvalidRecord

  def message: String = this match {
    case NotFound        => "No cached SSO login was found for this session."
    case Unreadable      => "Could not read the cached SSO login."
    case SessionMismatch => "The cached SSO login does not match the selected session."
    case ExpiredToken    => "The cached SSO login has expired."
    case InvalidRecord   => "The cached SSO login is incomplete or invalid."
  }
}
