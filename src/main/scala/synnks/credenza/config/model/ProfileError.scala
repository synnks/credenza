package synnks.credenza.config.model

import cats.data.NonEmptyChain

enum ProfileError {
  case InvalidLocation
  case ConfigMissing
  case ConfigUnreadable
  case InvalidConfiguration(errors: NonEmptyChain[AwsConfigError])

  def message: String = this match {
    case InvalidLocation              => "The AWS configuration location is invalid."
    case ConfigMissing                => "The AWS configuration file was not found."
    case ConfigUnreadable             => "Could not read the AWS configuration file."
    case InvalidConfiguration(errors) => errors.iterator.map(_.message).mkString(" ")
  }
}
