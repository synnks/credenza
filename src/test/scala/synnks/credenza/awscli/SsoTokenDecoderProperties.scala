package synnks.credenza.awscli

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import synnks.credenza.TestFixtures.session
import synnks.credenza.TestGenerators.given
import synnks.credenza.model.*
import synnks.credenza.model.SsoLogin.RefreshMaterial

import java.time.Instant

class SsoTokenDecoderProperties extends ScalaCheckSuite {
  property("generated login records preserve every value with and without refresh material") {
    forAll {
      (startUrl: SsoStartUrl, region: Region, accessToken: Secret, expiresAt: Instant, refresh: RefreshMaterial) =>
        val selected = session.copy(startUrl = startUrl, region = region)
        val complete = SsoLogin(startUrl, region, accessToken, expiresAt, Some(refresh))
        List(complete, complete.copy(refresh = None)).foreach { login =>
          assertEquals(SsoTokenDecoder.decode(SsoTokenFixture.from(login).json.noSpaces, selected), Right(login))
        }
    }
  }
}
