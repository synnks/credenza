package synnks.credenza.aws.config

import io.github.iltotore.iron.RefinedType
import io.github.iltotore.iron.constraint.any.DescribedAs
import io.github.iltotore.iron.constraint.string.Match

/** Case-sensitive section names in the AWS configuration file. */
object ConfigNames {
  private type Identifier = DescribedAs[Match["[A-Za-z0-9_/.%@:+-]+"], "a nonempty AWS profile or session identifier"]
  private[aws] type Token = DescribedAs[
    Match["[^\\p{javaWhitespace}\\p{javaISOControl}]+"],
    "a nonempty value without whitespace or control characters"
  ]

  type ProfileName = ProfileName.T
  object ProfileName extends RefinedType[String, Identifier]

  type SessionName = SessionName.T
  object SessionName extends RefinedType[String, Identifier]
}
