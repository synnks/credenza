package synnks.credenza.credentials

import cats.data.EitherT
import cats.effect.IO
import synnks.credenza.model.ConfigNames.ProfileName
import synnks.credenza.model.RoleCredentials

final class CredentialResolver(profiles: ProfileSource, loader: CredentialLoader) {
  def resolve(profile: ProfileName): IO[Either[CredentialFailure, RoleCredentials]] = {
    val result = for {
      source <- EitherT(IO.defer(profiles.resolve(profile)))
                  .leftMap(CredentialFailure.Configuration(profile, _))
      role   <- EitherT(loader.load(source)).leftMap(CredentialFailure.Resolution(profile, source.session.name, _))
    } yield role
    result.value
  }
}
