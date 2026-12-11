package synnks.credenza.credentials

import cats.effect.{ Clock, Deferred, IO, Ref }
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import munit.CatsEffectSuite
import synnks.credenza.TestFixtures.{ roleCredentials, roleSource, session, valid }
import synnks.credenza.cache.CaffeineRoleCredentialCache
import synnks.credenza.config.model.ProfileError
import synnks.credenza.model.*
import synnks.credenza.model.ConfigNames.ProfileName
import synnks.credenza.model.SsoApiError.Operation

import java.time.Instant
import scala.concurrent.duration.*

class CredentialResolverTests extends CatsEffectSuite {
  private val name    = valid(ProfileName.from("staging"))
  private val alias   = valid(ProfileName.from("alias"))
  private val source  = roleSource
  private val changed = source.copy(accountId = valid(AccountId.from("111122223333")))
  private val first   = roleCredentials(Instant.EPOCH.plusSeconds(3600))
  private val next    = first.copy(expiration = Instant.EPOCH.plusSeconds(7200))

  private def withResolver[A](
    loader: CredentialLoader,
    profiles: ProfileSource = _ => IO.pure(Right(source))
  )(use: CredentialResolver => IO[A]): IO[A] =
    CaffeineRoleCredentialCache.resource(loader).use(cache => use(new CredentialResolver(profiles, cache)))

  test("changed or invalid sources do not reuse the previous selection") {
    TestControl.executeEmbed {
      for {
        selected <- Ref.of[IO, Either[ProfileError, SsoRoleSource]](Right(source))
        calls    <- Ref.of[IO, Int](0)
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
                          Left(CredentialFailure(name, None, CredentialError.Configuration(ProfileError.ConfigMissing)))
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
        selected <- Ref.of[IO, SsoRoleSource](source)
        started  <- Deferred[IO, Unit]
        release  <- Deferred[IO, Unit]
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
        calls         <- Ref.of[IO, Int](0)
        signedInAgain <- Ref.of[IO, Boolean](false)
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
                             assertEquals(expired, Left(CredentialFailure(name, Some(session.name), expiredLogin)))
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
        calls <- Ref.of[IO, Int](0)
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
                     assertEquals(original, Left(CredentialFailure(name, Some(session.name), cause)))
                     assertEquals(other, Left(CredentialFailure(alias, Some(session.name), cause)))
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
        calls   <- Ref.of[IO, Int](0)
        started <- Deferred[IO, Unit]
        release <- Deferred[IO, Unit]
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
                       assertEquals(original, Left(CredentialFailure(name, Some(session.name), cause)))
                       assertEquals(other, Left(CredentialFailure(alias, Some(session.name), cause)))
                       assertEquals(total, 2)
                     }
                   }
      } yield ()
    }
  }
}
