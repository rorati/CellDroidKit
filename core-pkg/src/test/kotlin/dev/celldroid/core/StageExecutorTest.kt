package dev.celldroid.core

import dev.celldroid.core.service.AtomicCancellationToken
import dev.celldroid.core.service.DirectBufferPipeline
import dev.celldroid.core.service.StageExecutor
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.service.await
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class StageExecutorTest {
    @Test(timeout = 10000)
    fun reusesBoundedDaemonWorkersAcrossScopes() {
        val workers = List(64) {
            StageExecutor("reuse", 1).use { scope -> scope.submit { Thread.currentThread() }.await() }
        }.toSet()
        assertTrue(workers.size <= StageExecutor.MAX_WORKERS)
        assertTrue(workers.all { it.isDaemon && it.name.startsWith("pkg-stage-") })
    }

    @Test(timeout = 10000)
    fun saturatedNestedStagesAndPipelinesDoNotWaitForFreeWorkers() {
        val barrier = CountDownLatch(StageExecutor.MAX_WORKERS)
        StageExecutor("outer", StageExecutor.MAX_WORKERS).use { outer ->
            val futures = List(StageExecutor.MAX_WORKERS) {
                outer.submit {
                    barrier.countDown()
                    check(barrier.await(5, TimeUnit.SECONDS))
                    val values = mutableListOf<Int>()
                    DirectBufferPipeline(16, 2).run(
                        produce = { p ->
                            StageExecutor("inner", 1).use { inner ->
                                repeat(12) { n ->
                                    val batch = p.acquire()
                                    batch.index = inner.submit { inner.submit { n }.await() }.await()
                                    batch.transform = true
                                    batch.length = 1
                                    p.emit(batch)
                                }
                            }
                        },
                        transform = { it.index++ },
                        consume = { values += it.index },
                    )
                    values
                }
            }
            futures.forEach { assertEquals((1..12).toList(), it.await()) }
        }
    }

    @Test(timeout = 10000)
    fun cancellationReleasesPipelineWorkersWaitingForNestedStages() {
        val token = AtomicCancellationToken()
        val failure = runCatching {
            DirectBufferPipeline(16, 2, token).run(
                produce = { pipeline ->
                    StageExecutor("read", 2).use { reads ->
                        repeat(50) { index ->
                            val batch = pipeline.acquire()
                            batch.index = reads.submit { token.throwIfCancelled(); index }.await()
                            pipeline.emit(batch)
                        }
                    }
                },
                transform = {},
                consume = { batch ->
                    if (batch.index == 2) token.cancel()
                    token.throwIfCancelled()
                },
            )
        }
        assertTrue(failure.exceptionOrNull() is TaskCancelledException)
        StageExecutor("after", 1).use { assertEquals(9, it.submit { 9 }.await()) }
    }

    @Test(timeout = 10000)
    fun cancellationAndCloseLeaveRunningWorkAndOtherScopesIntact() {
        val token = AtomicCancellationToken()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stage = StageExecutor("cancel", 1)
        val first = stage.submit {
            started.countDown()
            release.await()
            check(!Thread.currentThread().isInterrupted)
            token.throwIfCancelled()
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        val second = stage.submit { 42 }
        stage.close()
        token.cancel()
        release.countDown()
        assertTrue(runCatching { first.await() }.exceptionOrNull() is TaskCancelledException)
        assertEquals(42, second.await())
        assertTrue(runCatching { stage.submit {} }.exceptionOrNull() is RejectedExecutionException)
        StageExecutor("next", 1).use { assertEquals(7, it.submit { 7 }.await()) }
    }
}
