// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.JSONSerializer
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiDocumentManager
import ee.carlrobert.codegpt.agent.rollback.RollbackService
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.tokens.truncateToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Paths

/**
 * Writes content to files, creating new files or overwriting existing ones.
 *
 * Uses IntelliJ's Document API for proper IDE integration with undo/redo support.
 * Limits writes to approved text files within the project root.
 */
class WriteTool(
    private val project: Project,
    private val sessionId: String,
    hookManager: HookManager,
) : BaseTool<WriteTool.Args, WriteTool.Result>(
    workingDirectory = project.basePath ?: System.getProperty("user.dir"),
    name = NAME,
    description = """
        Writes content to a file, creating it if it doesn't exist or overwriting if it does.

        This tool requires an existing parent directory inside the project and handles both
        new file creation and existing file overwrites.

        Parameters:
        - file_path: Absolute path to the file to write (required)
        - content: The content to write to the file (required, cannot be empty)

        Important notes:
        - Always use absolute paths
        - Parent directories must already exist; linked and protected paths are denied
        - Existing files will be overwritten completely
        - Uses UTF-8 encoding by default
        - Binary content should be handled differently
        - Content field is required and cannot be empty
    """.trimIndent(),
    argsClass = Args::class,
    resultClass = Result::class,
    hookManager = hookManager,
    sessionId = sessionId,
) {

    companion object {
        const val NAME = "Write"
    }

    @Serializable
    data class Args(
        @property:LLMDescription(
            "The absolute path to the file to write. Must be an absolute path, not a relative path."
        )
        @SerialName("file_path")
        val filePath: String = "",
        @property:LLMDescription(
            "The content to write to the file. Must not be empty."
        )
        val content: String = ""
    )

    @Serializable
    sealed class Result {
        @Serializable
        data class Success(
            val filePath: String,
            val bytesWritten: Int,
            val isNewFile: Boolean,
            val message: String
        ) : Result()

        @Serializable
        data class Error(
            val filePath: String,
            val error: String
        ) : Result()
    }

    private val approved = java.util.Collections.synchronizedMap(java.util.IdentityHashMap<Args, ProjectFileAccess.Mutation>())

    internal suspend fun prepareApproval(args: Args): ProjectFileAccess.Mutation = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val access = ProjectFileAccess(project.basePath)
        require(!project.service<ProxyAISettingsService>().isPathIgnored(args.filePath)) { "File is ignored" }
        require(args.content.isNotEmpty()) { "Content field is required and cannot be empty" }
        access.capture(project, args.filePath, args, true) { args.content }
    }

    internal suspend fun executeApproved(args: Args, mutation: ProjectFileAccess.Mutation): Result {
        currentCoroutineContext().ensureActive()
        approved[args] = mutation
        return try { execute(args) } finally { approved.remove(args) }
    }

    override suspend fun doExecute(args: Args): Result {
        return try {
            val job = currentCoroutineContext()
            job.ensureActive()
            val mutation = requireNotNull(approved.remove(args)) { "Fresh approval is required" }
            require(mutation.claim(args)) { "Approval already consumed" }
            val access = ProjectFileAccess(project.basePath)
            require(!project.service<ProxyAISettingsService>().isPathIgnored(mutation.path.toString())) { "File is ignored" }
            if (mutation.disk.exists) {
                ProjectFileAccess.onEdt {
                    com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                        require(!project.isDisposed && access.unchanged(mutation)) { "File changed after approval" }
                        val document = requireNotNull(mutation.document)
                        job.ensureActive()
                        document.setText(mutation.after)
                        FileDocumentManager.getInstance().saveDocument(document)
                        project.service<RollbackService>().recordAppliedMutation(sessionId, access, mutation)
                    }
                }
            } else {
                ProjectFileAccess.onEdt {
                    require(!project.isDisposed && access.unchanged(mutation)) { "File changed after approval" }
                    job.ensureActive()
                    java.nio.file.Files.write(mutation.path, mutation.after.toByteArray(Charsets.UTF_8),
                        java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    project.service<RollbackService>().recordAppliedMutation(sessionId, access, mutation)
                }
            }
            if (!mutation.disk.exists) withContext(Dispatchers.IO) {
                LocalFileSystem.getInstance().refreshAndFindFileByNioFile(mutation.path)
            }
            Result.Success(mutation.path.toString(), mutation.after.toByteArray(Charsets.UTF_8).size,
                !mutation.disk.exists, "File written successfully")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Error(args.filePath, error.message ?: "File operation failed")
        }
    }


    override fun createDeniedResult(
        originalArgs: Args,
        deniedReason: String
    ): Result {
        return Result.Error(
            filePath = originalArgs.filePath,
            error = deniedReason
        )
    }

    override fun encodeResultToString(result: Result, serializer: JSONSerializer): String =
        when (result) {
            is Result.Success -> ("File '${result.filePath}' ${result.message}").truncateToolResult()

            is Result.Error -> ("Error writing file '${result.filePath}': ${result.error}").truncateToolResult()
        }
}
