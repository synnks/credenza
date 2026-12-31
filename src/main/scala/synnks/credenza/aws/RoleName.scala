package synnks.credenza.aws

import io.github.iltotore.iron.RefinedType
import synnks.credenza.aws.config.ConfigNames

/** The role name passed to IAM Identity Center for a particular account. */
type RoleName = RoleName.T
object RoleName extends RefinedType[String, ConfigNames.Token]
