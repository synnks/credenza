package synnks.credenza.broker.protocol

import io.circe.{ Encoder, Json }
import io.circe.syntax.*
import munit.ScalaCheckSuite
import org.scalacheck.Prop.forAll
import synnks.credenza.TestFixtures.{ processDocument, roleCredentials }
import synnks.credenza.TestGenerators.given
import synnks.credenza.Secret
import synnks.credenza.aws.RoleCredentials
import synnks.credenza.aws.config.ConfigNames.{ ProfileName, SessionName }
import synnks.credenza.broker.protocol.BrokerProtocol.{ processCredentials, replyJson, requestJson, Rejection, Reply }
import synnks.credenza.credentials.CredentialRecovery

import java.time.Instant

class BrokerProtocolTests extends ScalaCheckSuite {
  final private case class Extra(unexpected: Boolean) derives Encoder.AsObject
  private val extra = Extra(true).asJson

  property("request JSON preserves the exact profile name") {
    forAll { (name: ProfileName) =>
      assertEquals(requestJson.decode(requestJson.encode(name)), Some(name))
    }
  }

  property("granted replies and process documents preserve secrets and expiration") {
    forAll { (key: Secret, secret: Secret, token: Secret, expiry: Instant) =>
      val credentials = RoleCredentials(key, secret, token, expiry)
      val granted     = Reply.Granted(credentials)
      assertEquals(replyJson.decode(replyJson.encode(granted)), Some(granted))
      assertEquals(processCredentials.decode(processCredentials.encode(credentials)), Some(credentials))
    }
  }

  test("accept only a valid profile name with no additional request fields") {
    final case class Request(profile: String) derives Encoder.AsObject
    val profile = ProfileName("staging")
    val request = Request(profile.value).asJson
    assertEquals(requestJson.encode(profile), request.noSpaces)
    assertEquals(requestJson.decode(request.noSpaces), Some(profile))
    assertEquals(requestJson.decode(Request("bad name").asJson.noSpaces), None)
    assertEquals(requestJson.decode(request.deepMerge(extra).noSpaces), None)
  }

  test("round-trip every rejection and validate the session name before reporting it") {
    val errors = List(
      Rejection.InvalidRequest,
      Rejection.TimedOut,
      Rejection.ResolutionUnavailable,
      Rejection.ResponseTooLarge,
      Rejection.LoginRequired(SessionName("Work"), "The cached SSO login has expired."),
      Rejection.ResolutionFailed(CredentialRecovery.CheckConfiguration, "Invalid profile.")
    )
    errors.foreach { error =>
      val reply = Reply.Refused(error)
      assertEquals(replyJson.decode(replyJson.encode(reply)), Some(reply))
    }

    val invalid = Reply.Refused(Rejection.LoginRequired(SessionName.assume("bad name"), "Login required."))
    assertEquals(replyJson.decode(replyJson.encode(invalid)), None)
  }

  test("require exactly the version 1 credential fields, nonempty secrets and a valid expiration") {
    enum Response derives Encoder.AsObject {
      case Granted(credentials: Json)
    }
    def decode(credentials: Json): Option[Reply] =
      replyJson.decode((Response.Granted(credentials): Response).asJson.noSpaces)

    val expiry   = Instant.parse("2030-01-01T00:00:00Z")
    val document = processDocument(expiry)
    val granted  = Reply.Granted(roleCredentials(expiry))
    assertEquals(decode(document.asJson), Some(granted))
    assertEquals(decode(document.asJson.deepMerge(extra)), None)
    assertEquals(processCredentials.decode(document.asJson.noSpaces), Some(roleCredentials(expiry)))
    List(
      document.copy(Version = 2),
      document.copy(AccessKeyId = ""),
      document.copy(SecretAccessKey = ""),
      document.copy(SessionToken = ""),
      document.copy(Expiration = "invalid")
    ).foreach { invalid =>
      assertEquals(decode(invalid.asJson), None)
      assertEquals(processCredentials.decode(invalid.asJson.noSpaces), None)
    }
  }
}
