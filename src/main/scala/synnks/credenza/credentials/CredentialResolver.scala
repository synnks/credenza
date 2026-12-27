package synnks.credenza.credentials

import cats.data.EitherT
import cats.effect.IO
import synnks.credenza.model.ConfigNames.ProfileName
import synnks.credenza.model.RoleCredentials

final class CredentialResolver(profiles: ProfileSource, credentials: RoleCredentialCache) {
  def resolve(profile: ProfileName): IO[Either[CredentialFailure, RoleCredentials]] = {
    val result = for {
      source <- EitherT(IO.defer(profiles.resolve(profile)))
                  .leftMap(error => CredentialFailure(profile, None, CredentialError.Configuration(error)))
      role   <-
        EitherT(credentials.get(source)).leftMap(error => CredentialFailure(profile, Some(source.session.name), error))
    } yield role
    result.value
  }
}
