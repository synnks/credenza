package synnks.credenza.awscli

import io.circe.{ Json, JsonObject }
import io.circe.parser.parse
import munit.FunSuite
import synnks.credenza.TestFixtures.{ resourceText, secret, session, valid }
import synnks.credenza.model.*
import synnks.credenza.model.LoginError.RecordError

import java.time.Instant

class SsoTokenDecoderTests extends FunSuite {
  private val fixture       = resourceText("sso-token.json")
  private val fixtureFields =
    parse(fixture).fold(_ => fail("Invalid test fixture"), _.asObject.getOrElse(fail("Expected JSON object")))

  private def withFields(update: JsonObject => JsonObject): String = Json.fromJsonObject(update(fixtureFields)).noSpaces

  private def errors(result: Either[LoginError, SsoLogin]): List[RecordError] = result match {
    case Left(LoginError.InvalidRecord(values)) => values.toNonEmptyList.toList
    case _                                      => fail("Expected invalid record")
  }

  private val refreshKeys    = List("clientId", "clientSecret", "refreshToken", "registrationExpiresAt")
  private val refreshSubsets = (1 to refreshKeys.size).toList.flatMap(size => refreshKeys.combinations(size).toList)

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
    val text  = """{"startUrl":"https://example.awsapps.com/start","region":"eu-central-1",
                 |"accessToken":"synthetic-access-token","expiresAt":"2030-05-01T14:00:00.123+02:00"} """.stripMargin
    val token = SsoTokenDecoder.decode(text, session).toOption.getOrElse(fail("Expected cached token"))
    assertEquals(token.expiresAt, Instant.parse("2030-05-01T12:00:00.123Z"))
    assertEquals(token.refresh, None)
  }

  test("any missing refresh field leaves the access token usable") {
    val expected = SsoLogin(
      session.startUrl,
      session.region,
      secret("synthetic-access-token"),
      Instant.parse("2030-05-01T12:00:00Z"),
      None
    )
    refreshSubsets.foreach { missing =>
      val text = withFields(fields => missing.foldLeft(fields)((record, key) => record.remove(key)))
      assertEquals(SsoTokenDecoder.decode(text, session), Right(expected))
    }
  }

  test("expiry is checked at use, and an expired record remains readable for later refresh") {
    val text  = withFields(_.add("expiresAt", Json.fromString(Instant.EPOCH.toString)))
    val token = SsoTokenDecoder.decode(text, session).toOption.getOrElse(fail("Expected cached token"))
    assertEquals(token.expiresAt, Instant.EPOCH)
    assert(token.isValidAt(token.expiresAt.minusNanos(1)))
    assert(!token.isValidAt(token.expiresAt))
  }

  test("reject metadata from another session even when the start URL matches") {
    val other    = session.copy(region = valid(Region.from("us-east-1")))
    assertEquals(SsoTokenDecoder.decode(fixture, other), Left(LoginError.SessionMismatch))
    val wrongUrl = withFields(_.add("startUrl", Json.fromString("https://Example.awsapps.com/start")))
    assertEquals(SsoTokenDecoder.decode(wrongUrl, session), Left(LoginError.SessionMismatch))
  }

  test("confirmed session mismatches take precedence over unrelated invalid fields") {
    val mismatchedRegion =
      withFields(_.add("region", Json.fromString("us-east-1")).remove("startUrl").remove("accessToken"))
    val mismatchedUrl    =
      withFields(
        _.add("startUrl", Json.fromString("https://Example.awsapps.com/start"))
          .add("region", Json.Null)
          .add("expiresAt", Json.Null)
      )
    List(mismatchedRegion, mismatchedUrl).foreach { text =>
      assertEquals(SsoTokenDecoder.decode(text, session), Left(LoginError.SessionMismatch))
    }
  }

  test("report malformed JSON, missing fields, malformed expiry, and missing token") {
    assertEquals(errors(SsoTokenDecoder.decode("{", session)), List(RecordError.MalformedJson))
    assertEquals(errors(SsoTokenDecoder.decode("[]", session)), List(RecordError.MalformedJson))
    assertEquals(
      errors(SsoTokenDecoder.decode("{}", session)),
      List(
        RecordError.MissingField("startUrl"),
        RecordError.MissingField("region"),
        RecordError.MissingField("accessToken"),
        RecordError.MissingField("expiresAt")
      )
    )
    val text = withFields(_.remove("accessToken").add("expiresAt", Json.fromString("not-a-date")))
    assertEquals(
      errors(SsoTokenDecoder.decode(text, session)),
      List(RecordError.MissingField("accessToken"), RecordError.InvalidField("expiresAt"))
    )
    assertEquals(
      errors(SsoTokenDecoder.decode(withFields(_.add("accessToken", Json.fromString(""))), session)),
      List(RecordError.InvalidField("accessToken"))
    )
  }

  test("validate present but malformed optional refresh material") {
    val text = withFields(_.add("registrationExpiresAt", Json.fromString("bad-date")).add("clientSecret", Json.Null))
    assertEquals(
      errors(SsoTokenDecoder.decode(text, session)),
      List(RecordError.InvalidField("clientSecret"), RecordError.InvalidField("registrationExpiresAt"))
    )
  }

  test("report every combination of malformed present refresh fields in schema order") {
    val withoutRefresh = refreshKeys.foldLeft(fixtureFields)((fields, key) => fields.remove(key))
    for {
      base        <- List(fixtureFields, withoutRefresh)
      invalid     <- List(Json.Null, Json.fromString(""))
      invalidKeys <- refreshSubsets
    } {
      val corrupted = invalidKeys.foldLeft(base)((fields, key) => fields.add(key, invalid))
      val expected  = invalidKeys.map(RecordError.InvalidField.apply)
      assertEquals(errors(SsoTokenDecoder.decode(Json.fromJsonObject(corrupted).noSpaces, session)), expected)
    }
  }

}
