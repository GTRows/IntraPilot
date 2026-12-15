package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.encoding.EncodingProjectManager
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinNT
import kotlinx.coroutines.suspendCancellableCoroutine
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class ProjectFileAccess(basePath: String?) {
    private val root = Path.of(requireNotNull(basePath) { "Project root is unavailable" }).toAbsolutePath().normalize()
    init { ModelFileAccess.requireAllowed(root.toString()) }
    private val excluded = setOf(".git", ".idea", ".proxyai", ".intrapilot", ".ai")
    private val reserved = Regex("(?i)(CON|PRN|AUX|NUL|COM[1-9\u00b9\u00b2\u00b3]|LPT[1-9\u00b9\u00b2\u00b3]|CONIN\\$|CONOUT\\$)(\\..*)?")

    fun resolve(requested: String, creating: Boolean = false): Path =
        resolve(requested, creating, allowMissingParents = false)

    fun resolveHistorical(requested: String): Path =
        resolve(requested, creating = true, allowMissingParents = true)

    private fun resolve(requested: String, creating: Boolean, allowMissingParents: Boolean): Path {
        require(requested.isNotBlank() && requested.length <= 4096 && !requested.startsWith("\\\\") && !requested.startsWith("//")) { "Project path required" }
        require(requested.none { it.code < 32 }) { "Invalid project path" }
        val input = Path.of(requested)
        require(input.none { it.toString() in setOf(".", "..") }) { "Traversal is not allowed" }
        val path = if (input.isAbsolute) input.normalize() else root.resolve(input).normalize()
        require(path.startsWith(root) && path != root) { "Path is outside the project" }
        ModelFileAccess.requireAllowed(path.toString())
        val relative = root.relativize(path)
        for (part in relative) {
            val name = part.toString()
            require(name.lowercase() !in excluded && !reserved.matches(name) && name.none { it in ":<>\"|?*" } && !name.endsWith('.') && !name.endsWith(' ')) { "Protected or invalid project path" }
        }
        validateRoot()
        var cursor = root
        for ((index, part) in relative.withIndex()) {
            cursor = cursor.resolve(part)
            val attrs = attributes(cursor)
            if (attrs == null) {
                require(creating && (allowMissingParents || index == relative.nameCount - 1)) { "Parent directory must exist" }
            } else {
                noLink(cursor, attrs)
                require(if (index == relative.nameCount - 1) attrs.isRegularFile || attrs.isDirectory else attrs.isDirectory) { "Unsupported project path" }
                require(cursor.toRealPath() == cursor.toAbsolutePath()) { "Linked project path denied" }
            }
        }
        return path
    }

    private fun validateRoot() {
        require(!root.toString().startsWith("\\\\") && !root.toString().startsWith("//")) { "Network projects are not supported" }
        if (System.getProperty("os.name").startsWith("Windows", true)) require(Kernel32.INSTANCE.GetDriveType(root.root.toString()) == 3) { "A fixed local project drive is required" }
        var cursor = root.root
        for (part in root) {
            cursor = cursor.resolve(part)
            val attrs = requireNotNull(attributes(cursor)) { "Project root is unavailable" }
            noLink(cursor, attrs)
            require(attrs.isDirectory) { "Project root is unavailable" }
        }
    }

    private fun noLink(path: Path, attrs: BasicFileAttributes) {
        require(!attrs.isSymbolicLink && !attrs.isOther) { "Linked project paths are not supported" }
        if (System.getProperty("os.name").startsWith("Windows", true)) {
            val flags = Kernel32.INSTANCE.GetFileAttributes(path.toString())
            require(flags != -1 && flags and 0x400 == 0) { "Reparse project path denied" }
        }
        if (attrs.isRegularFile) ModelFileAccess.requireSingleLink(path)
    }

    fun <T> readChecked(path: Path, read: (Long) -> T): T {
        resolve(path.toString())
        val before = requireNotNull(attributes(path)) { "File does not exist" }
        require(before.isRegularFile && before.size() <= MAX_BYTES) { "Only text files up to 1 MiB are supported" }
        val result = read(before.size())
        resolve(path.toString())
        checkUnchanged(path, before)
        return result
    }

    private fun checkUnchanged(path: Path, before: BasicFileAttributes) {
        val after = requireNotNull(attributes(path))
        require(before.fileKey() == after.fileKey() && before.lastModifiedTime() == after.lastModifiedTime() &&
            before.size() == after.size()) { "File changed while reading" }
    }

    internal class Revision(val exists: Boolean, val key: Any?, val modified: FileTime?, val bytes: ByteArray, val charset: Charset)
    fun revision(path: Path, charset: Charset = Charsets.UTF_8): Revision {
        resolve(path.toString(), true)
        val before = attributes(path) ?: return Revision(false, null, null, ByteArray(0), Charsets.UTF_8)
        require(before.isRegularFile && before.size() <= MAX_BYTES) { "Only bounded text files are supported" }
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        require(bytes.size <= MAX_BYTES) { "File is too large" }
        decode(bytes, charset)
        checkUnchanged(path, before)
        return Revision(true, before.fileKey(), before.lastModifiedTime(), bytes, charset)
    }

    fun matches(path: Path, expected: Revision): Boolean = runCatching {
        val current = revision(path, expected.charset)
        current.exists == expected.exists && current.key == expected.key && current.modified == expected.modified && current.bytes.contentEquals(expected.bytes)
    }.getOrDefault(false)

    fun capture(project: Project, requested: String, args: Any, creating: Boolean, replacement: (String) -> String): Mutation {
        val path = resolve(requested, creating)
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
        val disk = revision(path, fileCharset(project, vf))
        require(creating || disk.exists) { "File does not exist" }
        require(disk.exists == (vf != null)) { "File changed while preparing approval" }
        val document = vf?.let { runReadAction { FileDocumentManager.getInstance().getDocument(it) } }
        require(!disk.exists || document != null) { "File cannot be edited as text" }
        val (before, stamp) = runReadAction { (document?.text ?: "") to document?.modificationStamp }
        require(vf == null || vf.charset == disk.charset) { "File encoding changed while loading. Read the file again." }
        encode(before, disk.charset)
        val after = normalizeText(replacement(before))
        encode(after, disk.charset)
        require(matches(path, disk)) { "File changed while preparing approval" }
        return Mutation(path, args, disk, document, stamp, before, after)
    }

    internal class Mutation(val path: Path, private val args: Any, val disk: Revision, val document: Document?, val stamp: Long?, val before: String, val after: String) {
        private val consumed = AtomicBoolean()
        fun claim(actual: Any): Boolean = actual === args && consumed.compareAndSet(false, true)
    }

    fun unchanged(mutation: Mutation): Boolean = matches(mutation.path, mutation.disk) && runReadAction {
        mutation.document?.let {
            FileDocumentManager.getInstance().getFile(it)?.charset == mutation.disk.charset &&
                it.modificationStamp == mutation.stamp && it.text == mutation.before
        } ?: !mutation.disk.exists
    }

    private fun attributes(path: Path): BasicFileAttributes? = try { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) } catch (_: NoSuchFileException) { null }
    fun encode(text: String, charset: Charset = Charsets.UTF_8): ByteArray {
        require(text.length <= MAX_BYTES && '\u0000' !in text) { "Only bounded text files are supported" }
        val buffer = try {
            charset.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text))
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("The proposed text cannot be saved as $charset. The file was not changed. Use characters supported by this encoding or check the file encoding in IntelliJ.")
        }
        require(buffer.remaining() <= MAX_BYTES) { "File is too large" }
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    fun decode(bytes: ByteArray, charset: Charset = Charsets.UTF_8): String {
        require(bytes.none { it == 0.toByte() }) { "Binary files are not supported" }
        return try {
            charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("Cannot decode file as $charset. Check the file encoding in IntelliJ before retrying.")
        }
    }

    companion object {
        const val MAX_BYTES = 1024 * 1024

        fun fileCharset(project: Project, file: VirtualFile?): Charset {
            if (file == null) return Charsets.UTF_8
            if (file.isCharsetSet) return file.charset
            val encodings = EncodingProjectManager.getInstance(project)
            return encodings.getEncoding(file, true) ?: encodings.defaultCharset
        }

        fun normalizeText(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')
        suspend fun <T> onEdt(action: () -> T): T = suspendCancellableCoroutine { continuation ->
            ApplicationManager.getApplication().invokeLater {
                if (continuation.isActive) try { continuation.resume(action()) } catch (error: Throwable) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                    if (error is VirtualMachineError || error is ThreadDeath) throw error
                }
            }
        }
    }
}

