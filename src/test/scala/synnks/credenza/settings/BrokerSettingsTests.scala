package synnks.credenza.settings

import cats.effect.IO
import cats.syntax.all.*
import munit.CatsEffectSuite
import synnks.credenza.TestFixtures.tempDirectory

import java.nio.file.{ Files, Path }
import scala.concurrent.duration.*

class BrokerSettingsTests extends CatsEffectSuite {
  private def write(home: Path, json: String): IO[Unit] = IO.blocking {
    val directory = Files.createDirectories(home.resolve(".credenza"))
    Files.writeString(directory.resolve("config.json"), json)
  }.void

  test("load the bundled broker configuration and allow a user socket override") {
    tempDirectory("credenza-settings-").use { home =>
      for {
        bundled <- BrokerSettings.load(home).map(_.fold(error => fail(error.message), identity))
        _       <- write(home, "{}")
        empty   <- BrokerSettings.load(home)
        _       <- write(home, """{"socket":"custom/broker.sock"}""")
        user    <- BrokerSettings.load(home).map(_.fold(error => fail(error.message), identity))
      } yield {
        assertEquals(bundled.socket, home.resolve(".credenza/broker.sock"))
        assertEquals(bundled.maxConcurrentHandlers, 16)
        assertEquals(bundled.timeouts, BrokerSettings.Timeouts(15.seconds, 20.seconds, 2.seconds, 25.seconds))
        assertEquals(empty, Right(bundled))
        assertEquals(user, bundled.copy(socket = home.resolve("custom/broker.sock")))
      }
    }
  }

  test("reject malformed user settings, internal settings, and invalid socket paths") {
    tempDirectory("credenza-settings-").use { home =>
      List(
        "{"                                   -> BrokerSettings.Failure.InvalidJson,
        ""                                    -> BrokerSettings.Failure.InvalidJson,
        "[]"                                  -> BrokerSettings.Failure.InvalidJson,
        """{"timeouts":{"clientMs":27000}}""" -> BrokerSettings.Failure.InvalidFields,
        """{"socket":null}"""                 -> BrokerSettings.Failure.InvalidFields,
        """{"socket":123}"""                  -> BrokerSettings.Failure.InvalidFields,
        """{"socket":" "}"""                  -> BrokerSettings.Failure.InvalidSocket
      ).traverse_ { (json, expected) =>
        write(home, json) *> BrokerSettings.load(home).map(result => assertEquals(result, Left(expected)))
      }
    }
  }

  test("report an unreadable user settings source instead of using defaults") {
    tempDirectory("credenza-settings-").use { home =>
      IO.blocking(Files.createDirectories(home.resolve(".credenza/config.json"))) *>
        BrokerSettings.load(home).map(result => assertEquals(result, Left(BrokerSettings.Failure.Unreadable)))
    }
  }
}
