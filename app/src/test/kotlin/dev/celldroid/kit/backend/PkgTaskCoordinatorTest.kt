package dev.celldroid.kit.backend

import dev.celldroid.kit.data.InMemoryPkgPreferencesStore
import dev.celldroid.kit.model.PkgTaskState
import dev.celldroid.kit.model.PkgTaskUi
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.core.service.TaskCancelledException
import dev.celldroid.core.service.TaskProgress
import dev.celldroid.core.service.TaskStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PkgTaskCoordinatorTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = InMemoryPkgPreferencesStore()

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun runsTasksSequentiallyInFifoOrder() = runBlocking {
        val coordinator = PkgTaskCoordinator(scope, store)
        val order = Collections.synchronizedList(mutableListOf<Int>())
        val running = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val deferreds = (1..5).map { i ->
            coordinator.enqueue(title = "Tarefa $i", stage = TaskStage.PACKING) { _, _ ->
                val now = running.incrementAndGet()
                maxConcurrent.updateAndGet { maxOf(it, now) }
                Thread.sleep(30)
                order += i
                running.decrementAndGet()
                i * 10
            }
        }
        val results = withTimeout(10_000) { deferreds.map { it.await() } }
        assertEquals(listOf(10, 20, 30, 40, 50), results)
        assertEquals(listOf(1, 2, 3, 4, 5), order)
        assertEquals(1, maxConcurrent.get())
        assertNull(coordinator.activeTask.value)
        assertEquals(0, coordinator.queuedCount.value)
        val history = store.taskHistory.value
        assertEquals(5, history.size)
        assertEquals(listOf("Tarefa 5", "Tarefa 4", "Tarefa 3", "Tarefa 2", "Tarefa 1"), history.map { it.title })
        assertTrue(history.all { it.state == PkgTaskState.COMPLETED })
    }

    @Test
    fun progressUpdatesActiveTaskSpeedAndEta() = runBlocking {
        val time = AtomicLong(0L)
        val coordinator = PkgTaskCoordinator(scope, store, clock = { time.get() }, callbackThrottleMillis = 0L)
        val callbacks = Collections.synchronizedList(mutableListOf<PkgTaskUi?>())
        coordinator.onActiveTaskChanged = { callbacks += it }
        val mb = 1024L * 1024L

        val observed = coordinator.run(title = "Empacotar", detail = "pasta", stage = TaskStage.PREPARING, totalBytes = 10 * mb) { listener, _ ->
            time.set(1_000)
            listener.onProgress(TaskProgress(TaskStage.PACKING, 2 * mb, 10 * mb, "USRDIR/EBOOT.BIN", 1, 4))
            val first = coordinator.activeTask.value!!
            val firstMetrics = coordinator.activeMetrics.value!!
            time.set(2_000)
            listener.onProgress(TaskProgress(TaskStage.PACKING, 4 * mb, 10 * mb, "USRDIR/DATA.BIN", 2, 4))
            Triple(first, firstMetrics, coordinator.activeTask.value!! to coordinator.activeMetrics.value!!)
        }
        val (first, firstMetrics, second) = observed
        assertEquals(TaskStage.PACKING, first.stage)
        assertEquals(2 * mb, first.bytesProcessed)
        assertEquals(0.2f, first.progressFraction, 0.001f)
        assertEquals(2.0f, first.speedMbPerSec, 0.01f)
        assertEquals("USRDIR/EBOOT.BIN", firstMetrics.currentItem)
        assertEquals(4L, firstMetrics.etaSeconds)

        val (task2, metrics2) = second
        assertEquals(4 * mb, task2.bytesProcessed)
        assertEquals(2.0f, task2.speedMbPerSec, 0.01f)
        assertEquals(3L, metrics2.etaSeconds)
        assertEquals(2, metrics2.itemsProcessed)

        assertTrue(callbacks.size >= 4)
        assertEquals(PkgTaskState.RUNNING, callbacks.first()?.state)
        assertNull(callbacks.last())
        val finished = store.taskHistory.value.single()
        assertEquals(PkgTaskState.COMPLETED, finished.state)
        assertEquals(10 * mb, finished.bytesProcessed)
        assertEquals(2_000L, finished.durationMillis)
    }

    @Test
    fun localizedCancellationAndFailureMessagesSupportEs() = runBlocking {
        val prev = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale("es"))
            val coordinator = PkgTaskCoordinator(scope, store)
            try {
                coordinator.run(title = "Tarea ES") { _, _ -> throw TaskCancelledException() }
                fail("Expected TaskCancelledException")
            } catch (_: TaskCancelledException) {
            }
            assertEquals("Operación cancelada por el usuario", store.taskHistory.value.first().detail)
        } finally {
            java.util.Locale.setDefault(prev)
        }
    }

    @Test
    fun cancelActiveTaskThrowsTaskCancelledAndRecordsHistory() = runBlocking {
        val coordinator = PkgTaskCoordinator(scope, store)
        val started = CompletableDeferred<Unit>()
        val sawToken = AtomicInteger(0)
        val blocking = coordinator.enqueue(title = "Extrair", stage = TaskStage.UNPACKING) { _, token ->
            started.complete(Unit)
            while (true) {
                if (token.isCancelled) sawToken.incrementAndGet()
                token.throwIfCancelled()
                Thread.sleep(5)
            }
            @Suppress("UNREACHABLE_CODE")
            Unit
        }
        val next = coordinator.enqueue(title = "Seguinte") { _, _ -> "ok" }
        withTimeout(5_000) { started.await() }
        assertNotNull(coordinator.activeTask.value)
        assertTrue(coordinator.cancelActiveTask())
        try {
            withTimeout(5_000) { blocking.await() }
            fail("Esperava TaskCancelledException")
        } catch (e: TaskCancelledException) {
            // esperado
        }
        assertEquals(1, sawToken.get())
        assertEquals("ok", withTimeout(5_000) { next.await() })
        val history = store.taskHistory.value
        assertEquals(PkgTaskState.COMPLETED, history[0].state)
        assertEquals(PkgTaskState.CANCELLED, history[1].state)
        assertEquals("Extrair", history[1].title)
        assertTrue(!coordinator.cancelActiveTask())
    }

    @Test
    fun cooperativeCancellationFromCoreAndFailuresAreRecorded() = runBlocking {
        val coordinator = PkgTaskCoordinator(scope, store)
        try {
            coordinator.run(title = "Cancelada pelo núcleo") { _, _ -> throw TaskCancelledException() }
            fail("Esperava TaskCancelledException")
        } catch (_: TaskCancelledException) {
        }
        try {
            coordinator.run(title = "Com falha") { _, _ -> throw IllegalArgumentException("Pasta inválida") }
            fail("Esperava IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("Pasta inválida", e.message)
        }
        val history = store.taskHistory.value
        assertEquals(PkgTaskState.FAILED, history[0].state)
        assertEquals("Pasta inválida", history[0].detail)
        assertEquals(PkgTaskState.CANCELLED, history[1].state)
    }

    @Test
    fun uiProgressThrottleCoalescesRapidTicksButEmitsStageAndCompletionImmediately() = runBlocking {
        val time = AtomicLong(1_000L)
        val coordinator = PkgTaskCoordinator(
            scope = scope,
            preferencesStore = store,
            clock = { time.get() },
            callbackThrottleMillis = 0L,
            uiProgressThrottleMillis = 66L,
        )
        coordinator.run(title = "Teste Throttle", detail = "blocos", stage = TaskStage.PREPARING, totalBytes = 1_000L) { listener, _ ->
            time.set(1_010L)
            listener.onProgress(TaskProgress(TaskStage.PACKING, 100L, 1_000L, "a", 1, 10))
            assertEquals(100L, coordinator.activeTask.value?.bytesProcessed)

            time.set(1_030L)
            listener.onProgress(TaskProgress(TaskStage.PACKING, 200L, 1_000L, "b", 2, 10))
            assertEquals(100L, coordinator.activeTask.value?.bytesProcessed)

            time.set(1_040L)
            listener.onProgress(TaskProgress(TaskStage.VERIFYING, 300L, 1_000L, "c", 3, 10))
            assertEquals(TaskStage.VERIFYING, coordinator.activeTask.value?.stage)
            assertEquals(300L, coordinator.activeTask.value?.bytesProcessed)

            time.set(1_060L)
            listener.onProgress(TaskProgress(TaskStage.VERIFYING, 400L, 1_000L, "c2", 4, 10))
            assertEquals(300L, coordinator.activeTask.value?.bytesProcessed)

            time.set(1_110L)
            listener.onProgress(TaskProgress(TaskStage.VERIFYING, 600L, 1_000L, "d", 6, 10))
            assertEquals(600L, coordinator.activeTask.value?.bytesProcessed)

            time.set(1_120L)
            listener.onProgress(TaskProgress(TaskStage.VERIFYING, 1_000L, 1_000L, "e", 10, 10))
            assertEquals(1_000L, coordinator.activeTask.value?.bytesProcessed)
        }
    }

    @Test
    fun cancellationAtInitialPublicationPreventsOpeningResources() = runBlocking {
        val coordinator = PkgTaskCoordinator(scope, store)
        val opened = AtomicInteger()
        val cancelled = CompletableDeferred<Boolean>()
        coordinator.onActiveTaskChanged = { task ->
            if (task != null) cancelled.complete(coordinator.cancelActiveTask())
        }
        val result = coordinator.enqueue("Cancelar imediatamente") { _, _ -> opened.incrementAndGet() }
        withTimeout(5_000) {
            assertTrue(cancelled.await())
            assertTrue(runCatching { result.await() }.exceptionOrNull() is TaskCancelledException)
        }
        assertEquals(0, opened.get())
        assertEquals(PkgTaskState.CANCELLED, store.taskHistory.value.single().state)
    }

    @Test
    fun shutdownDrainsTheQueueAndRejectsNewWork() = runBlocking {
        val coordinator = PkgTaskCoordinator(scope, store)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val active = coordinator.enqueue("Ativa") { _, _ ->
            started.complete(Unit)
            gate.await()
        }
        withTimeout(5_000) { started.await() }
        val executed = AtomicInteger()
        val pending = List(10) { coordinator.enqueue("Pendente") { _, _ -> executed.incrementAndGet() } }
        coordinator.shutdown()
        coordinator.shutdown()
        withTimeout(5_000) {
            pending.forEach { it.join() }
            active.join()
            val rejected = coordinator.enqueue("Depois") { _, _ -> executed.incrementAndGet() }
            assertTrue(runCatching { rejected.await() }.exceptionOrNull() is IllegalStateException)
        }
        assertTrue(pending.all { it.isCancelled })
        assertEquals(0, executed.get())
        assertEquals(0, coordinator.queuedCount.value)
        assertNull(coordinator.activeTask.value)
    }
}
