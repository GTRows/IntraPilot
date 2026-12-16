// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.JSONSerializer
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import ee.carlrobert.codegpt.agent.rollback.RollbackDiffData
import ee.carlrobert.codegpt.agent.rollback.RollbackService
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.tokens.truncateToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Writes content to files, creating new files or overwriting existing ones.
 *
 * Uses IntelliJ's Document API for proper IDE integration with undo/redo support.
 * Limits writes to approved text files within the project root.
 */
class WriteTool(
    private val project: Project,
    private val sessionId: String,
    private val hookManager: HookManager,
    private val reviewSet: (suspend (List<RollbackDiffData>) -> Boolean)? = null,
    private val trackingId: String = sessionId,
) : BaseTool<WriteTool.Args, WriteTool.Result>(
    workingDirectory = project.basePath ?: System.getProperty("user.dir"),
    name = NAME,
    description = """
        Writes content to a file, creating it if it doesn't exist or overwriting if it does.

        Missing project folders are included in the file preview and created only after approval.
        If Write fails, use the reported reason. Do not repeat unchanged calls or reread unrelated files.

        Parameters:
        - file_path: Absolute path to the file to write (required)
        - content: The content to write to the file (required, cannot be empty)

        - additional_files: optional list of 1 to 4 other {file_path, content} replacements.
          Use only in main Build for related existing files, with one exact preview. Never retry a failed set automatically.

        Important notes:
        - Always use absolute paths
        - Linked, ignored and protected paths are denied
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
        internal const val NOT_APPROVED = "Write was not approved. Do not retry without user direction."

        internal fun failure(error: Exception): String {
            val message = error.message.orEmpty()
            return when {
                error is java.nio.file.FileAlreadyExistsException || message.startsWith("Folder changed") ||
                    message.startsWith("File changed") || message.startsWith("File encoding changed") ->
                    "The file or folder changed after preview. Review the current target and request a new preview."
                error is java.nio.file.AccessDeniedException ->
                    "Access denied. Check write access to the target folder before retrying."
                error is java.nio.file.NotDirectoryException || (error as? java.nio.file.FileSystemException)?.reason == "Not a directory" ||
                    message in setOf("Unsupported project path", "A parent is not a local directory") ->
                    "A parent is not a directory. Choose a different project path."
                message == "File is ignored" -> "The file or a parent folder is ignored. Choose a non-ignored project path."
                message == "Write denied" -> "Project permissions deny this write. Do not retry."
                message == "Too many new folders" -> "At most 32 new folders can be created per write. Use a shallower path."
                message == "Directory identity is unavailable" -> "Cannot verify folder identity. Use a supported local file system."
                message == "Content field is required and cannot be empty" -> "Provide non-empty content for Write."
                message == "File is too large" || message == "Only bounded text files are supported" ->
                    "Write requires a text file up to 1 MiB. Reduce the size or choose a text file."
                message.startsWith("The proposed text cannot be saved as ") || message.startsWith("Cannot decode file as ") -> message
                message == "Fresh approval is required" || message == "Approval already consumed" ->
                    "Write requires a fresh preview and approval. Do not replay a previous change."
                error is IllegalArgumentException || error is java.nio.file.FileSystemLoopException ->
                    "Invalid, linked or protected path. Choose a regular local file inside the project."
                else -> "Write failed during file access. Check the target, permissions and free space before retrying."
            }
        }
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
        val content: String = "",
        @SerialName("additional_files")
        val additionalFiles: List<Replacement> = emptyList()
    )

    @Serializable
    data class Replacement(@SerialName("file_path") val filePath: String, val content: String)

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

    internal suspend fun reviewFileSet(args: Args): Result = withContext(Dispatchers.IO) {
        fun failed(reason: String) = Result.Error(args.filePath, reason)
        val review = reviewSet ?: return@withContext failed("Grouped writes require the main Build agent.")
        if (args.additionalFiles.size !in 1..4) return@withContext failed("Select two to five existing files.")
        val preferences = AgentPreferences(project)
        fun permitted() = !project.isDisposed && preferences.choice(AgentOperation.WRITE) != AgentChoice.DENY
        if (!permitted()) return@withContext failed(NOT_APPROVED)
        val inputs = listOf(args.copy(additionalFiles = emptyList())) +
            args.additionalFiles.map { Args(it.filePath, it.content) }
        val batch = try {
            inputs.map { it to prepareApproval(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext failed(failure(e))
        }
        val plans = batch.map { it.second }
        if (plans.any { !it.disk.exists || it.before == it.after || it.document == null } ||
            plans.distinctBy { it.path }.size != plans.size ||
            plans.distinctBy { it.document }.size != plans.size ||
            plans.sumOf { it.before.length + it.after.length } > 512_000
        ) return@withContext failed("Use distinct existing files with changed text and at most 512000 preview characters.")
        val access = ProjectFileAccess(project.basePath)
        if (plans.any { plan ->
                val saved = try {
                    access.decode(plan.disk.bytes, plan.disk.charset)
                } catch (_: java.nio.charset.CharacterCodingException) {
                    return@withContext failed("Could not read a saved target. Check its encoding.")
                } catch (_: IllegalArgumentException) {
                    return@withContext failed("Could not read a saved target. Check its encoding.")
                }
                ProjectFileAccess.normalizeText(saved).removePrefix("\uFEFF") != plan.before.removePrefix("\uFEFF")
            }) return@withContext failed("Save or reload the changed documents before requesting a new set.")
        val diffs = plans.map { RollbackDiffData(it.path.toString(), it.before, it.after) }
        if (!review(diffs)) return@withContext failed(NOT_APPROVED)
        currentCoroutineContext().ensureActive()
        if (!permitted() || plans.any { !access.unchanged(it) }) {
            return@withContext failed("The set changed. Review all files again.")
        }
        val ledger = project.service<RollbackService>()
        val token = java.util.UUID.randomUUID().toString()
        val writer = WriteTool(project, sessionId, hookManager, trackingId = token)
        val run = ledger.startSession(token)
        var done = false
        try {
            for ((input, mutation) in batch) {
                currentCoroutineContext().ensureActive()
                if (!permitted() || writer.executeApproved(input, mutation) !is Result.Success) {
                    return@withContext failed("Write set interrupted. Check the selected files. Do not retry automatically.")
                }
            }
            currentCoroutineContext().ensureActive()
            if (!ledger.confirmedSet(token, batch.size)) {
                return@withContext failed("Could not confirm every saved file. Inspect the changes before proceeding.")
            }
            plans.forEach { ledger.recordAppliedMutation(sessionId, access, it) }
            done = true
            Result.Success(args.filePath, plans.sumOf { it.after.toByteArray().size }, false,
                "Approved set of " + batch.size + " files written successfully")
        } finally {
            val snapshot = ledger.finishRun(run)
            try {
                if (!done && snapshot != null) withContext(kotlinx.coroutines.NonCancellable) {
                    ledger.rollbackRun(run)
                }
            } finally { ledger.releaseSession(token) }
        }
    }

    private val approved = java.util.Collections.synchronizedMap(java.util.IdentityHashMap<Args, ProjectFileAccess.Mutation>())

    private fun checkTarget(path: java.nio.file.Path) {
        val settings = project.service<ProxyAISettingsService>()
        val target = path.toString()
        val base = java.nio.file.Path.of(requireNotNull(project.basePath)).toAbsolutePath().normalize()
        require(!settings.isWritePathIgnored(path, base)) { "File is ignored" }
        val decision = settings.permissionFor(NAME, target, base.relativize(path).toString().replace('\\', '/'))
        require(decision != ToolPermissionPolicy.Decision.DENY &&
            (!settings.hasAllowRulesForTool(NAME) || decision == ToolPermissionPolicy.Decision.ALLOW)) {
            "Write denied"
        }
    }

    internal suspend fun prepareApproval(args: Args): ProjectFileAccess.Mutation = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val access = ProjectFileAccess(project.basePath)
        require(!project.service<ProxyAISettingsService>().isPathIgnored(args.filePath)) { "File is ignored" }
        require(args.content.isNotEmpty()) { "Content field is required and cannot be empty" }
        checkTarget(access.resolveWriteTarget(args.filePath))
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
            if (mutation.disk.exists) {
                checkTarget(mutation.path)
                ProjectFileAccess.onEdt {
                    com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                        require(!project.isDisposed && access.unchanged(mutation)) { "File changed after approval" }
                        val document = requireNotNull(mutation.document)
                        job.ensureActive()
                        document.setText(mutation.after)
                        FileDocumentManager.getInstance().saveDocument(document)
                        project.service<RollbackService>().recordAppliedMutation(trackingId, access, mutation)
                    }
                }
            } else {
                withContext(Dispatchers.IO) {
                    checkTarget(mutation.path)
                    access.createApprovedFile(mutation) {
                        job.ensureActive()
                        check(!project.isDisposed) { "Project closed" }
                    }
                    project.service<RollbackService>().recordAppliedMutation(trackingId, access, mutation)
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(mutation.path)
                }
            }
            Result.Success(mutation.path.toString(), mutation.after.toByteArray(Charsets.UTF_8).size,
                !mutation.disk.exists, "File written successfully")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Error(args.filePath, failure(error))
        }
    }


    override fun createDeniedResult(
        originalArgs: Args,
        deniedReason: String
    ): Result {
        return Result.Error(
            filePath = originalArgs.filePath,
            error = "Write blocked by a project hook. Check the hook rules before retrying."
        )
    }

    override fun encodeResultToString(result: Result, serializer: JSONSerializer): String =
        when (result) {
            is Result.Success -> ("File '${result.filePath}' ${result.message}").truncateToolResult()

            is Result.Error -> ("Error writing file '${result.filePath}': ${result.error}").truncateToolResult()
        }
}
