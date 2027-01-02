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
        assertTrue(item.getValue("properties").jsonObject.keys.containsAll(setOf("old_string", "new_string", "file_path")))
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

    private fun extra(name: String, text: String): Path {
        val path = Files.writeString(Path.of(requireNotNull(project.basePath)).resolve(session).resolve(name), text)
        requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        return path
    }

    fun testScriptBodyPreviewAndExactReplacement() {
        file()
        project.service<RollbackService>().startSession(session)
        for ((name, symbol, declaration) in listOf(
            Triple("main.js", "#run", "export function run() { return /[{}]/.test('}'); }"),
            Triple("service.ts", "Box#run", "export class Box<T> { run(v: T): T { return v; } }"),
            Triple("arrow.ts", "#run", "export const run = (v: number): number => { return v; };")
        )) {
            val text = "// \uD801\uDC00 function run() {}\n$declaration\n"
            val path = extra(name, text)
            val expected = text.replace(if (name.endsWith(".js")) "{ return /[{}]/.test('}'); }" else "{ return v; }",
                "{ throw new Error(); }")
            val args = EditSymbolTool.Args("$session/$name", symbol, "{ throw new Error(); }", "Update", 2)
            var seen = 0
            val tool = EditSymbolTool(editor {
                seen++
                assertEquals(expected, it.proposedContent)
                true
            })
            for (bad in listOf(args.copy(declarationLine = 1), args.copy(newBody = "{} function other() {}"),
                args.copy(newBody = "{ const x = ; }"))) {
                assertTrue(background { tool.execute(bad) } is EditTool.Result.Error)
            }
            assertEquals(0, seen)
            val result = background { tool.execute(args) }
            assertTrue(result.toString(), result is EditTool.Result.Success)
            assertEquals(1, seen)
            assertEquals(expected, Files.readString(path))
        }
    }

    fun testMultiFileEditApprovalStaleAndRollback() {
        val path = file()
        val extra = extra("second.txt", "alpha")
        val ledger = project.service<RollbackService>()
        val run = ledger.startSession(session)
        val args = batch().copy(edits = batch().edits + MultiEditTool.Change("alpha", "beta", "$session/second.txt"))
        val confirm = editor { error("Single file approval not expected") }
        val tool = MultiEditTool(confirm) { diffs ->
            assertEquals(2, diffs.size)
            assertEquals("beta", diffs.last().afterText)
            setOf(0, 1)
        }
        assertTrue(background { MultiEditTool(confirm).execute(args) } is EditTool.Result.Error)
        assertTrue(background { MultiEditTool(confirm) { emptySet() }.execute(args) } is EditTool.Result.Error)
        assertTrue(background { tool.execute(args.copy(edits = args.edits + MultiEditTool.Change("absent", "new"))) } is EditTool.Result.Error)
        assertEquals(original, Files.readString(path))
        assertEquals("alpha", Files.readString(extra))
        val result = background { tool.execute(args) }
        assertTrue(result.toString(), result is EditTool.Result.Success)
        assertEquals(listOf(0, 1), (result as EditTool.Result.Success).appliedIndices)
        assertTrue("long n" in Files.readString(path))
        assertEquals("beta", Files.readString(extra))
        ledger.finishRun(run)
        background { ledger.rollbackRun(run) }
        assertEquals(original, Files.readString(path))
        assertEquals("alpha", Files.readString(extra))
        ledger.startSession(session)
        var reviewed = false
        val stale = MultiEditTool(confirm) { reviewed = true; Files.writeString(extra, "changed"); setOf(0, 1) }
        assertTrue(background { stale.execute(args) } is EditTool.Result.Error)
        assertEquals(original, Files.readString(path))
        assertTrue(reviewed)
        assertEquals("changed", Files.readString(extra))
    }

    fun testMultiFileEditSelectOnlySecondAndShowCount() {
        val path = file()
        val other = extra("other.txt", "old")
        val ledger = project.service<RollbackService>()
        val run = ledger.startSession(session)
        val args = batch().copy(edits = batch().edits + MultiEditTool.Change("old", "new", "$session/other.txt"))
        val tool = MultiEditTool(editor { error("Not a single file") }) { setOf(1) }
        val audit = SaveAudit(project.basePath)
        val result = background { withContext(audit) { tool.execute(args) } } as EditTool.Result.Success
        audit.record(args, result)
        assertEquals(SaveState.PARTIAL, SaveState.of(result, args))
        val report = background { audit.report() }!!
        assertTrue(report, report.contains("verified=1 unresolved=1"))
        assertTrue(report, report.contains("DECLINED") && report.contains("VERIFIED"))
        assertEquals(listOf(1), result.appliedIndices)
        assertEquals(original, Files.readString(path))
        assertEquals("new", Files.readString(other))
        val card = ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolCallDescriptorFactory.create(
            project, MultiEditTool.NAME, args, result)
        assertEquals("other.txt", card.titleMain)
        assertEquals("[1 of 2 files]", card.secondaryBadges.single().text)
        ledger.finishRun(run)
        assertEquals(1, ledger.getRunDiffs(run).size)
        background { ledger.rollbackRun(run) }
        assertEquals("old", Files.readString(other))
    }

    fun testEightEditsWithSixMismatchesAndOneFreshCorrection() {
        file()
        project.service<RollbackService>().startSession(session)
        val audit = SaveAudit(project.basePath)
        val tool = editor { true }
        fun apply(n: Int, old: String): EditTool.Result {
            val args = EditTool.Args("$session/$n.txt", old, "after", "Update")
            val result = background { withContext(audit) { tool.execute(args) } }
            audit.record(args, result)
            return result
        }
        for (n in 1..8) {
            val target = extra("$n.txt", "before")
            val result = apply(n, if (n <= 2) "before" else "missing")
            assertEquals(if (n <= 2) "after" else "before", Files.readString(target))
            assertEquals(if (n <= 2) SaveState.VERIFIED else SaveState.TEXT_NOT_FOUND, SaveState.of(result))
        }
        val summary = background { audit.report() }!!
        assertTrue(summary, summary.startsWith("Incomplete: File saves: verified=2 unresolved=6"))
        assertEquals(6, summary.lines().count { it.startsWith("TEXT_NOT_FOUND ") })
        assertTrue(apply(3,"before") is EditTool.Result.Success)
        assertTrue(background { audit.report() }!!.contains("verified=3 unresolved=5"))
        Files.writeString(Path.of(project.basePath!!, session, "1.txt"), "user revision")
        val changed = background { audit.report() }!!
        assertTrue(changed, changed.contains("verified=2 unresolved=6"))
        assertTrue(changed, changed.contains("UNVERIFIED $session/1.txt"))
    }

    fun testToolCardErrorsAndRejectionDoNotComplete() {
        file()
        project.service<RollbackService>().startSession(session)
        val args = EditTool.Args(relative, "int run()", "int start()", "Update")
        val denied = background { editor { false }.execute(args) }
        assertEquals(SaveState.DECLINED, SaveState.of(denied))
        val stale = EditTool.Result.Error(relative, EditTool.Issue.STALE.hint)
        assertEquals(SaveState.CONFLICT, SaveState.of(stale))
        val missing = EditTool.Result.Error(relative, EditTool.Issue.MISSING.hint)
        val write = WriteTool.Args(relative, original)
        val writer = ConfirmingWriteTool(WriteTool(project, session, HookManager(project))) { _, _ ->
            error("Identical text should never reach approval")
        }
        val same = background { writer.execute(write) }
        assertEquals(SaveState.NO_CHANGE, SaveState.of(same))
        for (result in listOf(denied, stale, missing, same)) {
            val card = if (result is WriteTool.Result) ee.carlrobert.codegpt.toolwindow.agent.ui.ToolCallCard(project, "Write", write)
                else ee.carlrobert.codegpt.toolwindow.agent.ui.ToolCallCard(project, "Edit", args)
            card.complete(true, result)
            val labels = com.intellij.util.ui.UIUtil.findComponentsOfType(card, javax.swing.JLabel::class.java)
            assertTrue(labels.any { it.text == ee.carlrobert.codegpt.CodeGPTBundle.get("ui.tool.failed") })
            assertFalse(labels.any { it.text == ee.carlrobert.codegpt.CodeGPTBundle.get("ui.tool.done") })
        }
    }

    fun testMismatchRecoveryRequiresFreshApproval() {
        val path = file()
        project.service<RollbackService>().startSession(session)
        var seen = 0
        val edit = editor { seen++; true }
        val args = EditTool.Args(relative, "int run(int n) { return 1; }\nwrong", "int run(int n) { return n; }", "Fix")
        assertNull((background { edit.execute(args) } as EditTool.Result.Error).recovery)
        edit.recoveryReader = ReadTool(project, session, HookManager(project))
        val limited = background { withContext(ReadAllowance(0)) { edit.execute(args) } }
        assertNull((limited as EditTool.Result.Error).recovery)
        val failed = background { edit.execute(args) } as EditTool.Result.Error
        assertTrue(failed.toString(), failed.recovery.orEmpty().contains("int run(int n)"))
        assertEquals(0, seen)
        assertEquals(original, Files.readString(path))
        assertTrue(background { edit.execute(args.copy(oldString = args.oldString.substringBefore('\n'))) } is EditTool.Result.Success)
        assertEquals(1, seen)
    }

}
