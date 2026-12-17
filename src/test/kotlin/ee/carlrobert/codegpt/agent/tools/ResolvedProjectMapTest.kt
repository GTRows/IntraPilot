package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Args
import ee.carlrobert.codegpt.settings.hooks.HookManager
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

class ResolvedProjectMapTest : BasePlatformTestCase() {
    private fun fixtureRoot(): Path {
        val root = Files.createDirectories(Path.of(requireNotNull(project.basePath)))
        val fs = LocalFileSystem.getInstance()
        val folder = requireNotNull(fs.refreshAndFindFileByNioFile(root))
        if (!ProjectFileIndex.getInstance(project).isInContent(folder)) PsiTestUtil.addContentRoot(myFixture.module, folder)
        val source = Files.createDirectories(root.resolve("map-src"))
        PsiTestUtil.addSourceRoot(myFixture.module, requireNotNull(fs.refreshAndFindFileByNioFile(source)))
        return source
    }

    private fun add(root: Path, name: String, content: String): VirtualFile {
        val path = root.resolve(name)
        Files.createDirectories(path.parent)
        Files.writeString(path, content)
        return requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
    }

    private fun run(args: Args, recover: Boolean = false): IntelliJSearchTool.Result =
        PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync {
            runBlocking {
                val tool = IntelliJSearchTool(project, "synthetic", HookManager(project))
                if (recover) tool.recoverTimeout(args) else tool.execute(args)
            }
        })

    private fun sources(root: Path): VirtualFile {
        add(root, "sample/Cart.java", """
            package sample;
            class Cart {
                void checkout() {
                    new Store().lookup(1);
                }
            }
        """.trimIndent())
        add(root, "sample/Other.java", "package sample; class Other { void lookup(int key) {} }")
        return add(root, "sample/Store.java", """
            package sample;
            class Store {
                void lookup(int key) {}
                void lookup(boolean key) {}
            }
        """.trimIndent())
    }

    private fun caller(args: Args): String {
        val result = run(args)
        val match = result.matches.singleOrNull { it.text == "sample.Cart#checkout()" }
        assertNotNull(result.output, match)
        return requireNotNull(match?.context)
    }

    fun testResolvedCallUsesCorrectOverloadAndRefreshesWhenOnlyTargetChanges() {
        val store = sources(fixtureRoot())
        val args = Args("checkout", mode = "map", path = "map-src")
        val evidence = caller(args)
        assertTrue(evidence, "resolved L4 -> map-src/sample/Store.java:3 sample.Store#lookup(int)" in evidence)
        assertFalse(evidence, "Other.java" in evidence || "lookup(boolean)" in evidence)
        assertEquals(evidence, caller(args))
        val graph = project.service<ProjectCodeMap>()
        assertTrue(graph.status(), "0 refreshed" in graph.status())
        val doc = requireNotNull(FileDocumentManager.getInstance().getDocument(store))
        val initial = doc.text
        fun replace(text: String) {
            WriteCommandAction.runWriteCommandAction(project) { doc.setText(text) }
            PsiDocumentManager.getInstance(project).commitDocument(doc)
        }
        try {
            replace("\n$initial")
            val moved = caller(args)
            assertTrue(moved, "Store.java:4 sample.Store#lookup(int)" in moved)
            assertTrue(graph.status(), "1 refreshed" in graph.status())
            replace(initial.replace("lookup(int key)", "renamed(int key)"))
            val missing = caller(args)
            assertFalse(missing, "resolved L" in missing || "Other.java" in missing)
            assertTrue(missing, "inferred calls by name: lookup" in missing)
        } finally {
            replace(initial)
        }
    }

    fun testWarmGraphDoesNotRevealTargetsExcludedByScopeOrRules() {
        val root = fixtureRoot()
        sources(root)
        val args = Args("checkout", mode = "map", path = "map-src")
        assertTrue("Store.java" in caller(args))
        val narrow = caller(args.copy(scope = "file", path = "map-src/sample/Cart.java"))
        assertFalse(narrow, "Store" in narrow || "resolved L" in narrow)
        val settings = Files.createDirectories(root.parent.resolve(".intrapilot")).resolve("settings.json")
        Files.writeString(settings, """{"ignore":["map-src/sample/Store.java"]}""")
        val restricted = caller(args)
        assertFalse(restricted, "Store" in restricted || "resolved L" in restricted || "Other.java" in restricted)
    }

    fun testLargeCandidateSetUsesExplicitResolutionBudget() {
        val root = fixtureRoot()
        val body = (1..30).joinToString("\n") {
            "void call$it() { one(); two(); three(); }"
        }
        add(root, "large/Example.java",
            "package large; class Example { void one() {} void two() {} void three() {} $body }")
        val result = run(Args("*", mode = "map", path = "map-src/large", limit = 5))
        assertTrue(result.output, "Resolution budget reached." in result.output)
        assertTrue(result.output, "64 resolved Java edges" in result.output)
        assertEquals(5, result.matches.size)
    }
}
