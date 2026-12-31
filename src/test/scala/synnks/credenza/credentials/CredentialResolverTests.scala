package synnks.credenza.credentials

import cats.effect.{ Clock, IO }
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import munit.CatsEffectSuite
import synnks.credenza.TestFixtures.{ roleCredentials, roleSource, session }
import synnks.credenza.aws.AccountId
import synnks.credenza.aws.config.ConfigNames.ProfileName
import synnks.credenza.aws.config.model.ProfileError
import synnks.credenza.aws.sso.{ LoginError, SsoApiError, SsoRoleSource }
import synnks.credenza.aws.sso.SsoApiError.Operation
import synnks.credenza.credentials.cache.CaffeineRoleCredentialCache.cached

import java.time.Instant
import scala.concurrent.duration.*

class CredentialResolverTests extends CatsEffectSuite {
  private val name    = ProfileName("staging")
  private val alias   = ProfileName("alias")
  private val source  = roleSource
  private val changed = source.copy(accountId = AccountId("111122223333"))
  private val first   = roleCredentials(Instant.EPOCH.plusSeconds(3600))
  private val next    = first.copy(expiration = Instant.EPOCH.plusSeconds(7200))

  private def withResolver[A](
    loader: CredentialLoader,
    profiles: ProfileSource = _ => IO.pure(Right(source))
  )(use: CredentialResolver => IO[A]): IO[A] =
    loader.cached().map(CredentialResolver(profiles, _)).use(use)

  test("changed or invalid sources do not reuse the previous selection") {
    TestControl.executeEmbed {
      for {
        selected <- IO.ref[Either[ProfileError, SsoRoleSource]](Right(source))
        calls    <- IO.ref(0)
        _        <- withResolver(
                      _ => calls.getAndUpdate(_ + 1).map(i => Right(if (i == 0) first else next)),
                      _ => selected.get
                    ) { resolver =>
                      for {
                        initial     <- resolver.resolve(name)
                        _           <- selected.set(Right(changed))
                        replacement <- resolver.resolve(name)
                        _           <- selected.set(Left(ProfileError.ConfigMissing))
                        invalid     <- resolver.resolve(name)
                        total       <- calls.get
                      } yield {
                        assertEquals(initial, Right(first))
                        assertEquals(replacement, Right(next))
                        assertEquals(
                          invalid,
                          Left(CredentialFailure.Configuration(name, ProfileError.ConfigMissing))
                        )
                        assertEquals(total, 2)
                      }
                    }
      } yield ()
    }
  }

  test("a late result from the previous source cannot overwrite the changed source") {
    TestControl.executeEmbed {
      for {
        selected <- IO.ref(source)
        started  <- IO.deferred[Unit]
        release  <- IO.deferred[Unit]
        _        <- withResolver(
                      key =>
                        if (key == source) started.complete(()).void *> release.get.as(Right(first))
                        else IO.pure(Right(next)),
                      _ => selected.get.map(Right(_))
                    ) { resolver =>
                      for {
                        pending     <- resolver.resolve(name).start
                        _           <- started.get *> selected.set(changed)
                        replacement <- resolver.resolve(name)
                        _           <- release.complete(())
                        original    <- pending.joinWithNever
                        retained    <- resolver.resolve(name)
                      } yield {
                        assertEquals(original, Right(first))
                        assertEquals(replacement, Right(next))
                        assertEquals(retained, Right(next))
                      }
                    }
      } yield ()
    }
  }

  test("cached role credentials outlive login expiry and recover after a corrected login") {
    TestControl.executeEmbed {
      val expiredLogin = CredentialError.Login(LoginError.ExpiredToken)
      for {
        calls         <- IO.ref(0)
        signedInAgain <- IO.ref(false)
        _             <- withResolver { _ =>
                           calls.update(_ + 1) *> (Clock[IO].realTimeInstant, signedInAgain.get).mapN { (at, renewed) =>
                             if (renewed) Right(next)
                             else if (at.isBefore(Instant.EPOCH.plusSeconds(60))) Right(first)
                             else Left(expiredLogin)
                           }
                         } { resolver =>
                           for {
                             _         <- resolver.resolve(name) *> IO.sleep(120.seconds)
                             cached    <- resolver.resolve(name)
                             _         <- IO.sleep(3470.seconds)
                             fallback  <- resolver.resolve(name)
                             _         <- IO.sleep(10.seconds)
                             expired   <- resolver.resolve(name)
                             _         <- signedInAgain.set(true)
                             recovered <- resolver.resolve(name)
                             total     <- calls.get
                           } yield {
                             assertEquals(cached, Right(first))
                             assertEquals(fallback, Right(first))
                             assertEquals(expired, Left(CredentialFailure.Resolution(name, session.name, expiredLogin)))
                             assertEquals(recovered, Right(next))
                             assertEquals(total, 4)
                           }
                         }
      } yield ()
    }
  }

  test("shared failure cooldown is published before returning and context is attached per alias") {
    TestControl.executeEmbed {
      val cause = CredentialError.Api(Operation.GetRoleCredentials, SsoApiError.Throttled)
      for {
        calls <- IO.ref(0)
        _     <- withResolver(_ =>
                   calls.getAndUpdate(_ + 1).map {
                     case 0 => Right(first)
                     case 1 => Left(cause)
                     case _ => Right(next)
                   }
                 ) { resolver =>
                   for {
                     _         <- resolver.resolve(name) *> IO.sleep(3590.seconds)
                     fallback  <- resolver.resolve(name)
                     repeated  <- resolver.resolve(alias)
                     _         <- IO.sleep(10.seconds)
                     original  <- resolver.resolve(name)
                     other     <- resolver.resolve(alias)
                     before    <- calls.get
                     _         <- IO.sleep(20.seconds)
                     recovered <- resolver.resolve(name)
                     total     <- calls.get
                   } yield {
                     assertEquals(fallback, Right(first))
                     assertEquals(repeated, fallback)
                     assertEquals(original, Left(CredentialFailure.Resolution(name, session.name, cause)))
                     assertEquals(other, Left(CredentialFailure.Resolution(alias, session.name, cause)))
                     assertEquals(before, 2)
                     assertEquals(recovered, Right(next))
                     assertEquals(total, 3)
                   }
                 }
      } yield ()
    }
  }

  test("a shared renewal cannot return expired fallback credentials when the request completes late") {
    TestControl.executeEmbed {
      val cause = CredentialError.Api(Operation.GetRoleCredentials, SsoApiError.Throttled)
      for {
        calls   <- IO.ref(0)
        started <- IO.deferred[Unit]
        release <- IO.deferred[Unit]
        _       <- withResolver(_ =>
                     calls.getAndUpdate(_ + 1).flatMap {
                       case 0 => IO.pure(Right(first))
                       case _ => started.complete(()).void *> release.get.as(Left(cause))
                     }
                   ) { resolver =>
                     for {
                       _        <- resolver.resolve(name) *> IO.sleep(55.minutes)
                       renewing <- resolver.resolve(name).start
                       _        <- started.get *> IO.sleep(5.minutes)
                       waiting  <- resolver.resolve(alias).start
                       _        <- release.complete(())
                       original <- renewing.joinWithNever
                       other    <- waiting.joinWithNever
                       total    <- calls.get
                     } yield {
                       assertEquals(original, Left(CredentialFailure.Resolution(name, session.name, cause)))
                       assertEquals(other, Left(CredentialFailure.Resolution(alias, session.name, cause)))
                       assertEquals(total, 2)
                     }
                   }
      } yield ()
    }
  }
}
