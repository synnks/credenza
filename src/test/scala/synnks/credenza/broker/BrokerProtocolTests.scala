package synnks.credenza.broker

import io.circe.{ Encoder, Json }
import io.circe.syntax.*
import munit.FunSuite
import synnks.credenza.TestFixtures.{ processDocument, roleCredentials }
import synnks.credenza.broker.BrokerProtocol.{ Rejection, Reply }
import synnks.credenza.credentials.CredentialRecovery
import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }

import java.time.Instant

class BrokerProtocolTests extends FunSuite {
  final private case class Extra(unexpected: Boolean) derives Encoder.AsObject
  private val extra = Extra(true).asJson

  test("accept only a valid profile name with no additional request fields") {
    final case class Request(profile: String) derives Encoder.AsObject
    val profile = ProfileName("staging")
    val request = Request(profile.value).asJson
    assertEquals(BrokerProtocol.decodeRequest(BrokerProtocol.encodeRequest(profile)), Some(profile))
    assertEquals(BrokerProtocol.decodeRequest(request.noSpaces), Some(profile))
    assertEquals(BrokerProtocol.decodeRequest(Request("bad name").asJson.noSpaces), None)
    assertEquals(BrokerProtocol.decodeRequest(request.deepMerge(extra).noSpaces), None)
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
      assertEquals(BrokerProtocol.decodeReply(BrokerProtocol.encodeReply(reply)), Some(reply))
    }

    val invalid = Reply.Refused(Rejection.LoginRequired(SessionName.assume("bad name"), "Login required."))
    assertEquals(BrokerProtocol.decodeReply(BrokerProtocol.encodeReply(invalid)), None)
  }

  test("require exactly the version 1 credential fields, nonempty secrets and a valid expiration") {
    enum Response derives Encoder.AsObject {
      case Granted(credentials: Json)
    }
    def decode(credentials: Json): Option[Reply] =
      BrokerProtocol.decodeReply((Response.Granted(credentials): Response).asJson.noSpaces)

    val expiry   = Instant.parse("2030-01-01T00:00:00Z")
    val document = processDocument(expiry)
    val granted  = Reply.Granted(roleCredentials(expiry))
    assertEquals(decode(document.asJson), Some(granted))
    assertEquals(decode(document.asJson.deepMerge(extra)), None)
    assertEquals(BrokerProtocol.decodeReply(BrokerProtocol.encodeReply(granted)), Some(granted))
    List(
      document.copy(Version = 2),
      document.copy(AccessKeyId = ""),
      document.copy(SecretAccessKey = ""),
      document.copy(SessionToken = ""),
      document.copy(Expiration = "invalid")
    ).foreach(invalid => assertEquals(decode(invalid.asJson), None))
  }
}
