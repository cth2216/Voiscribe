package com.cth2216.voiscribe.storage

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class UsageHistoryStore(
    baseDir: File,
    private val lock: ReentrantLock = StorageLock.lock,
) {

    val usageFile: File = File(baseDir, "usage_events.json")
    val historyFile: File = File(baseDir, "history_items.json")
    val ledgerFile: File = File(baseDir, "budget_ledger.json")

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = false
    }

    /** Fail-closed read of all stored usage events (including pre-reset events for Tailscale sync). */
    fun listUsageEvents(): List<UsageEvent> = lock.withLock {
        if (!usageFile.exists()) return@withLock emptyList()
        val raw = runCatching { usageFile.readText(Charsets.UTF_8) }
            .getOrElse { throw StorageCorruptException("사용량 파일을 읽을 수 없습니다.", it) }
        return@withLock runCatching { json.decodeFromString<List<UsageEvent>>(raw) }
            .getOrElse { throw StorageCorruptException("사용량 데이터가 손상되었습니다.", it) }
    }

    /** Dashboard display events: excludes events older than `budget_ledger.statsResetAt`. */
    fun listVisibleUsageEvents(): List<UsageEvent> = lock.withLock {
        val ledger = loadBudgetLedger()
        val all = listUsageEvents()
        val resetAt = ledger.statsResetAt ?: return@withLock all
        all.filterNot { isBeforeReset(it.createdAt, resetAt) }
    }

    private fun saveUsageEvents(events: List<UsageEvent>) {
        AtomicFileWriter.writeText(usageFile, json.encodeToString(events))
    }

    /** Fail-closed read of persistent monthly budget ledger with per-entry validation. */
    fun loadBudgetLedger(): BudgetLedger = lock.withLock {
        if (!ledgerFile.exists()) {
            val events = listUsageEvents()
            val ledger = BudgetLedger()
            for (ev in events) {
                validateUsageEvent(ev)
                ledger.entries[ev.eventId] = BudgetLedgerEntry(ev.monthKey, ev.estimatedCostUsd)
            }
            return@withLock ledger
        }
        val raw = runCatching { ledgerFile.readText(Charsets.UTF_8) }
            .getOrElse { throw StorageCorruptException("예산 원장 파일을 읽을 수 없습니다.", it) }
        val ledger = runCatching { json.decodeFromString<BudgetLedger>(raw) }
            .getOrElse { throw StorageCorruptException("예산 원장 데이터가 손상되었습니다.", it) }
        validateBudgetLedger(ledger)
        return@withLock ledger
    }

    private fun saveBudgetLedger(ledger: BudgetLedger) {
        validateBudgetLedger(ledger)
        AtomicFileWriter.writeText(ledgerFile, json.encodeToString(ledger))
    }

    fun upsertLedgerCost(key: String, monthKey: String, costUsd: Double): Double = lock.withLock {
        if (!isValidMonthKey(monthKey) || !costUsd.isFinite() || costUsd < 0.0 || costUsd > MAX_REASONABLE_EVENT_COST_USD) {
            throw StorageValidationException("유효하지 않은 예산 원장 항목입니다.")
        }
        val ledger = loadBudgetLedger()
        ledger.entries[key] = BudgetLedgerEntry(monthKey, costUsd)
        val spent = ledger.monthlySpentUsd(monthKey)
        saveBudgetLedger(ledger)
        spent
    }

    fun finalizeLedgerCost(
        provisionalKey: String,
        finalEventId: String,
        monthKey: String,
        totalCostUsd: Double,
    ) = lock.withLock {
        if (!isValidMonthKey(monthKey) || !totalCostUsd.isFinite() || totalCostUsd < 0.0 || totalCostUsd > MAX_REASONABLE_EVENT_COST_USD) {
            throw StorageValidationException("유효하지 않은 예산 원장 정산 항목입니다.")
        }
        val ledger = loadBudgetLedger()
        ledger.entries.remove(provisionalKey)
        ledger.entries[finalEventId] = BudgetLedgerEntry(monthKey, totalCostUsd)
        saveBudgetLedger(ledger)
    }

    /**
     * Recalculates per-month remote budget floor (`__remote_sync_floor__:<YYYY-MM>`)
     * from authoritative Windows `monthlyBudgetTotals`. Should be called once AFTER all sync
     * pages have merged so newly fetched historical-month events are never double-counted.
     */
    fun applyRemoteMonthlyBudgetTotals(remoteTotals: Map<String, Double>) = lock.withLock {
        if (remoteTotals.isEmpty()) return@withLock
        for ((monthKey, total) in remoteTotals) {
            if (!isValidMonthKey(monthKey) || !total.isFinite() || total < 0.0 || total > MAX_REASONABLE_LEDGER_TOTAL_USD) {
                throw StorageValidationException("원격 월간 예산 합계 값이 유효하지 않습니다: $monthKey")
            }
        }
        val ledger = loadBudgetLedger()
        var changed = false
        for ((monthKey, remoteTotal) in remoteTotals) {
            val floorKey = "$REMOTE_FLOOR_PREFIX$monthKey"
            val nonFloorLocal = ledger.entries
                .filter { (k, v) -> k != floorKey && v.monthKey == monthKey }
                .values
                .sumOf { it.costUsd }
            val neededFloor = (remoteTotal - nonFloorLocal).coerceAtLeast(0.0)
            val existingFloor = ledger.entries[floorKey]?.costUsd
            if (neededFloor <= 1e-9) {
                if (existingFloor != null) {
                    ledger.entries.remove(floorKey)
                    changed = true
                }
            } else if (existingFloor == null || kotlin.math.abs(neededFloor - existingFloor) > 1e-9) {
                ledger.entries[floorKey] = BudgetLedgerEntry(monthKey, neededFloor)
                changed = true
            }
        }
        if (changed) {
            saveBudgetLedger(ledger)
        }
    }

    fun listHistoryItems(): List<HistoryItem> = lock.withLock {
        if (!historyFile.exists()) return@withLock emptyList()
        val raw = runCatching { historyFile.readText(Charsets.UTF_8) }
            .getOrElse { throw StorageCorruptException("기록 파일을 읽을 수 없습니다.", it) }
        val items = runCatching { json.decodeFromString<List<HistoryItem>>(raw) }
            .getOrElse { throw StorageCorruptException("기록 데이터가 손상되었습니다.", it) }
        items.sortedByDescending { parseTsMillis(it.createdAt) ?: 0L }.take(MAX_HISTORY_ITEMS)
    }

    private fun saveHistoryItems(items: List<HistoryItem>) {
        AtomicFileWriter.writeText(historyFile, json.encodeToString(items))
    }

    fun recordDictation(
        event: UsageEvent,
        historyItem: HistoryItem?,
        saveHistory: Boolean,
    ) = lock.withLock {
        mergeUsageEvents(listOf(event))
        if (saveHistory && historyItem != null) {
            mergeHistoryItems(listOf(historyItem))
        }
    }

    fun mergeUsageEvents(incoming: List<UsageEvent>): Int = lock.withLock {
        for (ev in incoming) {
            validateUsageEvent(ev)
        }
        val ledger = loadBudgetLedger()
        val existing = listUsageEvents()
        val byId = existing.associateBy { it.eventId }.toMutableMap()

        var inserted = 0
        var ledgerChanged = false

        for (ev in incoming) {
            if (!ledger.entries.containsKey(ev.eventId)) {
                ledger.entries[ev.eventId] = BudgetLedgerEntry(ev.monthKey, ev.estimatedCostUsd)
                ledgerChanged = true
            }
            if (!byId.containsKey(ev.eventId)) {
                byId[ev.eventId] = ev
                inserted++
            }
        }

        if (ledgerChanged) {
            saveBudgetLedger(ledger)
        }

        val all = byId.values.sortedByDescending { parseTsMillis(it.createdAt) ?: 0L }
        saveUsageEvents(all)
        inserted
    }

    fun mergeHistoryItems(incoming: List<HistoryItem>): Int = lock.withLock {
        for (item in incoming) {
            validateHistoryItem(item)
        }
        val existing = listHistoryItems()
        val byId = existing.associateBy { it.eventId }.toMutableMap()
        var inserted = 0
        for (item in incoming) {
            if (!byId.containsKey(item.eventId)) {
                byId[item.eventId] = item
                inserted++
            }
        }
        val all = byId.values
            .sortedByDescending { parseTsMillis(it.createdAt) ?: 0L }
            .take(MAX_HISTORY_ITEMS)
        saveHistoryItems(all)
        inserted
    }

    fun deleteHistoryItem(eventId: String): Boolean = lock.withLock {
        val items = listHistoryItems()
        val next = items.filterNot { it.eventId == eventId }
        val removed = next.size != items.size
        if (removed) {
            saveHistoryItems(next)
        }
        removed
    }

    fun clearHistory() = lock.withLock {
        saveHistoryItems(emptyList())
    }

    /**
     * Updates `statsResetAt` display watermark WITHOUT deleting `usage_events.json` or
     * `budget_ledger.entries`, so offline events still sync to Windows and the $10 cap
     * is never bypassed.
     */
    fun resetUsageStats() = lock.withLock {
        val ledger = loadBudgetLedger()
        saveBudgetLedger(ledger.copy(statsResetAt = Instant.now().toString()))
    }

    /** Authoritative monthly spent USD; verifies both `usage_events.json` and `budget_ledger.json` fail-closed. */
    fun monthlyBudgetSpentUsd(monthKey: String): Double = lock.withLock {
        listUsageEvents()
        val ledger = loadBudgetLedger()
        ledger.monthlySpentUsd(monthKey)
    }

    fun monthlyBudgetTotalsMap(): Map<String, Double> = lock.withLock {
        loadBudgetLedger().monthlyTotalsMap()
    }

    /**
     * Selectively recovers corrupt files WITHOUT allowing monthly cap bypass:
     * - If `usage_events.json` is corrupt while `budget_ledger.json` is valid: backs up and resets `usage_events.json`.
     * - If `budget_ledger.json` is corrupt: rebuilds from validated non-empty `usage_events.json` ONLY;
     *   if prior spend cannot be proven (missing/empty/corrupt `usage_events.json`), refuses to reset to
     *   an empty ledger and throws [StorageCorruptException] so fail-closed protection stays active.
     */
    fun recoverCorruptUsageFiles(): List<String> = lock.withLock {
        val stamp = Instant.now().epochSecond
        val backedUp = mutableListOf<String>()
        var usageWasCorrupt = false

        if (usageFile.exists() && runCatching { listUsageEvents().forEach { validateUsageEvent(it) } }.isFailure) {
            usageWasCorrupt = true
            val bakName = "${usageFile.name}.corrupt.$stamp.bak"
            usageFile.renameTo(File(usageFile.parentFile, bakName))
            saveUsageEvents(emptyList())
            backedUp.add(bakName)
        }

        if (ledgerFile.exists()) {
            val ledgerCorrupt = runCatching {
                val parsed = json.decodeFromString<BudgetLedger>(ledgerFile.readText(Charsets.UTF_8))
                validateBudgetLedger(parsed)
            }.isFailure

            if (ledgerCorrupt) {
                val validEvents = if (!usageWasCorrupt && usageFile.exists()) {
                    runCatching {
                        val list = listUsageEvents()
                        list.forEach { validateUsageEvent(it) }
                        list
                    }.getOrNull()
                } else {
                    null
                }

                if (validEvents.isNullOrEmpty()) {
                    throw StorageCorruptException(
                        "유효한 사용량 기록으로 이전 지출을 증명할 수 없어 손상된 예산 원장을 빈 원장으로 초기화하지 않았습니다. 월간 한도 보호를 위해 API 차단을 유지합니다.",
                    )
                }

                val rebuilt = BudgetLedger()
                for (ev in validEvents) {
                    rebuilt.entries[ev.eventId] = BudgetLedgerEntry(ev.monthKey, ev.estimatedCostUsd)
                }
                val bakName = "${ledgerFile.name}.corrupt.$stamp.bak"
                ledgerFile.renameTo(File(ledgerFile.parentFile, bakName))
                saveBudgetLedger(rebuilt)
                backedUp.add(bakName)
            }
        }
        backedUp
    }

    companion object {
        const val MAX_HISTORY_ITEMS = 200
        const val MAX_REASONABLE_EVENT_COST_USD = 10_000.0
        const val MAX_REASONABLE_LEDGER_TOTAL_USD = MAX_REASONABLE_EVENT_COST_USD * 100.0
        const val MAX_REASONABLE_AUDIO_SECS = 86_400.0
        const val MAX_REASONABLE_TOKENS = 100_000_000L
        const val MAX_REASONABLE_WORDS = 10_000_000
        private const val REMOTE_FLOOR_PREFIX = "__remote_sync_floor__:"

        fun currentMonthKey(): String = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM"))

        fun currentDatePrefix(): String = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)

        fun isValidMonthKey(monthKey: String): Boolean {
            if (monthKey.length != 7 || monthKey[4] != '-') return false
            val year = monthKey.substring(0, 4).toIntOrNull() ?: return false
            val month = monthKey.substring(5, 7).toIntOrNull() ?: return false
            return year in 2000..9999 && month in 1..12
        }

        fun parseTsMillis(ts: String): Long? =
            runCatching { OffsetDateTime.parse(ts.trim()).toInstant().toEpochMilli() }.getOrNull()

        fun isBeforeReset(createdAt: String, resetAt: String?): Boolean {
            if (resetAt == null) return false
            val evMs = parseTsMillis(createdAt) ?: return false
            val resetMs = parseTsMillis(resetAt) ?: return false
            return evMs < resetMs
        }

        fun validateBudgetLedger(ledger: BudgetLedger) {
            if (ledger.statsResetAt != null && parseTsMillis(ledger.statsResetAt) == null) {
                throw StorageCorruptException("예산 원장의 statsResetAt 형식이 손상되었습니다.")
            }
            for ((key, entry) in ledger.entries) {
                if (key.isBlank() ||
                    !isValidMonthKey(entry.monthKey) ||
                    !entry.costUsd.isFinite() ||
                    entry.costUsd < 0.0 ||
                    entry.costUsd > MAX_REASONABLE_LEDGER_TOTAL_USD
                ) {
                    throw StorageCorruptException("예산 원장 항목($key)이 손상되어 안전을 위해 차단합니다.")
                }
            }
        }

        fun validateUsageEvent(ev: UsageEvent) {
            if (ev.eventId.trim().isEmpty() || ev.eventId.length > 128) {
                throw StorageValidationException("유효하지 않은 eventId입니다.")
            }
            if (ev.deviceId.trim().isEmpty() || ev.deviceId.length > 128) {
                throw StorageValidationException("유효하지 않은 deviceId입니다.")
            }
            if (parseTsMillis(ev.createdAt) == null) {
                throw StorageValidationException("잘못된 createdAt 형식입니다: ${ev.createdAt}")
            }
            if (!isValidMonthKey(ev.monthKey)) {
                throw StorageValidationException("잘못된 monthKey 형식입니다(YYYY-MM 필요): ${ev.monthKey}")
            }
            if (!ev.estimatedCostUsd.isFinite() || ev.estimatedCostUsd < 0.0 || ev.estimatedCostUsd > MAX_REASONABLE_EVENT_COST_USD) {
                throw StorageValidationException("estimatedCostUsd는 0 이상의 유한한 값이어야 합니다.")
            }
            if (!ev.audioDurationSec.isFinite() || ev.audioDurationSec < 0.0 || ev.audioDurationSec > MAX_REASONABLE_AUDIO_SECS) {
                throw StorageValidationException("audioDurationSec 값이 유효 범위를 벗어났습니다.")
            }
            if (ev.wordCount < 0 || ev.charCount < 0 ||
                ev.sttLatencyMs < 0 || ev.polishLatencyMs < 0 ||
                ev.sttInputTokens < 0 || ev.sttOutputTokens < 0 ||
                ev.polishInputTokens < 0 || ev.polishOutputTokens < 0 ||
                ev.wordCount > MAX_REASONABLE_WORDS ||
                ev.charCount > MAX_REASONABLE_WORDS * 20 ||
                ev.sttInputTokens > MAX_REASONABLE_TOKENS ||
                ev.sttOutputTokens > MAX_REASONABLE_TOKENS ||
                ev.polishInputTokens > MAX_REASONABLE_TOKENS ||
                ev.polishOutputTokens > MAX_REASONABLE_TOKENS
            ) {
                throw StorageValidationException("사용량 토큰/단어 수치가 유효 범위를 벗어났습니다.")
            }
        }

        fun validateHistoryItem(item: HistoryItem) {
            if (item.eventId.trim().isEmpty() || item.eventId.length > 128) {
                throw StorageValidationException("유효하지 않은 history eventId입니다.")
            }
            if (item.deviceId.trim().isEmpty() || item.deviceId.length > 128) {
                throw StorageValidationException("유효하지 않은 history deviceId입니다.")
            }
            if (parseTsMillis(item.createdAt) == null) {
                throw StorageValidationException("잘못된 history createdAt 형식입니다: ${item.createdAt}")
            }
            if (!item.estimatedCostUsd.isFinite() || item.estimatedCostUsd < 0.0 ||
                !item.estimatedCostKrw.isFinite() || item.estimatedCostKrw < 0.0
            ) {
                throw StorageValidationException("history 비용 값이 유효하지 않습니다.")
            }
        }
    }
}
