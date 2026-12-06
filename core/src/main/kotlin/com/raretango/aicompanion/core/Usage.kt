package com.raretango.aicompanion.core

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/** One API call, as billed. [purpose] is "chat", "memory" or "summary". */
data class UsageRecord(
    val ts: Long,
    val model: String,
    val purpose: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
) {
    val totalTokens: Long get() = inputTokens + outputTokens + cacheReadTokens + cacheWriteTokens

    val costUsd: Double
        get() {
            val m = Models.byId(model)
            return (inputTokens * m.inputPerM + outputTokens * m.outputPerM +
                cacheReadTokens * m.cacheReadPerM + cacheWriteTokens * m.cacheWritePerM) / 1_000_000.0
        }
}

data class UsageTotals(
    val calls: Int = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val costUsd: Double = 0.0,
) {
    val totalTokens: Long get() = inputTokens + outputTokens + cacheReadTokens + cacheWriteTokens

    /** Share of prompt tokens served from the cache, 0..1. */
    val cacheHitRate: Double
        get() {
            val prompt = inputTokens + cacheReadTokens + cacheWriteTokens
            return if (prompt == 0L) 0.0 else cacheReadTokens.toDouble() / prompt
        }

    operator fun plus(r: UsageRecord) = UsageTotals(
        calls + 1,
        inputTokens + r.inputTokens,
        outputTokens + r.outputTokens,
        cacheReadTokens + r.cacheReadTokens,
        cacheWriteTokens + r.cacheWriteTokens,
        costUsd + r.costUsd,
    )

    companion object {
        fun of(records: List<UsageRecord>) = records.fold(UsageTotals()) { acc, r -> acc + r }
    }
}

object UsagePeriods {
    fun startOfToday(zone: ZoneId = ZoneId.systemDefault(), now: Instant = Instant.now()): Long =
        LocalDate.ofInstant(now, zone).atStartOfDay(zone).toInstant().toEpochMilli()

    /** Weeks start on Monday. */
    fun startOfWeek(zone: ZoneId = ZoneId.systemDefault(), now: Instant = Instant.now()): Long =
        LocalDate.ofInstant(now, zone)
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            .atStartOfDay(zone).toInstant().toEpochMilli()

    /** Totals for each of the last [days] days, oldest first. */
    fun daily(records: List<UsageRecord>, days: Int, zone: ZoneId = ZoneId.systemDefault()): List<Pair<LocalDate, UsageTotals>> {
        val today = LocalDate.now(zone)
        val byDay = records.groupBy { LocalDate.ofInstant(Instant.ofEpochMilli(it.ts), zone) }
        return (days - 1 downTo 0).map { back ->
            val d = today.minusDays(back.toLong())
            d to UsageTotals.of(byDay[d].orEmpty())
        }
    }
}

data class BudgetStatus(
    val today: UsageTotals,
    val week: UsageTotals,
    val dailyTokenLimit: Long,
    val weeklyTokenLimit: Long,
    val dailyCostLimit: Double,
    val weeklyCostLimit: Double,
) {
    val dailyOver: Boolean
        get() = (dailyTokenLimit > 0 && today.totalTokens >= dailyTokenLimit) ||
            (dailyCostLimit > 0 && today.costUsd >= dailyCostLimit)
    val weeklyOver: Boolean
        get() = (weeklyTokenLimit > 0 && week.totalTokens >= weeklyTokenLimit) ||
            (weeklyCostLimit > 0 && week.costUsd >= weeklyCostLimit)

    /** Highest fraction of any limit used, 0..1+ (0 when no limits are set). */
    val dailyFraction: Double get() = maxOf(frac(today.totalTokens.toDouble(), dailyTokenLimit.toDouble()), frac(today.costUsd, dailyCostLimit))
    val weeklyFraction: Double get() = maxOf(frac(week.totalTokens.toDouble(), weeklyTokenLimit.toDouble()), frac(week.costUsd, weeklyCostLimit))

    private fun frac(used: Double, limit: Double) = if (limit <= 0) 0.0 else used / limit
}
