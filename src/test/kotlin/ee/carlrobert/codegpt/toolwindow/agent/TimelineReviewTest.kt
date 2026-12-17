package ee.carlrobert.codegpt.toolwindow.agent

import ee.carlrobert.codegpt.agent.rollback.ChangeKind
import ee.carlrobert.codegpt.agent.rollback.FileChange
import ee.carlrobert.codegpt.agent.rollback.RollbackDiffData
import ee.carlrobert.codegpt.toolwindow.agent.ui.ChangeExcerpt
import ee.carlrobert.codegpt.toolwindow.agent.ui.ReviewNote
import ee.carlrobert.codegpt.toolwindow.agent.ui.reviewDraft
import org.junit.Assert.*
import org.junit.Test

class TimelineReviewTest {
    private fun change(turn: Int, path: String, before: String, after: String) = TimelineDelta(
        turn, "run-$turn", FileChange(path, ChangeKind.MODIFIED, null), RollbackDiffData(path, before, after), path
    )

    @Test
    fun keepsTurnBoundariesAcrossManualChanges() {
        val first = change(1, "Example.kt", "old", "first")
        val next = change(3, "Example.kt", "manual", "second")
        val other = change(2, "Other.kt", "before", "after")
        val review = TimelineReview(listOf(first, other, next), emptySet(), 0)
        assertFalse(review.reversible(first))
        assertFalse(review.reversible(next))
        assertTrue(review.reversible(other))
        assertEquals("first", review.changes.first().diff.afterText)
        assertEquals("manual", review.changes.last().diff.beforeText)
    }

    @Test
    fun blocksStaleInterruptedAndLocallyModifiedSelections() {
        val clean = change(1, "Example.kt", "before", "after")
        val local = clean.copy(file = clean.file.copy(localChanges = true))
        val interrupted = clean.copy(file = clean.file.copy(interrupted = true))
        assertFalse(TimelineReview(listOf(local), emptySet(), 0).reversible(local))
        assertFalse(TimelineReview(listOf(interrupted), emptySet(), 0).reversible(interrupted))
        assertFalse(TimelineReview(listOf(clean), setOf(clean.diff.path), 1).reversible(clean))
        val stale = clean.copy(diff = clean.diff.copy(afterText = "updated"))
        assertFalse(TimelineReview(listOf(stale), emptySet(), 0).reversible(clean))
    }

    @Test
    fun combinesSelectedNotesOnlyWithinOneDraftBudget() {
        val a = ReviewNote("One.kt", ChangeExcerpt("@@ first", "-one\n+two\n"), "Rename")
        val b = ReviewNote("Two.kt", ChangeExcerpt("@@ next", "-a\n+b\n"), "Review the return")
        val text = requireNotNull(reviewDraft(listOf(a, b)))
        assertTrue(text.indexOf("Rename") < text.indexOf("Review the return"))
        assertTrue("One.kt" in text && "Two.kt" in text)
        assertTrue("-one\n+two" in text && "-a\n+b" in text)
        assertNull(reviewDraft(emptyList()))
        assertNull(reviewDraft(listOf(a.copy(note = ""))))
        assertNull(reviewDraft(List(21) { b }))
        assertNull(reviewDraft(List(15) { a.copy(note = "x".repeat(1900)) }))
    }
}