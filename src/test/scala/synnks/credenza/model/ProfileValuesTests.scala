package synnks.credenza.model

import munit.FunSuite
import synnks.credenza.TestFixtures.{ roleSource, secret, valid }
import ConfigNames.{ ProfileName, SessionName }

import java.nio.file.Path

class ProfileValuesTests extends FunSuite {
  test("account IDs preserve leading zeroes and require twelve ASCII digits") {
    assertEquals(AccountId.from("000011112222").map(_.value), Right("000011112222"))
    for (value <- List("", "123", "1234567890123", "abcdefghijkl", "0000 11112222", "00001111222\u0661"))
      assertEquals(AccountId.from(value), Left(ValueError.InvalidAccountId))
  }

  test("profile and session names preserve case and AWS identifier characters") {
    val value = "Work/admin@example.com:read+only_%25-test"
    assertEquals(ProfileName.from(value).map(_.value), Right(value))
    assertEquals(SessionName.from(value).map(_.value), Right(value))
    for (invalid <- List("", " Work", "Work ", "Work Team", "Work\nother", "Work\u0000", "Work!")) {
      assertEquals(ProfileName.from(invalid), Left(ValueError.InvalidIdentifier))
      assertEquals(SessionName.from(invalid), Left(ValueError.InvalidIdentifier))
    }
  }

  test("role names must be nonempty and contain no whitespace or control characters") {
    assertEquals(RoleName.from("ReadOnlyAccess").map(_.value), Right("ReadOnlyAccess"))
    for (value <- List("", " ", "Read Only", "ReadOnly\nother", "ReadOnly\u0000"))
      assertEquals(RoleName.from(value), Left(ValueError.InvalidRoleName))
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
      assertEquals(Region.from(value).map(_.value), Right(value))
    for (value <- List("", " ", "not a region", "us-east-1\nother", "us-east-1\u0000"))
      assertEquals(Region.from(value), Left(ValueError.InvalidRegion))
  }

  test("start URLs require HTTPS without user information and preserve their original spelling") {
    for (value <- List("https://aws.example.com", "HTTPS://Example.awsapps.com/a%2fb?view=roles#landing"))
      assertEquals(SsoStartUrl.from(value).map(_.value), Right(value))
    for (
      value <- List(
                 "http://example.com/start",
                 "/start",
                 "https:///start",
                 "https://user:password@example.com/start",
                 "not a URL"
               )
    )
      assertEquals(SsoStartUrl.from(value), Left(ValueError.InvalidStartUrl))
    assertNotEquals(
      SsoStartUrl.from("https://Example.awsapps.com/start"),
      SsoStartUrl.from("https://example.awsapps.com/start")
    )
  }

  test("domain values cannot be substituted for other identifiers or constructed from raw strings") {
    assert(compileErrors("val id: AccountId = Region.from(\"us-east-1\").toOption.get").nonEmpty)
    assert(compileErrors("val name: ProfileName = SessionName.from(\"Work\").toOption.get").nonEmpty)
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
      roleSource.copy(accountId = valid(AccountId.from("111122223333"))),
      roleSource.copy(roleName = valid(RoleName.from("ReadOnly"))),
      roleSource.copy(session = session.copy(name = valid(SessionName.from("work")))),
      roleSource.copy(session = session.copy(region = valid(Region.from("us-east-1")))),
      roleSource.copy(session = session.copy(startUrl = valid(SsoStartUrl.from("https://Example.awsapps.com/start"))))
    )
    changed.foreach(source => assertNotEquals(source, roleSource))
  }

  test("redact sensitive values and source paths in diagnostics") {
    val token  = secret("synthetic-secret")
    val url    = valid(SsoStartUrl.from("https://example.awsapps.com/start?value=synthetic-query"))
    val source = roleSource.copy(
      cacheDirectory = Path.of("synthetic-private-path"),
      session = roleSource.session.copy(startUrl = url)
    )
    assert(!token.toString.contains(token.value))
    assert(!url.toString.contains("synthetic-query"))
    assert(!source.toString.contains("synthetic-private-path"))
    assert(!source.toString.contains("synthetic-query"))
  }
}
