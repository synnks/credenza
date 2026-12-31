package synnks.credenza.model

import io.github.iltotore.iron.RefinedType
import io.github.iltotore.iron.constraint.any.DescribedAs
import io.github.iltotore.iron.constraint.string.Match

/** A twelve-digit AWS account ID. Leading zeroes are significant. */
type AccountId = AccountId.T
object AccountId extends RefinedType[String, DescribedAs[Match["[0-9]{12}"], "a 12-digit AWS account ID"]]
