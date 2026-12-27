package synnks.credenza.model

import io.github.iltotore.iron.RefinedType

type RoleName = RoleName.T
object RoleName extends RefinedType[String, ConfigNames.Token]
