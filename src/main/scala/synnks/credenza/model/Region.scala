package synnks.credenza.model

import io.github.iltotore.iron.RefinedType

/** An AWS region identifier. The SDK determines whether the region has a service endpoint. */
type Region = Region.T
object Region extends RefinedType[String, ConfigNames.Token]
