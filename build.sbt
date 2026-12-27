import org.scalafmt.sbt.ScalafmtPlugin
import sbt.plugins.JUnitXmlReportPlugin

scalaVersion := "3.9.0"
licenses     := List(License.Apache2)

val AwsSdkVersion          = "2.56.0"
val CatsCoreVersion        = "2.13.0"
val CatsEffectVersion      = "3.7.1"
val CaffeineVersion        = "3.3.1"
val CirceVersion           = "0.14.17"
val PureConfigVersion      = "0.17.12"
val DeclineVersion         = "2.6.2"
val Fs2Version             = "3.14.0"
val IronVersion            = "3.4.1"
val MUnitVersion           = "1.3.7"
val MUnitScalaCheckVersion = "1.3.1"
val MUnitCatsEffectVersion = "2.2.1"
val TestcontainersVersion  = "2.0.5"
val WireMockVersion        = "3.13.3"
val Slf4jVersion           = "2.0.20"
val SttpModelVersion       = "1.9.2"
val SslConfigVersion       = "0.7.2"

val Jackson2Version = "2.23.1"
val Jackson3Version = "3.3.1"
val JLineVersion    = "4.7.1"
val JsoupVersion    = "1.24.1"

lazy val It              = config("it").extend(Runtime)
lazy val integrationTest = taskKey[Unit]("Run all JVM integration tests with managed fixtures")

libraryDependencies ++= Seq(
  "com.github.pureconfig" %% "pureconfig-cats-effect"    % PureConfigVersion,
  "com.github.pureconfig" %% "pureconfig-generic-scala3" % PureConfigVersion,

  "software.amazon.awssdk"        % "profiles"             % AwsSdkVersion,
  ("software.amazon.awssdk"       % "sso"                  % AwsSdkVersion).exclude("software.amazon.awssdk" % "apache5-client"),
  ("software.amazon.awssdk"       % "ssooidc"              % AwsSdkVersion).exclude("software.amazon.awssdk" % "apache5-client"),
  "software.amazon.awssdk"        % "netty-nio-client"     % AwsSdkVersion,
  "org.typelevel"                %% "cats-core"            % CatsCoreVersion,
  "org.typelevel"                %% "cats-effect"          % CatsEffectVersion,
  "com.github.ben-manes.caffeine" % "caffeine"             % CaffeineVersion,
  "io.circe"                     %% "circe-parser"         % CirceVersion,
  "io.github.iltotore"           %% "iron"                 % IronVersion,
  "io.github.iltotore"           %% "iron-circe"           % IronVersion,
  "com.monovore"                 %% "decline"              % DeclineVersion,
  "co.fs2"                       %% "fs2-reactive-streams" % Fs2Version,
  "org.slf4j"                     % "slf4j-api"            % Slf4jVersion,
  "co.fs2"                       %% "fs2-io"               % Fs2Version,
  "com.softwaremill.sttp.model"  %% "core"                 % SttpModelVersion       % "it",
  "com.typesafe"                 %% "ssl-config-core"      % SslConfigVersion       % "it",
  "org.scalameta"                %% "munit"                % MUnitVersion           % "test,it",
  "org.scalameta"                %% "munit-scalacheck"     % MUnitScalaCheckVersion % "test",
  "org.typelevel"                %% "munit-cats-effect"    % MUnitCatsEffectVersion % "test,it",
  "org.typelevel"                %% "cats-effect-testkit"  % CatsEffectVersion      % "test",
  "org.testcontainers"            % "testcontainers"       % TestcontainersVersion  % "it",
  "org.wiremock"                  % "wiremock-standalone"  % WireMockVersion        % "it",
  "org.slf4j"                     % "slf4j-simple"         % Slf4jVersion           % "it"
)

// Keep Scaladoc and REPL dependency families aligned on patched versions.
libraryDependencies ++= Seq(
  ("com.fasterxml.jackson" % "jackson-bom"  % Jackson2Version % "scala-doc-tool").pomOnly(),
  ("tools.jackson"         % "jackson-bom"  % Jackson3Version % "scala-doc-tool").pomOnly(),
  ("org.jline"             % "jline-parent" % JLineVersion    % "scala-repl-tool").pomOnly()
)
dependencyOverrides += "org.jsoup" % "jsoup" % JsoupVersion

lazy val root = rootProject
  .enablePlugins(NativeImagePlugin)
  .configs(It)
  .settings(inConfig(It)(Defaults.testSettings ++ JUnitXmlReportPlugin.autoImport.testReportSettings))
  .settings(ScalafmtPlugin.scalafmtConfigSettings(It))
  .settings(
    name                 := "credenza",
    integrationTest      := Def.uncached { (It / testFull).value; () },
    Compile / mainClass  := Some("synnks.credenza.CredenzaApp"),
    NativeImage / target := baseDirectory.value / "target" / "native",
    nativeImageInstalled := true,
    nativeImageReady     := (() => ()),
    nativeImageTestReady := (() => ()),
    // The plugin adds Scala 2.12 substitutions that Credenza does not need.
    excludeDependencies += ExclusionRule("org.scalameta", "svm-subs"),
    It / extraTestDigests ++= Def.uncached {
      (It / resources).value.sortBy(_.getPath).flatMap { file =>
        Seq(
          sbt.util.Digest.sha256Hash(file.getPath.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
          sbt.util.Digest.sha256Hash(IO.readBytes(file))
        )
      }
    }
  )
