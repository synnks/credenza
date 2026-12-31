package synnks.credenza.credentials

import cats.data.EitherT
import cats.effect.IO
import synnks.credenza.aws.RoleCredentials
import synnks.credenza.aws.config.ConfigNames.ProfileName

/** Resolves AWS profiles to temporary role credentials. */
final class CredentialResolver(profiles: ProfileSource, loader: CredentialLoader) {

  /** Looks up `profile` on every call, even when the loader caches credentials.
    *
    * @return the role credentials, or a [[CredentialFailure]] for the requested profile
    */
  def resolve(profile: ProfileName): IO[Either[CredentialFailure, RoleCredentials]] = {
    val result = for {
      source <- EitherT(IO.defer(profiles.resolve(profile)))
                  .leftMap(CredentialFailure.Configuration(profile, _))
      role   <- EitherT(loader.load(source)).leftMap(CredentialFailure.Resolution(profile, source.session.name, _))
    } yield role
    result.value
  }
}
