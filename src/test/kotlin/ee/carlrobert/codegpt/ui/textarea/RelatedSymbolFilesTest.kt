package ee.carlrobert.codegpt.ui.textarea

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

class RelatedSymbolFilesTest : BasePlatformTestCase() {
    override fun createTempDirTestFixture() = TempDirTestFixtureImpl()

    fun testRelatedFilesIdentifyDirectReferencesAndRecheckDirtyEditors() {
        val root = Files.createDirectories(Path.of(requireNotNull(project.basePath)))
        val fs = LocalFileSystem.getInstance()
        val dir = requireNotNull(fs.refreshAndFindFileByNioFile(root))
        if (!com.intellij.openapi.roots.ProjectFileIndex.getInstance(project).isInContent(dir)) {
            PsiTestUtil.addContentRoot(myFixture.module, dir)
        }
        val src = Files.createDirectories(root.resolve("related-symbols"))
        PsiTestUtil.addSourceRoot(myFixture.module, requireNotNull(fs.refreshAndFindFileByNioFile(src)))
        fun add(name: String, content: String) =
            requireNotNull(fs.refreshAndFindFileByNioFile(Files.writeString(src.resolve(name), content)))
        add("Target.java", "class Target { void inspectTarget() {} }")
        val source = add("Related.java", "class Related { void check() { new Target().inspectTarget(); } }")
        add("Unrelated.java", "class Unrelated {}")
        val files = PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking { findComposerSymbols(project, "inspectTarget").single().relatedFiles(project) }
        })
        val related = files.single()
        assertEquals(source, related.file)
        assertEquals(source.length, related.bytes)
        assertTrue(related.current(project))
        val doc = requireNotNull(FileDocumentManager.getInstance().getDocument(source))
        WriteCommandAction.runWriteCommandAction(project) { doc.setText("class Related {}") }
        assertFalse(related.current(project))
    }
}
