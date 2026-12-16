// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.JSONSerializer
import com.google.common.io.ByteStreams
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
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
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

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
        Reads a text file using its IntelliJ encoding inside the local project root, up to 1 MiB.
        Prefer the project-relative path when the file is identified relative to the project.
        Linked, network, binary, and protected metadata paths are denied.
        Unsaved editor content is included. Results use line numbers starting at 1.
        Prefer the selected code or a search hit. Set offset to its first line and limit to the number of lines needed.
        Each page has at most 250 lines. Do not start at line 1 to inspect a known method further down.
        Use the next offset shown in a truncated result to continue. Lines longer than 2000 characters are truncated.
    """.trimIndent(),
    argsClass = Args::class,
    resultClass = Result::class,
    hookManager = hookManager,
    sessionId = sessionId,
) {

    companion object {
        const val NAME = "Read"
        internal const val MAX_PAGE_LINES = 250
        private const val MAX_PAGE_TOKENS = 2_000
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
            val access = ProjectFileAccess(project.basePath)
            val path = access.resolve(args.filePath)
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

            val result = withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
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
                            readPage(access, path, virtualFile, fileType.name, args) { context.ensureActive() }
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
                            else "Note: If more context is needed, continue with offset=$nextOffset."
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

    private data class RecentPage(
        val document: java.lang.ref.WeakReference<com.intellij.openapi.editor.Document>,
        val stamp: Long,
        val args: Args,
        val result: java.lang.ref.WeakReference<Result.Success>
    )

    @Volatile private var recentPage: RecentPage? = null

    private fun readPage(
        access: ProjectFileAccess,
        path: Path,
        file: VirtualFile?,
        fileType: String,
        args: Args,
        checkCancelled: () -> Unit
    ): Result.Success = access.readChecked(path) { size ->
        val start = (args.offset ?: 1).coerceAtLeast(1) - 1
        val document = file?.let { FileDocumentManager.getInstance().getCachedDocument(it) }
        if (document != null) {
            require(document.textLength <= ProjectFileAccess.MAX_BYTES) { "File is too large" }
            checkCancelled()
            recentPage?.takeIf { it.args == args && it.document.get() === document &&
                it.stamp == document.modificationStamp }?.result?.get()?.takeIf { it.fileType == fileType }
                ?.let { return@readChecked it }
            val lines = (start until document.lineCount).asSequence().map { index ->
                val from = document.getLineStartOffset(index)
                val to = minOf(from + 2000, document.getLineEndOffset(index))
                document.getText(TextRange(from, to))
            }
            return@readChecked formatPage(args, fileType, start, lines.iterator(), checkCancelled).also {
                recentPage = RecentPage(java.lang.ref.WeakReference(document), document.modificationStamp,
                    args, java.lang.ref.WeakReference(it))
            }
        }

        val charset = ProjectFileAccess.fileCharset(project, file)
        try {
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
                val reader = InputStreamReader(ByteStreams.limit(input, size), charset.newDecoder()).buffered()
                val lines = reader.lineSequence().mapIndexed { index, line ->
                    if (index % 256 == 0) checkCancelled()
                    require('\u0000' !in line) { "Binary files are not supported" }
                    if (index == 0) line.removePrefix("\uFEFF") else line
                }
                formatPage(args, fileType, start, lines.drop(start).iterator(), checkCancelled)
            }
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("Cannot decode file as $charset. Check the file encoding in IntelliJ before retrying.")
        }
    }

    private fun formatPage(
        args: Args,
        fileType: String,
        start: Int,
        lines: Iterator<String>,
        checkCancelled: () -> Unit
    ): Result.Success {
        val limit = (args.limit ?: MAX_PAGE_LINES).coerceIn(1, MAX_PAGE_LINES)
        val page = StringBuilder()
        var count = 0
        var remaining = MAX_PAGE_TOKENS
        var more = false
        while (count < limit && remaining > 0 && lines.hasNext()) {
            checkCancelled()
            val text = lines.next()
            require('\u0000' !in text) { "Binary files are not supported" }
            val line = "${start + count + 1}\t${text.take(2000)}\n"
            val tokens = line.countTokens()
            if (tokens > remaining && count > 0) {
                more = true
                break
            }
            page.append(if (tokens > remaining) line.truncateTokens(remaining) else line)
            remaining -= tokens
            count++
        }
        val complete = args.limit != null && count >= args.limit.coerceAtLeast(1)
        more = !complete && (more || lines.hasNext())
        return Result.Success(
            filePath = args.filePath,
            content = page.toString().trimEnd(),
            lineCount = count,
            truncated = more,
            fileType = fileType,
            startLine = (start + 1).takeIf { start > 0 && count > 0 },
            endLine = (start + count).takeIf { count > 0 && (complete || more) }
        )
    }
}
