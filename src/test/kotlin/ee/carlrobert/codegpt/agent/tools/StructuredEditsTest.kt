package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.components.service
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.ReadAllowance
import ee.carlrobert.codegpt.agent.ToolSpecs
import ee.carlrobert.codegpt.agent.rollback.RollbackService
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.EditPayload
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalRequest
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

class StructuredEditsTest : BasePlatformTestCase() {
    private val session get() = "structured-" + getTestName(false)
    private val relative get() = "$session/Sample.java"
    private val original = "class Sample {\n    /** Keep */ int run() { return 1; }\n    int run(int n) { return 1; }\n}\n"

    private fun file(): Path {
        val root = Files.createDirectories(Path.of(requireNotNull(project.basePath)))
        val fs = LocalFileSystem.getInstance()
        val folder = requireNotNull(fs.refreshAndFindFileByNioFile(root))
        if (!ProjectFileIndex.getInstance(project).isInContent(folder)) PsiTestUtil.addContentRoot(myFixture.module, folder)
        val source = Files.createDirectories(root.resolve(session))
        PsiTestUtil.addSourceRoot(myFixture.module, requireNotNull(fs.refreshAndFindFileByNioFile(source)))
        return Files.writeString(source.resolve("Sample.java"), original).also {
            requireNotNull(fs.refreshAndFindFileByNioFile(it))
        }
    }

    private fun editor(approve: (EditPayload) -> Boolean) =
        ConfirmingEditTool(EditTool(project, session, HookManager(project))) { name, details ->
            assertEquals("Edit", name)
            approve(ToolApprovalRequest.fromDetails(ToolApprovalType.EDIT, name, details).payload as EditPayload)
        }

