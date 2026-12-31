package synnks.credenza.cache

import cats.effect.{ IO, ResourceIO }
import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.numeric.Positive0
import synnks.credenza.credentials.{ CredentialCachePolicy, CredentialLoader }
import synnks.credenza.credentials.CredentialCachePolicy.Entry
import synnks.credenza.model.SsoRoleSource

object CaffeineRoleCredentialCache {
  extension (loader: CredentialLoader) {
    def cached(
      policy: CredentialCachePolicy = CredentialCachePolicy.default,
      maximumSize: Long :| Positive0 = 256L
    ): ResourceIO[CredentialLoader] =
      CaffeineCache
        .resource[SsoRoleSource, Entry](
          (source, previous) =>
            for {
              result  <- loader.load(source)
              now     <- IO.realTimeInstant
              elapsed <- IO.monotonic
            } yield policy.update(previous, result, now, elapsed),
          maximumSize
        )
        .map { entries => source =>
          for {
            now        <- IO.realTimeInstant
            elapsed    <- IO.monotonic
            entry      <- entries.get(source, _.needsLoad(now, elapsed))
            returnedAt <- IO.realTimeInstant
          } yield entry.resultAt(returnedAt)
        }
  }
}
