package synnks.credenza.broker

import munit.FunSuite
import synnks.credenza.TestFixtures.roleCredentials
import synnks.credenza.broker.BrokerProtocol.{ Rejection, Reply, Request }
import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }

import java.time.Instant

class BrokerProtocolTests extends FunSuite {
  test("round-trip typed requests and replies through the protocol codecs") {
    val request = Request(ProfileName("staging"))
    val granted = Reply.Granted(roleCredentials(Instant.parse("2030-01-01T00:00:00Z")))
    val refused =
      Reply.Refused(Rejection.LoginRequired(SessionName("Work"), "The cached SSO login has expired."))
    assertEquals(BrokerProtocol.decodeRequest(BrokerProtocol.encodeRequest(request)), Some(request))
    assertEquals(BrokerProtocol.decodeRequest("""{"profile":"staging","extra":true}"""), None)
    List(granted, refused).foreach { reply =>
      assertEquals(BrokerProtocol.decodeReply(BrokerProtocol.encodeReply(reply)), Some(reply))
    }
  }

  test("reject invalid profile and session names on the wire") {
    assertEquals(BrokerProtocol.decodeRequest("""{"profile":"bad profile"}"""), None)
    val reply = Reply.Refused(Rejection.LoginRequired(SessionName("Work"), "Expired"))
    assertEquals(BrokerProtocol.decodeReply(BrokerProtocol.encodeReply(reply).replace("Work", "bad session")), None)
  }

  test("reject unsupported process credential versions") {
    val reply       = Reply.Granted(roleCredentials(Instant.parse("2030-01-01T00:00:00Z")))
    val unsupported = BrokerProtocol.encodeReply(reply).replace("\"Version\":1", "\"Version\":2")
    assertEquals(BrokerProtocol.decodeReply(unsupported), None)
  }
}
