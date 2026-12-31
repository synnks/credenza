package synnks.credenza

import org.scalacheck.{ Arbitrary, Gen }
import org.scalacheck.Arbitrary.arbitrary
import synnks.credenza.TestFixtures.{ secret, valid }
import synnks.credenza.aws.{ AccountId, Region, RoleName }
import synnks.credenza.aws.config.ConfigNames.{ ProfileName, SessionName }
import synnks.credenza.aws.config.model.SsoProfile
import synnks.credenza.aws.sso.{ SsoSession, SsoStartUrl }
import synnks.credenza.aws.sso.SsoLogin.RefreshMaterial

import java.time.Instant

private[credenza] object TestGenerators {
  private def text(characters: Gen[Char]): Gen[String] =
    Gen.chooseNum(1, 24).flatMap(size => Gen.listOfN(size, characters).map(_.mkString))

  private val alphaNumeric = text(Gen.alphaNumChar)

  private val accountIdText: Gen[String]  = Gen.listOfN(12, Gen.numChar).map(_.mkString)
  private val identifierText: Gen[String] = text(
    Gen.oneOf("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_/.%@:+-".toSeq)
  )
  private val startUrlText: Gen[String]   = for {
    scheme <- Gen.oneOf("https", "HTTPS")
    host   <- Gen.oneOf("example.invalid", "Example.invalid")
    path   <- alphaNumeric
  } yield s"$scheme://$host/start/$path%2f?value=synthetic-$path#landing"
  private val secretCharacters            = Gen.frequency(4 -> Gen.alphaNumChar, 1 -> Gen.oneOf('"', '\\', '\n', '\t', '\u2603'))

  private def generatedSecret(kind: String): Gen[Secret] =
    text(secretCharacters).map(value => secret(s"synthetic-$kind-$value"))

  given Arbitrary[AccountId]   = Arbitrary(accountIdText.map(value => valid(AccountId.either(value))))
  given Arbitrary[ProfileName] = Arbitrary(identifierText.map(value => valid(ProfileName.either(value))))
  given Arbitrary[SessionName] = Arbitrary(identifierText.map(value => valid(SessionName.either(value))))
  given Arbitrary[RoleName]    = Arbitrary(identifierText.map(value => valid(RoleName.either(value))))
  given Arbitrary[Region]      = Arbitrary(alphaNumeric.map(value => valid(Region.either(s"synthetic-$value-1"))))
  given Arbitrary[SsoStartUrl] = Arbitrary(startUrlText.map(value => valid(SsoStartUrl.from(value))))
  given Arbitrary[Secret]      = Arbitrary(generatedSecret("access-token"))
  given Arbitrary[Instant]     = Arbitrary {
    val earliest = Instant.parse("1900-01-01T00:00:00Z")
    val latest   = Instant.parse("2100-01-01T00:00:00Z")
    for {
      seconds <- Gen.chooseNum(earliest.getEpochSecond, latest.getEpochSecond)
      nanos   <- Gen.chooseNum(0L, 999999999L)
    } yield Instant.ofEpochSecond(seconds, nanos)
  }

  given Arbitrary[SsoSession] = Arbitrary {
    for {
      name     <- arbitrary[SessionName]
      startUrl <- arbitrary[SsoStartUrl]
      region   <- arbitrary[Region]
    } yield SsoSession(name, startUrl, region)
  }

  given Arbitrary[SsoProfile] = Arbitrary {
    for {
      name    <- arbitrary[ProfileName]
      session <- arbitrary[SsoSession]
      account <- arbitrary[AccountId]
      role    <- arbitrary[RoleName]
      region  <- Gen.option(arbitrary[Region])
    } yield SsoProfile(name, session, account, role, region)
  }

  given Arbitrary[RefreshMaterial] = Arbitrary {
    for {
      clientId     <- generatedSecret("client-id")
      clientSecret <- generatedSecret("client-secret")
      token        <- generatedSecret("refresh-token")
      expiresAt    <- arbitrary[Instant]
    } yield RefreshMaterial(
      clientId = clientId,
      clientSecret = clientSecret,
      refreshToken = token,
      registrationExpiresAt = expiresAt
    )
  }

}
