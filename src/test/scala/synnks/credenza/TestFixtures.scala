package synnks.credenza

import cats.effect.{ IO, Resource }
import io.circe.Encoder
import munit.{ Assertions, Location }
import synnks.credenza.aws.{ AccountId, Region, RoleCredentials, RoleName }
import synnks.credenza.aws.config.ConfigNames.SessionName
import synnks.credenza.aws.sso.{ SsoRoleSource, SsoSession, SsoStartUrl }
import synnks.credenza.broker.BrokerDirectoryPath

import java.nio.file.{ Files, Path }
import java.time.Instant
import scala.io.Source
import scala.jdk.CollectionConverters.*
import scala.util.Using

private[credenza] object TestFixtures extends Assertions {
  def valid[A](result: Either[String, A])(using Location): A =
    result.fold(error => fail(error), identity)

  def secret(value: String)(using Location): Secret =
    Secret.from(value).getOrElse(fail("Expected a synthetic test secret"))

  def brokerDirectory(path: fs2.io.file.Path)(using Location): BrokerDirectoryPath =
    BrokerDirectoryPath.resolve(path.toString).getOrElse(fail("Invalid test directory"))

  def resourceText(name: String): String =
    Using.resource(Source.fromResource(name))(_.mkString)

  val session: SsoSession = SsoSession(
    SessionName("Work"),
    valid(SsoStartUrl.from("https://example.awsapps.com/start")),
    Region("eu-central-1")
  )

  val roleSource: SsoRoleSource = SsoRoleSource(
    Path.of("synthetic-cache"),
    session,
    AccountId("000011112222"),
    RoleName("DeveloperAccess")
  )

  def roleCredentials(expiration: Instant): RoleCredentials =
    RoleCredentials(
      accessKeyId = secret("synthetic-key-id"),
      secretAccessKey = secret("synthetic-secret-key"),
      sessionToken = secret("synthetic-session-token"),
      expiration = expiration
    )

  // Keep the AWS wire spelling independent of the broker's naming configuration.
  final case class ProcessDocument(
    Version: Int,
    AccessKeyId: String,
    SecretAccessKey: String,
    SessionToken: String,
    Expiration: String
  ) derives Encoder.AsObject

  def processDocument(expiration: Instant): ProcessDocument =
    ProcessDocument(1, "synthetic-key-id", "synthetic-secret-key", "synthetic-session-token", expiration.toString)

  def tempDirectory(prefix: String): Resource[IO, Path] =
    Resource.make(IO.blocking(Files.createTempDirectory(prefix))) { root =>
      IO.blocking {
        Using.resource(Files.walk(root)) { paths =>
          paths.iterator().asScala.toList.sortBy(_.getNameCount).reverse.foreach(Files.delete)
        }
      }
    }
}
