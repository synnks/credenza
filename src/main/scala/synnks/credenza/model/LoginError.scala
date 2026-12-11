package synnks.credenza.model

import cats.data.NonEmptyChain

enum LoginError {
  case NotFound, Unreadable, SessionMismatch, ExpiredToken
  case InvalidRecord(errors: NonEmptyChain[LoginError.RecordError])

  def message: String = this match {
    case NotFound              => "No cached SSO login was found for this session."
    case Unreadable            => "Could not read the cached SSO login."
    case SessionMismatch       => "The cached SSO login does not match the selected session."
    case ExpiredToken          => "The cached SSO login has expired."
    case InvalidRecord(errors) => errors.iterator.map(_.message).mkString(" ")
  }
}

object LoginError {
  enum RecordError {
    case MalformedJson
    case MissingField(key: String)
    case InvalidField(key: String)

    def message: String = this match {
      case MalformedJson     => "The cached SSO login is not a valid SSO cache JSON object."
      case MissingField(key) => s"The cached SSO login is missing '$key'."
      case InvalidField(key) => s"The cached SSO login has an invalid '$key'."
    }
  }
}
