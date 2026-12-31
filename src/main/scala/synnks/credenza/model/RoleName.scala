package synnks.credenza.model

import io.github.iltotore.iron.RefinedType

/** The role name passed to IAM Identity Center for a particular account. */
type RoleName = RoleName.T
object RoleName extends RefinedType[String, ConfigNames.Token]
