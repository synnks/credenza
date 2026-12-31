package synnks.credenza.aws.config

import cats.data.EitherNec
import munit.FunSuite
import synnks.credenza.TestFixtures.{ resourceText, roleSource, session, valid }
import synnks.credenza.aws.{ AccountId, Region, RoleName }
import synnks.credenza.aws.config.ConfigNames.{ ProfileName, SessionName }
import synnks.credenza.aws.config.model.*
import synnks.credenza.aws.config.model.AwsConfigError.Section as ConfigSection
import synnks.credenza.aws.sso.{ SsoSession, SsoStartUrl }

class AwsConfigTests extends FunSuite {
  import AwsConfigError.*

  private val fixture = resourceText("aws-config")

  private val name           = ProfileName("staging")
  private val profileSection = ConfigSection.Profile(name)
  private val sessionSection = ConfigSection.Session(session.name)

  private val staging = SsoProfile(
    name,
    session,
    roleSource.accountId,
    roleSource.roleName,
    Some(Region("eu-west-1"))
  )

  private val profileSettings = """sso_session = Work
                                 |sso_account_id = 000011112222
                                 |sso_role_name = DeveloperAccess
                                 |region = eu-west-1""".stripMargin

  private val credenzaSettings = """credenza_sso_session = Work
                                  |credenza_sso_account_id = 000011112222
                                  |credenza_sso_role_name = DeveloperAccess
                                  |region = eu-west-1
                                  |credential_process = /example/credenza credential-process --profile staging""".stripMargin

  private val sessionSettings = """sso_start_url = https://example.awsapps.com/start
                                 |sso_region = eu-central-1""".stripMargin

  private def config(profile: String = profileSettings, session: String = sessionSettings): String =
    s"[profile staging]\n$profile\n[sso-session Work]\n$session\n"

  private def resolve(text: String, profile: ProfileName = name): EitherNec[AwsConfigError, SsoProfile] =
    AwsConfig.resolveSsoProfile(text, profile)

  private def errors(result: EitherNec[AwsConfigError, SsoProfile]): List[AwsConfigError] = result match {
    case Left(values) => values.toNonEmptyList.toList
    case Right(_)     => fail("Expected configuration errors")
  }

  test("resolve a typed SSO profile while ignoring unrelated profiles, settings, and nested entries") {
    assertEquals(resolve(fixture), Right(staging))
  }

  test("resolve the SSO role from unified named and default profiles") {
    val named   = config(credenzaSettings)
    val default = named.replace("[profile staging]", "[default]").replace("--profile staging", "--profile default")
    assertEquals(resolve(named), Right(staging))
    assertEquals(resolve(default, ProfileName("default")), Right(staging.copy(name = ProfileName("default"))))
  }

  test("validate a partially configured Credenza profile using the Credenza field names") {
    val settings = credenzaSettings
      .replace("000011112222", "invalid-account")
      .replace("credenza_sso_role_name = DeveloperAccess", "")
    assertEquals(
      errors(resolve(config(settings))),
      List(
        InvalidSetting(profileSection, ConfigField.CredenzaAccountId, AccountId.rtc.message),
        MissingSetting(profileSection, ConfigField.CredenzaRoleName)
      )
    )
  }

  test("reject standard SSO role settings and competing providers on a unified Credenza profile") {
    val settings = s"$credenzaSettings\n$profileSettings\nsource_profile = another-provider"
    assertEquals(
      errors(resolve(config(settings))),
      List(
        UnsupportedProfile(name, ConfigField.SourceProfile),
        UnsupportedProfile(name, ConfigField.SsoSession),
        UnsupportedProfile(name, ConfigField.SsoAccountId),
        UnsupportedProfile(name, ConfigField.SsoRoleName)
      )
    )
  }

  test("resolve the default profile") {
    assertEquals(
      resolve(fixture, ProfileName("default")),
      Right(
        staging.copy(
          name = ProfileName("default"),
          accountId = AccountId("111122223333"),
          roleName = RoleName("ReadOnlyAccess"),
          region = Some(Region("us-west-2"))
        )
      )
    )
  }

  test("select the exact session name when sessions share a start URL") {
    assertEquals(
      resolve(fixture, ProfileName("production")),
      Right(
        SsoProfile(
          ProfileName("production"),
          SsoSession(SessionName("work"), staging.session.startUrl, Region("us-east-1")),
          AccountId("444455556666"),
          RoleName("ReadOnlyAccess"),
          None
        )
      )
    )
  }

