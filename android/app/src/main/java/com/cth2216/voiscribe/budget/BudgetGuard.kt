package com.cth2216.voiscribe.budget

import com.cth2216.voiscribe.storage.UsageEvent
import com.cth2216.voiscribe.storage.UsageHistoryStore
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class BudgetLevel {
    OK,
    WARNING,
    EXCEEDED,
}

data class BudgetStatus(
    val monthKey: String,
    val monthlySpentUsd: Double,
    val monthlySpentKrw: Double,
    val monthlyLimitUsd: Double,
    val warnPercent: Int,
    val warnThresholdUsd: Double,
    val percentUsed: Double,
    val level: BudgetLevel,
    val message: String? = null,
)

data class UsageDashboardStats(
    val todayWords: Long,
    val todayChars: Long,
    val monthWords: Long,
    val monthChars: Long,
    val totalWords: Long,
    val totalChars: Long,
    val monthSttInputTokens: Long,
    val monthSttOutputTokens: Long,
    val monthPolishInputTokens: Long,
    val monthPolishOutputTokens: Long,
    val totalSttInputTokens: Long,
    val totalSttOutputTokens: Long,
    val totalPolishInputTokens: Long,
    val totalPolishOutputTokens: Long,
    val monthCostUsd: Double,
    val monthCostKrw: Double,
    val totalCostUsd: Double,
    val totalCostKrw: Double,
    val totalAudioDurationSec: Double,
    val totalCalls: Long,
    val avgLatencyMs: Long,
    val budget: BudgetStatus,
)

class BudgetExceededException(val status: BudgetStatus?, message: String) :
    IllegalStateException(message)

object BudgetGuard {
    private val LOCAL_DATE_FMT = DateTimeFormatter.ISO_LOCAL_DATE

    fun evaluateBudget(
        monthlySpentUsd: Double,
        monthlyLimitUsd: Double,
        warnPercent: Int,
        krwPerUsd: Double,
        monthKey: String,
    ): BudgetStatus {
        val limit = monthlyLimitUsd.coerceAtLeast(0.01)
        val warnPct = warnPercent.coerceIn(10, 99)
        val warnThresholdUsd = limit * (warnPct / 100.0)
        val percentUsed = ((monthlySpentUsd / limit) * 100.0).coerceAtLeast(0.0)
        val monthlySpentKrw = monthlySpentUsd * krwPerUsd

        val (level, message) = when {
            monthlySpentUsd >= limit -> BudgetLevel.EXCEEDED to String.format(
                Locale.US,
                "이번 달 설정한 예산 한도($%.2f)에 도달했습니다. 설정에서 한도를 조정할 수 있습니다.",
                limit,
            )
            monthlySpentUsd >= warnThresholdUsd -> BudgetLevel.WARNING to String.format(
                Locale.US,
                "이번 달 예산의 %d%% 이상($%.2f / $%.2f)을 사용했습니다.",
                warnPct,
                monthlySpentUsd,
                limit,
            )
            else -> BudgetLevel.OK to null
        }

        return BudgetStatus(
            monthKey = monthKey,
            monthlySpentUsd = monthlySpentUsd,
            monthlySpentKrw = monthlySpentKrw,
            monthlyLimitUsd = limit,
            warnPercent = warnPct,
            warnThresholdUsd = warnThresholdUsd,
            percentUsed = percentUsed,
            level = level,
            message = message,
        )
    }

    /**
     * Fail-closed budget check using authoritative monthly spend from persistent ledger.
     * Throws [BudgetExceededException] when spent >= limit or when data is NaN/negative/infinite.
     */
    fun checkBudgetSpentUsd(
        monthlySpentUsd: Double,
        monthKey: String,
        monthlyLimitUsd: Double,
        warnPercent: Int = 80,
        krwPerUsd: Double = PricingTable.defaultKrwPerUsd,
    ): BudgetStatus {
        if (!monthlySpentUsd.isFinite() || monthlySpentUsd < 0.0) {
            throw BudgetExceededException(
                status = null,
                message = "예산 데이터가 손상되어 안전을 위해 API 호출을 차단했습니다.",
            )
        }
        val status = evaluateBudget(monthlySpentUsd, monthlyLimitUsd, warnPercent, krwPerUsd, monthKey)
        if (status.level == BudgetLevel.EXCEEDED) {
            throw BudgetExceededException(
                status = status,
                message = status.message ?: String.format(
                    Locale.US,
                    "이번 달 설정한 예산 한도($%.2f)에 도달했습니다. 설정에서 한도를 조정할 수 있습니다.",
                    monthlyLimitUsd,
                ),
            )
        }
        return status
    }

