package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.ui.DialogWrapper
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.EditorTextField
import com.intellij.util.ui.UIUtil
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JTextArea

class ReviewGuideTest : BasePlatformTestCase() {
    fun testFilterAndNavigationPreviewOnlySelectedFindingsAndDraftCannotPost() {
        val snapshot = PrSnapshot(IntegrationConnection(), "TEAM/sample", "2", "a".repeat(40), "b".repeat(40),
            "", """
                diff --git a/Sample.kt b/Sample.kt
                --- a/Sample.kt
                +++ b/Sample.kt
                @@ -1 +1 @@
                -previous
                +current
            """.trimIndent(), "fixture", "")
        val lines = snapshot.patch.parts.single().lines
        val direct = Issue(lines.getValue(2), Severity.HIGH, "Missing guard", "Input", "Evidence",
            "Fix", "Logic", strength = EvidenceStrength.DIRECT)
        val assumed = direct.copy(anchor = lines.getValue(1), title = "Possible regression", strength = EvidenceStrength.ASSUMPTION)
        val report = ReviewReport(listOf(direct, assumed), emptyMap(), emptyList(), emptyList(), 1, emptyList(), emptySet())
        val dialog = PrReviewDialog(project, snapshot, report, ReviewOptions(), ReviewBaseline(), true)
        val ui = UIUtil.uiTraverser(dialog.reviewPanel)
        try {
            assertEquals(3, dialog.drafts().size)
            ui.filter(JButton::class.java).single { it.text == "Next finding" }.doClick(0)
            assertTrue(requireNotNull(ui.filter(EditorTextField::class.java).single()).text.contains("previous"))
            ui.filter(JButton::class.java).single { it.text == "Previous finding" }.doClick(0)
            ui.filter(JComboBox::class.java).single { it.itemCount == 4 }.selectedIndex = 2
            assertEquals(2, dialog.drafts().size)
            assertFalse(dialog.drafts().any { assumed.title in it.text })
            ui.filter(JButton::class.java).first { it.text == "Open Build draft" }.doClick(0)
            assertTrue(dialog.drafts().isEmpty())
            assertTrue(requireNotNull(dialog.buildDraft).contains(direct.title))
        } finally {
            if (dialog.buildDraft == null) dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
        }
    }

    fun testTemporaryReadingGuideHasNoLocalStorageAndRegularSaveIsExplicit() {
        val part = ReviewPart("file.kt", "diff", emptyMap())
        val files = ReviewPatch(listOf(part), 0).readingOrder()
        val baseline = ReviewBaseline()
        val temp = readingGuide(files, baseline, null)
        assertTrue(UIUtil.uiTraverser(temp).filter(JButton::class.java).none { it.text == "Save locally" })
        val panel = readingGuide(files, baseline) { file, read, text, changed ->
            baseline.annotate(file, read, text, changed)
        }
        val ui = UIUtil.uiTraverser(panel)
        ui.filter(JTextArea::class.java).single { it.isEditable }.text = "Local note"
        assertTrue(baseline.annotations.isEmpty())
        ui.filter(JButton::class.java).single { it.text == "Save locally" }.doClick(0)
        assertEquals("Local note", baseline.annotations.single().note)
    }
}
