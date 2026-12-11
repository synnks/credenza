package synnks.credenza.awscli

import io.circe.{ Json, JsonObject }
import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import synnks.credenza.TestFixtures.session
import synnks.credenza.TestGenerators.given
import synnks.credenza.model.*
import synnks.credenza.model.SsoLogin.RefreshMaterial

import java.time.Instant

class SsoTokenDecoderProperties extends ScalaCheckSuite {
  private def record(login: SsoLogin): JsonObject =
    JsonObject.fromIterable(
      List(
        "startUrl"    -> Json.fromString(login.startUrl.value),
        "region"      -> Json.fromString(login.region.value),
        "accessToken" -> Json.fromString(login.accessToken.value),
        "expiresAt"   -> Json.fromString(login.expiresAt.toString)
      ) ++ login.refresh.toList.flatMap { material =>
        List(
          "clientId"              -> Json.fromString(material.clientId.value),
          "clientSecret"          -> Json.fromString(material.clientSecret.value),
          "refreshToken"          -> Json.fromString(material.refreshToken.value),
          "registrationExpiresAt" -> Json.fromString(material.registrationExpiresAt.toString)
        )
      }
    )

  property("generated login records preserve every value with and without refresh material") {
    forAll {
      (startUrl: SsoStartUrl, region: Region, accessToken: Secret, expiresAt: Instant, refresh: RefreshMaterial) =>
        val selected = session.copy(startUrl = startUrl, region = region)
        val complete = SsoLogin(startUrl, region, accessToken, expiresAt, Some(refresh))
        List(complete, complete.copy(refresh = None)).foreach { login =>
          assertEquals(SsoTokenDecoder.decode(Json.fromJsonObject(record(login)).noSpaces, selected), Right(login))
        }
    }
  }
}
