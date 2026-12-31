package synnks.credenza.aws.cli

import cats.syntax.all.*
import io.circe.{ parser, Decoder, Json }
import synnks.credenza.Secret
import synnks.credenza.aws.Region
import synnks.credenza.aws.sso.{ LoginError, SsoLogin, SsoSession, SsoStartUrl }
import synnks.credenza.aws.sso.LoginError.{ InvalidRecord, SessionMismatch }
import synnks.credenza.aws.sso.SsoLogin.RefreshMaterial

import java.time.{ Instant, OffsetDateTime }
import java.time.format.DateTimeParseException

private[cli] object SsoTokenDecoder {
  private type Result[A] = Either[LoginError, A]

  // Either session field can rule out credential reuse even when the rest of the record is malformed.
  final private case class CachedStartUrl(startUrl: String) derives Decoder
  final private case class CachedRegion(region: String) derives Decoder

  final private case class TokenRecord(
    accessToken: String,
    expiresAt: String,
    clientId: Option[String],
    clientSecret: Option[String],
    refreshToken: Option[String],
    registrationExpiresAt: Option[String]
  ) derives Decoder {
    def login(session: SsoSession): Result[SsoLogin] =
      (secret(accessToken), timestamp(expiresAt), refresh)
        .mapN(SsoLogin(session.startUrl, session.region, _, _, _))

    private def refresh: Result[Option[RefreshMaterial]] =
      (
        clientId.traverse(secret),
        clientSecret.traverse(secret),
        refreshToken.traverse(secret),
        registrationExpiresAt.traverse(timestamp)
      ).tupled.map(_.mapN(RefreshMaterial.apply))

    override def toString: String = "TokenRecord(<redacted>)"
  }

  def decode(text: String, session: SsoSession): Result[SsoLogin] =
    for {
      json   <- parser.parse(text).leftMap(_ => InvalidRecord)
      _      <- validateSession(json, session)
      record <- json.as[TokenRecord].leftMap(_ => InvalidRecord)
      login  <- record.login(session)
    } yield login

  private def validateSession(json: Json, session: SsoSession): Result[Unit] = {
    val url    = json.as[CachedStartUrl].flatMap(r => SsoStartUrl.from(r.startUrl))
    val region = json.as[CachedRegion].flatMap(r => Region.either(r.region))
    if (url.exists(_ != session.startUrl) || region.exists(_ != session.region)) Left(SessionMismatch)
    else Either.cond(url.isRight && region.isRight, (), InvalidRecord)
  }

  private def secret(value: String): Result[Secret] =
    Secret.from(value).toRight(InvalidRecord)

  private def timestamp(value: String): Result[Instant] = {
    val iso = if (value.endsWith("UTC")) value.stripSuffix("UTC") + "Z" else value
    Either.catchOnly[DateTimeParseException](OffsetDateTime.parse(iso).toInstant).leftMap(_ => InvalidRecord)
  }
}
