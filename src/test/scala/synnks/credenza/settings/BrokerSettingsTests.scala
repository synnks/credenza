package synnks.credenza.settings

import fs2.io.file.Path
import munit.FunSuite
import synnks.credenza.TestFixtures.brokerDirectory

import scala.concurrent.duration.*

class BrokerSettingsTests extends FunSuite {
  private val home     = Path("/synthetic/home")
  private val defaults = BrokerSettings.default(home)

  test("default broker directory and deadlines") {
    assertEquals(BrokerSettings.fromHome(Some(home.toString)), Some(defaults))
    assertEquals(defaults.directory, brokerDirectory(home.resolve(".credenza/run")))
    assertEquals(defaults.timeouts.sdk, 15.seconds)
    assertEquals(defaults.timeouts.request, 20.seconds)
    assertEquals(defaults.timeouts.write, 2.seconds)
    assertEquals(defaults.timeouts.client, 25.seconds)
  }

  test("missing, blank and invalid home paths fail before resolving a directory") {
    List(None, Some(""), Some("  "), Some("bad\u0000path")).foreach { value =>
      assertEquals(BrokerSettings.fromHome(value), None)
    }
  }
}
