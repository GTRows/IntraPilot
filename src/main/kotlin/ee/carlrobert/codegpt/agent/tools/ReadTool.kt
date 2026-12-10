// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.JSONSerializer
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy
import ee.carlrobert.codegpt.settings.hooks.HookEventType
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.tokens.countTokens
import ee.carlrobert.codegpt.tokens.truncateTokens
import ee.carlrobert.codegpt.tokens.truncateToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Reads a file from the local filesystem using IntelliJ's Document and VirtualFile APIs.
 */
class ReadTool(
    private val project: Project,
    private val sessionId: String,
    private val hookManager: HookManager,
) : BaseTool<ReadTool.Args, ReadTool.Result>(
    workingDirectory = project.basePath ?: System.getProperty("user.dir"),
    name = NAME,
    description = """
        Reads a UTF-8 text file inside the local project root, up to 1 MiB.
        Prefer the project-relative path when the file is identified relative to the project.
        Linked, network, binary, and protected metadata paths are denied.
        Unsaved editor content is included. Results use line numbers starting at 1.
        Use offset and limit to read sections; limit is a count, and each page has at most 250 lines.
        Use the next offset shown in a truncated result to continue. Lines longer than 2000 characters are truncated.
    """.trimIndent(),
    argsClass = Args::class,
    resultClass = Result::class,
    hookManager = hookManager,
    sessionId = sessionId,
) {

    companion object {
        const val NAME = "Read"
        private const val MAX_PAGE_LINES = 250
        private const val MAX_PAGE_TOKENS = 2_000
        private val logger = thisLogger()
    }

    @Serializable
    data class Args(
        @property:LLMDescription(
            "Path to the file inside the project. Prefer a project-relative path such as src/Main.java. An absolute path inside the project also works."
        )
        @SerialName("file_path")
        val filePath: String,
        @property:LLMDescription(
            "The first line to read (1-indexed). Defaults to line 1."
        )
        val offset: Int? = null,
        @property:LLMDescription(
            "The number of lines to read from offset, up to 250. This is a line count."
        )
        val limit: Int? = null
    )

    @Serializable
    sealed class Result {
        @Serializable
        data class Success(
            val filePath: String,
            val content: String,
            val lineCount: Int,
            val truncated: Boolean,
            val fileType: String?,
            val startLine: Int? = null,
            val endLine: Int? = null
        ) : Result()

        @Serializable
        data class Error(
            val filePath: String,
            val error: String
        ) : Result()
    }

    override suspend fun doExecute(args: Args): Result {
        val settingsService = project.service<ProxyAISettingsService>()
        return try {
            currentCoroutineContext().ensureActive()
            val path = ProjectFileAccess(project.basePath).resolve(args.filePath)
            val resolvedPath = path.toRealPath().toString()
            val decision = settingsService.evaluateToolPermission(this, args.filePath, resolvedPath)
            if (decision == ToolPermissionPolicy.Decision.DENY) {
                return Result.Error(args.filePath, "Access denied by permissions.deny for Read")
            }
            if (settingsService.hasAllowRulesForTool("Read") && decision != ToolPermissionPolicy.Decision.ALLOW) {
                return Result.Error(args.filePath, "Access denied by permissions.allow for Read")
            }
            if (!Files.exists(path)) {
                return Result.Error(
                    filePath = args.filePath,
                    error = "File not found: ${args.filePath}"
                )
            }
            if (Files.isDirectory(path)) {
                return Result.Error(
                    filePath = args.filePath,
                    error = "Path is a directory, not a file: ${args.filePath}"
                )
            }

            val result = withContext(Dispatchers.Default) {
                runReadAction {
                    if (settingsService.isPathIgnored(args.filePath) || settingsService.isPathIgnored(resolvedPath)) {
                        return@runReadAction Result.Error(
                            filePath = args.filePath,
                            error = "File not found: ${args.filePath}"
                        )
                    }

                    val fileSystemPath = path.toString().replace('\\', '/')
                    val virtualFile = LocalFileSystem.getInstance().findFileByPath(fileSystemPath)

                    val fileType = when {
                        virtualFile != null -> FileTypeManager.getInstance()
                            .getFileTypeByFile(virtualFile)

                        else -> FileTypeManager.getInstance()
                            .getFileTypeByFileName(path.fileName.toString())
                    }

                    when {
                        fileType.isBinary -> {
                            Result.Error(
                                filePath = args.filePath,
                                error = "Binary files are not supported by IntraPilot."
                            )
                        }

                        else -> {
                            val content = readFileContent(path, virtualFile?.path)

                            val lines = content.lines()
                            val totalLines = lines.size

                            val startIdx = ((args.offset ?: 1).coerceAtLeast(1) - 1)
                                .coerceAtMost(totalLines)
                            val requestedLines = (args.limit ?: MAX_PAGE_LINES)
                                .coerceIn(1, MAX_PAGE_LINES)
                            val end = startIdx + requestedLines.coerceAtMost(totalLines - startIdx)
                            val page = StringBuilder()
                            var endIdx = startIdx
                            var remainingTokens = MAX_PAGE_TOKENS
                            while (endIdx < end) {
                                val line = "${endIdx + 1}\t${lines[endIdx].take(2000)}\n"
                                val lineTokens = line.countTokens()
                                if (lineTokens > remainingTokens && endIdx > startIdx) break
                                page.append(if (lineTokens > remainingTokens) line.truncateTokens(remainingTokens) else line)
                                remainingTokens -= minOf(remainingTokens, lineTokens)
                                endIdx++
                                if (remainingTokens == 0) break
                            }

                            Result.Success(
                                filePath = args.filePath,
                                content = page.toString().trimEnd(),
                                lineCount = endIdx - startIdx,
                                truncated = endIdx < totalLines,
                                fileType = fileType.name,
                                startLine = (startIdx + 1).takeIf { startIdx > 0 },
                                endLine = endIdx.takeIf { endIdx < totalLines }
                            )
                        }
                    }
                }
            }

            if (result is Result.Success) {
                val payload = mapOf(
                    "file_path" to args.filePath,
                    "content" to result.content,
                    "attachments" to emptyList<Any>()
                )
                val deniedReason = hookManager.checkHooksForDenial(
                    HookEventType.BEFORE_READ_FILE,
                    payload,
                    name,
                    sessionId
                )
                if (deniedReason != null) {
                    return Result.Error(
                        filePath = args.filePath,
                        error = deniedReason
                    )
                }
            }

            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.Error(
                filePath = args.filePath,
                error = "Failed to read file: ${e.message}"
            )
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
            is Result.Success -> {
                val raw = buildString {
                    if (result.truncated) {
                        val nextOffset = result.endLine?.plus(1)
                        appendLine(
                            if (nextOffset == null) "Note: Content truncated."
                            else "Note: Further lines are available. Continue with offset=$nextOffset."
                        )
                        appendLine()
                    }
                    append(result.content)
                }.trimEnd()
                raw.truncateTokens(MAX_PAGE_TOKENS + 50)
            }

            is Result.Error -> {
                ("Error reading file '${result.filePath}': ${result.error}").truncateToolResult()
            }
        }

    private fun readFileContent(path: Path, virtualFilePath: String?): String {
        val access = ProjectFileAccess(project.basePath)
        val revision = access.revision(path)
        require(revision.exists) { "File does not exist" }
        val document = virtualFilePath?.let { LocalFileSystem.getInstance().findFileByPath(it) }
            ?.let { FileDocumentManager.getInstance().getCachedDocument(it) }
        val content = document?.let {
            require(it.textLength <= ProjectFileAccess.MAX_BYTES) { "File is too large" }
            it.text
        } ?: access.decode(revision.bytes)
        access.encode(content)
        require(access.matches(path, revision)) { "File changed while reading" }
        return content
    }
}