    /**
     * Fail-closed check directly against [UsageHistoryStore].
     * Any corruption or IO failure in `usage_events.json` or `budget_ledger.json` blocks API calls.
     */
    fun checkStoreBudgetFailClosed(
        store: UsageHistoryStore,
        monthKey: String = UsageHistoryStore.currentMonthKey(),
        monthlyLimitUsd: Double,
        warnPercent: Int = 80,
        krwPerUsd: Double = PricingTable.defaultKrwPerUsd,
    ): BudgetStatus {
        val spent = try {
            store.monthlyBudgetSpentUsd(monthKey)
        } catch (e: Exception) {
            throw BudgetExceededException(
                status = null,
                message = "예산 원장을 읽을 수 없어 안전을 위해 API 호출을 차단했습니다. 설정에서 사용량 파일 복구를 실행해 주세요.",
            )
        }
        return checkBudgetSpentUsd(spent, monthKey, monthlyLimitUsd, warnPercent, krwPerUsd)
    }

    private fun isSameLocalDay(createdAt: String, todayYmd: String): Boolean {
        val parsed = runCatching {
            OffsetDateTime.parse(createdAt.trim())
                .atZoneSameInstant(ZoneId.systemDefault())
                .toLocalDate()
                .format(LOCAL_DATE_FMT)
        }.getOrNull()
        return if (parsed != null) parsed == todayYmd else createdAt.startsWith(todayYmd)
    }

    fun aggregateUsageDashboard(
        events: List<UsageEvent>,
        authoritativeMonthlySpentUsd: Double,
        todayYmd: String = UsageHistoryStore.currentDatePrefix(),
        monthKey: String = UsageHistoryStore.currentMonthKey(),
        monthlyLimitUsd: Double = 10.0,
        warnPercent: Int = 80,
        krwPerUsd: Double = PricingTable.defaultKrwPerUsd,
    ): UsageDashboardStats {
        var todayWords = 0L
        var todayChars = 0L
        var monthWords = 0L
        var monthChars = 0L
        var totalWords = 0L
        var totalChars = 0L

        var monthSttIn = 0L
        var monthSttOut = 0L
        var monthPolIn = 0L
        var monthPolOut = 0L

        var totalSttIn = 0L
        var totalSttOut = 0L
        var totalPolIn = 0L
        var totalPolOut = 0L

        var monthCostUsd = 0.0
        var totalCostUsd = 0.0
        var totalAudioSec = 0.0
        var totalLatencySum = 0L

        for (ev in events) {
            val w = ev.wordCount.toLong().coerceAtLeast(0L)
            val c = ev.charCount.toLong().coerceAtLeast(0L)
            totalWords += w
            totalChars += c
            totalSttIn += ev.sttInputTokens
            totalSttOut += ev.sttOutputTokens
            totalPolIn += ev.polishInputTokens
            totalPolOut += ev.polishOutputTokens
            totalCostUsd += ev.estimatedCostUsd
            totalAudioSec += ev.audioDurationSec
            totalLatencySum += ev.sttLatencyMs + ev.polishLatencyMs

            if (ev.monthKey == monthKey) {
                monthWords += w
                monthChars += c
                monthSttIn += ev.sttInputTokens
                monthSttOut += ev.sttOutputTokens
                monthPolIn += ev.polishInputTokens
                monthPolOut += ev.polishOutputTokens
                monthCostUsd += ev.estimatedCostUsd
            }

            if (isSameLocalDay(ev.createdAt, todayYmd)) {
                todayWords += w
                todayChars += c
            }
        }

        val totalCalls = events.size.toLong()
        val avgLatencyMs = if (totalCalls > 0) totalLatencySum / totalCalls else 0L
        val effectiveMonthCost = maxOf(authoritativeMonthlySpentUsd, monthCostUsd)
        val budget = evaluateBudget(effectiveMonthCost, monthlyLimitUsd, warnPercent, krwPerUsd, monthKey)

        return UsageDashboardStats(
            todayWords = todayWords,
            todayChars = todayChars,
            monthWords = monthWords,
            monthChars = monthChars,
            totalWords = totalWords,
            totalChars = totalChars,
            monthSttInputTokens = monthSttIn,
            monthSttOutputTokens = monthSttOut,
            monthPolishInputTokens = monthPolIn,
            monthPolishOutputTokens = monthPolOut,
            totalSttInputTokens = totalSttIn,
            totalSttOutputTokens = totalSttOut,
            totalPolishInputTokens = totalPolIn,
            totalPolishOutputTokens = totalPolOut,
            monthCostUsd = effectiveMonthCost,
            monthCostKrw = effectiveMonthCost * krwPerUsd,
            totalCostUsd = totalCostUsd,
            totalCostKrw = totalCostUsd * krwPerUsd,
            totalAudioDurationSec = totalAudioSec,
            totalCalls = totalCalls,
            avgLatencyMs = avgLatencyMs,
            budget = budget,
        )
    }

    fun countWordsAndChars(text: String): Pair<Int, Int> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return 0 to 0
        val words = trimmed.split(Regex("\\s+")).count { it.isNotEmpty() }
        val chars = trimmed.length
        return words to chars
    }
}
