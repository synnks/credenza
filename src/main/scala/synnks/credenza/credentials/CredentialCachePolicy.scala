package synnks.credenza.credentials

import cats.syntax.all.*
import synnks.credenza.credentials.CredentialRecovery.*
import synnks.credenza.credentials.CredentialError.Result
import synnks.credenza.model.RoleCredentials

import java.time.Instant
import scala.concurrent.duration.*

final class CredentialCachePolicy private (
  val renewBefore: FiniteDuration,
  val retryDelay: FiniteDuration
) {
  import CredentialCachePolicy.*

  private[credenza] def update(
    previous: Option[Entry],
    result: Result[RoleCredentials],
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
  val default: CredentialCachePolicy = new CredentialCachePolicy(5.minutes, 30.seconds)

  enum Error {
    case NegativeRenewalMargin, NonPositiveRetryDelay
  }

  def from(renewBefore: FiniteDuration, retryDelay: FiniteDuration): Either[Error, CredentialCachePolicy] =
    if (renewBefore < Duration.Zero) Left(Error.NegativeRenewalMargin)
    else if (retryDelay <= Duration.Zero) Left(Error.NonPositiveRetryDelay)
    else Right(new CredentialCachePolicy(renewBefore, retryDelay))

  private[credenza] enum Entry {
    case Available(credentials: RoleCredentials, renewAt: Instant)
    case Retry(error: CredentialError, retryAt: FiniteDuration, lastKnown: Option[RoleCredentials])

    def needsLoad(now: Instant, elapsed: FiniteDuration): Boolean = this match {
      case Available(_, renewAt) => !now.isBefore(renewAt)
      case Retry(_, retryAt, _)  => elapsed >= retryAt
    }

    def resultAt(now: Instant): Result[RoleCredentials] = this match {
      case Available(credentials, _)  =>
        Either.cond(credentials.isValidAt(now), credentials, CredentialError.ExpiredCredentials)
      case Retry(error, _, lastKnown) => lastKnown.filter(_.isValidAt(now)).toRight(error)
    }
  }
}
