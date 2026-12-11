package synnks.credenza.credentials

import cats.effect.{ IO, Resource }
import synnks.credenza.model.{ AccountId, Region, RoleCredentials, RoleName, Secret, SsoApiError }
import synnks.credenza.model.SsoApiError.SetupFailure

trait RoleRequest {
  def getRoleCredentials(
    accountId: AccountId,
    roleName: RoleName,
    accessToken: Secret
  ): IO[Either[SsoApiError, RoleCredentials]]
}

object RoleRequest {

  /** Borrows the shared transport; the acquired request is valid only within its resource scope. */
  type ForRegion = Region => Resource[IO, Either[SetupFailure, RoleRequest]]
}
