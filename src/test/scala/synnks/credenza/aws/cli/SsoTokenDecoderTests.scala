package synnks.credenza.aws.cli

import io.circe.Encoder
import io.circe.syntax.*
import munit.FunSuite
import synnks.credenza.TestFixtures.{ resourceText, secret, session, valid }
import synnks.credenza.aws.Region
import synnks.credenza.aws.cli.SsoTokenFixture.example
import synnks.credenza.aws.sso.{ LoginError, SsoLogin, SsoStartUrl }

import java.time.Instant

class SsoTokenDecoderTests extends FunSuite {
  private val fixture        = resourceText("sso-token.json")
  private val withoutRefresh = example.copy(
    clientId = None,
    clientSecret = None,
    refreshToken = None,
    registrationExpiresAt = None
  )

  private val refreshChanges = List[(SsoTokenFixture, Option[String]) => SsoTokenFixture](
    (r, v) => r.copy(clientId = v),
    (r, v) => r.copy(clientSecret = v),
    (r, v) => r.copy(refreshToken = v),
    (r, v) => r.copy(registrationExpiresAt = v)
  )
  private val refreshSubsets = (1 to refreshChanges.size).toList.flatMap(refreshChanges.combinations(_).toList)

  test("decode refreshable CLI tokens and timestamps with UTC and numeric offsets") {
    val token   = SsoTokenDecoder.decode(fixture, session).toOption.getOrElse(fail("Expected cached token"))
    assertEquals(token.accessToken.value, "synthetic-access-token")
    assertEquals(token.expiresAt, Instant.parse("2030-05-01T12:00:00Z"))
    val refresh = token.refresh.getOrElse(fail("Expected refresh material"))
    assertEquals(refresh.clientId.value, "synthetic-client-id")
    assertEquals(refresh.clientSecret.value, "synthetic-client-secret")
    assertEquals(refresh.refreshToken.value, "synthetic-refresh-token")
    assertEquals(refresh.registrationExpiresAt, Instant.parse("2030-06-01T12:00:00Z"))
  }

  test("decode a usable token without refresh material, including fractional timestamp and offset") {
    val text  = withoutRefresh.copy(expiresAt = Some("2030-05-01T14:00:00.123+02:00")).json.noSpaces
    val token = SsoTokenDecoder.decode(text, session).toOption.getOrElse(fail("Expected cached token"))
    assertEquals(token.expiresAt, Instant.parse("2030-05-01T12:00:00.123Z"))
    assertEquals(token.refresh, None)
  }

  test("any omitted or null refresh field leaves only the access token usable") {
    val expected = SsoLogin(
      session.startUrl,
      session.region,
      secret("synthetic-access-token"),
      Instant.parse("2030-05-01T12:00:00Z"),
      None
    )
    refreshSubsets.foreach { missing =>
      val record = missing.foldLeft(example)((record, change) => change(record, None))
      assertEquals(SsoTokenDecoder.decode(record.json.noSpaces, session), Right(expected))
      assertEquals(SsoTokenDecoder.decode(record.asJson.noSpaces, session), Right(expected))
    }
  }

  test("expiry is checked at use, and an expired record remains readable for later refresh") {
    val text  = example.copy(expiresAt = Some(Instant.EPOCH.toString)).json.noSpaces
    val token = SsoTokenDecoder.decode(text, session).toOption.getOrElse(fail("Expected cached token"))
    assertEquals(token.expiresAt, Instant.EPOCH)
    assert(token.isValidAt(token.expiresAt.minusNanos(1)))
    assert(!token.isValidAt(token.expiresAt))
  }

  test("reject metadata from another session even when the start URL matches") {
    val other    = session.copy(region = Region("us-east-1"))
    assertEquals(SsoTokenDecoder.decode(fixture, other), Left(LoginError.SessionMismatch))
    val wrongUrl = example.copy(startUrl = Some("https://Example.awsapps.com/start")).json.noSpaces
    assertEquals(SsoTokenDecoder.decode(wrongUrl, session), Left(LoginError.SessionMismatch))
  }

  test("match a nonblank start URL by its exact text") {
    val url      = "synthetic start"
    val selected = session.copy(startUrl = valid(SsoStartUrl.from(url)))
    val record   = example.copy(startUrl = Some(url)).json.noSpaces
    assertEquals(SsoTokenDecoder.decode(record, selected).map(_.startUrl), Right(selected.startUrl))
    assertEquals(SsoTokenDecoder.decode(record, session), Left(LoginError.SessionMismatch))
  }

  test("confirmed session mismatches take precedence over unrelated invalid fields") {
    final case class InvalidRegion(startUrl: String, region: Int) derives Encoder.AsObject
    final case class InvalidUrl(startUrl: Boolean, region: String) derives Encoder.AsObject
    val mismatchedRegion = example.copy(region = Some("us-east-1"), startUrl = None, accessToken = None).json.noSpaces
    val mismatchedUrl    = example
      .copy(startUrl = Some("https://Example.awsapps.com/start"), region = None, expiresAt = None)
      .asJson
      .noSpaces
    List(
      mismatchedRegion,
      mismatchedUrl,
      InvalidRegion("https://other.awsapps.com/start", 1).asJson.noSpaces,
      InvalidUrl(false, "us-east-1").asJson.noSpaces
    ).foreach { text =>
      assertEquals(SsoTokenDecoder.decode(text, session), Left(LoginError.SessionMismatch))
    }
  }

  test("reject missing or null required fields") {
    List(
      example.copy(startUrl = None),
      example.copy(region = None),
      example.copy(accessToken = None),
      example.copy(expiresAt = None)
    ).foreach { record =>
      assertEquals(SsoTokenDecoder.decode(record.json.noSpaces, session), Left(LoginError.InvalidRecord))
      assertEquals(SsoTokenDecoder.decode(record.asJson.noSpaces, session), Left(LoginError.InvalidRecord))
    }
  }

  test("reject malformed documents and invalid domain values without exposing the record") {
    List(
      "{",
      "[]",
      "{}",
      example.copy(startUrl = Some(" \t")).json.noSpaces,
      example.copy(region = Some("bad region")).json.noSpaces,
      example.copy(accessToken = Some("")).json.noSpaces,
      example.copy(expiresAt = Some("synthetic-private-value")).json.noSpaces,
      example.copy(registrationExpiresAt = Some("bad-date"), clientSecret = None).asJson.noSpaces
    ).foreach { text =>
      val result = SsoTokenDecoder.decode(text, session)
      assertEquals(result, Left(LoginError.InvalidRecord))
      assert(!result.left.exists(_.message.contains("synthetic")))
    }
  }

  test("reject a refresh field of the wrong JSON type even when the remaining refresh fields are absent") {
    final case class InvalidRefresh(
      startUrl: String,
      region: String,
      accessToken: String,
      expiresAt: String,
      clientId: Int
    ) derives Encoder.AsObject
    val record =
      InvalidRefresh(session.startUrl.value, session.region.value, "synthetic-token", Instant.EPOCH.toString, 1)
    assertEquals(SsoTokenDecoder.decode(record.asJson.noSpaces, session), Left(LoginError.InvalidRecord))
  }

  test("reject empty refresh fields in both complete and partial records") {
    for {
      base    <- List(example, withoutRefresh)
      changes <- refreshSubsets
      empty    = changes.foldLeft(base)((record, change) => change(record, Some("")))
    }
      assertEquals(SsoTokenDecoder.decode(empty.json.noSpaces, session), Left(LoginError.InvalidRecord))
  }
}
