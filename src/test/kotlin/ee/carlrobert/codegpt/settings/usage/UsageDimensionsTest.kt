package ee.carlrobert.codegpt.settings.usage

import ee.carlrobert.codegpt.settings.service.FeatureType
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UsageDimensionsTest {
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
