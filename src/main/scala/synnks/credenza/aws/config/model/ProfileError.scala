package synnks.credenza.aws.config.model

import cats.data.NonEmptyChain

/** A failure to locate, read or decode an AWS profile. */
enum ProfileError {
  case InvalidLocation
  case ConfigMissing
  case ConfigUnreadable
  case InvalidConfiguration(errors: NonEmptyChain[AwsConfigError])

  /** The file access diagnostic or all validation messages in the order they were reported. */
  def message: String = this match {
    case InvalidLocation              => "The AWS configuration location is invalid."
    case ConfigMissing                => "The AWS configuration file was not found."
    case ConfigUnreadable             => "Could not read the AWS configuration file."
    case InvalidConfiguration(errors) => errors.iterator.map(_.message).mkString(" ")
  }
}
