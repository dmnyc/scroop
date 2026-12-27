package com.scroop.app.viewmodel

import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletJobsTest {

    private val log = Collections.synchronizedList(mutableListOf<String>())

    private fun test(block: suspend (CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        try {
            withTimeout(5_000) { block(scope) }
        } finally {
            scope.cancel()
        }
    }

    /** A job that, like a mint request, only stops at [release] after being canceled. */
    private suspend fun slowToStop(scope: CoroutineScope, release: CompletableDeferred<Unit>): Job {
        val started = CompletableDeferred<Unit>()
        val job = scope.launch {
            try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { release.await() }
                log.add("first stopped")
            }
        }
        started.await()
        job.cancel()
        return job
    }

    @Test
    fun `a canceled restore still waits for the one before it`() = test { scope ->
        val release = CompletableDeferred<Unit>()
        val first = slowToStop(scope, release)
        val second = scope.launchAfter(first) { log.add("second ran") }
        second.cancel()
        val third = scope.launchAfter(second) { log.add("third ran") }

        delay(50)
        assertFalse(second.isCompleted)
        assertTrue(log.isEmpty())

        release.complete(Unit)
        third.join()
        assertEquals(listOf("first stopped", "third ran"), log.toList())
    }

    @Test
    fun `deleting waits for a running restore, and creating waits for the delete`() = test { scope ->
        val release = CompletableDeferred<Unit>()
        val restore = slowToStop(scope, release)
        val delete = scope.launchCleanupAfter(null, restore) { log.add("deleted") }
        val create = scope.launchAfter(null, delete) { log.add("created") }

        delay(50)
        assertTrue(log.isEmpty())

        release.complete(Unit)
        create.join()
        assertEquals(listOf("first stopped", "deleted", "created"), log.toList())
    }

    @Test
    fun `deleting finishes even if its scope is canceled while waiting`() = test { scope ->
        val release = CompletableDeferred<Unit>()
        val restore = slowToStop(scope, release)
        val deleted = AtomicBoolean(false)
        val delete = scope.launchCleanupAfter(restore) {
            delay(1)
            deleted.set(true)
        }
        scope.cancel()
        release.complete(Unit)
        delete.join()
        assertTrue(deleted.get())
    }

    @Test
    fun `with nothing to wait for it runs right away`() = test { scope ->
        scope.launchAfter(null, null) { log.add("ran") }
        assertEquals(listOf("ran"), log.toList())
    }
}
