package com.cth2216.voiscribe.budget

import com.cth2216.voiscribe.storage.AtomicFileWriter
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Caps paid API calls per rolling minute and per local calendar day; counts survive restarts. */
class CallRateGuard(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    /** Records one call, or throws [BudgetExceededException] without recording it. */
    @Synchronized
    fun acquire(maxPerMinute: Int, maxPerDay: Int) {
        val at = now()
        fun day(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone()).toLocalDate()
        val saved = try {
            if (file.exists()) Json.decodeFromString<List<Long>>(file.readText()) else emptyList()
        } catch (_: Exception) {
            throw BudgetExceededException(null, "API 호출 기록을 읽지 못해 호출을 차단했습니다.")
        }
        val calls = saved.filter { it > at - MINUTE_MS || day(it) == day(at) }
        if (calls.count { it > at - MINUTE_MS } >= maxPerMinute) {
            throw BudgetExceededException(null, "분당 API 호출 상한(${maxPerMinute}회)에 도달했습니다. 잠시 후 다시 시도해 주세요.")
        }
        if (calls.count { day(it) == day(at) } >= maxPerDay) {
            throw BudgetExceededException(null, "일일 API 호출 상한(${maxPerDay}회)에 도달했습니다. 설정에서 조정할 수 있습니다.")
        }
        AtomicFileWriter.writeText(file, Json.encodeToString(calls + at))
    }

    private companion object {
        const val MINUTE_MS = 60_000L
    }
}
