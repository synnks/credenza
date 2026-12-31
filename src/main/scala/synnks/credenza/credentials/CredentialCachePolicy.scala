package synnks.credenza.credentials

import cats.syntax.all.*
import synnks.credenza.aws.RoleCredentials
import synnks.credenza.credentials.CredentialRecovery.*

import java.time.Instant
import scala.concurrent.duration.*

/** Renewal and retry policy for cached credentials.
  *
  * The first lookup within `renewBefore` of expiry triggers a new load.
  * After a transient failure the cache waits `retryDelay` before trying again
  * and serves the previous credentials only while they remain valid.
  */
final case class CredentialCachePolicy(renewBefore: FiniteDuration, retryDelay: FiniteDuration) {
  import CredentialCachePolicy.*

  private[credentials] def update(
    previous: Option[Entry],
    result: Either[CredentialError, RoleCredentials],
    now: Instant,
    elapsed: FiniteDuration
  ): Entry =
    result.ensure(CredentialError.ExpiredCredentials)(_.isValidAt(now)) match {
      case Right(value) => Entry.Available(value, value.expiration.minusNanos(renewBefore.toNanos))
      case Left(error)  =>
        def retained            = previous.flatMap(_.resultAt(now).toOption)
        val (retryAt, fallback) = CredentialRecovery.from(error) match {
          case RetryLater                                    => (elapsed + retryDelay, retained)
          case ReloadLogin                                   => (elapsed, retained)
          case CheckConfiguration | CheckTrust | Investigate => (elapsed, None)
        }
        Entry.Retry(error, retryAt, fallback)
    }
}

object CredentialCachePolicy {
  val default: CredentialCachePolicy = CredentialCachePolicy(renewBefore = 5.minutes, retryDelay = 30.seconds)

  private[credentials] enum Entry {
    case Available(credentials: RoleCredentials, renewAt: Instant)
    case Retry(error: CredentialError, retryAt: FiniteDuration, lastKnown: Option[RoleCredentials])

    def needsLoad(now: Instant, elapsed: FiniteDuration): Boolean = this match {
      case Available(_, renewAt) => !now.isBefore(renewAt)
      case Retry(_, retryAt, _)  => elapsed >= retryAt
    }

    def resultAt(now: Instant): Either[CredentialError, RoleCredentials] = this match {
      case Available(credentials, _)  =>
        Either.cond(credentials.isValidAt(now), credentials, CredentialError.ExpiredCredentials)
      case Retry(error, _, lastKnown) => lastKnown.filter(_.isValidAt(now)).toRight(error)
    }
  }
}
