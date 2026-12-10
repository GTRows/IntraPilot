// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl
import ee.carlrobert.codegpt.agent.rollback.ChangeKind
import ee.carlrobert.codegpt.agent.rollback.RollbackResult
import ee.carlrobert.codegpt.agent.rollback.RollbackService
import ee.carlrobert.codegpt.agent.tools.ConfirmingWriteTool
import ee.carlrobert.codegpt.agent.tools.WriteTool
import ee.carlrobert.codegpt.settings.hooks.HookManager
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

class RollbackServiceTrackingTest : BasePlatformTestCase() {
    override fun createTempDirTestFixture() = TempDirTestFixtureImpl()

    fun testOnlyAnAppliedWriteProducesAPromptSnapshot() {
        val rollback = project.service<RollbackService>()
        val denied = rollback.startSession("no-write")
        val path = fixturePath("rejected.txt")
        assertThat(write("no-write", path, "forbidden", approve = false)).isInstanceOf(WriteTool.Result.Error::class.java)
        rollback.finishRun(denied)
        assertThat(Files.exists(path)).isFalse()
        assertThat(rollback.getRunSnapshot(denied)).isNull()

        val accepted = rollback.startSession("approved-write")
        assertThat(write("approved-write", path, "approved")).isInstanceOf(WriteTool.Result.Success::class.java)
        rollback.finishRun(accepted)
        assertThat(rollback.getRunSnapshot(accepted)?.changes?.single()?.kind).isEqualTo(ChangeKind.ADDED)
        assertThat(rollback.getRunDiffs(accepted).single().afterText).isEqualTo("approved")
    }

    fun testUndoOnePromptRestoresOnlyItsAppliedFile() {
        val rollback = project.service<RollbackService>()
        val first = fixturePath("first.txt")
        val second = fixturePath("second.txt")
        Files.writeString(first, "original")
        val firstRun = rollback.startSession("session")
        assertThat(write("session", first, "first result")).isInstanceOf(WriteTool.Result.Success::class.java)
        rollback.finishRun(firstRun)
        val secondRun = rollback.startSession("session")
        assertThat(write("session", second, "second result")).isInstanceOf(WriteTool.Result.Success::class.java)
        rollback.finishRun(secondRun)

        assertThat(onWorker { rollback.rollbackRun(firstRun) }).isInstanceOf(RollbackResult.Success::class.java)
        assertThat(Files.readString(first)).isEqualTo("original")
        assertThat(Files.readString(second)).isEqualTo("second result")
        assertThat(rollback.getRunSnapshot(firstRun)).isNull()
        assertThat(rollback.getRunSnapshot(secondRun)?.changes).hasSize(1)
    }

    fun testUndoPreflightPreservesAFileChangedAfterTheRunAndOtherFiles() {
        val rollback = project.service<RollbackService>()
        val first = fixturePath("a-safe.txt")
        val editedLater = fixturePath("z-changed.txt")
        Files.writeString(editedLater, "before")
        val run = rollback.startSession("stale")
        assertThat(write("stale", first, "created")).isInstanceOf(WriteTool.Result.Success::class.java)
        assertThat(write("stale", editedLater, "after")).isInstanceOf(WriteTool.Result.Success::class.java)
        rollback.finishRun(run)
        val file = requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(editedLater))
        val document = requireNotNull(FileDocumentManager.getInstance().getDocument(file))
        WriteCommandAction.runWriteCommandAction(project) { document.setText("unsaved user edit") }

        assertThat(onWorker { rollback.rollbackRun(run) }).isInstanceOf(RollbackResult.Failure::class.java)
        assertThat(document.text).isEqualTo("unsaved user edit")
        assertThat(Files.readString(first)).isEqualTo("created")
        assertThat(rollback.getRunDiffs(run)).hasSize(2)
    }

    private fun write(session: String, path: Path, text: String, approve: Boolean = true): WriteTool.Result =
        onWorker { ConfirmingWriteTool(WriteTool(project, session, HookManager(project))) { _, _ -> approve }
            .execute(WriteTool.Args(path.toString(), text)) }

    private fun fixturePath(name: String): Path =
        Files.createDirectories(Path.of(requireNotNull(project.basePath))).resolve(name)

    private fun <T> onWorker(action: suspend () -> T): T =
        PlatformTestUtil.waitForFuture(CompletableFuture.supplyAsync { runBlocking { action() } })
}
