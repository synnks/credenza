package synnks.credenza.cache

import cats.effect.{ Clock, IO, Resource }
import synnks.credenza.credentials.{ CredentialCachePolicy, CredentialLoader, RoleCredentialCache }
import synnks.credenza.credentials.CredentialCachePolicy.Entry
import synnks.credenza.model.SsoRoleSource

object CaffeineRoleCredentialCache {
  def resource(
    loader: CredentialLoader,
    policy: CredentialCachePolicy = CredentialCachePolicy.default,
    maximumSize: Long = 256
  ): Resource[IO, RoleCredentialCache] =
    CaffeineCache
      .resource[SsoRoleSource, Entry](
        (source, previous) =>
          for {
            result  <- loader.load(source)
            now     <- Clock[IO].realTimeInstant
            elapsed <- Clock[IO].monotonic
          } yield policy.update(previous, result, now, elapsed),
        maximumSize
      )
      .map { entries => source =>
        for {
          now        <- Clock[IO].realTimeInstant
          elapsed    <- Clock[IO].monotonic
          entry      <- entries.get(source, _.needsLoad(now, elapsed))
          returnedAt <- Clock[IO].realTimeInstant
        } yield entry.resultAt(returnedAt)
      }
}
