package com.raretango.aicompanion.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raretango.aicompanion.MainViewModel
import com.raretango.aicompanion.Screen
import com.raretango.aicompanion.core.Models
import com.raretango.aicompanion.core.UsagePeriods
import com.raretango.aicompanion.core.UsageRecord
import com.raretango.aicompanion.core.UsageTotals
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

private val BarColor = Color(0xFF2BA9BC) // validated against the dark surface
private val Ink = Color(0xFFEAF0FF)
private val Muted = Color(0xFF9AA3C7)
private val Grid = Color(0x33FFFFFF)

@Composable
fun UsageScreen(vm: MainViewModel) {
    val records by produceState(initialValue = emptyList<UsageRecord>(), vm.budget) {
        value = withContext(Dispatchers.IO) { vm.weekUsage() }
    }
    val b = vm.budget
    val s = vm.settings
    ScreenScaffold("Usage meter", onBack = { vm.screen = Screen.CHAT }) {
        Section("Today") {
            TotalsBlock(b?.today ?: UsageTotals(), s.dailyTokenLimit, s.dailyCostLimit, b?.dailyFraction ?: 0.0)
        }
        Section("This week (since Monday)") {
            TotalsBlock(b?.week ?: UsageTotals(), s.weeklyTokenLimit, s.weeklyCostLimit, b?.weeklyFraction ?: 0.0)
        }
        val days = remember(records) { UsagePeriods.daily(records, 7) }
        Section("Tokens per day, last 7 days") {
            DailyBars(days)
            // Table view of the same numbers.
            days.reversed().forEach { (d, t) ->
                Row {
                    Text(dayLabel(d, long = true), color = Muted, fontSize = 13.sp, modifier = Modifier.width(110.dp))
                    Text(fmtTokens(t.totalTokens) + " tokens", color = Ink, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text(fmtUsd(t.costUsd), color = Ink, fontSize = 13.sp)
                }
            }
        }
        val weekStart = remember(records) { UsagePeriods.startOfWeek() }
        val week = records.filter { it.ts >= weekStart }
        Section("This week by job") {
            listOf("chat" to "Chatting", "memory" to "Learning memories", "summary" to "Summarising old messages").forEach { (key, label) ->
                val t = UsageTotals.of(week.filter { it.purpose == key })
                BreakdownRow(label, t)
            }
        }
        Section("This week by model") {
            week.groupBy { it.model }.forEach { (model, list) -> BreakdownRow(if (Models.isCloud(model)) Models.byId(model).label.substringBefore(" (") else model.removePrefix("local:") + " (offline)", UsageTotals.of(list)) }
            if (week.isEmpty()) Hint("No usage yet this week.")
        }
        Section("How the numbers work") {
            Hint("Tokens = new input + cached input + cache writes + output (including her hidden thinking). Cost is an estimate from Anthropic's list prices; your Anthropic Console shows the exact bill.")
            Hint("Cache hit rate is the share of prompt tokens served from the prompt cache at about a tenth of the price. It rises when you chat in bursts, since the cache lasts about 5 minutes.")
        }
    }
}

private fun dayLabel(d: LocalDate, long: Boolean = false): String =
    if (d == LocalDate.now()) "Today" else d.dayOfWeek.getDisplayName(if (long) TextStyle.FULL else TextStyle.SHORT, Locale.getDefault())

@Composable
private fun TotalsBlock(t: UsageTotals, tokenLimit: Long, costLimit: Double, fraction: Double) {
    Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
        Stat(fmtTokens(t.totalTokens), "tokens")
        Stat(fmtUsd(t.costUsd), "est. cost")
        Stat(t.calls.toString(), "requests")
        Stat("${(t.cacheHitRate * 100).toInt()}%", "cache hits")
    }
    Text(
        "In ${fmtTokens(t.inputTokens)} · cached ${fmtTokens(t.cacheReadTokens)} · cache writes ${fmtTokens(t.cacheWriteTokens)} · out ${fmtTokens(t.outputTokens)}",
        color = Muted, fontSize = 12.sp,
    )
    if (tokenLimit > 0 || costLimit > 0) {
        val limits = listOfNotNull(
            if (tokenLimit > 0) "${fmtTokens(tokenLimit)} tokens" else null,
            if (costLimit > 0) fmtUsd(costLimit) else null,
        ).joinToString(" / ")
        LinearProgressIndicator(
            progress = { fraction.toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
            color = if (fraction >= 1) Color(0xFFFF6B6B) else if (fraction > 0.8) Color(0xFFFFC857) else BarColor,
        )
        Text("${(fraction * 100).toInt()}% of your limit ($limits)" + if (fraction >= 1) " ⚠ reached" else "", color = Ink, fontSize = 12.sp)
    } else {
        Hint("No limit set. Add one in Settings > Usage limits.")
    }
}

@Composable
private fun Stat(value: String, label: String) {
    Column {
        Text(value, color = Ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Text(label, color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun BreakdownRow(label: String, t: UsageTotals) {
    Row {
        Text(label, color = Ink, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text("${fmtTokens(t.totalTokens)} · ${fmtUsd(t.costUsd)}", color = Ink, fontSize = 13.sp)
    }
}

/** One series, so no legend: the section title names it. Tap a bar to see its value. */
@Composable
private fun DailyBars(days: List<Pair<LocalDate, UsageTotals>>) {
    var selected by remember(days) { mutableIntStateOf(days.lastIndex) }
    val max = (days.maxOfOrNull { it.second.totalTokens } ?: 0L).coerceAtLeast(1L)
    val sel = days.getOrNull(selected)
    Text(
        if (sel == null) "" else "${dayLabel(sel.first, long = true)}: ${fmtTokens(sel.second.totalTokens)} tokens · ${fmtUsd(sel.second.costUsd)}",
        color = Ink, fontSize = 13.sp,
    )
    Canvas(
        Modifier.fillMaxWidth().height(140.dp).padding(top = 6.dp).pointerInput(days) {
            detectTapGestures { pos ->
                val slot = size.width / days.size.coerceAtLeast(1)
                selected = (pos.x / slot).toInt().coerceIn(0, days.lastIndex)
            }
        },
    ) {
        val slot = size.width / days.size.coerceAtLeast(1)
        val barW = (slot * 0.5f).coerceAtMost(28.dp.toPx())
        val base = size.height
        // Recessive gridlines at 50% and 100% of the max.
        listOf(0.5f, 1f).forEach { f ->
            val y = base - base * f
            drawLine(Grid, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
        }
        drawLine(Grid, Offset(0f, base), Offset(size.width, base), strokeWidth = 1.5f)
        val r = 4.dp.toPx()
        days.forEachIndexed { i, (_, t) ->
            val h = (t.totalTokens.toFloat() / max) * (base - 4.dp.toPx())
            if (h <= 0f) return@forEachIndexed
            val left = i * slot + (slot - barW) / 2
            val top = base - h
            val alpha = if (i == selected) 1f else 0.55f
            // Rounded data end, square at the baseline.
            val path = Path().apply {
                addRoundRect(
                    androidx.compose.ui.geometry.RoundRect(
                        left, top, left + barW, base,
                        topLeftCornerRadius = CornerRadius(r, r), topRightCornerRadius = CornerRadius(r, r),
                        bottomLeftCornerRadius = CornerRadius.Zero, bottomRightCornerRadius = CornerRadius.Zero,
                    ),
                )
            }
            drawPath(path, BarColor.copy(alpha = alpha))
            if (h < r) drawRect(BarColor.copy(alpha = alpha), Offset(left, top), Size(barW, h))
        }
    }
    Row(Modifier.fillMaxWidth()) {
        days.forEach { (d, _) ->
            Text(dayLabel(d), color = Muted, fontSize = 11.sp, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
    Hint("Max ${fmtTokens(max)} tokens/day shown at the top line. Tap a bar for details.")
}