    private fun <T> background(op: suspend () -> T): T =
        PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync { runBlocking { op() } })

    private fun batch() = MultiEditTool.Args(relative, listOf(
        MultiEditTool.Change("int n", "long n"), MultiEditTool.Change("run()", "start()")
    ), "Update both")

    fun testMultiEditSingleApprovalAndRollback() {
        val path = file()
        val rollback = project.service<RollbackService>()
        val run = rollback.startSession(session)
        val expected = original.replace("int n", "long n").replace("run()", "start()")
        var approvals = 0
        val tool = MultiEditTool(editor {
            approvals++
            assertTrue(it.adjusted)
            assertEquals(original, it.beforeContent)
            assertEquals(expected, it.proposedContent)
            true
        })
        val result = background { tool.execute(batch()) }
        assertTrue(result.toString(), result is EditTool.Result.Success)
        assertEquals(2, (result as EditTool.Result.Success).replacementsMade)
        assertEquals(1, approvals)
        assertEquals(expected, Files.readString(path))
        rollback.finishRun(run)
        assertEquals(1, rollback.getRunDiffs(run).size)
        background { rollback.rollbackRun(run) }
        assertEquals(original, Files.readString(path))
    }

    fun testAmbiguityOverlapAndMissingMatchNeverPartiallyApply() {
        val path = file()
        val confirm = editor { error("Unexpected approval") }
        val multi = MultiEditTool(confirm)
        for (old in listOf("int run()", "missing", "return 1;", "run()")) {
            val args = batch().copy(edits = listOf(batch().edits.last(), MultiEditTool.Change(old, "other")))
            assertTrue(background { multi.execute(args) } is EditTool.Result.Error)
        }
        val edit = EditTool.Args(relative, "return 1;", "return 2;", "Update")
        assertEquals(EditTool.Issue.AMBIGUOUS.hint, (background { confirm.execute(edit) } as EditTool.Result.Error).error)
        assertEquals(original, Files.readString(path))
        project.service<RollbackService>().startSession(session)
        val all = editor { it.replaceAll }
        assertTrue(background { all.execute(edit.copy(replaceAll = true)) } is EditTool.Result.Success)
        assertEquals(original.replace("return 1;", "return 2;"), Files.readString(path))
    }

    fun testSymbolRequiresUnambiguousTargetAndValidBody() {
        val path = file()
        project.service<RollbackService>().startSession(session)
        val expected = original.replace("int n) { return 1;", "int n) { return n;")
        val args = EditSymbolTool.Args(relative, "Sample#run", "{ return n; }", "Use input")
        var approvals = 0
        val tool = EditSymbolTool(editor {
            approvals++
            assertEquals(expected, it.proposedContent)
            true
        })
        for (bad in listOf(args, args.copy(declarationLine = 4), args.copy(declarationLine = 3, newBody = "{ x = ; }"),
            args.copy(declarationLine = 3, newBody = "{} void other() {}"))) {
            assertTrue(background { tool.execute(bad) } is EditTool.Result.Error)
        }
        assertEquals(0, approvals)
        val result = background { tool.execute(args.copy(declarationLine = 3)) }
        assertTrue(result.toString(), result is EditTool.Result.Success)
        assertEquals(1, approvals)
        assertEquals(expected, Files.readString(path))
    }

    fun testRejectCancelAndStale() {
        val path = file()
        val denied = MultiEditTool(editor { false })
        assertEquals(EditTool.Issue.REJECTED.hint, (background { denied.execute(batch()) } as EditTool.Result.Error).error)
        val cancelled = MultiEditTool(editor { throw CancellationException() })
        assertTrue(background {
            try { cancelled.execute(batch()); false } catch (_: CancellationException) { true }
        })
        assertEquals(original, Files.readString(path))
        val stale = MultiEditTool(editor { Files.writeString(path, original + "// newer\n"); true })
        assertTrue(background { stale.execute(batch()) } is EditTool.Result.Error)
        assertEquals(original + "// newer\n", Files.readString(path))
    }

    fun testTransmittedSchemasAndInvalidInput() {
        val generator = ee.carlrobert.codegpt.agent.clients.AgentToolSchemaGenerator()
        val confirm = editor { error("No approval") }
        val multi = generator.generate(MultiEditTool(confirm).descriptor)
        val fields = multi.getValue("properties").jsonObject
        val item = fields.getValue("edits").jsonObject.getValue("items").jsonObject
        assertEquals(setOf("old_string", "new_string"), item.getValue("required").jsonArray.map { it.jsonPrimitive.content }.toSet())
        assertTrue(item.getValue("properties").jsonObject.keys.containsAll(setOf("old_string", "new_string")))
        val single = generator.generate(EditSymbolTool(confirm).descriptor)
        assertTrue(single.getValue("properties").jsonObject.keys.containsAll(setOf("file_path", "symbol", "new_body", "short_description", "declaration_line")))
        assertFalse(single.getValue("required").jsonArray.any { it.jsonPrimitive.content == "declaration_line" })
        assertNull(ToolSpecs.decodeArgsOrNull("MultiEdit", """{"file_path":"Sample.java","short_description":"Update","edits":[{"old_string":"old"}]}"""))
    }

    fun testModelArgumentsAndBatchBudget() {
        val json = """{"file_path":"src/Sample.java","edits":[{"old_string":"int n","new_string":"long n"},{"old_string":"run()","new_string":"start()"}],"short_description":"Update both"}"""
        assertEquals(batch().copy(filePath = "src/Sample.java"), ToolSpecs.decodeArgsOrNull("MultiEdit", json))
        val symbol = """{"file_path":"src/Sample.java","symbol":"Sample#run","new_body":"{}","declaration_line":2,"short_description":"Update"}"""
        assertTrue(ToolSpecs.decodeArgsOrNull("EditSymbol", symbol) is EditSymbolTool.Args)
        assertNull(ReadTool.pageBudget(128, targeted = true))
        assertTrue(requireNotNull(ReadTool.pageBudget(448, targeted = true)).lines >= 1)
        assertNull(ReadAllowance.perRead(null, 512, 1000, 1))
        assertEquals(0, ReadAllowance.perRead(8192, 2048, 7000, 1))
        val remaining = ReadAllowance.perRead(8192, 2048, 2048, 2)
        assertEquals(2048, remaining)
        runBlocking {
            withContext(ReadAllowance(remaining)) { assertEquals(2048, ReadAllowance.current()) }
            assertNull(ReadAllowance.current())
        }
    }
}
