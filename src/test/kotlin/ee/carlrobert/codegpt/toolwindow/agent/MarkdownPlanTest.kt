package ee.carlrobert.codegpt.toolwindow.agent

import ee.carlrobert.codegpt.agent.tools.TodoWriteTool.TodoItem
import ee.carlrobert.codegpt.agent.tools.TodoWriteTool.TodoStatus
import org.junit.Assert.*
import org.junit.Test

class MarkdownPlanTest {
    @Test fun requiredAndOptionalSubtasksHaveDifferentCompletionRules() {
        val initial = MarkdownPlan.parse("- [x] Parent\n  - [x] Child\n    - [ ] Test\n  - [ ] [optional] Extra")
        assertFalse(initial.steps[0].done)
        assertFalse(initial.steps[1].done)
        val closed = initial.revise(initial.steps.take(3).associate { it.line to it.copy(done = true) })
        assertTrue(closed.steps.take(3).all { it.done })
        assertTrue(closed.steps.last().open)
        val required = closed.revise(mapOf(3 to closed.steps.last().copy(optional = false)))
        assertFalse(required.steps.first().done)
        assertFalse(MarkdownPlan.parse(required.render()).steps.last().optional)
        val panel = MarkdownPlan.enforceRequired(listOf(
            TodoItem("Parent", TodoStatus.COMPLETED, "Parent"),
            TodoItem("  Required", TodoStatus.IN_PROGRESS, "Running")))
        assertEquals(TodoStatus.PENDING, panel.first().status)
        assertEquals(TodoStatus.IN_PROGRESS, panel.last().status)
    }

    @Test fun unselectedLinesAndCodeSamplesArePreservedAndNeverTransferred() {
        val text = "# Plan\n- [ ] Same\n- [ ] Same\n- [X] Complete\n~~~md\n- [ ] Example\n~~~\n"
        val initial = MarkdownPlan.parse(text)
        assertEquals(3, initial.steps.size)
        val changed = initial.revise(mapOf(2 to initial.steps[1].copy(done = true)))
        assertEquals(text.replace("Same\n- [ ] Same", "Same\n- [x] Same"), changed.render(setOf(2)))
        assertEquals("- [x] Same", changed.selectedItems(setOf(2)))
        assertEquals("- [ ] Same", changed.openItems(setOf(1, 2, 3, 5)))
        assertTrue(changed.openItems(setOf(2)).isBlank())
    }

    @Test fun exclusionRoundTripsWithoutFabricatingCompletion() {
        val parsed = MarkdownPlan.parse("- [ ] A\n- [ ] B")
        val revised = parsed.revise(mapOf(0 to parsed.steps[0].copy(done = true, excluded = "Another release")))
        val loaded = MarkdownPlan.parse(revised.render())
        assertEquals("Another release", loaded.steps.first().excluded)
        assertFalse(loaded.steps.first().done)
        assertFalse(loaded.steps.first().open)
        assertEquals("- [ ] B", loaded.openItems(setOf(0, 1)))
    }

    @Test fun traceMatrixAndRegressionChecklistBoundTheirInput() {
        val matrix = MarkdownPlan.requirements("# Source\nKeep A | B\nKeep C")
        assertTrue(matrix.contains("R1 | Keep A \\| B"))
        assertEquals(4, MarkdownPlan.parse(matrix).steps.size)
        val regression = MarkdownPlan.parse(MarkdownPlan.regression("Synthetic mismatch"))
        assertEquals(3, regression.steps.count { it.depth == 0 })
        assertTrue(runCatching { MarkdownPlan.parse("- [ ] task\n".repeat(101)) }.isFailure)
        assertTrue(runCatching { MarkdownPlan.parse("x".repeat(64_001)) }.isFailure)
    }
}
