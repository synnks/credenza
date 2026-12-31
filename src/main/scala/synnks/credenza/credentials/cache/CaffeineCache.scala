package synnks.credenza.credentials.cache

import cats.effect.{ IO, Ref, Resource }
import cats.effect.std.{ Mutex, Supervisor }
import cats.syntax.all.*
import com.github.benmanes.caffeine.cache.{ AsyncCache, Caffeine }
import io.github.iltotore.iron.:|
import io.github.iltotore.iron.constraint.numeric.Positive0

import java.util.concurrent.{ CancellationException, CompletableFuture, Future }
import scala.jdk.CollectionConverters.*

final private[cache] class CaffeineCache[K, V] private (
  underlying: AsyncCache[K, V],
  load: (K, Option[V]) => IO[V],
  admission: Mutex[IO],
  closed: Ref[IO, Boolean],
  supervisor: Supervisor[IO]
) {
  import CaffeineCache.*

  def get(key: K, refreshWhen: V => Boolean): IO[V] = {
    val lookup = closed.get.flatMap(IO.raiseWhen(_)(new Closed)) *>
      select(key, refreshWhen).flatMap {
        case Selection.Reuse(future)          => IO.pure(future)
        case Selection.Load(future, previous) => start(future, IO.defer(load(key, previous))).as(future)
      }
    admission.lock.surround(lookup.uncancelable).flatMap(await)
  }

  private def select(key: K, refreshWhen: V => Boolean): IO[Selection[V]] = IO.delay {
    val replacement = new CompletableFuture[V]
    var previous    = Option.empty[V]
    val selected    = underlying
      .asMap()
      .compute(
        key,
        (_, current) =>
          Option(current) match {
            case None         => replacement
            case Some(future) =>
              future.state() match {
                case Future.State.RUNNING                         => future
                case Future.State.FAILED | Future.State.CANCELLED => replacement
                case Future.State.SUCCESS                         =>
                  val value = future.resultNow()
                  if (refreshWhen(value)) {
                    previous = Some(value)
                    replacement
                  } else future
              }
          }
      )
    if (selected eq replacement) Selection.Load(replacement, previous)
    else Selection.Reuse(selected)
  }

  private def start(future: CompletableFuture[V], action: IO[V]): IO[Unit] =
    IO.deferred[Unit].flatMap { ready =>
      val publish = action.redeemWith(
        error => IO(future.completeExceptionally(new LoadFailed(error.getClass))).void,
        value => IO(future.complete(value)).void
      )
      // Admission remains held until the worker has installed its cancellation finalizer.
      val worker  = (ready.complete(()).void *> publish).onCancel(IO(future.cancel(false)).void)
      (supervisor.supervise(worker) *> ready.get)
        .handleErrorWith(error => IO(future.completeExceptionally(new LoadFailed(error.getClass))).void)
    }

  private def stop: IO[Unit] =
    admission.lock.surround(
      closed.set(true) *> IO.delay(underlying.asMap().values().asScala.foreach(_.cancel(false)))
    )
}

private[cache] object CaffeineCache {
  final class LoadFailed(val failureType: Class[? <: Throwable])
      extends RuntimeException(s"Cache loading failed (${failureType.getName}).")

  final class Closed extends IllegalStateException("The credential cache is closed.")

  private enum Selection[V] {
    case Reuse(future: CompletableFuture[V])
    case Load(future: CompletableFuture[V], previous: Option[V])
  }

  def resource[K, V](load: (K, Option[V]) => IO[V], maximumSize: Long :| Positive0): Resource[IO, CaffeineCache[K, V]] =
    for {
      context    <- Resource.executionContext[IO]
      underlying <-
        Resource.make(IO.delay {
          Caffeine.newBuilder().maximumSize(maximumSize).executor(task => context.execute(task)).buildAsync[K, V]()
        })(cache => IO.delay(cache.asMap().clear()))
      supervisor <- Supervisor[IO](await = false)
      admission  <- Mutex[IO].toResource
      closed     <- IO.ref(false).toResource
      cache      <- Resource.make(IO.pure(new CaffeineCache(underlying, load, admission, closed, supervisor)))(_.stop)
    } yield cache

  private def await[A](future: CompletableFuture[A]): IO[A] =
    // A dependent future belongs to the caller; the mapped future belongs to the cache.
    IO.fromCompletableFuture(IO.delay(future.copy())).recoverWith { case _: CancellationException =>
      IO.canceled *> IO.raiseError(new CancellationException("Cache loading was canceled."))
    }
}
