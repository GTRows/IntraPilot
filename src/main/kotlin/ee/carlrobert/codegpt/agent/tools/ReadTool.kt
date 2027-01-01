// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.JSONSerializer
import com.google.common.io.ByteStreams
import ee.carlrobert.codegpt.util.readNow
import com.intellij.openapi.components.service
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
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
    private val remainingContext: suspend () -> Int? = { null },
) : BaseTool<ReadTool.Args, ReadTool.Result>(
    workingDirectory = project.basePath ?: System.getProperty("user.dir"),
    name = NAME,
    description = """
        Reads a text file using its IntelliJ encoding inside the local project root, up to 16 MiB.
        Prefer the project-relative path when the file is identified relative to the project.
        Linked, network, binary, and protected metadata paths are denied.
        Unsaved editor content is included. Results use line numbers starting at 1.
        Prefer the selected code or a search hit. Set offset to its first line and limit to the number of lines needed.
        Pages adapt to available context, up to 500 lines. Do not start at line 1 to inspect a known method further down.
        Use the next offset shown in a truncated result to continue. For a clipped line set offset to that line, limit=1 and column to the suggested 1-based UTF-16 column.
    """.trimIndent(),
    argsClass = Args::class,
    resultClass = Result::class,
    hookManager = hookManager,
    sessionId = sessionId,
) {

    companion object {
        const val NAME = "Read"
        internal const val MAX_PAGE_LINES = 250
        internal const val MAX_READ_LINES = 500
        private const val MAX_PAGE_TOKENS = 8_192
        private const val HEADER_TOKENS = 96
        private const val MAX_LINE_CHARS = 2_000

        internal fun pageBudget(remaining: Int?, targeted: Boolean = false): PageBudget? {
            if (remaining == null) return PageBudget(MAX_PAGE_LINES, 2_000)
            // Leave room for the next model turn and concurrent tool results.
            val share = remaining.coerceAtLeast(0)
            // Small explicit ranges should still fit when several reads share a small model window.
            val allowance = if (targeted) maxOf(share / 8, minOf(share / 2, 1_120)) else share / 8
            val tokens = minOf(MAX_PAGE_TOKENS, allowance - HEADER_TOKENS)
            if (tokens < 64) return null
            return PageBudget(minOf(MAX_READ_LINES, tokens / 8), tokens)
        }
    }

    internal data class PageBudget(val lines: Int, val tokens: Int)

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
            "The number of lines to read from offset, up to 500. The actual page may be smaller depending on remaining context."
        )
        val limit: Int? = null,
        @property:LLMDescription("First UTF-16 column, 1-based. Only with limit=1. Read up to 2000 more characters.")
        val column: Int? = null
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
            val endLine: Int? = null,
            val unsaved: Boolean = false,
            val encoding: String? = null,
            val clipped: Boolean = false,
            val nextColumn: Int? = null,
            val clippedLine: Int? = null
        ) : Result()

        @Serializable
        data class Error(
            val filePath: String,
            val error: String
        ) : Result()
    }

    override suspend fun doExecute(args: Args): Result = withContext(Dispatchers.IO) {
        ee.carlrobert.codegpt.agent.timedLookup { readFile(args) }
    }

    private suspend fun readFile(args: Args): Result {
        if (args.column != null && (args.column !in 1..ProjectFileAccess.MAX_READ_BYTES || args.limit != 1))
            return Result.Error(args.filePath, "Use column >= 1 with limit=1.")
        val settingsService = project.service<ProxyAISettingsService>()
        return try {
            currentCoroutineContext().ensureActive()
            val metrics = currentCoroutineContext()[ee.carlrobert.codegpt.agent.ToolTimings]
            val resolving = System.nanoTime()
            val access = ProjectFileAccess(project.basePath)
            val requested = args.filePath
            val relative = requested.removePrefix("./")
            val path = access.resolve(if (relative != requested && relative.isNotEmpty() &&
                relative.none { it == ':' || it == '\\' } && !relative.startsWith('/')) relative else requested)
            val canonical = path.toRealPath().toString()
            metrics?.add("Path", resolving)
            val checking = System.nanoTime()
            val before = settingsService.checkFile(NAME, path, requested, canonical)
            metrics?.add("Settings", checking)
            if (before.denied) {
                return Result.Error(args.filePath, "Access denied by permissions.deny for Read")
            }
            if (before.outsideAllowList) {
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

            val budget = pageBudget(remainingContext(), args.limit != null) ?: return Result.Error(args.filePath,
                "Too little context remains for a Read page. Summarize or compact before requesting more.")
            val context = currentCoroutineContext()
            require(!before.ignored) { "File is ignored" }
            val waiting = System.nanoTime()
            val (virtualFile, fileType) = com.intellij.openapi.application.readAction {
                val file = LocalFileSystem.getInstance().findFileByNioFile(path)
                val types = FileTypeManager.getInstance()
                val type = if (file != null) types.getFileTypeByFile(file)
                    else types.getFileTypeByFileName(path.fileName.toString())
                require(!type.isBinary) { "Binary files are not supported" }
                file to type.name
            }
            metrics?.add("IDE read", waiting)
            val reading = System.nanoTime()
            val adjusted = if (args.limit == null && metrics != null)
                budget.copy(lines = metrics.lines(budget.lines)) else budget
            val result = readPage(access, path, virtualFile, fileType, args, adjusted) { context.ensureActive() }
            metrics?.page(System.nanoTime() - reading)
            context.ensureActive()
            metrics?.add("File page", reading)
            val after = settingsService.checkFile(NAME, path, requested, canonical)
            require(!after.ignored) { "File is ignored" }
            require(!after.denied && !after.outsideAllowList) { "Read permission changed" }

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

            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: com.intellij.openapi.progress.ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            val message = e.message.orEmpty()
            val reason = ProjectFileAccess.exclusion(message) ?: when {
                message.startsWith("Cannot decode file as ") -> message
                message == "File is too large" ->
                    "Read supports text files up to 16 MiB. Ask for a selected excerpt instead of retrying."
                message == "Read permission changed" -> "Read permission changed. Do not retry."
                message.startsWith("File changed") -> "File changed while reading. Verify the editor and request the range again."
                e is java.nio.file.AccessDeniedException -> "File access denied by the local filesystem. Do not retry."
                message == "File does not exist" || message == "Parent directory must exist" || e is java.nio.file.NoSuchFileException ->
                    "File not found. Use mode=list on the parent directory and Read only a returned file path."
                else -> "Cannot read this file. Check the local project path, encoding and access permissions."
            }
            Result.Error(args.filePath, reason)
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
                    if (result.unsaved) appendLine("Unsaved editor text. Ask the user to save before editing.")
                    if (result.clipped) appendLine("Long line clipped. Do not use it for exact replacement." +
                        (result.nextColumn?.let { " Continue with offset=${result.clippedLine}, limit=1, column=$it." } ?: ""))
                    if (result.lineCount == 0) appendLine("No lines in this range. Check the offset before retrying.")
                    if (result.truncated) {
                        val nextOffset = result.endLine?.plus(1)
                        appendLine(
                            if (nextOffset == null) "Note: Content truncated."
                            else "Note: If more context is needed, continue with offset=$nextOffset."
                        )
                        appendLine()
                    }
                    append(result.content)
                }
                raw.truncateTokens(MAX_PAGE_TOKENS + HEADER_TOKENS)
            }

            is Result.Error -> {
                ("Error reading file '${result.filePath}': ${result.error}").truncateToolResult()
            }
        }

    private data class RecentPage(
        val document: java.lang.ref.WeakReference<com.intellij.openapi.editor.Document>,
        val stamp: Long,
        val modified: java.nio.file.attribute.FileTime,
        val size: Long,
        val args: Args,
        val budget: PageBudget,
        val result: java.lang.ref.WeakReference<Result.Success>
    )

    @Volatile private var recentPage: RecentPage? = null

    internal fun readPage(
        access: ProjectFileAccess, path: Path, file: VirtualFile?, fileType: String, args: Args, budget: PageBudget,
        checkCancelled: () -> Unit
    ): Result.Success {
        fun attempt() = readSnapshot(access, path, file, fileType, args, budget, checkCancelled)
        return attempt() ?: requireNotNull(attempt()) { "File changed while reading" }
    }

    private fun readSnapshot(
        access: ProjectFileAccess,
        path: Path,
        file: VirtualFile?,
        fileType: String,
        args: Args,
        budget: PageBudget,
        checkCancelled: () -> Unit
    ): Result.Success? = access.readPageChecked(path) { size ->
        val start = (args.offset ?: 1).coerceAtLeast(1) - 1
        val modified = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS)
        val manager = FileDocumentManager.getInstance()
        val (document, stamp, charset) = readNow {
            val doc = file?.let { manager.getCachedDocument(it) }
            Triple(doc, doc?.modificationStamp, ProjectFileAccess.fileCharset(project, file))
        }
        val dirty = readNow { document != null && manager.isDocumentUnsaved(document) }
        fun verify() = readNow {
            checkCancelled()
            if (file == null) return@readNow true
            require(file.isValid && file.toNioPath() == path && ProjectFileAccess.fileCharset(project, file) == charset) {
                "File changed while reading"
            }
            val current = manager.getCachedDocument(file)
            // The editor can open an unchanged disk file while its first page is being tokenized.
            if (document == null && current != null && !manager.isDocumentUnsaved(current)) return@readNow false
            require(current === document && (document == null || document.modificationStamp == stamp &&
                manager.isDocumentUnsaved(document) == dirty)) { "File changed while reading" }
            true
        }
        if (document != null) {
            verify()
            recentPage?.takeIf { it.args == args && it.budget == budget && it.document.get() === document && it.stamp == stamp &&
                it.modified == modified && it.size == size }?.result?.get()?.takeIf {
                it.fileType == fileType && it.unsaved == dirty && it.encoding == charset.name()
            }?.let { return@readPageChecked it }
        }
        // Take only a bounded immutable range under the IDEA read lock. Disk I/O and tokenization stay outside it.
        val lines = readNow {
            // A large clean IDEA document may be only a preview of the file.
            if (document == null || file == null || !dirty &&
                (size > ProjectFileAccess.MAX_BYTES || file.timeStamp != modified.toMillis() || file.length != size))
                return@readNow null
            verify()
            require(document.textLength <= ProjectFileAccess.MAX_READ_BYTES) { "File is too large" }
            val count = (args.limit ?: budget.lines).coerceIn(1, budget.lines)
            (start until document.lineCount).asSequence().take(count + 1).map { index ->
                checkCancelled()
                val from = document.getLineStartOffset(index) + ((args.column ?: 1) - 1)
                if (from > document.getLineEndOffset(index)) return@map ""
                val to = minOf(from + MAX_LINE_CHARS + 1, document.getLineEndOffset(index))
                document.getText(TextRange(from, to))
            }.toList()
        }
        val page = (if (lines != null) {
            formatPage(args, fileType, start, lines.iterator(), budget, checkCancelled).copy(encoding = charset.name())
        } else {
            diskPage(path, size, charset, args, fileType, start, budget, checkCancelled)
        }).copy(unsaved = dirty)
        if (!verify()) return@readPageChecked null
        if (document != null && lines != null) recentPage = RecentPage(java.lang.ref.WeakReference(document), requireNotNull(stamp),
            modified, size, args, budget, java.lang.ref.WeakReference(page))
        page
    }

    private fun diskPage(
        path: Path, size: Long, charset: java.nio.charset.Charset, args: Args, fileType: String,
        start: Int, budget: PageBudget, checkCancelled: () -> Unit
    ): Result.Success {
        var effective = charset
        try {
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
                val stream = ByteStreams.limit(input, size).buffered()
                stream.mark(3)
                effective = ProjectFileAccess.observationCharset(stream.readNBytes(3), charset)
                stream.reset()
                val reader = InputStreamReader(stream, effective.newDecoder())
                val lines = boundedLines(reader, start, skipColumns = (args.column ?: 1) - 1, checkCancelled = checkCancelled)
                return formatPage(args, fileType, start, lines, budget, checkCancelled).copy(encoding = effective.name())
            }
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("Cannot decode file as $effective. Check the file encoding in IntelliJ before retrying.")
        }
    }

    // readLine() would allocate the whole physical line, including lines skipped before offset.
    internal fun boundedLines(reader: java.io.Reader, start: Int, skipColumns: Int = 0, checkCancelled: () -> Unit): Iterator<String> =
        iterator {
            val chunk = CharArray(4096)
            val prefix = StringBuilder(MAX_LINE_CHARS + 1)
            var skip = start
            var columns = skipColumns
            var afterCr = false
            var first = true
            while (true) {
                checkCancelled()
                val length = reader.read(chunk)
                if (length < 0) break
                for (i in 0 until length) {
                    val ch = chunk[i]
                    if (first) {
                        first = false
                        if (ch == '\uFEFF') continue
                    }
                    if (afterCr) {
                        afterCr = false
                        if (ch == '\n') continue
                    }
                    when (ch) {
                        '\u0000' -> throw IllegalArgumentException("Binary files are not supported")
                        '\r', '\n' -> {
                            afterCr = ch == '\r'
                            if (skip > 0) skip-- else {
                                yield(prefix.toString())
                                prefix.setLength(0)
                            }
                        }
                        else -> if (skip == 0) {
                            if (columns > 0) columns-- else if (prefix.length <= MAX_LINE_CHARS) prefix.append(ch)
                        }
                    }
                }
            }
            if (prefix.isNotEmpty()) yield(prefix.toString())
        }

    private fun formatPage(
        args: Args,
        fileType: String,
        start: Int,
        lines: Iterator<String>,
        budget: PageBudget,
        checkCancelled: () -> Unit
    ): Result.Success {
        val limit = (args.limit ?: budget.lines).coerceIn(1, budget.lines)
        val page = StringBuilder()
        var count = 0
        var remaining = budget.tokens
        var more = false
        var clipped = false
        var nextColumn: Int? = null
        var clippedLine: Int? = null
        while (count < limit && remaining > 0 && lines.hasNext()) {
            checkCancelled()
            val text = lines.next()
            if (text.firstOrNull()?.isLowSurrogate() == true || (args.column ?: 1) > 1 && text.isEmpty())
                return Result.Success(args.filePath, "", 0, false, fileType)
            require('\u0000' !in text) { "Binary files are not supported" }
            val end = if (text.length > MAX_LINE_CHARS && text[MAX_LINE_CHARS - 1].isHighSurrogate())
                MAX_LINE_CHARS - 1 else MAX_LINE_CHARS
            val line = "${start + count + 1}\t${text.take(end)}\n"
            // The local estimator can omit angle brackets or return zero for unsupported text.
            val estimated = line.countTokens()
            val tokens = if (estimated > 0) estimated + line.count { it == '<' || it == '>' }
                else line.toByteArray(Charsets.UTF_8).size
            if (tokens > remaining && count > 0) {
                more = true
                break
            }
            var shown = line
            if (text.length > MAX_LINE_CHARS || tokens > remaining) {
                clipped = true
                if (tokens > remaining) {
                    var n = minOf(end, text.length, (remaining - 12).coerceAtLeast(1) / 4)
                    if (n > 0 && text[n - 1].isHighSurrogate()) n--
                    shown = "${start + count + 1}\t${text.take(n)}\n"
                }
                clippedLine = start + count + 1
                nextColumn = (args.column ?: 1) + shown.length - shown.indexOf('\t') - 2
            }
            page.append(shown)
            remaining -= tokens
            count++
            if (clipped) break
        }
        val complete = args.limit != null && count >= args.limit.coerceAtLeast(1)
        more = !complete && (more || lines.hasNext())
        return Result.Success(
            filePath = args.filePath,
            content = page.toString().removeSuffix("\n"),
            clipped = clipped, nextColumn = nextColumn, clippedLine = clippedLine,
            lineCount = count,
            truncated = more,
            fileType = fileType,
            startLine = (start + 1).takeIf { start > 0 && count > 0 },
            endLine = (start + count).takeIf { count > 0 && (complete || more) }
        )
    }
}
