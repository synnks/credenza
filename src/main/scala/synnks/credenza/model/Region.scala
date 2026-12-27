package synnks.credenza.model

import io.github.iltotore.iron.RefinedType

type Region = Region.T
object Region extends RefinedType[String, ConfigNames.Token]
