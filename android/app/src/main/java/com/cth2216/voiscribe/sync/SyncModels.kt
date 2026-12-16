package com.cth2216.voiscribe.sync

import com.cth2216.voiscribe.storage.DictionaryEntry
import com.cth2216.voiscribe.storage.HistoryItem
import com.cth2216.voiscribe.storage.UsageEvent
import kotlinx.serialization.Serializable

/**
 * Exact JSON contract matching `desktop/src-tauri/src/sync/mod.rs`.
 */
@Serializable
data class SyncPageCursor(
    val createdAt: String,
    val eventId: String,
)

@Serializable
data class SyncPayload(
    val schemaVersion: Int = SYNC_SCHEMA_VERSION,
    val deviceId: String,
    val sentAt: String,
    val sinceCreatedAt: String? = null,
    val includeUsage: Boolean = true,
    val includeHistory: Boolean = true,
    val usageBeforeCursor: SyncPageCursor? = null,
    val historyBeforeCursor: SyncPageCursor? = null,
    val truncated: Boolean = false,
    val nextUsageCursor: SyncPageCursor? = null,
    val nextHistoryCursor: SyncPageCursor? = null,
    val monthlyBudgetTotals: Map<String, Double> = emptyMap(),
    val dictionary: List<DictionaryEntry> = emptyList(),
    val usageEvents: List<UsageEvent> = emptyList(),
    val historyItems: List<HistoryItem> = emptyList(),
)

@Serializable
data class SyncHealthResponse(
    val status: String,
    val schemaVersion: Int,
    val deviceId: String,
    val syncHistoryEnabled: Boolean,
    val timestamp: String,
)

data class SyncRunSummary(
    val peerDeviceId: String,
    val pagesFetched: Int,
    val dictionaryInserted: Int,
    val dictionaryUpdated: Int,
    val usageInserted: Int,
    val historyInserted: Int,
    val syncedAt: String,
)

class SyncException(message: String) : Exception(message)

const val SYNC_SCHEMA_VERSION = 1
const val MAX_SYNC_BODY_BYTES = 5 * 1024 * 1024 // 5 MiB request/response safety limit
const val MAX_SYNC_PAGES = 50
