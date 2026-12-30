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
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Status
import ee.carlrobert.codegpt.settings.hooks.HookManager
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

class ProjectCodeMapTest : BasePlatformTestCase() {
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

    fun testImpactFollowsOnlyResolvedEdgesAndRequiresUniqueDeclaration() {
        val root = fixtureRoot()
        add(root, "sample/Actions.java", """
            package sample;
            class Actions {
                void commit() {}
                void commit(int n) {}
            }
            class Service {
                void save() { new Actions().commit(); }
                void unrelated() { new Actions().commit(1); }
            }
            class Controller {
                void submit() { new Service().save(); }
            }
            class ControllerTest {
                void verifies() { new Controller().submit(); }
            }
            class Unrelated {
                void commit() {}
                void ignored() { commit(); }
            }
        """.trimIndent())
        val args = Args("sample.Actions#commit", mode = "impact", path = "map-src")
        val ambiguous = run(args)
        assertEquals(Status.FAILED, ambiguous.status)
        assertTrue(ambiguous.output, ambiguous.output.contains("Ambiguous"))
        val result = run(args.copy(pattern = "sample.Actions#commit:3"))
        assertEquals(result.output, listOf(7, 11, 14), result.matches.map { it.line })
        assertTrue(result.output, "hop 3" in result.output && "ControllerTest#verifies" in result.output)
        assertFalse(result.output, "Unrelated" in result.output || "unrelated" in result.output)
        assertEquals(1, run(args.copy(pattern = "sample.Actions#commit:3", limit = 1)).matches.size)
    }

    fun testMapRefreshesOnlyTheEditedDocumentAndKeepsInferencesSeparate() {
        val root = fixtureRoot()
        val file = add(root, "sample/Stock.java", "package sample; class Stock { void reserve() {} }")
        add(root, "sample/Order.java", "package sample; class Order { void submit() { new Stock().reserve(); } }")
        add(root, ".ai/Hidden.java", "class Hidden { void reserve() {} }")
        val map = project.service<ProjectCodeMap>()
        val args = Args("reserve", mode = "map", path = "map-src")
        val cold = System.nanoTime()
        val result = run(args)
        val coldDuration = System.nanoTime() - cold
        assertTrue(result.output, result.matches.first().text.contains("Stock#reserve()"))
        assertTrue(result.output, "inferred calls by name: reserve" in result.output)
        assertFalse(result.output.contains("Hidden"))
        val warm = System.nanoTime()
        assertEquals(result.matches, run(args).matches)
        println("Synthetic project map cold-ns=$coldDuration warm-ns=" + (System.nanoTime() - warm))
        assertTrue(map.status(), "0 refreshed" in map.status())
        val doc = requireNotNull(FileDocumentManager.getInstance().getDocument(file))
        val initial = doc.text
        try {
            WriteCommandAction.runWriteCommandAction(project) {
                doc.setText("package sample; class Stock { void allocate() {} }")
            }
            PsiDocumentManager.getInstance(project).commitDocument(doc)
            val updated = run(args.copy(pattern = "allocate"))
            assertTrue(updated.output, "Stock#allocate()" in updated.output)
            assertTrue(map.status(), "1 refreshed" in map.status())
            assertEquals(1, run(args.copy(pattern = "*", limit = 1)).matches.size)
            assertTrue(run(args.copy(path = "map-src/.ai")).matches.isEmpty())
        } finally {
            WriteCommandAction.runWriteCommandAction(project) { doc.setText(initial) }
            PsiDocumentManager.getInstance(project).commitDocument(doc)
        }
    }

    fun testTextUsesUnsavedBufferAndIncludesPartialWords() {
        val root = fixtureRoot()
        val file = add(root, "doc/Example.txt", "old-value")
        add(root, "doc/Other.txt", "prefixmarkerSuffix")
        val doc = requireNotNull(FileDocumentManager.getInstance().getDocument(file))
        WriteCommandAction.runWriteCommandAction(project) { doc.setText("new marker") }
        val args = Args("marker", path = "map-src/doc", mode = "text")
        assertEquals(2, run(args).matches.size)
        assertEquals(0, run(args.copy(pattern = "old-value")).matches.size)
        assertEquals("old-value", Files.readString(file.toNioPath()))
    }

    fun testAlternativesAreBoundedAndKeepOriginalFileScope() {
        val root = fixtureRoot()
        add(root, "in/Terms.txt", "warehouse\ndepot\nstore")
        add(root, "out/Terms.txt", "warehouse")
        val map = project.service<ProjectCodeMap>()
        val previous = map.dictionary()
        try {
            map.setDictionary("inventory=inventory, warehouse,Warehouse,depot, store")
            val result = run(Args("inventory", path = "map-src/in/Terms.txt", scope = "file", mode = "text"))
            assertEquals(result.output, listOf("warehouse", "depot"), result.matches.map { it.text })
            assertTrue(result.output, "Original literal: no matches" in result.output &&
                "Alternative 'depot'" in result.output)
            assertTrue(result.matches.all { "/in/" in it.file })
        } finally {
            map.setDictionary(previous)
        }
    }

