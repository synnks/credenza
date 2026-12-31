package synnks.credenza.broker.unix

import cats.data.EitherT
import cats.effect.{ IO, ResourceIO }
import cats.syntax.all.*
import fs2.{ Chunk, Stream }
import fs2.io.net.{ Network, Socket }
import synnks.credenza.aws.config.ConfigNames.ProfileName
import synnks.credenza.broker.{ BrokerDirectoryPath, BrokerFailure, BrokerSettings }
import synnks.credenza.broker.BrokerFailure.*
import synnks.credenza.broker.protocol.BrokerProtocol.{ replies, requests, Rejection, Reply }

import scala.concurrent.duration.{ Duration, FiniteDuration }

private[credenza] object LocalBroker {
  private inline val MaxConcurrentHandlers = 16

  def serve(settings: BrokerSettings)(
    handle: ProfileName => IO[Reply]
  ): ResourceIO[Either[BrokerFailure, IO[Unit]]] =
    EitherT(BrokerSocket.listen(settings.directory)).map { listener =>
      // parJoin keeps each accepted socket's resource scope open until its handler finishes.
      listener.accept
        .map(socket => Stream.eval(exchange(socket, settings.timeouts, handle)))
        .parJoin(MaxConcurrentHandlers)
        .compile
        .drain
    }.value

  def request(settings: BrokerSettings, profile: ProfileName): IO[Either[BrokerFailure, Reply]] =
    IO.defer {
      val result = for {
        frame  <- EitherT.fromOption[ResourceIO](requests.encode(profile), RequestTooLarge)
        socket <- EitherT(connect(settings.directory))
        reply  <- EitherT(attempt(Unavailable)(socket.write(frame) *> replies.read(socket.reads)).toResource)
                    .subflatMap(_.toRight(InvalidResponse))
      } yield reply
      result.value.use(IO.pure)
    }.timeoutTo(settings.timeouts.client, IO.pure(Left(TimedOut)))

  private[unix] def connect(directory: BrokerDirectoryPath): ResourceIO[Either[BrokerFailure, Socket[IO]]] =
    EitherT(BrokerSocket.clientAddress(directory).toResource)
      .flatMapF(address => attempt(Unavailable)(Network[IO].connect(address)))
      .value

  private def exchange(
    socket: Socket[IO],
    timeouts: BrokerSettings.Timeouts,
    handle: ProfileName => IO[Reply]
  ): IO[Either[BrokerFailure, Unit]] = {
    val reply = transfer(timeouts.request)(requests.read(socket.reads).timed).semiflatMap {
      case (_, None)                => IO.pure(Reply.Refused(Rejection.InvalidRequest))
      case (elapsed, Some(profile)) =>
        val remaining = timeouts.request - elapsed
        val timedOut  = IO.pure(Reply.Refused(Rejection.TimedOut))
        if (remaining <= Duration.Zero) timedOut
        else IO.defer(handle(profile)).timeoutTo(remaining, timedOut)
    }
    reply.subflatMap(encodeReply).flatMap(frame => transfer(timeouts.write)(socket.write(frame))).value
  }

  private def transfer[A](timeout: FiniteDuration)(action: IO[A]): EitherT[IO, BrokerFailure, A] =
    EitherT(attempt(Unavailable)(action).timeoutTo(timeout, IO.pure(Left(TimedOut))))

  private def encodeReply(reply: Reply): Either[BrokerFailure, Chunk[Byte]] =
    replies.encode(reply).orElse(replies.encode(Reply.Refused(Rejection.ResponseTooLarge))).toRight(InvalidResponse)
}
