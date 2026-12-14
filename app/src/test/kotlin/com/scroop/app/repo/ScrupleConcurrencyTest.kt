package com.scroop.app.repo

import com.scroop.app.repo.scruple.ScrupleOperationGate
import com.scroop.app.viewmodel.ScrupleKeyTracker
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the concurrent Scruple tip deadlock.
 *
 * UniFFI 0.29's `RustFuture::wake` holds a non-reentrant `std::sync::Mutex<Scheduler>` across
 * invoking the Kotlin continuation callback. Calling two contending `FfiWallet` methods from an
 * immediate dispatcher (`Dispatchers.Main.immediate` on Android Main, or `Dispatchers.Unconfined`)
 * causes the first future's mutex drop to synchronously resume the second coroutine on the same
 * thread, which immediately calls `RustFuture::poll` -> `scheduler.lock()` and deadlocks.
 */
class ScrupleConcurrencyTest {

    /**
     * Models a UniFFI `RustFuture` whose `wake()` holds a non-reentrant scheduler lock across
     * `continuation.resume(...)` and whose `poll()` acquires that same lock immediately upon
     * resumption. On an immediate dispatcher, waking on the same thread re-enters `poll()` while
     * `schedulerLock` is still held and fails immediately (mirroring the native deadlock).
     */
    private class SimulatedUniffiFuture {
        private val schedulerLock = Semaphore(1)
        private val waiter = AtomicReference<(() -> Unit)?>(null)
        private val ready = AtomicInteger(0)

        suspend fun await() {
            while (true) {
                check(schedulerLock.tryAcquire()) {
                    "Deadlock: RustFuture::poll re-entered scheduler lock while held by RustFuture::wake!"
                }
                val isReady = ready.get() != 0
                schedulerLock.release()
                if (isReady) return

                suspendCancellableCoroutine<Unit> { cont ->
                    waiter.set {
                        // Hold non-reentrant scheduler lock across continuation.resume(),
                        // matching uniffi_core 0.29's RustFuture::wake -> Scheduler::wake.
                        check(schedulerLock.tryAcquire()) {
                            "Scheduler lock already held during wake"
                        }
                        try {
                            cont.resume(Unit)
                        } finally {
                            schedulerLock.release()
                        }
                    }
                    if (ready.get() != 0) {
                        waiter.getAndSet(null)?.invoke()
                    }
                }
            }
        }

        fun completeAndWakeInline() {
            ready.set(1)
            waiter.getAndSet(null)?.invoke()
        }
    }

    @Test
    fun `unprotected immediate dispatcher reproduces UniFFI wake-poll re-entrancy deadlock`() = runBlocking {
        val future = SimulatedUniffiFuture()
        val reentrancyError = AtomicReference<Throwable?>(null)

        val job = async(Dispatchers.Unconfined) {
            try {
                future.await()
            } catch (t: Throwable) {
                reentrancyError.set(t)
            }
        }
        // Wake inline on the calling thread, just like FfiWallet dropping its tokio::sync::Mutex
        // guard on Android's Main thread while a second tip waits on the mutex.
        future.completeAndWakeInline()
        job.await()

        assertTrue(
            "Expected re-entrant scheduler lock failure on immediate dispatcher",
            reentrancyError.get() is IllegalStateException
        )
    }

    @Test
    fun `ScrupleOperationGate switches off immediate dispatcher and avoids wake-poll deadlock`() = runBlocking {
        val gate = ScrupleOperationGate(Dispatchers.IO)
        val future = SimulatedUniffiFuture()
        val entered = CompletableDeferred<Unit>()

        withTimeout(5_000L) {
            val job = async(Dispatchers.Unconfined) {
                gate.run {
                    entered.complete(Unit)
                    future.await()
                    "ok"
                }
            }
            entered.await()
            // Give future.await() a moment to suspend and install its waiter.
            delay(20L)
            future.completeAndWakeInline()
            assertEquals("ok", job.await())
        }
    }

    @Test
    fun `ScrupleOperationGate serializes concurrent tips launched before the first finishes`() = runBlocking {
        val gate = ScrupleOperationGate(Dispatchers.IO)
        val activeCount = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val allowFirstToFinish = CompletableDeferred<Unit>()

        withTimeout(5_000L) {
            withContext(Dispatchers.Unconfined) {
                coroutineScope {
                    val tip1 = async {
                        gate.run {
                            val active = activeCount.incrementAndGet()
                            maxConcurrent.accumulateAndGet(active, ::maxOf)
                            firstStarted.complete(Unit)
                            allowFirstToFinish.await()
                            activeCount.decrementAndGet()
                            "tip-1"
                        }
                    }

                    firstStarted.await()

                    // Launch 5 more tips while tip-1 is still in flight.
                    val others = (2..6).map { idx ->
                        async {
                            gate.run {
                                val active = activeCount.incrementAndGet()
                                maxConcurrent.accumulateAndGet(active, ::maxOf)
                                delay(10L)
                                activeCount.decrementAndGet()
                                "tip-$idx"
                            }
                        }
                    }

                    delay(30L)
                    assertEquals(1, maxConcurrent.get())
                    allowFirstToFinish.complete(Unit)

                    val results = (listOf(tip1) + others).awaitAll()
                    assertEquals(listOf("tip-1", "tip-2", "tip-3", "tip-4", "tip-5", "tip-6"), results)
                    assertEquals(1, maxConcurrent.get())
                    assertEquals(0, activeCount.get())
                }
            }
        }
    }

    @Test
    fun `ScrupleKeyTracker reference-counts overlapping tips on the same target`() {
        val tracker = ScrupleKeyTracker()
        assertEquals(emptySet<String>(), tracker.activeKeys.value)

        tracker.acquire("note-a")
        tracker.acquire("note-b")
        tracker.acquire("note-a")
        assertEquals(setOf("note-a", "note-b"), tracker.activeKeys.value)

        // First completion on note-a must keep note-a active while second is still running.
        tracker.release("note-a")
        assertTrue("note-a" in tracker.activeKeys.value)
        assertTrue("note-b" in tracker.activeKeys.value)

        tracker.release("note-a")
        assertFalse("note-a" in tracker.activeKeys.value)
        assertEquals(setOf("note-b"), tracker.activeKeys.value)

        tracker.release("note-b")
        assertEquals(emptySet<String>(), tracker.activeKeys.value)

        // Extra release is a safe no-op.
        tracker.release("note-b")
        assertEquals(emptySet<String>(), tracker.activeKeys.value)
    }
}