object ModelFileAccess {
    internal fun projectPath(project: Project, value: String?, creating: Boolean = false): Path? =
        value?.let { runCatching { ProjectFileAccess(project.basePath).resolve(it, creating) }.getOrNull() }

    @JvmStatic
    fun findProjectFile(project: Project, value: String?): VirtualFile? =
        projectPath(project, value)?.let { path ->
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
        }

    private fun protectedRoots(): List<Path> = listOf(
        com.intellij.openapi.application.PathManager.getConfigPath(),
        com.intellij.openapi.application.PathManager.getSystemPath()
    ).map { Path.of(it).toAbsolutePath().normalize() }


    internal fun requireSingleLink(path: Path) {
        if (System.getProperty("os.name").startsWith("Windows", true)) {
                val handle = Kernel32.INSTANCE.CreateFile(path.toString(), WinNT.FILE_READ_ATTRIBUTES,
                    WinNT.FILE_SHARE_READ or WinNT.FILE_SHARE_WRITE or WinNT.FILE_SHARE_DELETE,
                    null, WinNT.OPEN_EXISTING, WinNT.FILE_FLAG_OPEN_REPARSE_POINT, null)
                require(handle != null && handle != WinBase.INVALID_HANDLE_VALUE) { "File link information is unavailable" }
                try {
                    val info = WinBase.FILE_STANDARD_INFO()
                    require(Kernel32.INSTANCE.GetFileInformationByHandleEx(handle, 1, info.pointer, WinDef.DWORD(info.size().toLong()))) { "File link information is unavailable" }
                    info.read()
                    require(info.NumberOfLinks == 1) { "Hard-linked project files are not supported" }
                } finally {
                    require(Kernel32.INSTANCE.CloseHandle(handle)) { "File handle could not be closed" }
                }
        } else {
            require((Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS) as Number).toLong() == 1L) { "Hard-linked model files are not supported" }
        }
    }

    @JvmStatic
    fun requireAllowed(document: Document) {
        requireAllowed(FileDocumentManager.getInstance().getFile(document))
    }

    @JvmStatic
    fun requireAllowed(file: com.intellij.openapi.vfs.VirtualFile?) {
        if (file == null) return
        require(file.isInLocalFileSystem) { "Model-assisted access requires a local file" }
        requireAllowed(file.path)
    }

    @JvmStatic
    fun isAllowed(file: com.intellij.openapi.vfs.VirtualFile?): Boolean =
        runCatching { requireAllowed(file) }.isSuccess

    @JvmStatic
    fun requireAllowed(value: String) {
        val input = Path.of(value)
        require(value.isNotBlank() && input.isAbsolute && input.none { it.toString() == "." || it.toString() == ".." }) { "An absolute model file path without traversal is required" }
        require(!value.startsWith("\\\\") && !value.startsWith("//")) { "Network paths are not permitted" }
        val path = Path.of(value).toAbsolutePath().normalize()
        val roots = protectedRoots()
        require(roots.none { path.startsWith(it) }) { "IDE-owned configuration and state cannot enter model operations" }
        val windows = System.getProperty("os.name").startsWith("Windows", true)
        if (windows) require(Kernel32.INSTANCE.GetDriveType(path.root.toString()) == 3) { "Model-assisted access requires a local fixed drive" }
        for (part in generateSequence(path) { it.parent }.toList().asReversed()) {
            val attrs = try { Files.readAttributes(part, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
                catch (_: NoSuchFileException) { break }
            require(!attrs.isSymbolicLink && !attrs.isOther) { "Linked model file paths are not permitted" }
            if (attrs.isRegularFile) requireSingleLink(part)
            if (windows) {
                val flags = Kernel32.INSTANCE.GetFileAttributes(part.toString())
                require(flags != -1 && flags and 0x400 == 0) { "Reparse model file paths are not permitted" }
            }
        }
        var existing = path
        while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = requireNotNull(existing.parent)
        val canonical = existing.toRealPath().resolve(existing.relativize(path)).normalize()
        require(roots.none { root ->
            canonical.startsWith(root) || Files.exists(root, LinkOption.NOFOLLOW_LINKS) && canonical.startsWith(root.toRealPath())
        }) { "IDE-owned configuration and state cannot enter model operations" }
    }
}
