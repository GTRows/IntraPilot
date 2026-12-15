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
}
