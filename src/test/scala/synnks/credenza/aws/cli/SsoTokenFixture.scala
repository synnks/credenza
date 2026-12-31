package synnks.credenza.aws.cli

import io.circe.{ Codec, Json }
import io.circe.parser.decode
import io.circe.syntax.*
import munit.Assertions
import synnks.credenza.TestFixtures.resourceText
import synnks.credenza.aws.sso.SsoLogin

final private[credenza] case class SsoTokenFixture(
  startUrl: Option[String],
  region: Option[String],
  accessToken: Option[String],
  expiresAt: Option[String],
  clientId: Option[String] = None,
  clientSecret: Option[String] = None,
  refreshToken: Option[String] = None,
  registrationExpiresAt: Option[String] = None
) derives Codec.AsObject {
  def json: Json = this.asJson.dropNullValues
}

private[credenza] object SsoTokenFixture extends Assertions {
  lazy val example: SsoTokenFixture =
    decode[SsoTokenFixture](resourceText("sso-token.json")).fold(_ => fail("Invalid token fixture"), identity)

  def from(login: SsoLogin): SsoTokenFixture =
    SsoTokenFixture(
      startUrl = Some(login.startUrl.value),
      region = Some(login.region.value),
      accessToken = Some(login.accessToken.value),
      expiresAt = Some(login.expiresAt.toString),
      clientId = login.refresh.map(_.clientId.value),
      clientSecret = login.refresh.map(_.clientSecret.value),
      refreshToken = login.refresh.map(_.refreshToken.value),
      registrationExpiresAt = login.refresh.map(_.registrationExpiresAt.toString)
    )
}
