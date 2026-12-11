package synnks.credenza.awscli

import cats.data.NonEmptyChain
import cats.effect.IO
import cats.syntax.all.*
import munit.CatsEffectSuite
import synnks.credenza.TestFixtures.{ resourceText, roleSource, session, tempDirectory, valid }
import synnks.credenza.model.*
import synnks.credenza.model.ConfigNames.SessionName
import synnks.credenza.model.LoginError.RecordError

import java.nio.file.{ Files, Path }

class SsoTokenStoreTests extends CatsEffectSuite {
  private val fixture = resourceText("sso-token.json")

  private def withCache[A](use: Path => IO[A]): IO[A] =
    tempDirectory("credenza-sso-cache-").use(use)

  private def write(directory: Path, name: SessionName, text: String): IO[Unit] =
    IO.blocking(Files.writeString(SsoTokenStore.pathFor(directory, name), text)).void

  test("derive the exact CLI filename by SHA-1 of the session name") {
    val directory = Path.of("cache")
    val name      = valid(SessionName.from("abc"))
    assertEquals(SsoTokenStore.defaultDirectory(Path.of("home")), Path.of("home", ".aws", "sso", "cache"))
    assertEquals(
      SsoTokenStore.pathFor(directory, name).getFileName.toString,
      "a9993e364706816aba3e25717850c26c9cd0d89d.json"
    )
    assertNotEquals(
      SsoTokenStore.pathFor(directory, session.name),
      SsoTokenStore.pathFor(directory, valid(SessionName.from("work")))
    )
  }

  test("a deferred load reads only the selected session, not another token with the same start URL") {
    withCache { directory =>
      val otherSession = session.copy(name = valid(SessionName.from("work")))
      val source       =
        roleSource.copy(cacheDirectory = directory)
      val load         = SsoTokenStore.read(source)
      for {
        _       <- write(directory, otherSession.name, fixture)
        missing <- load
        _       <- IO(assertEquals(missing, Left(LoginError.NotFound)))
        _       <- write(directory, session.name, fixture)
        login   <- load.map(_.toOption.getOrElse(fail("Expected cached token")))
      } yield assertEquals(login.accessToken.value, "synthetic-access-token")
    }
  }

  test("reject mismatched or malformed selected records without falling back to another session") {
    withCache { directory =>
      val secret   = "synthetic-secret-value"
      val rejected = List(
        fixture.replace("eu-central-1", "us-east-1") -> LoginError.SessionMismatch,
        s"{\"accessToken\":\"$secret\",broken}"      -> LoginError.InvalidRecord(
          NonEmptyChain.one(RecordError.MalformedJson)
        )
      )
      write(directory, valid(SessionName.from("work")), fixture) *> rejected.traverse_ { (text, expected) =>
        write(directory, session.name, text) *> SsoTokenStore.readStored(directory, session).map { result =>
          assertEquals(result, Left(expected))
          assert(!result.swap.toOption.get.message.contains(secret))
        }
      }
    }
  }

  test("retain the exact, stable SHA-256 fingerprint and detect an externally replaced record") {
    withCache { directory =>
      val read = SsoTokenStore.readStored(directory, session).map(_.toOption.getOrElse(fail("Expected cached token")))
      for {
        _      <- write(directory, session.name, fixture)
        first  <- read
        same   <- read
        _      <- write(directory, session.name, fixture.replace("synthetic-access-token", "synthetic-new-access-token"))
        second <- read
      } yield {
        assertEquals(first.snapshot.sha256, "d9f0038fb95485201df1b514cb7bedff967c6bd42b42e713675f1fe3b6ea7bab")
        assertEquals(first.snapshot.path, SsoTokenStore.pathFor(directory, session.name))
        assertEquals(same.snapshot.sha256, first.snapshot.sha256)
        assertNotEquals(first.snapshot.sha256, second.snapshot.sha256)
        assert(!first.snapshot.toString.contains(first.snapshot.sha256))
        assert(!first.snapshot.toString.contains(directory.toString))
      }
    }
  }

  test("report unreadable cache paths and invalid UTF-8") {
    withCache { directory =>
      val path = SsoTokenStore.pathFor(directory, session.name)
      for {
        _          <- IO.blocking(Files.write(path, Array(0xc3.toByte, 0x28.toByte)))
        malformed  <- SsoTokenStore.readStored(directory, session)
        _          <- IO(assertEquals(malformed, Left(LoginError.Unreadable)))
        _          <- IO.blocking { Files.delete(path); Files.createDirectory(path) }
        unreadable <- SsoTokenStore.readStored(directory, session)
      } yield assertEquals(unreadable, Left(LoginError.Unreadable))
    }
  }

}
