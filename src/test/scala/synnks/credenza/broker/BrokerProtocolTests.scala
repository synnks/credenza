package synnks.credenza.broker

import munit.FunSuite
import synnks.credenza.TestFixtures.{ roleCredentials, valid }
import synnks.credenza.broker.BrokerProtocol.{ Rejection, Reply, Request }
import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }

import java.time.Instant

class BrokerProtocolTests extends FunSuite {
  test("round-trip typed requests and replies through the protocol codecs") {
    val request = Request(valid(ProfileName.from("staging")))
    val granted = Reply.Granted(roleCredentials(Instant.parse("2030-01-01T00:00:00Z")))
    val refused =
      Reply.Refused(Rejection.LoginRequired(valid(SessionName.from("Work")), "The cached SSO login has expired."))
    assertEquals(BrokerProtocol.decodeRequest(BrokerProtocol.encodeRequest(request)), Some(request))
    assertEquals(BrokerProtocol.decodeRequest("""{"profile":"staging","extra":true}"""), None)
    List(granted, refused).foreach { reply =>
      assertEquals(BrokerProtocol.decodeReply(BrokerProtocol.encodeReply(reply)), Some(reply))
    }
  }

  test("reject unsupported process credential versions") {
    val reply       = Reply.Granted(roleCredentials(Instant.parse("2030-01-01T00:00:00Z")))
    val unsupported = BrokerProtocol.encodeReply(reply).replace("\"Version\":1", "\"Version\":2")
    assertEquals(BrokerProtocol.decodeReply(unsupported), None)
  }
}
