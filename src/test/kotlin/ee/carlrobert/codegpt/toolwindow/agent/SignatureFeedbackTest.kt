package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel

class SignatureFeedbackTest : BasePlatformTestCase() {
    fun testTwoJavaCallSitesAfterParameterChangeRemainReadOnly() {
        val old = "class Example { void check(int a) {} void run() { check(1); check(2); other(); } }"
        val updated = old.replace("int a", "int a, int b")
        val file = myFixture.configureByText("Example.java", updated)
        val scope = CoroutineScope(Dispatchers.Default)
        val drafts = mutableListOf<String>()
        try {
            val review = EditorChanges(project, "fixture", scope) { drafts.add(it) }
            val delta = signatureChanges(review.signatures(file.name, old), review.signatures(file.name, updated)).single()
            val calls = PsiTreeUtil.findChildrenOfType(file, PsiMethodCallExpression::class.java)
                .filter { linkedCallMatch(it, delta.first) != null }
            assertEquals(setOf("check(1)", "check(2)"), calls.map { it.text }.toSet())
            assertTrue(drafts.isEmpty())
            assertEquals(updated, file.text)
        } finally {
            scope.cancel()
        }
    }
}
