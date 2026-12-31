package synnks.credenza.broker.unix

import cats.effect.{ IO, Resource }
import cats.syntax.all.*
import fs2.io.file.{ Files, Path }

import java.lang.ProcessBuilder.Redirect
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

private[unix] object ManagedChild {
  enum Shutdown {
    case Graceful, Forced
  }

  final case class Result(exit: Int, stdoutEmpty: Boolean, diagnostics: List[String])
}

final private[unix] class ManagedChild(command: List[String], environment: Map[String, String]) {
  import ManagedChild.*

  private val deadline = 10.seconds

  def running(shutdown: Shutdown): Resource[IO, IO[Int]] =
    Resource
      .make(spawn(Redirect.DISCARD, Redirect.DISCARD)) { process =>
        IO(process.isAlive).flatMap(IO.raiseUnless(_)(new AssertionError("Broker exited before shutdown"))) *>
          (shutdown match {
            case Shutdown.Forced   => kill(process)
            case Shutdown.Graceful =>
              // FS2's process finalizer can wait indefinitely if the child ignores SIGTERM.
              IO.blocking(process.destroy()) *> exit(process).void.timeoutTo(
                deadline,
                kill(process) *> IO.raiseError(new AssertionError("Broker did not stop after TERM"))
              )
          })
      }
      .map(exit)

  def run(home: Path): IO[Result] = {
    val output = Files[IO].tempFile(Some(home), "command-", ".log", None)
    (output, output).tupled.use { (out, err) =>
      val start = spawn(Redirect.to(out.toNioPath.toFile), Redirect.to(err.toNioPath.toFile))
      Resource.make(start)(process => IO(process.isAlive).ifM(kill(process), IO.unit)).use { process =>
        for {
          code     <- exit(process).timeout(deadline)
          size     <- Files[IO].size(out)
          messages <- Files[IO].readUtf8Lines(err).filter(_.nonEmpty).compile.toList
        } yield Result(code, size == 0, messages)
      }
    }
  }

  private def spawn(out: Redirect, err: Redirect): IO[Process] =
    IO.blocking {
      val builder = new ProcessBuilder(command.asJava)
      builder.environment().clear()
      builder.environment().putAll(environment.asJava)
      builder.redirectOutput(out).redirectError(err).start()
    }

  private def exit(process: Process): IO[Int] =
    IO.fromCompletableFuture(IO(process.onExit())).map(_.exitValue())

  private def kill(process: Process): IO[Unit] =
    IO.blocking(process.destroyForcibly()) *> exit(process).timeout(deadline).void
}
