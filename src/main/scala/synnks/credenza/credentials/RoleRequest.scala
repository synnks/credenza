package synnks.credenza.credentials

import cats.effect.{ IO, Resource }
import synnks.credenza.model.{ AccountId, Region, RoleCredentials, RoleName, Secret, SsoApiError }
import synnks.credenza.model.SsoApiError.SetupFailure

/** A regional IAM Identity Center client. */
trait RoleRequest {

  /** Requests `roleName` in `accountId` using the session's SSO bearer token. */
  def getRoleCredentials(
    accountId: AccountId,
    roleName: RoleName,
    accessToken: Secret
  ): IO[Either[SsoApiError, RoleCredentials]]
}

object RoleRequest {

  /** A regional client factory. Each client is valid only within its `Resource` scope. */
  type ForRegion = Region => Resource[IO, Either[SetupFailure, RoleRequest]]
}
