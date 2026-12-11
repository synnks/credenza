package synnks.credenza.credentials

import munit.ScalaCheckSuite
import org.scalacheck.{ Arbitrary, Gen }
import org.scalacheck.Prop.*
import synnks.credenza.TestFixtures.{ roleCredentials, secret }
import synnks.credenza.TestGenerators.given
import synnks.credenza.model.{ RoleCredentials, SsoApiError }
import synnks.credenza.model.SsoApiError.Operation

import java.time.Instant
import scala.concurrent.duration.*

class CredentialCachePolicyProperties extends ScalaCheckSuite {
  private val elapsed      = 1.hour
  private val failure      = Left(CredentialError.Api(Operation.GetRoleCredentials, SsoApiError.Throttled))
  private val policy       = CredentialCachePolicy.default
  private val lifetimes    = Gen.chooseNum(1L, 24.hours.toNanos)
  private val margins      = Gen.chooseNum(0L, 48.hours.toNanos)
  private val cooldowns    = Gen.chooseNum(1L, 1.hour.toNanos)
  private val elapsedTimes = Gen.chooseNum(0L, 24.hours.toNanos)
  private val expirations  = Arbitrary.arbitrary[Instant]

  property("renewal respects any generated margin without extending credential validity") {
    forAllNoShrink(expirations, lifetimes, margins) { (expiresAt, lifetime, margin) =>
      val value      = roleCredentials(expiresAt)
      val configured =
        CredentialCachePolicy.from(margin.nanos, 30.seconds).toOption.getOrElse(fail("Invalid test policy"))
      val observedAt = value.expiration.minusNanos(lifetime)
      val entry      = configured.update(None, Right(value), observedAt, elapsed)
      val boundary   = value.expiration.minusNanos(margin)
      assertEquals(entry.resultAt(observedAt), Right(value))
      assert(!entry.needsLoad(boundary.minusNanos(1), elapsed))
      assert(entry.needsLoad(boundary, elapsed))
      assertEquals(entry.resultAt(value.expiration.minusNanos(1)), Right(value))
      assertEquals(entry.resultAt(value.expiration), Left(CredentialError.ExpiredCredentials))
    }
  }

  property("retry cooldown uses only monotonic time and cannot prolong fallback validity") {
    forAllNoShrink(expirations, lifetimes, cooldowns, elapsedTimes) { (expiresAt, lifetime, cooldown, elapsedNanos) =>
      val value       = roleCredentials(expiresAt)
      val configured  =
        CredentialCachePolicy.from(5.minutes, cooldown.nanos).toOption.getOrElse(fail("Invalid test policy"))
      val attemptedAt = value.expiration.minusNanos(lifetime)
      val started     = elapsedNanos.nanos
      val available   = configured.update(None, Right(value), attemptedAt, started)
      val entry       = configured.update(Some(available), failure, attemptedAt, started)
      val deadline    = started + cooldown.nanos
      assert(!entry.needsLoad(attemptedAt.plusSeconds(300), deadline - 1.nano))
      assert(entry.needsLoad(attemptedAt.minusSeconds(300), deadline))
      assertEquals(entry.resultAt(attemptedAt), Right(value))
      assertEquals(entry.resultAt(value.expiration.minusNanos(1)), Right(value))
      assertEquals(entry.resultAt(value.expiration), failure)

      val expired = configured.update(Some(entry), failure, value.expiration, deadline)
      assertEquals(expired.resultAt(value.expiration.minusNanos(1)), failure)
    }
  }

  property("successful recovery replaces the fallback after any number of failed renewals") {
    forAllNoShrink(expirations, lifetimes, Gen.chooseNum(1, 12)) { (expiresAt, lifetime, attempts) =>
      val first        = roleCredentials(expiresAt)
      val loadedAt     = first.expiration.minusNanos(lifetime)
      val loaded       = policy.update(None, Right(first), loadedAt, elapsed)
      val attemptTimes = (1 to attempts).map(index => loadedAt.plusNanos(lifetime * index / (attempts + 1)))
      val retries      = attemptTimes.zipWithIndex.foldLeft(loaded) { case (previous, (at, index)) =>
        val retried = policy.update(Some(previous), failure, at, elapsed + 30.seconds * (index + 1))
        assertEquals(retried.resultAt(at), Right(first))
        assertEquals(retried.resultAt(first.expiration), failure)
        retried
      }
      val recoveredAt  = attemptTimes.last
      val replacement  = RoleCredentials(
        accessKeyId = secret("synthetic-new-key-id"),
        secretAccessKey = secret("synthetic-new-secret-key"),
        sessionToken = secret("synthetic-new-session-token"),
        expiration = recoveredAt.plusNanos(lifetime + 1)
      )
      val recovered    =
        policy.update(Some(retries), Right(replacement), recoveredAt, elapsed + 30.seconds * (attempts + 1))
      val renewAt      = replacement.expiration.minusSeconds(300)
      assertEquals(recovered.resultAt(recoveredAt), Right(replacement))
      assert(!recovered.needsLoad(renewAt.minusNanos(1), elapsed))
      assert(recovered.needsLoad(renewAt, elapsed))
      assertEquals(recovered.resultAt(replacement.expiration), Left(CredentialError.ExpiredCredentials))
    }
  }
}
