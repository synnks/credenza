package synnks.credenza.broker

import cats.ApplicativeThrow
import cats.syntax.all.*

import java.io.IOException

private[credenza] enum BrokerFailure {
  case InvalidDirectory, AlreadyRunning, CannotBind
  case Unavailable, TimedOut, InvalidResponse, RequestTooLarge
}

private[credenza] object BrokerFailure {
  private[broker] def attempt[F[_]: ApplicativeThrow, A](failure: BrokerFailure)(
    action: F[A]
  ): F[Either[BrokerFailure, A]] =
    action.attemptNarrow[IOException].map(_.leftMap(_ => failure))
}