  test("profile region is optional and does not inherit from default or the SSO region") {
    val text = "[default]\nregion = us-west-2\n" + config(profileSettings.replace("region = eu-west-1", ""))
    assertEquals(resolve(text), Right(staging.copy(region = None)))
  }

  test("named profiles do not inherit missing credential settings from default") {
    val text = "[default]\nsso_account_id = 111122223333\n" + config(
      profileSettings.replace("sso_account_id = 000011112222", "")
    )
    assertEquals(errors(resolve(text)), List(MissingSetting(profileSection, ConfigField.SsoAccountId)))
  }

  test("accept AWS whitespace, comments, CRLF and last values in repeated sections") {
    val url  = "https://example.awsapps.com/start?view=roles#landing"
    val text = s"""# comment
                 |[ profile   staging ] ; comment
                 |sso_session = Work # shared session
                 |
                 |sso_account_id=999999999999
                 |[profile staging]
                 |sso_account_id=000011112222
                 |sso_role_name = ReadOnlyAccess
                 |sso_role_name = DeveloperAccess
                 |region = eu-west-1 ; service region
                 |[ sso-session Work ]
                 |sso_start_url = $url
                 |sso_region = eu-central-1
                 |; comment
                 |""".stripMargin.replace("\n", "\r\n")
    assertEquals(
      resolve(text),
      Right(staging.copy(session = staging.session.copy(startUrl = valid(SsoStartUrl.from(url)))))
    )
  }

  test("accept a nonblank start URL without parsing or normalizing it") {
    val url  = "synthetic start"
    val text = config(session = sessionSettings.replace(session.startUrl.value, url))
    assertEquals(resolve(text).map(_.session.startUrl.value), Right(url))
  }

  test("use case-sensitive setting names as the AWS reader does") {
    val text = config(profileSettings.replace("sso_session", "SSO_SESSION"))
    assertEquals(errors(resolve(text)), List(MissingSetting(profileSection, ConfigField.SsoSession)))
  }

  test("profile default takes precedence over default regardless of section order") {
    val preferred = config().replace("[profile staging]", "[profile default]")
    val other     = "[default]\ncredential_process = another-provider\n"
    for (text <- List(other + preferred, preferred + other))
      assertEquals(resolve(text, ProfileName("default")), Right(staging.copy(name = ProfileName("default"))))
  }

  test("report a missing profile without falling back to default or changing case") {
    for (profile <- List(ProfileName("missing"), ProfileName("Staging")))
      assertEquals(errors(resolve(fixture, profile)), List(ProfileNotFound(profile)))
    assertEquals(errors(resolve("", ProfileName("default"))), List(ProfileNotFound(ProfileName("default"))))
  }

  test("ignore named profiles without the profile prefix") {
    assertEquals(
      errors(resolve(config().replace("[profile staging]", "[staging]"))),
      List(ProfileNotFound(name))
    )
  }

  test("report a missing session, ignore unrelated session errors and continue independent profile validation") {
    val text = config(
      profileSettings.replace("sso_session = Work", "sso_session = missing").replace("000011112222", "123"),
      session = "sso_start_url =\nsso_region ="
    )
    assertEquals(
      errors(resolve(text)),
      List(
        SessionNotFound(name, SessionName("missing")),
        InvalidSetting(profileSection, ConfigField.SsoAccountId, AccountId.rtc.message)
      )
    )
  }

  test("accumulate every combination of independent profile and session errors in schema order") {
    val defects = List(
      (
        "sso_start_url = https://example.awsapps.com/start",
        "sso_start_url = \u2003",
        InvalidSetting(sessionSection, ConfigField.SsoStartUrl, "a nonblank SSO start URL")
      ),
      ("sso_region = eu-central-1", "sso_region =", MissingSetting(sessionSection, ConfigField.SsoRegion)),
      (
        "sso_account_id = 000011112222",
        "sso_account_id = 123",
        InvalidSetting(profileSection, ConfigField.SsoAccountId, AccountId.rtc.message)
      ),
      ("sso_role_name = DeveloperAccess", "sso_role_name =", MissingSetting(profileSection, ConfigField.SsoRoleName)),
      (
        "region = eu-west-1",
        "region = bad region",
        InvalidSetting(profileSection, ConfigField.Region, Region.rtc.message)
      )
    )
    for {
      size     <- 1 to defects.size
      selected <- defects.combinations(size)
    } {
      val text = selected.foldLeft(config()) { case (text, (original, invalid, _)) => text.replace(original, invalid) }
      assertEquals(errors(resolve(text)), selected.map(_._3))
    }
  }

