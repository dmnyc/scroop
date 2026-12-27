package com.scroop.app.viewmodel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs [block] once every job in [previous] has stopped.
 *
 * Canceling the new job doesn't cut the wait short. It only completes after the earlier ones have,
 * so waiting for the newest job is enough to know that nothing older is still using the wallet.
 * It starts undispatched because a job canceled before its first dispatch would never wait at all.
 */
internal fun CoroutineScope.launchAfter(vararg previous: Job?, block: suspend CoroutineScope.() -> Unit): Job =
    launch(start = CoroutineStart.UNDISPATCHED) {
        joinAllNonCancellable(*previous)
        ensureActive()
        block()
    }

/** Like [launchAfter], but [block] always runs to the end, even if the scope is canceled. */
internal fun CoroutineScope.launchCleanupAfter(vararg previous: Job?, block: suspend () -> Unit): Job =
    launch(start = CoroutineStart.UNDISPATCHED) {
        withContext(NonCancellable) {
            previous.forEach { it?.join() }
            block()
        }
    }

/** Waits for every job in [previous], even when the caller is canceled meanwhile. */
internal suspend fun joinAllNonCancellable(vararg previous: Job?) {
    withContext(NonCancellable) { previous.forEach { it?.join() } }
}
