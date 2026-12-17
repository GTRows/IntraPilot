package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Args
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Status
import ee.carlrobert.codegpt.settings.hooks.HookManager
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

class SearchScopeRegressionTest : BasePlatformTestCase() {
    private fun fixtureRoot(): Path {
        val root = Files.createDirectories(Path.of(requireNotNull(project.basePath)))
        val fs = LocalFileSystem.getInstance()
        val folder = requireNotNull(fs.refreshAndFindFileByNioFile(root))
        if (!ProjectFileIndex.getInstance(project).isInContent(folder)) PsiTestUtil.addContentRoot(myFixture.module, folder)
        val source = Files.createDirectories(root.resolve("scope-test-src"))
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

    fun testBareIgnoredAncestorHidesCachedSymbolsAndSearchResults() {
        val root = fixtureRoot()
        val hidden = add(root, "hidden/Secret.java",
            "package hidden; class Secret { void marker() {} void call() { marker(); } }")
        val other = add(root, "hiddenSibling/Visible.java",
            "package hiddenSibling; class Visible { void marker() {} }")
        val args = Args("marker", mode = "map", path = "scope-test-src")
        assertTrue(run(args).matches.any { it.file == hidden.path })
        val settings = Files.createDirectories(root.parent.resolve(".intrapilot")).resolve("settings.json")
        val backup = if (Files.exists(settings)) Files.readAllBytes(settings) else null
        try {
            Files.writeString(settings, """{"ignore":["scope-test-src/hidden"]}""")
            for (mode in listOf("map", "text", "regex", "names")) {
                val result = run(args.copy(mode = mode))
                assertEquals(result.output, Status.COMPLETE, result.status)
                assertTrue(result.output, result.matches.any { it.file == other.path })
                assertFalse(result.output, result.matches.any { it.file == hidden.path })
            }
            for (query in listOf(
                Args("Secret.java", mode = "names", path = "scope-test-src/hidden"),
                Args("*", mode = "list", path = "scope-test-src/hidden"),
                Args("*.java", mode = "glob", path = "scope-test-src/hidden"),
                Args("marker", mode = "text", path = hidden.path),
                Args("marker", mode = "callers", path = "scope-test-src/hidden"),
                Args("hidden.Secret#marker", mode = "impact", path = "scope-test-src")
            )) {
                val result = run(query)
                assertTrue(result.output, result.matches.isEmpty())
                assertFalse(result.output, result.output.contains("Secret.java"))
            }
            val timeout = run(Args("Secret.java", mode = "text", path = "scope-test-src"), recover = true)
            assertTrue(timeout.matches.isEmpty())
        } finally {
            if (backup != null) Files.write(settings, backup) else Files.deleteIfExists(settings)
        }
    }

    fun testQualifiedImpactSkipsUnrelatedSameNameDeclarations() {
        val root = fixtureRoot()
        val noise = (1..80).joinToString("\n") { "class Other$it { void save() {} }" }
        add(root, "many/Others.java", "package many;\n$noise")
        val file = add(root, "many/Focus.java",
            "package many; class Focus { void save() {} void dispatch() { save(); } }")
        val result = run(Args("many.Focus#save", mode = "impact", path = "scope-test-src/many", limit = 1))
        assertEquals(result.output, listOf(file.path), result.matches.map { it.file })
        assertTrue(result.output, result.matches.single().text.contains("Focus#dispatch"))
    }

    fun testFuzzyCandidatesStayBoundedWithStableTieOrder() {
        val top = RankedSearchNames(3)
        for (i in 1..10000) top.offer("symbol$i", i)
        top.offer("another", 10000)
        top.offer("another", 10000)
        assertEquals(listOf("another", "symbol10000", "symbol9999"), top.names())
    }
}
