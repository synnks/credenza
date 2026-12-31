package synnks.credenza.aws.sso

import cats.effect.{ IO, Resource }
import synnks.credenza.Secret
import synnks.credenza.aws.{ AccountId, Region, RoleCredentials, RoleName }
import synnks.credenza.aws.sso.SsoApiError.SetupFailure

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
