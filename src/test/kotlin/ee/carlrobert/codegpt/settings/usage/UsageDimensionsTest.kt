package ee.carlrobert.codegpt.settings.usage

import ee.carlrobert.codegpt.settings.service.FeatureType
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        assertFalse(history.getState().tracking)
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
}
