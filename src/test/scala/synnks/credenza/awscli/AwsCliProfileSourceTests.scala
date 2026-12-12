package synnks.credenza.awscli

import cats.data.NonEmptyChain
import cats.effect.IO
import munit.CatsEffectSuite
import synnks.credenza.TestFixtures.{ resourceText, tempDirectory, valid }
import synnks.credenza.config.model.{ AwsConfigError, ProfileError }
import synnks.credenza.model.*
import synnks.credenza.model.ConfigNames.ProfileName

import java.nio.file.{ Files, Path }

class AwsCliProfileSourceTests extends CatsEffectSuite {
  private val name   = valid(ProfileName.from("staging"))
  private val config = resourceText("aws-config")

  private def withConfig[A](use: AwsCliProfileSource.Locations => IO[A]): IO[A] =
    tempDirectory("credenza-profile-")
      .use { root =>
        use(AwsCliProfileSource.Locations(root.resolve("config"), root.resolve("cache")))
      }

  private def write(path: Path, content: String): IO[Unit] = IO.blocking {
    Files.writeString(path, content)
    ()
  }

  test("resolve the same role from standard and Credenza profiles without requiring a login") {
    withConfig { location =>
      val profiles     = AwsCliProfileSource(location)
      val alias        = valid(ProfileName.from("alias"))
      val aliasSection = """
                           |[profile alias]
                           |credenza_sso_session = Work
                           |credenza_sso_account_id = 000011112222
                           |credenza_sso_role_name = DeveloperAccess
                           |region = us-east-1
                           |credential_process = /example/credenza credential-process --profile alias
                           |""".stripMargin
      for {
        _        <- write(location.configFile, config + aliasSection)
        original <- profiles.resolve(name).map(_.toOption.getOrElse(fail("Expected source")))
        same     <- profiles.resolve(alias)
        _        <- write(location.configFile, config.replace("000011112222", "111122223333"))
        changed  <- profiles.resolve(name)
      } yield {
        assertEquals(original.cacheDirectory, location.cacheDirectory.toAbsolutePath)
        assertEquals(original.session.region, valid(Region.from("eu-central-1")))
        assertEquals(same, Right(original))
        assertEquals(changed, Right(original.copy(accountId = valid(AccountId.from("111122223333")))))
      }
    }
  }

  test("distinguish missing, invalid and unreadable configuration while preserving validation errors") {
    withConfig { location =>
      val profiles = AwsCliProfileSource(location)
      for {
        missing    <- profiles.resolve(name)
        _          <- write(location.configFile, "[default]\nregion = eu-west-1\n")
        absent     <- profiles.resolve(name)
        _          <-
          write(location.configFile, config.replace("000011112222", "synthetic-secret").replace("DeveloperAccess", ""))
        invalid    <- profiles.resolve(name)
        _          <- IO.blocking(Files.write(location.configFile, Array(0xc3.toByte, 0x28.toByte)))
        unreadable <- profiles.resolve(name)
      } yield {
        assertEquals(missing, Left(ProfileError.ConfigMissing))
        assertEquals(
          absent,
          Left(
            ProfileError.InvalidConfiguration(NonEmptyChain.one(AwsConfigError.ProfileNotFound(name)))
          )
        )
        invalid match {
          case Left(ProfileError.InvalidConfiguration(errors)) =>
            assertEquals(errors.length, 2L)
            assert(!errors.toNonEmptyList.toList.exists(_.message.contains("synthetic-secret")))
          case other                                           => fail(s"Expected accumulated configuration errors, got $other")
        }
        assertEquals(unreadable, Left(ProfileError.ConfigUnreadable))
      }
    }
  }
}
