package synnks.credenza.credentials.cache

import cats.effect.{ IO, Resource }
import cats.effect.std.CountDownLatch
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.github.iltotore.iron.autoRefine
import munit.CatsEffectSuite

import java.util.concurrent.CancellationException
import scala.concurrent.duration.*

class CaffeineCacheTests extends CatsEffectSuite {
  test("zero capacity is supported and negative capacities fail to compile") {
    assert(compileErrors("CaffeineCache.resource[String, Int]((_, _) => IO.pure(1), -1L)").nonEmpty)
    CaffeineCache.resource[String, Int]((_, _) => IO.pure(1), 0L).use { cache =>
      assertIO(cache.get("role", _ => false), 1)
    }
  }

  List(false, true).foreach { refreshing =>
    test(s"share ${
        if (refreshing) "renewals" else "loads"
      } across cancellation and publish the replacement before returning") {
      TestControl.executeEmbed {
        for {
          started <- IO.deferred[Unit]
          release <- IO.deferred[Unit]
          calls   <- IO.ref(0)
          load     = (key: String, previous: Option[Int]) =>
                       if (key == "other") IO.pure(3)
                       else if (refreshing && previous.isEmpty) IO.pure(1)
                       else calls.update(_ + 1) *> started.complete(()).void *> release.get.as(2)
          _       <- CaffeineCache.resource(load, 16L).use { cache =>
                       for {
                         _          <- cache.get("role", _ => false).void.whenA(refreshing)
                         initiating <- cache.get("role", _ == 1).start
                         _          <- started.get *> initiating.cancel
                         other      <- cache.get("other", _ => false)
                         waiters    <- List.fill(3)(cache.get("role", _ == 1).start).sequence
                         // Virtual time advances only once all runnable waiters have suspended.
                         _          <- IO.sleep(1.millis)
                         _          <- release.complete(())
                         results    <- waiters.traverse(_.joinWithNever)
                         published  <- cache.get("role", _ == 1)
                         count      <- calls.get
                       } yield {
                         assertEquals(other, 3)
                         assertEquals(results, List(2, 2, 2))
                         assertEquals(published, 2)
                         assertEquals(count, 1)
                       }
                     }
        } yield ()
      }
    }

    test(s"shutdown finalizes a pending ${if (refreshing) "renewal" else "load"} before releasing dependencies") {
      TestControl.executeEmbed {
        for {
          started       <- IO.deferred[Unit]
          stopped       <- IO.ref(false)
          load           = (_: String, previous: Option[Int]) =>
                             if (refreshing && previous.isEmpty) IO.pure(1)
                             else (started.complete(()).void *> IO.never[Int]).onCancel(stopped.set(true))
          allocated     <- Resource
                             .make(IO.unit)(_ => stopped.get.map(assert(_)))
                             .flatMap(_ => CaffeineCache.resource(load, 16L))
                             .allocated
          (cache, close) = allocated
          _             <- cache.get("role", _ => false).void.whenA(refreshing)
          waiter        <- cache.get("role", _ == 1).start
          _             <- started.get *> close
          outcome       <- waiter.join
          _             <- interceptIO[CaffeineCache.Closed](cache.get("role", _ => false))
        } yield assert(outcome.isCanceled)
      }
    }
  }

  test("unexpected loader defects are sanitized and a later request can retry immediately") {
    TestControl.executeEmbed {
      for {
        calls <- IO.ref(0)
        load   = (_: String, _: Option[Int]) =>
                   calls.getAndUpdate(_ + 1).flatMap {
                     case 0 => IO.raiseError[Int](new IllegalStateException("synthetic-secret"))
                     case _ => IO.pure(2)
                   }
        _     <- CaffeineCache.resource(load, 16L).use { cache =>
                   for {
                     failure <- interceptIO[CaffeineCache.LoadFailed](cache.get("role", _ => false))
                     result  <- cache.get("role", _ => false)
                   } yield {
                     assertEquals(failure.failureType, classOf[IllegalStateException])
                     assert(!failure.getMessage.contains("synthetic-secret"))
                     assertEquals(failure.getCause, null)
                     assertEquals(result, 2)
                   }
                 }
      } yield ()
    }
  }

  test("a self-canceled loader releases waiters and permits a new attempt") {
    TestControl.executeEmbed {
      for {
        calls <- IO.ref(0)
        load   = (_: String, _: Option[Int]) =>
                   calls.getAndUpdate(_ + 1).flatMap {
                     case 0 => IO.canceled *> IO.never[Int]
                     case _ => IO.pure(2)
                   }
        _     <- CaffeineCache.resource(load, 16L).use { cache =>
                   for {
                     waiter  <- cache.get("role", _ => false).start
                     outcome <- waiter.join
                     result  <- cache.get("role", _ => false)
                   } yield {
                     assert(outcome.isCanceled)
                     assertEquals(result, 2)
                   }
                 }
      } yield ()
    }
  }

  test("a canceled load terminates even when its caller masks cancellation") {
    TestControl.executeEmbed {
      for {
        handled   <- IO.ref(false)
        _         <- CaffeineCache.resource[String, Int]((_, _) => IO.canceled *> IO.pure(0), 16L).use { cache =>
                       val check = interceptIO[CancellationException](cache.get("role", _ => false)) *> handled.set(true)
                       check.uncancelable.start.flatMap(_.join)
                     }
        completed <- handled.get
      } yield assert(completed)
    }
  }

  test("parallel callers share a pending replacement on the real IO runtime") {
    val participants = 64
    for {
      calls    <- IO.ref(0)
      arrivals <- CountDownLatch[IO](participants)
      _        <- CaffeineCache
                    .resource[String, Int](
                      (_, previous) => if (previous.isEmpty) IO.pure(1) else calls.update(_ + 1) *> arrivals.await.as(2),
                      16L
                    )
                    .use { cache =>
                      val resolve = arrivals.release *> cache.get("role", _ == 1)
                      for {
                        _       <- cache.get("role", _ => false)
                        results <- List.fill(participants)(resolve).parSequence
                        total   <- calls.get
                      } yield {
                        assert(results.forall(_ == 2))
                        assertEquals(total, 1)
                      }
                    }
    } yield ()
  }
}
