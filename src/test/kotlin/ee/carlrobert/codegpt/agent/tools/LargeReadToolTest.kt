package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.koogJsonSerializer
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.tokens.countTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

class LargeReadToolTest : BasePlatformTestCase() {
    private fun root(): Path {
        val root = Files.createDirectories(Path.of(requireNotNull(project.basePath)))
        val folder = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root))
        if (!ProjectFileIndex.getInstance(project).isInContent(folder)) {
            PsiTestUtil.addContentRoot(myFixture.module, folder)
        }
        return root
    }

    fun testLargeReadStopsAtBoundAndDoesNotIncreaseMutationOrOtherReaderLimits() {
        val path = root().resolve("LargeRead.txt")
        val suffix = "\r\nsecond\rthird\nfourth".toByteArray()
        val chunk = ByteArray(8192) { 65 }
        Files.newOutputStream(path).use { output ->
            repeat(ProjectFileAccess.MAX_READ_BYTES / chunk.size - 1) { output.write(chunk) }
            output.write(chunk, 0, chunk.size - suffix.size)
            output.write(suffix)
        }
        val access = ProjectFileAccess(project.basePath)
        assertEquals(16L * 1024 * 1024, Files.size(path))
        assertTrue(runCatching { access.readChecked(path) { it } }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { access.revision(path) }.exceptionOrNull() is IllegalArgumentException)
        val reader = ReadTool(project, "large", HookManager(project))
        fun read(offset: Int, limit: Int) = runBlocking { reader.execute(ReadTool.Args(path.toString(), offset, limit)) }
        val line = read(1, 1) as ReadTool.Result.Success
        assertTrue(line.clipped)
        assertEquals("1\t" + "A".repeat(2000), line.content)
        assertEquals("2\tsecond\n3\tthird\n4\tfourth", (read(2, 3) as ReadTool.Result.Success).content)
        Files.write(path, byteArrayOf(65), StandardOpenOption.APPEND)
        assertTrue((read(1, 1) as ReadTool.Result.Error).error.contains("16 MiB"))
    }

    fun testScannerHandlesSplitCrLfCancellationAndBinaryBeyondClippedPrefix() {
        val tool = ReadTool(project, "scan", HookManager(project))
        val text = "\uFEFF" + "x".repeat(4094) + "\r\n\r\ny\nz"
        val lines = tool.boundedLines(text.reader(), 0) {}.asSequence().toList()
        assertEquals(listOf("x".repeat(2001), "", "y", "z"), lines)
        val binary = "x".repeat(6000) + "\u0000\nhidden"
        val invalid = runCatching { tool.boundedLines(binary.reader(), 1) {}.next() }
        assertTrue(invalid.exceptionOrNull() is IllegalArgumentException)
        var checks = 0
        val cancelled = runCatching {
            tool.boundedLines("a".repeat(20000).reader(), 1) {
                if (++checks == 3) throw CancellationException("stop")
            }.hasNext()
        }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
        assertEquals(3, checks)
    }

    fun testLiveBudgetAffectsCachedAndDirtyPagesAndNextOffset() {
        assertEquals(ReadTool.PageBudget(250, 2000), ReadTool.pageBudget(null))
        assertEquals(ReadTool.PageBudget(500, 8192), ReadTool.pageBudget(Int.MAX_VALUE))
        assertNull(ReadTool.pageBudget(0))
        val path = Files.writeString(root().resolve("ReadBudget.txt"), "a\n".repeat(600))
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        myFixture.openFileInEditor(file)
        var remaining: Int? = null
        val reader = ReadTool(project, "live", HookManager(project)) { remaining }
        fun page() = runBlocking { reader.execute(ReadTool.Args(file.path)) }
        assertEquals(250, (page() as ReadTool.Result.Success).lineCount)
        remaining = 128_000
        val large = page() as ReadTool.Result.Success
        assertEquals(500, large.lineCount)
        assertSame(large, page())
        remaining = 2048
        val small = page() as ReadTool.Result.Success
        assertEquals(20, small.lineCount)
        assertTrue(small.truncated)
        assertTrue(reader.encodeResultToString(small, koogJsonSerializer).contains("offset=21."))
        WriteCommandAction.runWriteCommandAction(project) {
            myFixture.editor.document.insertString(0, "word ".repeat(390))
        }
        val dirty = page() as ReadTool.Result.Success
        assertTrue(dirty.unsaved)
        assertTrue(dirty.clipped)
        assertTrue(dirty.content.startsWith("1\tword"))
        assertTrue(reader.encodeResultToString(dirty, koogJsonSerializer).countTokens() <= 256)
        remaining = 0
        assertTrue((page() as ReadTool.Result.Error).error.contains("compact"))
    }

    fun testLargePageRejectsChangesAndInvalidEncoding() {
        val path = root().resolve("LargeInvalid.txt")
        val bytes = ByteArray(1024 * 1024 + 1) { 97 }
        Files.write(path, bytes)
        val access = ProjectFileAccess(project.basePath)
        val stale = runCatching {
            access.readPageChecked(path) {
                Files.write(path, byteArrayOf(0xc3.toByte(), 0x28), StandardOpenOption.APPEND)
            }
        }
        assertEquals("File changed while reading", stale.exceptionOrNull()?.message)
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        file.charset = Charsets.UTF_8
        val tool = ReadTool(project, "malformed", HookManager(project))
        val result = runBlocking { tool.execute(ReadTool.Args(file.path, 1, 1)) } as ReadTool.Result.Error
        assertTrue(result.error.contains("UTF-8"))
    }

    fun testWideWebProjectRepeatedTargetedReads() {
        val root = Files.createDirectories(root().resolve("assets"))
        val wide = "const entry = '" + "x".repeat(16384) + "';"
        val text = "// line\n".repeat(3000) + wide
        repeat(500) { Files.writeString(root.resolve("asset$it.js"), text + "/*$it*/") }
        val tool = ReadTool(project, "web", HookManager(project))
        val times = runBlocking {
            (0 until 100).map {
                val n = it * 5
                val path = root.resolve("asset$n.js")
                val start = System.nanoTime()
                val result = tool.execute(ReadTool.Args(path.toString(), 3001, 1, 16001))
                assertTrue(result.toString(), result is ReadTool.Result.Success && result.content.endsWith("/*$n*/"))
                (System.nanoTime() - start) / 1000
            }
        }
        println("WideProject files=500 lines=1500500 readUs=$times")
    }

    fun testSuccessiveLongLinesReportEachContinuation() {
        val path = Files.writeString(root().resolve("several.js"), "a".repeat(2400) + "\n" + "b".repeat(2400))
        val reader = ReadTool(project, "successive", HookManager(project)) { 128000 }
        fun page(line: Int) = runBlocking { reader.execute(ReadTool.Args(path.toString(), line, 2)) } as ReadTool.Result.Success
        val first = page(1)
        assertTrue(first.truncated)
        assertEquals(1, first.endLine)
        assertEquals(2001, first.nextColumn)
        val second = page(2)
        assertEquals(2, second.clippedLine)
        assertEquals(2001, second.nextColumn)
    }

    fun testLongLineColumnContinuationDiskAndDirtyDocument() {
        val text = "x".repeat(1999) + "\uD801\uDC00" + "a".repeat(4000) + "END"
        val path = Files.writeString(root().resolve("wide.js"), "start\n$text\nnext")
        val reader = ReadTool(project, "columns", HookManager(project)) { 128000 }
        fun checkSlices(expected: String, unsaved: Boolean) {
            var column: Int? = 1
            val all = StringBuilder()
            while (column != null) {
                val next = column
                val page = runBlocking { reader.execute(ReadTool.Args(path.toString(), 2, 1, next)) } as ReadTool.Result.Success
                assertEquals(unsaved, page.unsaved)
                all.append(page.content.substringAfter('\t'))
                assertTrue(page.nextColumn == null || page.nextColumn > next)
                assertFalse(all.last().isHighSurrogate())
                column = page.nextColumn
            }
            assertEquals(expected, all.toString())
        }
        checkSlices(text, false)
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        myFixture.openFileInEditor(file)
        WriteCommandAction.runWriteCommandAction(project) {
            myFixture.editor.document.insertString(6, "new")
        }
        checkSlices("new$text", true)
        assertTrue(runBlocking { reader.execute(ReadTool.Args(path.toString(), 2, 2, 10)) } is ReadTool.Result.Error)
    }

}
