package synnks.credenza.config

import munit.ScalaCheckSuite
import org.scalacheck.Prop.*
import synnks.credenza.TestGenerators.given
import synnks.credenza.config.model.SsoProfile
import synnks.credenza.model.*
import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }

class AwsConfigProperties extends ScalaCheckSuite {
  property("generated named-session profiles resolve with their exact configured values") {
    forAll { (profile: SsoProfile) =>
      val session  = profile.session
      val settings = List(
        s"sso_session = ${session.name.value}",
        s"sso_account_id = ${profile.accountId.value}",
        s"sso_role_name = ${profile.roleName.value}"
      ) ++ profile.region.map(region => s"region = ${region.value}")
      val text     = s"""[profile ${profile.name.value}]
                        |${settings.mkString("\n")}
                        |[sso-session ${session.name.value}]
                        |sso_start_url = ${session.startUrl.value}
                        |sso_region = ${session.region.value}
                        |""".stripMargin
      assertEquals(AwsConfig.resolveSsoProfile(text, profile.name), Right(profile))
    }
  }

}
