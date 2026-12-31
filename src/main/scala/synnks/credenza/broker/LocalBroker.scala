package synnks.credenza.broker

import cats.data.EitherT
import cats.effect.{ IO, ResourceIO }
import cats.syntax.all.*
import fs2.{ Chunk, Stream }
import fs2.io.net.{ Network, Socket }
import synnks.credenza.broker.BrokerFailure.*
import synnks.credenza.broker.BrokerProtocol.{ Rejection, Reply }
import synnks.credenza.credentials.CredentialResolver
import synnks.credenza.model.ConfigNames.ProfileName
import synnks.credenza.settings.{ BrokerDirectoryPath, BrokerSettings }

import scala.concurrent.duration.{ Duration, FiniteDuration }

private[credenza] object LocalBroker {
  private inline val MaxConcurrentHandlers = 16

  def serve(
    settings: BrokerSettings,
    resolver: CredentialResolver
  ): ResourceIO[Either[BrokerFailure, IO[Unit]]] =
    EitherT(BrokerSocket.listen(settings.directory)).map { listener =>
      // parJoin keeps each accepted socket's resource scope open until its handler finishes.
      listener.accept
        .map(socket => Stream.eval(handle(socket, settings, resolver)))
        .parJoin(MaxConcurrentHandlers)
        .compile
        .drain
    }.value

  def request(settings: BrokerSettings, profile: ProfileName): IO[Either[BrokerFailure, Reply]] =
    IO.defer {
      val encoded = SocketFraming.encode(BrokerProtocol.encodeRequest(profile))
      val result  = for {
        frame  <- EitherT.fromOption[ResourceIO](encoded, RequestTooLarge)
        socket <- EitherT(connect(settings.directory))
        line   <- EitherT(attempt(Unavailable)(socket.write(frame) *> SocketFraming.read(socket)).toResource)
        reply  <- EitherT.fromOption[ResourceIO](line.flatMap(BrokerProtocol.decodeReply), InvalidResponse)
      } yield reply
      result.value.use(IO.pure)
    }.timeoutTo(settings.timeouts.client, IO.pure(Left(TimedOut)))

  private[broker] def connect(directory: BrokerDirectoryPath): ResourceIO[Either[BrokerFailure, Socket[IO]]] =
    EitherT(BrokerSocket.clientAddress(directory).toResource)
      .flatMapF(address => attempt(Unavailable)(Network[IO].connect(address)))
      .value

  private def handle(
    socket: Socket[IO],
    settings: BrokerSettings,
    resolver: CredentialResolver
  ): IO[Either[BrokerFailure, Unit]] = {
    val timeouts = settings.timeouts
    val read     = SocketFraming.read(socket).map(_.flatMap(BrokerProtocol.decodeRequest))
    val reply    = transfer(timeouts.request)(read.timed).semiflatMap {
      case (_, None)                => IO.pure(Reply.Refused(Rejection.InvalidRequest))
      case (elapsed, Some(profile)) => resolveReply(profile, resolver, timeouts.request - elapsed)
    }
    reply.subflatMap(encodeReply).flatMap(frame => transfer(timeouts.write)(socket.write(frame))).value
  }

  private def transfer[A](timeout: FiniteDuration)(action: IO[A]): EitherT[IO, BrokerFailure, A] =
    EitherT(attempt(Unavailable)(action).timeoutTo(timeout, IO.pure(Left(TimedOut))))

  private def resolveReply(
    profile: ProfileName,
    resolver: CredentialResolver,
    remaining: FiniteDuration
  ): IO[Reply] = {
    val timedOut = IO.pure(Reply.Refused(Rejection.TimedOut))
    if (remaining <= Duration.Zero) timedOut
    else
      resolver
        .resolve(profile)
        .redeem(
          _ => Reply.Refused(Rejection.ResolutionUnavailable),
          _.fold(failure => Reply.Refused(Rejection.from(failure)), Reply.Granted(_))
        )
        .timeoutTo(remaining, timedOut)
  }

  private def encodeReply(reply: Reply): Either[BrokerFailure, Chunk[Byte]] = {
    def frame(value: Reply) = SocketFraming.encode(BrokerProtocol.encodeReply(value))
    frame(reply).orElse(frame(Reply.Refused(Rejection.ResponseTooLarge))).toRight(InvalidResponse)
  }
}
