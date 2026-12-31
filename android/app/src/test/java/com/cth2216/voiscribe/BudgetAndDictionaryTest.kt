package com.cth2216.voiscribe

import com.cth2216.voiscribe.budget.BudgetExceededException
import com.cth2216.voiscribe.budget.BudgetGuard
import com.cth2216.voiscribe.budget.BudgetLevel
import com.cth2216.voiscribe.budget.PricingTable
import com.cth2216.voiscribe.storage.DictionaryEntry
import com.cth2216.voiscribe.storage.DictionaryImportMode
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.StorageCorruptException
import com.cth2216.voiscribe.storage.StorageValidationException
import com.cth2216.voiscribe.storage.UsageEvent
import com.cth2216.voiscribe.storage.UsageHistoryStore
import com.cth2216.voiscribe.ui.readBoundedUtf8
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BudgetAndDictionaryTest {

    private fun sampleEvent(id: String, month: String, createdAt: String, cost: Double, words: Int = 10) =
        UsageEvent(
            eventId = id,
            deviceId = "dev-1",
            createdAt = createdAt,
            monthKey = month,
            platform = "android",
            mode = "light",
            model = "gemini-3.8-flash",
            wordCount = words,
            charCount = words * 3,
            audioDurationSec = 5.0,
            sttLatencyMs = 300,
            polishLatencyMs = 200,
            sttInputTokens = 1000,
            sttOutputTokens = 100,
            polishInputTokens = 200,
            polishOutputTokens = 50,
            estimatedCostUsd = cost,
            status = "ok",
        )

    @Test
    fun budgetWarnsAt8UsdBlocksAt10UsdAndRespectsRemoteMonthlyTotals() {
        val dir = Files.createTempDirectory("voiscribe_budget_test").toFile()
        try {
            val store = UsageHistoryStore(dir)
            // Windows synced $6.00 (even if Windows cleared display events)
            store.applyRemoteMonthlyBudgetTotals(mapOf("2026-12" to 6.0))
            // Idempotent re-apply must not double-count
            store.applyRemoteMonthlyBudgetTotals(mapOf("2026-12" to 6.0))
            assertEquals(6.0, store.monthlyBudgetSpentUsd("2026-12"), 1e-6)

            // Android adds $2.20 offline -> combined $8.20 (>= $8.00 warning)
            store.mergeUsageEvents(listOf(sampleEvent("and-1", "2026-12", "2026-12-16T02:00:00Z", 2.2)))
            val warnStatus = BudgetGuard.checkStoreBudgetFailClosed(store, "2026-12", 10.0, 80)
            assertEquals(BudgetLevel.WARNING, warnStatus.level)
            assertTrue(warnStatus.message!!.contains("80%"))

            // Android adds $1.90 -> combined $10.10 -> blocked
            store.mergeUsageEvents(listOf(sampleEvent("and-2", "2026-12", "2026-12-16T03:00:00Z", 1.9)))
            try {
                BudgetGuard.checkStoreBudgetFailClosed(store, "2026-12", 10.0, 80)
                fail("Expected BudgetExceededException at $10.10")
            } catch (e: BudgetExceededException) {
                assertTrue(e.message!!.contains("$10.00"))
            }

            // Resetting dashboard stats must preserve unsynced usage_events AND never bypass budget ledger
            store.resetUsageStats()
            assertTrue("Visible dashboard events should be cleared", store.listVisibleUsageEvents().isEmpty())
            assertEquals("Unsynced usage_events must be preserved for Tailscale sync", 2, store.listUsageEvents().size)
            assertEquals(10.1, store.monthlyBudgetSpentUsd("2026-12"), 1e-6)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptLedgerRejectsNegativeEntryAndRefusesEmptyResetRecovery() {
        val dir = Files.createTempDirectory("voiscribe_ledger_guard_test").toFile()
        try {
            val store = UsageHistoryStore(dir)
            // 1. Negative entry inside budget_ledger.json must fail closed
            store.ledgerFile.writeText("""{"entries":{"bad":{"monthKey":"2026-12","costUsd":-5.0}}}""")
            try {
                store.loadBudgetLedger()
                fail("Negative ledger cost must throw StorageCorruptException")
            } catch (_: StorageCorruptException) {
                // expected
            }

            // 2. Corrupt ledger with NO valid usage_events must NOT reset to empty ledger (no cap bypass)
            try {
                store.recoverCorruptUsageFiles()
                fail("Must refuse to reset corrupt ledger when usage_events cannot prove prior spend")
            } catch (_: StorageCorruptException) {
                // expected
            }
            assertTrue("Corrupt ledger remains blocked fail-closed", runCatching { store.loadBudgetLedger() }.isFailure)

            // 3. Even when valid usage_events exist, corrupt budget_ledger.json stays fail-closed
            //    so __remote_sync_floor__ and provisional spend are never silently dropped
            store.usageFile.writeText(
                """[{"eventId":"ev-1","deviceId":"d1","createdAt":"2026-12-16T01:00:00Z","monthKey":"2026-12","platform":"android","mode":"light","model":"gemini-3.8-flash","wordCount":5,"charCount":15,"audioDurationSec":2.0,"sttLatencyMs":100,"polishLatencyMs":50,"sttInputTokens":100,"sttOutputTokens":10,"polishInputTokens":50,"polishOutputTokens":10,"estimatedCostUsd":4.25,"status":"ok"}]""",
            )
            try {
                store.recoverCorruptUsageFiles()
                fail("Corrupt budget_ledger.json must remain fail-closed even when usage_events exists")
            } catch (_: StorageCorruptException) {
                // expected
            }
            assertTrue(runCatching { store.loadBudgetLedger() }.isFailure)

            // 4. Streaming 2MiB reader rejects oversized SAF input
            val oversized = ByteArray(1024) { 'a'.code.toByte() }
            try {
                readBoundedUtf8(ByteArrayInputStream(oversized), maxBytes = 512)
                fail("Should reject stream exceeding maxBytes")
            } catch (_: StorageValidationException) {
                // expected
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptUsageFileFailsClosedAndSelectiveRecoveryPreservesLedger() {
        val dir = Files.createTempDirectory("voiscribe_corrupt_test").toFile()
        try {
            val store = UsageHistoryStore(dir)
            store.mergeUsageEvents(listOf(sampleEvent("e1", "2026-12", "2026-12-17T01:00:00Z", 3.5)))

            // Corrupt usage_events.json while ledger remains valid
            store.usageFile.writeText("{corrupt json")
            try {
                BudgetGuard.checkStoreBudgetFailClosed(store, "2026-12", 10.0, 80)
                fail("Corrupt usage file must fail closed")
            } catch (_: BudgetExceededException) {
                // expected
            }

            val backups = store.recoverCorruptUsageFiles()
            assertEquals(1, backups.size)
            assertTrue(backups[0].startsWith("usage_events.json.corrupt."))
            assertEquals(3.5, store.monthlyBudgetSpentUsd("2026-12"), 1e-6)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rejectsNegativeNaNAndInvalidMonthKeyUsageEvents() {
        val dir = Files.createTempDirectory("voiscribe_validation_test").toFile()
        try {
            val store = UsageHistoryStore(dir)
            for (bad in listOf(
                sampleEvent("neg", "2026-12", "2026-12-17T01:00:00Z", -0.5),
                sampleEvent("nan", "2026-12", "2026-12-17T01:00:00Z", Double.NaN),
                sampleEvent("inf", "2026-12", "2026-12-17T01:00:00Z", Double.POSITIVE_INFINITY),
                sampleEvent("mon", "2026-13", "2026-12-17T01:00:00Z", 0.1),
            )) {
                try {
                    store.mergeUsageEvents(listOf(bad))
                    fail("Should have rejected invalid event ${bad.eventId}")
                } catch (_: StorageValidationException) {
                    // expected
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pricingTableAppliesDateEffectiveSchedule() {
        val decCost = PricingTable.estimateCostUsd(
            modelId = "gemini-3.8-flash",
            inputTokens = 1_000_000,
            outputTokens = 1_000_000,
            date = LocalDate.of(2026, 12, 17),
        )
        assertEquals(0.75 + 3.75, decCost, 1e-6)

        val janCost = PricingTable.estimateCostUsd(
            modelId = "gemini-3.8-flash",
            inputTokens = 1_000_000,
            outputTokens = 1_000_000,
            date = LocalDate.of(2027, 1, 15),
        )
        assertEquals(1.50 + 7.50, janCost, 1e-6)
    }

    @Test
    fun audioPricingAppliesUnitAndMinimum() {
        val date = LocalDate.of(2027, 1, 1)
        listOf(
            Triple("groq/whisper-large-v3-turbo", 3600.0, 0.04),
            Triple("groq/whisper-large-v3-turbo", 1.0, 0.04 * 10.0 / 3600.0),
            Triple("openai/gpt-transcribe", 60.0, 0.0045),
            Triple("openai/whisper-1", 30.0, 0.003),
            Triple("local/tinyasr-ko", 600.0, 0.0),
            Triple("gemini-transcribe-1", 600.0, 0.0),
        ).forEach { (model, sec, usd) ->
            assertEquals(model, usd, PricingTable.estimateAudioCostUsd(model, sec, date), 1e-9)
        }
    }

    @Test
    fun dictionaryLwwTieFavorsDeletionAndV1JsonImportExportWorks() {
        val dir = Files.createTempDirectory("voiscribe_dict_test").toFile()
        try {
            val store = DictionaryStore(File(dir, "dictionary.json"))
            val active = DictionaryEntry(
                id = "tie-1",
                term = "voiscribe",
                aliases = listOf("보이스크라이브"),
                category = "app",
                note = "소문자 유지",
                updatedAt = "2026-12-17T05:00:00Z",
                deletedAt = null,
            )
            val deletedTie = active.copy(deletedAt = "2026-12-17T05:00:00Z")

            store.mergeEntries(listOf(active))
            store.mergeEntries(listOf(deletedTie))
            assertTrue(store.listActive().isEmpty())

            // Re-merging active with equal timestamp must NOT resurrect deleted entry
            val rep = store.mergeEntries(listOf(active))
            assertEquals(1, rep.skipped)
            assertTrue(store.listActive().isEmpty())

            // PLAN 7.1 JSON import (without per-entry updatedAt) + export round-trip
            val plan71 = """
                {
                  "schemaVersion": 1,
                  "updatedAt": "2026-12-17T06:00:00Z",
                  "entries": [
                    {
                      "id": "e-1",
                      "term": "Tailscale",
                      "aliases": ["테일스케일"],
                      "category": "app",
                      "note": "VPN"
                    }
                  ]
                }
            """.trimIndent()
            val imp = store.importV1Json(plan71, DictionaryImportMode.MERGE)
            assertEquals(1, imp.inserted)
            val exported = store.exportV1Json()
            assertTrue(exported.contains("\"schemaVersion\": 1"))
            assertTrue(exported.contains("Tailscale"))

            // Invalid schemaVersion rejected
            try {
                store.importV1Json(
                    """{"schemaVersion":2,"updatedAt":"2026-12-17T06:00:00Z","entries":[]}""",
                    DictionaryImportMode.MERGE,
                )
                fail("Should reject schemaVersion 2")
            } catch (_: StorageValidationException) {
                // expected
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