  List(
    "sso_session"    -> ConfigField.SsoSession,
    "sso_account_id" -> ConfigField.SsoAccountId,
    "sso_role_name"  -> ConfigField.SsoRoleName
  ).foreach { (key, field) =>
    test(s"require profile $key") {
      val without = profileSettings.linesIterator.filterNot(_.startsWith(s"$key =")).mkString("\n")
      List(without, s"$without\n$key =").foreach { settings =>
        assertEquals(errors(resolve(config(settings))), List(MissingSetting(profileSection, field)))
      }
    }
  }

  List("sso_start_url" -> ConfigField.SsoStartUrl, "sso_region" -> ConfigField.SsoRegion).foreach { (key, field) =>
    test(s"require session $key") {
      val without = sessionSettings.linesIterator.filterNot(_.startsWith(s"$key =")).mkString("\n")
      List(without, s"$without\n$key =").foreach { settings =>
        assertEquals(errors(resolve(config(session = settings))), List(MissingSetting(sessionSection, field)))
      }
    }
  }

  test("an explicitly empty service region is invalid") {
    assertEquals(
      errors(resolve(config(profileSettings.replace("region = eu-west-1", "region =")))),
      List(InvalidSetting(profileSection, ConfigField.Region, Region.rtc.message))
    )
  }

  test("reject inline SSO configuration before attempting named-session resolution") {
    val legacy = ProfileName("legacy")
    assertEquals(
      errors(resolve(fixture, legacy)),
      List(UnsupportedProfile(legacy, ConfigField.SsoStartUrl), UnsupportedProfile(legacy, ConfigField.SsoRegion))
    )
  }

  test("reject an external process profile explicitly") {
    assertEquals(
      errors(resolve(fixture, ProfileName("external"))),
      List(UnsupportedProfile(ProfileName("external"), ConfigField.CredentialProcess))
    )
  }

  List(
    "aws_access_key_id"       -> ConfigField.AccessKeyId,
    "aws_secret_access_key"   -> ConfigField.SecretAccessKey,
    "aws_session_token"       -> ConfigField.SessionToken,
    "aws_security_token"      -> ConfigField.SecurityToken,
    "credential_process"      -> ConfigField.CredentialProcess,
    "credential_source"       -> ConfigField.CredentialSource,
    "source_profile"          -> ConfigField.SourceProfile,
    "role_arn"                -> ConfigField.RoleArn,
    "web_identity_token_file" -> ConfigField.WebIdentityTokenFile,
    "login_session"           -> ConfigField.LoginSession
  ).foreach { (key, field) =>
    test(s"reject $key even alongside a named SSO session") {
      assertEquals(
        errors(resolve(config(s"$profileSettings\n$key = sensitive-value"))),
        List(UnsupportedProfile(name, field))
      )
    }
  }

  test("translate malformed syntax to a redacted error") {
    for (
      text <- List(
                "sso_session = Work",
                "[profile staging]\n[",
                "[profile staging",
                "[profile staging]\nbroken entry",
                "[profile staging]\n  sso_session = Work"
              )
    )
      assertEquals(errors(resolve(text)), List(InvalidSyntax))
  }

  test("reject continued SSO values instead of interpreting them as separate settings") {
    val text = config(profileSettings.replace("sso_session = Work", "sso_session = Work\n    extra-text"))
    assertEquals(
      errors(resolve(text)),
      List(InvalidSetting(profileSection, ConfigField.SsoSession, SessionName.rtc.message))
    )
  }

  test("errors do not echo invalid values or raw input") {
    val secret = "synthetic-secret-value"
    val inputs = List(
      config(profileSettings.replace("000011112222", secret)),
      config(session = sessionSettings.replace("eu-central-1", s"bad $secret")),
      s"[profile staging]\n$secret",
      config(s"$profileSettings\ncredential_process = $secret")
    )
    inputs.flatMap(text => errors(resolve(text))).foreach { error =>
      assert(!error.message.contains(secret))
    }
  }
}
