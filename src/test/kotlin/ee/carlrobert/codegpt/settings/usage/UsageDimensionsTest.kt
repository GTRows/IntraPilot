package ee.carlrobert.codegpt.settings.usage

import ee.carlrobert.codegpt.settings.service.FeatureType
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UsageDimensionsTest {
    @Test
    fun recordsNotifyOnlyAfterUpdatingAllCountsAndWhileSubscribed() {
        val history = UsageHistory()
        val totals = mutableListOf<Long>()
        val remove = history.onResponse {
            val state = history.getState()
            assertEquals(state.days.single().responses, state.dimensions.sumOf { it.usage.responses })
            totals.add(state.days.single().totalTokens)
        }
        val today = LocalDate.now()
        history.setPreferences(false, false)
        history.record(today, 10, 10, 20)
        history.setPreferences(true, false)
        history.record(today, 2, 5, null, "fixture", FeatureType.CHAT)
        history.record(today, null, null, null, "fixture", FeatureType.AGENT)
        remove()
        history.record(today, 1, 1, 2)
        assertEquals(listOf(7L, 7L), totals)
        assertEquals(9L, history.getState().days.single().totalTokens)
    }

    @Test
    fun dimensionsPreserveLegacyTotalsAndMissingCounts() {
        val day = LocalDate.of(2026, 1, 15)
        val history = UsageHistory()
        assertTrue(history.getState().tracking)
        assertTrue(history.getState().streamUsage)
        history.setPreferences(false, false)
        history.record(day, 100, 100, 200)
        assertTrue(history.getState().days.isEmpty())
        history.setPreferences(tracking = true, streamUsage = false)
        history.record(day, 2, 3, 5)
        history.record(day, 4, 6, 10, "synthetic-model", FeatureType.CHAT)
        history.record(day, null, null, null, "synthetic-model", FeatureType.AGENT)
        history.setPreferences(false, false)
        history.record(day, 100, 100, 200, "synthetic-model", FeatureType.CHAT)
        val restored = UsageHistory().apply { loadState(history.getState()) }.getState()

        val total = restored.days.single()
        assertEquals(15L, total.totalTokens)
        assertEquals(3L, total.responses)
        assertEquals(2, restored.dimensions.size)
        val chat = restored.dimensions.single { it.feature == "CHAT" }
        assertEquals("synthetic-model", chat.model)
        assertEquals(10L, chat.usage.totalTokens)
        val agent = restored.dimensions.single { it.feature == "AGENT" }
        assertEquals(1L, agent.usage.responses)
        assertEquals(0L, agent.usage.responsesWithUsage)
        assertEquals(5L, total.subtract(chat.usage).totalTokens)
    }

    @Test
    fun comparisonUsesOnlyMatchedResponsesAndDoesNotAddTokenDetails() {
        val history = UsageHistory()
        val day = LocalDate.of(2026, 6, 15)
        history.record(day, 90, 10, 100, "fixture", FeatureType.AGENT, cached = 30, reasoning = 0) { 80L }
        history.record(day, 5, 5, 10, "fixture", FeatureType.CHAT, cached = -1, reasoning = 4) { 12L }
        history.record(day, null, null, 900)
        history.record(day, null, null, null) { 50L }
        val state = history.getState()
        val total = state.days.single()
        assertEquals(1010L, total.totalTokens)
        assertEquals(1060L, total.chartTokens)
        assertEquals(142L, total.localTokens)
        assertEquals(110L, total.comparedReported)
        assertEquals(92L, total.comparedLocal)
        assertEquals(-18.0 / 110, total.relativeDifference)
        assertEquals(30L, total.cachedTokens)
        assertEquals(1L, total.cachedResponses)
        assertEquals(4L, total.reasoningTokens)
        assertEquals(2L, total.reasoningResponses)
        val agent = state.dimensions.single { it.feature == "AGENT" }.usage
        assertEquals(0L, agent.reasoningTokens)
        assertEquals(1L, agent.reasoningResponses)
        val rest = total.subtract(agent)
        assertEquals(0L, rest.cachedResponses)
        assertEquals(1L, rest.reasoningResponses)
        assertEquals(0.2, rest.relativeDifference)
        assertEquals(62L, rest.localTokens)
        for (period in UsagePeriod.entries) {
            val bin = period.bins(day, state.days).single { it.responses > 0 }
            assertEquals(total.copy(day = bin.day), bin)
        }
        val zero = UsageHistory()
        zero.record(day, null, null, 0) { 11L }
        assertEquals(null, zero.getState().days.single().relativeDifference)
        assertEquals(0L, zero.getState().days.single().chartTokens)
    }

    @Test
    fun estimatedCountsAreSeparateAndNeverReplaceReportedZero() {
        val day = LocalDate.of(2026, 6, 15)
        val history = UsageHistory()
        history.record(day, null, null, null, "fixture", FeatureType.AGENT) { 18L }
        history.record(day, 3, 2, null, "fixture", FeatureType.CHAT) { 7L }
        history.record(day, null, null, 0) { 3L }
        history.record(day, null, null, null)
        history.setPreferences(false, false)
        history.record(day, null, null, null) { error("Disabled") }
        val state = UsageHistory().apply { loadState(history.getState()) }.getState()
        val total = state.days.single()
        assertEquals(4L, total.responses)
        assertEquals(2L, total.responsesWithUsage)
        assertEquals(1L, total.responsesWithEstimate)
        assertEquals(5L, total.totalTokens)
        assertEquals(18L, total.estimatedTokens)
        assertEquals(28L, total.localTokens)
        assertEquals(2L, total.comparedResponses)
        assertEquals(5L, total.comparedReported)
        assertEquals(10L, total.comparedLocal)
        assertEquals(1.0, total.relativeDifference)
        val estimate = state.dimensions.single { it.feature == "AGENT" }.usage
        assertEquals(18L, estimate.estimatedTokens)
        assertEquals(0L, total.subtract(estimate).estimatedTokens)
        for (period in UsagePeriod.entries) {
            val bins = period.bins(day, state.days)
            assertEquals(23L, bins.sumOf { it.chartTokens })
            assertEquals(5L, bins.sumOf { it.totalTokens })
        }
    }
    @Test
    fun localHoursHandleMidnightAndDoNotInventLegacyActivity() {
        val day = LocalDate.of(2028, 2, 29)
        val history = UsageHistory()
        history.loadState(UsageHistoryState(tracking = true, days = mutableListOf(
            UsageDay(day = day.toEpochDay(), responses = 1, responsesWithUsage = 1, totalTokens = 80))))
        history.record(day, 7, 3, null, "first", FeatureType.AGENT, hour = 23) { 15 }
        history.record(day, null, null, null, "second", FeatureType.CHAT, hour = 23) { 20 }
        history.record(day.plusDays(1), 1, 2, null, hour = 0)
        val state = history.getState()
        val hours = state.slots(UsagePeriod.DAY, day)
        assertEquals(24, hours.size)
        assertEquals(30L, hours.sumOf { it.total.chartTokens })
        assertEquals(2L, hours.last().total.responses)
        assertEquals(30L, hours.last().tokenSplit().values.sum())
        assertEquals(20L, hours.last().breakdown(true).getValue("second").estimatedTokens)
        assertEquals(10L, hours.last().breakdown(false).getValue("AGENT").totalTokens)
        assertEquals(3L, state.slots(UsagePeriod.DAY, day.plusDays(1)).first().total.chartTokens)
        val month = state.slots(UsagePeriod.MONTH, day)
        assertEquals(29, month.size)
        assertEquals(110L, month.sumOf { it.total.chartTokens })
        assertEquals(80L, month.last().breakdown(true).getValue("").totalTokens)
        assertEquals(113L, state.slots(UsagePeriod.WEEK, day).sumOf { it.total.chartTokens })
        assertEquals(113L, state.slots(UsagePeriod.YEAR, day).sumOf { it.total.chartTokens })
    }

    @Test
    fun toolActivityIsSeparateLocalAndHonorsOptOut() {
        val day = LocalDate.of(2026, 12, 31)
        val time = day.atTime(12, 30)
        val history = UsageHistory()
        repeat(3) { history.recordTool("Read", false, time) }
        history.recordTool("IntelliJSearch", true, time)
        history.recordTool("PRIVATE_UNKNOWN_TOOL", true, time)
        history.recordTool("__exit__", false, time)
        history.setPreferences(false, false)
        history.recordTool("Write", true, time)
        history.record(day, 3, 2, null)
        val state = UsageHistory().apply { loadState(history.getState()) }.getState()
        assertTrue(state.days.isEmpty())
        assertTrue(state.hours.isEmpty())
        assertEquals(3, state.tools.size)
        val slot = state.slots(UsagePeriod.DAY, day)[12]
        assertEquals(5L, slot.toolCounts(null).values.sum())
        assertEquals(mapOf("Read" to 3L), slot.toolCounts(false))
        assertEquals(mapOf("IntelliJSearch" to 1L, "" to 1L), slot.toolCounts(true))
        assertEquals(5L, state.slots(UsagePeriod.WEEK, day).sumOf { it.toolCounts(null).values.sum() })
        assertTrue(state.slots(UsagePeriod.MONTH, day.plusDays(1)).all { it.tools.isEmpty() })
    }
}
