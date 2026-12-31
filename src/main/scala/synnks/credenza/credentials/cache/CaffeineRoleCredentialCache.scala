package synnks.credenza.credentials.cache

import cats.effect.{ IO, ResourceIO }
import io.github.iltotore.iron.*
import io.github.iltotore.iron.constraint.numeric.Positive0
import synnks.credenza.aws.sso.SsoRoleSource
import synnks.credenza.credentials.{ CredentialCachePolicy, CredentialLoader }
import synnks.credenza.credentials.CredentialCachePolicy.Entry

/** Caching syntax for `CredentialLoader`. */
object CaffeineRoleCredentialCache {
  extension (loader: CredentialLoader) {

    /** Returns a loader that caches credentials by `SsoRoleSource`.
      *
      * Profile aliases share both in-flight loads and retry deadlines. A caller
      * can stop waiting without canceling the load. The cache checks expiry again
      * after the wait, including when it falls back to older credentials.
      */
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
