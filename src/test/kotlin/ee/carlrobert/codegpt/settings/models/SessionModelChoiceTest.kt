package ee.carlrobert.codegpt.settings.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionModelChoiceTest {
    @Test
    fun `tab overrides are independent from each other and the default`() {
        val first = SessionModelChoice()
        val second = SessionModelChoice()
        first.selectionId = "model-two"

        assertEquals("model-two", first.resolve({ "default" }, { it }))
        assertEquals("default", second.resolve({ "default" }, { it }))
        first.selectionId = null
        assertEquals("new-default", first.resolve({ "new-default" }, { it }))
    }

    @Test
    fun `unavailable override does not fall back to another model`() {
        val choice = SessionModelChoice().apply { selectionId = "removed" }
        assertNull(choice.resolve({ "default" }, { null }))
    }
}
