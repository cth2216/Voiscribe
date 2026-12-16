package com.cth2216.voiscribe.storage

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Process-wide reentrant lock serializing all storage read-modify-write operations
 * across DictionaryStore, UsageHistoryStore, DictationPipeline, TailscaleSyncClient, and UI actions.
 */
object StorageLock {
    val lock: ReentrantLock = ReentrantLock(true)

    inline fun <T> withLock(block: () -> T): T = lock.withLock(block)
}
