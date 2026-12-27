package com.scroop.app.repo.scruple

/**
 * Tracks wallets that were asked to close or be deleted but are still in use. Requests can overlap,
 * such as a delete right after a disconnect, so each one is counted until it finishes.
 */
internal class WalletClosing {
    private var closing = 0
    private var deleting = 0

    val isClosing: Boolean @Synchronized get() = closing > 0
    val isDeleting: Boolean @Synchronized get() = deleting > 0

    @Synchronized
    fun begin(delete: Boolean) {
        closing++
        if (delete) deleting++
    }

    @Synchronized
    fun finish(delete: Boolean) {
        closing--
        if (delete) deleting--
    }
}