    fun testBoundedZeroAndNarrowHit() {
        val root = fixtureRoot()
        repeat(130) { i -> add(root, "wide/f$i/Entry$i.java", "class Entry$i { void marker${i}Tail() {} }") }
        val all = Args("*", mode = "map", path = "map-src/wide")
        val capped = run(all)
        assertTrue(capped.output, "128 files" in capped.output)
        assertTrue(IntelliJSearchTool.Limit.TRAVERSAL in capped.limits)
        val index = ProjectFileIndex.getInstance(project)
        val files = mutableListOf<String>()
        val folder = requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(root.resolve("wide")))
        index.iterateContentUnderDirectory(folder, { file ->
            if (!file.isDirectory) files += file.name
            true
        })
        val last = files.last().removePrefix("Entry").removeSuffix(".java").toInt()
        val query = all.copy(pattern = "ker${last}Tail")
        val broad = run(query)
        assertTrue(broad.output, broad.matches.isEmpty())
        assertTrue(IntelliJSearchTool.Limit.TRAVERSAL in broad.limits)
        assertFalse(broad.definitiveEmpty())
        val tool = IntelliJSearchTool(project, "synthetic", HookManager(project))
        val rendered = tool.encodeResultToString(broad, ee.carlrobert.codegpt.agent.koogJsonSerializer)
        val clipped = tool.encodeResultToString(broad.copy(coverage = IntelliJSearchTool.Coverage.COMPLETE,
            displayClipped = true), ee.carlrobert.codegpt.agent.koogJsonSerializer)
        assertTrue(clipped, "Display clipped" in clipped && "Total matches" !in clipped)
        assertTrue(rendered, "Coverage: PARTIAL" in rendered && "Total matches: 0" !in rendered)
        assertEquals(1, run(query.copy(path = "map-src/wide/f$last")).matches.size)
        assertTrue(run(Args("missing", mode = "text", path = "map-src/wide/f$last")).definitiveEmpty())
    }

    fun testWarmMapRetainsPerFileTraversalLimit() {
        val body = (1..55).joinToString("\n") { "void operation$it() {}" }
        add(fixtureRoot(), "Oversized.java", "class Oversized { $body }")
        val args = Args("ation55", mode = "map", path = "map-src/Oversized.java")
        repeat(2) {
            val result = run(args)
            assertTrue(result.output, result.matches.isEmpty())
            assertTrue(result.output, IntelliJSearchTool.Limit.TRAVERSAL in result.limits)
            assertFalse(result.definitiveEmpty())
        }
    }

    fun testIncompleteAlternativesPreserveHitsWithoutClaimingAbsence() {
        add(fixtureRoot(), "input.txt", "present")
        val first = run(Args("unrelated", mode = "text", path = "map-src/input.txt"))
        assertTrue(first.definitiveEmpty())
        val hit = run(Args("present", mode = "text", path = "map-src/input.txt"))
        val lead = hit.copy(status = Status.TIMED_OUT, totalMatches = null)
        val recovered = first.withAlternatives(listOf("one" to lead), 10)
        assertEquals(hit.matches, recovered.matches)
        assertTrue(recovered.timedOut())
        assertFalse(recovered.definitiveEmpty())
        for (status in listOf(Status.TIMED_OUT, Status.DENIED)) {
            val failed = first.copy(status = status, totalMatches = null)
            val partial = first.withAlternatives(listOf("one" to hit, "two" to failed), 10)
            assertEquals(hit.matches, partial.matches)
            assertEquals(IntelliJSearchTool.Coverage.PARTIAL, partial.coverage)
            assertFalse(first.withAlternatives(listOf("one" to failed), 10).definitiveEmpty())
        }
    }

    fun testTimeoutKeepsCountUnknownAndOnlySuggestsScopedFilenameLeads() {
        val root = fixtureRoot()
        val lead = add(root, "in/Entry.txt", "private-content")
        add(root, "out/Entry.txt", "other")
        val args = Args("Entry.txt", scope = "directory", path = "map-src/in", mode = "text")
        val result = run(args, recover = true)
        assertEquals(Status.TIMED_OUT, result.status)
        assertNull(result.totalMatches)
        assertEquals(result.output, listOf(lead.path), result.matches.map { it.file })
        assertFalse(result.output, "private-content" in result.output || "Total matches" in result.output)
        assertTrue(run(args.copy(fileType = "java"), recover = true).matches.isEmpty())
        assertTrue(run(args.copy(path = "missing"), recover = true).matches.isEmpty())
        assertTrue(run(args.copy(path = "map-src/.ai"), recover = true).matches.isEmpty())
    }
}
