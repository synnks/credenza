package synnks.credenza.broker

import cats.syntax.all.*
import io.circe.Json
import io.circe.derivation.{ Configuration, ConfiguredCodec, ConfiguredEnumCodec }
import io.circe.parser.decode
import io.circe.syntax.*
import io.github.iltotore.iron.circe.given
import synnks.credenza.credentials.{ CredentialFailure, CredentialRecovery }
import synnks.credenza.model.{ RoleCredentials, Secret }
import synnks.credenza.model.ConfigNames.{ ProfileName, SessionName }

import java.time.Instant

private[credenza] object BrokerProtocol {
  private given Configuration = Configuration.default.withStrictDecoding

  private given ConfiguredEnumCodec[CredentialRecovery] = ConfiguredEnumCodec.derived[CredentialRecovery]

  final private case class Request(profile: ProfileName) derives ConfiguredCodec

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

  enum Reply {
    case Granted(credentials: RoleCredentials)
    case Refused(error: Rejection)
  }

  final private case class ProcessCredentials(
    version: 1,
    accessKeyId: String,
    secretAccessKey: String,
    sessionToken: String,
    expiration: Instant
  ) {
    def credentials: Option[RoleCredentials] =
      (Secret.from(accessKeyId), Secret.from(secretAccessKey), Secret.from(sessionToken))
        .mapN(RoleCredentials(_, _, _, expiration))

    override def toString: String = "ProcessCredentials(<redacted>)"
  }

  private object ProcessCredentials {
    given ConfiguredCodec[ProcessCredentials] =
      ConfiguredCodec.derived(using Configuration.default.withStrictDecoding.withPascalCaseMemberNames)

    def from(value: RoleCredentials): ProcessCredentials =
      ProcessCredentials(
        1,
        value.accessKeyId.value,
        value.secretAccessKey.value,
        value.sessionToken.value,
        value.expiration
      )
  }

  private enum WireReply derives ConfiguredCodec {
    case Granted(credentials: ProcessCredentials)
    case Refused(error: Rejection)
  }

  def encodeRequest(profile: ProfileName): String       = Request(profile).asJson.noSpaces
  def decodeRequest(frame: String): Option[ProfileName] = decode[Request](frame).toOption.map(_.profile)

  def encodeReply(reply: Reply): String = {
    val wire = reply match {
      case Reply.Granted(credentials) => WireReply.Granted(ProcessCredentials.from(credentials))
      case Reply.Refused(error)       => WireReply.Refused(error)
    }
    wire.asJson.noSpaces
  }

  def decodeReply(frame: String): Option[Reply] =
    decode[WireReply](frame).toOption.flatMap {
      case WireReply.Granted(value) => value.credentials.map(Reply.Granted.apply)
      case WireReply.Refused(error) => Some(Reply.Refused(error))
    }

  def processCredentialJson(value: RoleCredentials): Json = ProcessCredentials.from(value).asJson
}
