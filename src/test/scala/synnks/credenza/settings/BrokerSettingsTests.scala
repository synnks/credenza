package synnks.credenza.settings

import fs2.io.file.Path
import munit.CatsEffectSuite
import synnks.credenza.TestFixtures.brokerDirectory

import scala.concurrent.duration.*

class BrokerSettingsTests extends CatsEffectSuite {
  test("load the bundled limits and resolve the default broker directory under the user's home") {
    val home     = Path("/synthetic/home")
    val expected = BrokerSettings(
      brokerDirectory(home.resolve(".credenza/run")),
      16,
      BrokerSettings.Timeouts(15.seconds, 20.seconds, 2.seconds, 25.seconds)
    )
    assertIO(BrokerSettings.load(home), Right(expected))
  }
}
