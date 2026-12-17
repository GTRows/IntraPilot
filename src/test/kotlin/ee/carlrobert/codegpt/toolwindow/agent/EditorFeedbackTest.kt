package ee.carlrobert.codegpt.toolwindow.agent

import ee.carlrobert.codegpt.agent.JavaCheckPlan
import ee.carlrobert.codegpt.agent.JavaCheckResult
import org.junit.Assert.*
import org.junit.Test

class EditorFeedbackTest {
    @Test
    fun consolePreviewContainsOnlyKnownJavaNamesAndLineNumbers() {
        val input = """
            Access denied, id=plaintext
            at sample.Example.run(Example.java:97) private-value
            Example.java:4:7: compiler.err.example
            Other.java:8:3: not selected
            at sample.Hidden.run(Hidden.java:2)
        """.trimIndent()
        val files = listOf("src/Example.java", "a/Hidden.java", "b/Hidden.java")
        assertEquals(listOf("Example.java:97", "Example.java:4"), consoleLocations(input, files))
        assertTrue(consoleLocations(input.repeat(300), files).isEmpty())
    }

    @Test
    fun checkSelectionRetainsInputsButStatusNeverIncludesOutputOrImage() {
        val plan = JavaCheckPlan(listOf("test/PaymentTest.java"), "demo.PaymentTest", "sha256:" + "a".repeat(64))
        val row = CheckRow.from(plan, JavaCheckResult("Compilation passed. Test failed.\nprivate-output", true))
        assertSame(plan, row.plan)
        assertEquals("demo.PaymentTest | Failed", row.toString())
        assertEquals("Unconfirmed", CheckRow.from(plan, JavaCheckResult("Check stopped.")).status)
        assertEquals("Passed", CheckRow.from(plan, JavaCheckResult("Compilation and test passed.")).status)
    }

    @Test
    fun movedMessagesAreNotNewButAdditionalOccurrencesAreVisible() {
        val before = listOf(EditorProblem(9, "Missing type"))
        val after = listOf(EditorProblem(12, "Missing type"), EditorProblem(13, "Missing type"),
            EditorProblem(14, "Wrong arity"))
        assertEquals(after.drop(1), introducedErrors(before, after))
        assertTrue(introducedErrors(after, before).isEmpty())
    }

    @Test
    fun onlyUnambiguousSignatureChangesAreSuggested() {
        val old = MethodShape("pkg.Invoice", "save", listOf("int"), "void")
        val extra = old.copy(parameters = listOf("String"))
        val updated = old.copy(parameters = listOf("int", "int"))
        assertEquals(listOf(old to updated), signatureChanges(listOf(old, extra), listOf(updated, extra)))
        assertTrue(signatureChanges(listOf(old), listOf(old)).isEmpty())
        assertTrue(signatureChanges(listOf(old), listOf(extra, updated)).isEmpty())
        assertTrue(signatureChanges(listOf(old), listOf(updated.copy(owner = "Other"))).isEmpty())
    }

    @Test
    fun gitReadsOnlyWholeResolvedObjectIdsAndEligibleFiles() {
        val old = "a".repeat(40)
        val current = "b".repeat(40)
        val raw = ":100644 100644 $old $current M\u0000src/File.java\u0000"
        assertEquals(GitFilePair("src/File.java", old, current), GitReviewData.raw(raw).single())
        assertEquals(old, GitReviewData.tree("100644 blob $old\tsrc/File.java\u0000", "src/File.java"))
        assertTrue(GitReviewData.raw(raw.replace("100644", "120000")).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { GitReviewData.raw(raw.dropLast(1)) }
        assertThrows(IllegalArgumentException::class.java) { GitReviewData.raw(raw.replace("src/", "../")) }
        assertThrows(IllegalArgumentException::class.java) { GitReviewData.raw(raw.replace(old, "--output")) }
        assertThrows(IllegalArgumentException::class.java) { GitReviewData.tree("100644 blob $old\tx\u0000", "other") }
    }
}
