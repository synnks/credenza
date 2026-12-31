package synnks.credenza.aws

import io.github.iltotore.iron.RefinedType
import synnks.credenza.aws.config.ConfigNames

/** An AWS region identifier. The SDK determines whether the region has a service endpoint. */
type Region = Region.T
object Region extends RefinedType[String, ConfigNames.Token]
