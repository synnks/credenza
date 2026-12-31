package synnks.credenza.aws

import munit.FunSuite
import synnks.credenza.Secret
import synnks.credenza.TestFixtures.{ roleSource, secret, valid }
import synnks.credenza.aws.config.ConfigNames.{ ProfileName, SessionName }
import synnks.credenza.aws.sso.SsoStartUrl

class ProfileValuesTests extends FunSuite {
  test("account IDs preserve leading zeroes and require twelve ASCII digits") {
    assertEquals(AccountId("000011112222").value, "000011112222")
    for (value <- List("", "123", "1234567890123", "abcdefghijkl", "0000 11112222", "00001111222\u0661"))
      assertEquals(AccountId.option(value), None)
  }

  test("profile and session names preserve case and AWS identifier characters") {
    val value = "Work/admin@example.com:read+only_%25-test"
    assertEquals(valid(ProfileName.either(value)).value, value)
    assertEquals(valid(SessionName.either(value)).value, value)
    for (invalid <- List("", " Work", "Work ", "Work Team", "Work\nother", "Work\u0000", "Work!")) {
      assertEquals(ProfileName.option(invalid), None)
      assertEquals(SessionName.option(invalid), None)
    }
  }

  test("role names must be nonempty and contain no whitespace or control characters") {
    assertEquals(RoleName("ReadOnlyAccess").value, "ReadOnlyAccess")
    for (value <- List("", " ", "Read Only", "ReadOnly\nother", "ReadOnly\u0000", "Read\u2003Only"))
      assertEquals(RoleName.option(value), None)
  }

  test("region values preserve future naming conventions without trying to verify AWS availability") {
    for (
      value <- List(
                 "eu-central-1",
                 "us-gov-west-1",
                 "cn-north-1",
                 "us-isob-east-1",
                 "eusc-de-east-1",
                 "us-east",
                 "future_region"
               )
    )
      assertEquals(valid(Region.either(value)).value, value)
    for (value <- List("", " ", "not a region", "us-east-1\nother", "us-east-1\u0000", "us-east-1\u0085"))
      assertEquals(Region.option(value), None)
  }

  test("start URLs preserve nonblank text exactly") {
    for (value <- List("http://example.invalid", "HTTPS://Example.awsapps.com/a%2fb?view=roles#landing", " raw text "))
      assertEquals(SsoStartUrl.from(value).map(_.value), Right(value))
    for (value <- List(null, "", " ", "\t\n", "\u2003"))
      assert(SsoStartUrl.from(value).isLeft)
    assertNotEquals(
      SsoStartUrl.from("https://Example.awsapps.com/start"),
      SsoStartUrl.from("https://example.awsapps.com/start")
    )
  }

  test("domain types reject invalid literals and remain distinct even with the same constraint") {
    assert(compileErrors("AccountId(\"123\")").nonEmpty)
    assert(compileErrors("val role: RoleName = Region(\"us-east-1\")").nonEmpty)
    assert(compileErrors("val name: ProfileName = SessionName(\"Work\")").nonEmpty)
    assert(compileErrors("val id: AccountId = \"000011112222\"").nonEmpty)
  }

  test("validated secrets have structural value equality") {
    val first     = Secret.from("synthetic-secret").get
    val same      = Secret.from("synthetic-secret").get
    val different = Secret.from("synthetic-other").get
    assertEquals(first.value, "synthetic-secret")
    assertEquals(first, same)
    assertNotEquals(first, different)
    assertEquals(first.hashCode(), same.hashCode())
    assertEquals(Secret.from(""), None)
    assertEquals(Secret.from(null), None)
    assert(compileErrors("val secret: Secret = \"raw\"").nonEmpty)
  }

  test("each configured component distinguishes the role source identity") {
    val session = roleSource.session
    val changed = List(
      roleSource.copy(cacheDirectory = roleSource.cacheDirectory.resolve("child/..")),
      roleSource.copy(accountId = AccountId("111122223333")),
      roleSource.copy(roleName = RoleName("ReadOnly")),
      roleSource.copy(session = session.copy(name = SessionName("work"))),
      roleSource.copy(session = session.copy(region = Region("us-east-1"))),
      roleSource.copy(session = session.copy(startUrl = valid(SsoStartUrl.from("https://Example.awsapps.com/start"))))
    )
    changed.foreach(source => assertNotEquals(source, roleSource))
  }

  test("secrets and SSO URL queries stay private") {
    val token = secret("synthetic-secret")
    val url   = valid(SsoStartUrl.from("https://example.awsapps.com/start?value=synthetic-query"))
    assert(!token.toString.contains(token.value))
    assert(!url.toString.contains("synthetic-query"))
  }
}
