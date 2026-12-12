package synnks.credenza.broker

import io.circe.{ Codec, Decoder, Encoder, Json }
import io.circe.derivation.{ Configuration, ConfiguredCodec, ConfiguredEnumCodec }
import io.circe.parser.decode
import io.circe.syntax.*
import synnks.credenza.credentials.{ CredentialFailure, CredentialRecovery }
import synnks.credenza.model.{ RoleCredentials, Secret }
import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }

import java.time.Instant

private[credenza] object BrokerProtocol {
  private given Configuration = Configuration.default.withStrictDecoding

  private given Codec[ProfileName] = Codec.from(
    Decoder.decodeString.emap(value => ProfileName.from(value).left.map(_.expected)),
    Encoder.encodeString.contramap(_.value)
  )

  private given Codec[SessionName] = Codec.from(
    Decoder.decodeString.emap(value => SessionName.from(value).left.map(_.expected)),
    Encoder.encodeString.contramap(_.value)
  )

  private given Codec[Secret] = Codec.from(
    Decoder.decodeString.emap(value => Secret.from(value).toRight("Empty credential field.")),
    Encoder.encodeString.contramap(_.value)
  )

  private given Codec[CredentialRecovery] = ConfiguredEnumCodec.derived[CredentialRecovery]

  final case class Request(profile: ProfileName) derives ConfiguredCodec

  enum Rejection derives ConfiguredCodec {
    case InvalidRequest, TimedOut, ResolutionUnavailable, ResponseTooLarge
    case LoginRequired(session: SessionName, detail: String)
    case ResolutionFailed(recovery: CredentialRecovery, detail: String)
  }

  object Rejection {
    def from(failure: CredentialFailure): Rejection =
      (failure.recovery, failure.session) match {
        case (CredentialRecovery.ReloadLogin, Some(session)) => LoginRequired(session, failure.message)
        case (recovery, _)                                   => ResolutionFailed(recovery, failure.message)
      }
  }

  enum Reply derives ConfiguredCodec {
    case Granted(credentials: RoleCredentials)
    case Refused(error: Rejection)
  }

  final private case class ProcessCredentials(
    version: Int,
    accessKeyId: Secret,
    secretAccessKey: Secret,
    sessionToken: Secret,
    expiration: Instant
  )

  private val processCodec =
    ConfiguredCodec.derived[ProcessCredentials](using Configuration.default.withPascalCaseMemberNames)

  private given Codec[RoleCredentials] = processCodec.iemap { value =>
    Either.cond(
      value.version == 1,
      RoleCredentials(value.accessKeyId, value.secretAccessKey, value.sessionToken, value.expiration),
      "Unsupported process credential version."
    )
  }(value => ProcessCredentials(1, value.accessKeyId, value.secretAccessKey, value.sessionToken, value.expiration))

  def encodeRequest(request: Request): String       = request.asJson.noSpaces
  def decodeRequest(frame: String): Option[Request] = decode[Request](frame).toOption

  def encodeReply(reply: Reply): String         = reply.asJson.noSpaces
  def decodeReply(frame: String): Option[Reply] = decode[Reply](frame).toOption

  def processCredentialJson(value: RoleCredentials): Json = value.asJson
}
