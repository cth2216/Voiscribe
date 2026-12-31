package com.cth2216.voiscribe.budget

import java.time.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class PricingSchedule(
    val effectiveFrom: String,
    val effectiveThrough: String? = null,
    val inputPer1mUsd: Double = 0.0,
    val outputPer1mUsd: Double = 0.0,
    /** USD per hour or minute of audio, depending on the model's `unit`. */
    val pricePerUnitUsd: Double = 0.0,
    val minBillableSec: Double = 0.0,
)

@Serializable
data class ModelPricing(
    val role: String,
    val unit: String,
    val schedules: List<PricingSchedule>,
)

@Serializable
data class PricingDocument(
    val schemaVersion: Int,
    val currency: String,
    val defaultKrwPerUsd: Double,
    val models: Map<String, ModelPricing>,
)

object PricingTable {
    private val json = Json { ignoreUnknownKeys = true }

    // Models the app offers that shared/schema/pricing.v1.json does not list yet. The JSON entry wins once added.
    private val FALLBACK_MODELS = mapOf(
        "openai/gpt-6-luna" to ModelPricing(
            role = "polisher",
            unit = "per_1m_tokens",
            schedules = listOf(PricingSchedule("2026-01-01", null, inputPer1mUsd = 0.10, outputPer1mUsd = 0.50)),
        ),
    )

    val document: PricingDocument by lazy {
        val stream = PricingTable::class.java.classLoader
            ?.getResourceAsStream("schema/pricing.v1.json")
            ?: error("Embedded shared/schema/pricing.v1.json not found on classpath")
        val raw = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        json.decodeFromString<PricingDocument>(raw)
    }

    val defaultKrwPerUsd: Double
        get() = document.defaultKrwPerUsd

    fun resolveSchedule(modelId: String, date: LocalDate = LocalDate.now()): PricingSchedule? {
        val pricing = document.models[modelId] ?: FALLBACK_MODELS[modelId] ?: return null
        return pricing.schedules.firstOrNull { schedule ->
            val from = LocalDate.parse(schedule.effectiveFrom)
            val through = schedule.effectiveThrough?.let { LocalDate.parse(it) }
            !date.isBefore(from) && (through == null || !date.isAfter(through))
        } ?: pricing.schedules.lastOrNull()
    }

    fun estimateCostUsd(
        modelId: String,
        inputTokens: Long,
        outputTokens: Long,
        date: LocalDate = LocalDate.now(),
    ): Double {
        val schedule = resolveSchedule(modelId, date) ?: return 0.0
        val inCost = (inputTokens.coerceAtLeast(0L) / 1_000_000.0) * schedule.inputPer1mUsd
        val outCost = (outputTokens.coerceAtLeast(0L) / 1_000_000.0) * schedule.outputPer1mUsd
        return (inCost + outCost).coerceAtLeast(0.0)
    }

    /** Cost of duration-billed models; 0 for token-billed ones. */
    fun estimateAudioCostUsd(
        modelId: String,
        audioSec: Double,
        date: LocalDate = LocalDate.now(),
    ): Double {
        val schedule = resolveSchedule(modelId, date) ?: return 0.0
        val unitSec = when (document.models[modelId]?.unit) {
            "per_hour" -> 3600.0
            "per_minute" -> 60.0
            else -> return 0.0
        }
        return maxOf(audioSec, schedule.minBillableSec) / unitSec * schedule.pricePerUnitUsd
    }

    fun estimateKrw(usd: Double): Double = (usd * defaultKrwPerUsd).coerceAtLeast(0.0)
}
