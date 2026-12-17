package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiVariable
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class JavaRefactorPreviewTest : BasePlatformTestCase() {
    fun testOnlyDeclarationsAreEligibleAndConstructorsAreExcluded() {
        val text = "class Example { Example() {} void run() { int count = 1; run(); } }"
        val java = myFixture.configureByText("Example.java", text) as PsiJavaFile
        assertTrue(javaDeclaration(java, text.indexOf("run")) is PsiMethod)
        assertTrue(javaDeclaration(java, text.indexOf("count")) is PsiVariable)
        assertNull(javaDeclaration(java, text.lastIndexOf("run")))
        assertNull(javaDeclaration(java, text.indexOf("Example()")))
        assertNull(javaDeclaration(java, text.length))
        assertEquals(text, myFixture.editor.document.text)
    }

    fun testExtractionRequiresCompleteStatementsInOneBlock() {
        val text = "class Example { void run() { int count = 1; count++; if (true) { count--; } } }"
        val java = myFixture.configureByText("Example.java", text) as PsiJavaFile
        val from = text.indexOf(" int")
        val until = text.indexOf("if")
        val statements = extractionStatements(java, from, until)
        assertEquals(listOf("int count = 1;", "count++;"), statements.map { it.text })
        assertTrue(extractionStatements(java, from + 2, until).isEmpty())
        assertTrue(extractionStatements(java, from, until - 2).isEmpty())
        assertTrue(extractionStatements(java, from, text.lastIndexOf(';') + 1).isEmpty())
        assertTrue(extractionStatements(java, until, from).isEmpty())
        assertTrue(extractionStatements(java, -1, until).isEmpty())
        assertTrue(extractionStatements(java, from, text.length + 1).isEmpty())
        assertEquals(text, myFixture.editor.document.text)
    }

    fun testOnlyBoundedPlainDraftDataIsAccepted() {
        assertTrue(safeRefactorDraft("Example.java:3\nvoid run(int count)"))
        assertFalse(safeRefactorDraft(" "))
        assertFalse(safeRefactorDraft("X".repeat(4097)))
        assertFalse(safeRefactorDraft("Example.java\u0000"))
        assertFalse(safeRefactorDraft("file:///Example.java"))
    }
}
