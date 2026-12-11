package synnks.credenza

import cats.effect.{ IO, Resource }
import munit.{ Assertions, Location }
import synnks.credenza.model.*
import synnks.credenza.model.ConfigNames.SessionName

import java.nio.file.{ Files, Path }
import java.time.Instant
import scala.io.Source
import scala.jdk.CollectionConverters.*
import scala.util.Using

private[credenza] object TestFixtures extends Assertions {
  def valid[A](result: Either[ValueError, A])(using Location): A =
    result.fold(error => fail(error.expected), identity)

  def secret(value: String)(using Location): Secret =
    Secret.from(value).getOrElse(fail("Expected a synthetic test secret"))

  def resourceText(name: String): String =
    Using.resource(Source.fromResource(name))(_.mkString)

  val session: SsoSession = SsoSession(
    valid(SessionName.from("Work")),
    valid(SsoStartUrl.from("https://example.awsapps.com/start")),
    valid(Region.from("eu-central-1"))
  )

  val roleSource: SsoRoleSource = SsoRoleSource(
    Path.of("synthetic-cache"),
    session,
    valid(AccountId.from("000011112222")),
    valid(RoleName.from("DeveloperAccess"))
  )

  def roleCredentials(expiration: Instant): RoleCredentials =
    RoleCredentials(
      accessKeyId = secret("synthetic-key-id"),
      secretAccessKey = secret("synthetic-secret-key"),
      sessionToken = secret("synthetic-session-token"),
      expiration = expiration
    )

  def tempDirectory(prefix: String): Resource[IO, Path] =
    Resource.make(IO.blocking(Files.createTempDirectory(prefix))) { root =>
      IO.blocking {
        Using.resource(Files.walk(root)) { paths =>
          paths.iterator().asScala.toList.sortBy(_.getNameCount).reverse.foreach(Files.delete)
        }
      }
    }
}
