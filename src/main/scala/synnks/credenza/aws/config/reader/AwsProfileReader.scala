package synnks.credenza.aws.config.reader

import cats.syntax.all.*
import software.amazon.awssdk.profiles.ProfileFile
import synnks.credenza.aws.config.model.{ AwsConfigError, ConfigField }

import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

private[config] object AwsProfileReader {
  final case class Sections(profiles: Map[String, Map[String, String]], sessions: Map[String, Map[String, String]]) {
    override def toString: String = "Sections(<redacted>)"
  }

  def read(text: String): Either[AwsConfigError, Sections] =
    // The SDK strips both brackets before checking the header length.
    if (text.linesIterator.contains("[")) Left(AwsConfigError.InvalidSyntax)
    else
      Either
        .catchOnly[IllegalArgumentException] {
          ProfileFile.builder().content(text).`type`(ProfileFile.Type.CONFIGURATION).build()
        }
        .leftMap(_ => AwsConfigError.InvalidSyntax)
        .map(snapshot)

  private def snapshot(file: ProfileFile): Sections = {
    val profiles = file
      .profiles()
      .asScala
      .iterator
      .map { (name, profile) =>
        name -> profile.properties().asScala.toMap
      }
      .toMap

    // The SDK exposes named section lookup, so snapshot sessions referenced by the profiles.
    val sessionNames = profiles.valuesIterator.flatMap { properties =>
      Iterator(ConfigField.SsoSession, ConfigField.CredenzaSsoSession).flatMap(field => properties.get(field.key))
    }.toSet
    val sessions     = sessionNames.iterator.flatMap { name =>
      file.getSection("sso-session", name).toScala.map { session =>
        name -> session.properties().asScala.toMap
      }
    }.toMap

    Sections(profiles, sessions)
  }
}
