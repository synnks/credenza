package synnks.credenza.aws.config.decoding

import munit.FunSuite
import synnks.credenza.aws.{ AccountId, Region }
import synnks.credenza.aws.config.ConfigNames.ProfileName
import synnks.credenza.aws.config.model.ConfigField
import synnks.credenza.aws.config.model.AwsConfigError.Section as ConfigSection

class SectionDecoderTests extends FunSuite {
  import SectionDecoder.*

  private val name    = ProfileName("staging")
  private val section = ConfigSection.Profile(name)

  test("the account field determines the decoder's result type") {
    val decoder: Decoder[AccountId] = required(ConfigField.SsoAccountId)
    val input                       = Input(section, Map("sso_account_id" -> "000011112222"))

    assertEquals(decoder.run(input).toEither, Right(AccountId("000011112222")))
    assert(compileErrors("val wrong: Decoder[Region] = required(ConfigField.SsoAccountId)").nonEmpty)
    assert(compileErrors("required(ConfigField.CredentialProcess)").nonEmpty)
  }

  test("raw section representations redact property values") {
    val secret = "synthetic-secret-value"
    val input  = Input(section, Map("aws_secret_access_key" -> secret))

    assert(!input.toString.contains(secret))
  }
}
