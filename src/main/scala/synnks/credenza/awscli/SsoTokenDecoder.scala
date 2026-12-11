package synnks.credenza.awscli

import cats.data.{ NonEmptyChain, ValidatedNec }
import cats.syntax.all.*
import io.circe.{ Json, JsonObject }
import io.circe.parser.parse
import synnks.credenza.model.{ LoginError, Region, Secret, SsoLogin, SsoSession, SsoStartUrl }
import synnks.credenza.model.LoginError.RecordError
import synnks.credenza.model.SsoLogin.RefreshMaterial

import java.time.{ Instant, OffsetDateTime }
import scala.util.Try

private[awscli] object SsoTokenDecoder {
  final private class Field[A](val key: String, val decode: String => Option[A])

  private object Fields {
    val startUrl              = new Field("startUrl", value => SsoStartUrl.from(value).toOption)
    val region                = new Field("region", value => Region.from(value).toOption)
    val accessToken           = new Field("accessToken", Secret.from)
    val expiresAt             = new Field("expiresAt", timestamp)
    val clientId              = new Field("clientId", Secret.from)
    val clientSecret          = new Field("clientSecret", Secret.from)
    val registrationExpiresAt = new Field("registrationExpiresAt", timestamp)
    val refreshToken          = new Field("refreshToken", Secret.from)
  }

  def decode(text: String, session: SsoSession): Either[LoginError, SsoLogin] =
    parse(text).toOption
      .flatMap(_.asObject)
      .toRight(LoginError.InvalidRecord(NonEmptyChain.one(RecordError.MalformedJson)))
      .flatMap(fields => decodeRecord(fields, session))

  private def decodeRecord(fields: JsonObject, session: SsoSession): Either[LoginError, SsoLogin] = {
    val startUrl = required(fields, Fields.startUrl)
    val region   = required(fields, Fields.region)
    val mismatch = startUrl.exists(_ != session.startUrl) || region.exists(_ != session.region)

    if (mismatch) Left(LoginError.SessionMismatch)
    else
      (
        startUrl,
        region,
        required(fields, Fields.accessToken),
        required(fields, Fields.expiresAt),
        refresh(fields)
      ).mapN(SsoLogin.apply).toEither.leftMap(LoginError.InvalidRecord.apply)
  }

  private def refresh(fields: JsonObject): ValidatedNec[RecordError, Option[RefreshMaterial]] =
    (
      optional(fields, Fields.clientId),
      optional(fields, Fields.clientSecret),
      optional(fields, Fields.refreshToken),
      optional(fields, Fields.registrationExpiresAt)
    ).mapN { (clientId, clientSecret, refreshToken, expiresAt) =>
      (clientId, clientSecret, refreshToken, expiresAt).mapN { (id, secret, token, expiry) =>
        RefreshMaterial(clientId = id, clientSecret = secret, refreshToken = token, registrationExpiresAt = expiry)
      }
    }

  private def required[A](fields: JsonObject, field: Field[A]): ValidatedNec[RecordError, A] =
    fields(field.key)
      .toValidNec(RecordError.MissingField(field.key))
      .andThen(value => decode(value, field))

  private def optional[A](fields: JsonObject, field: Field[A]): ValidatedNec[RecordError, Option[A]] =
    fields(field.key).traverse(value => decode(value, field))

  private def decode[A](json: Json, field: Field[A]): ValidatedNec[RecordError, A] =
    json.asString.flatMap(field.decode).toValidNec(RecordError.InvalidField(field.key))

  private def timestamp(value: String): Option[Instant] = {
    val iso = if (value.endsWith("UTC")) value.stripSuffix("UTC") + "Z" else value
    Try(OffsetDateTime.parse(iso).toInstant).toOption
  }
}
