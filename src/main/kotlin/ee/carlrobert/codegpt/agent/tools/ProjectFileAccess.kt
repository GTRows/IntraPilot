package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.application.ApplicationManager
import ee.carlrobert.codegpt.util.readNow
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.encoding.EncodingProjectManager
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinNT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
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

// Use extended paths only for native metadata checks on normalized local drive paths.
private fun Path.win32MetadataPath(): String {
    val value = toString()
    if (value.length < 248) return value
    require(isAbsolute && value[1] == ':' && value[2] == '\\' && normalize() == this)
    return "\\\\?\\" + value
}

internal class ProjectFileAccess(basePath: String?) {
    private val root = Path.of(requireNotNull(basePath) { "Project root is unavailable" }).toAbsolutePath().normalize()
    init { ModelFileAccess.requireAllowed(root.toString()) }
    private val reserved = Regex("(?i)(CON|PRN|AUX|NUL|COM[1-9\u00b9\u00b2\u00b3]|LPT[1-9\u00b9\u00b2\u00b3]|CONIN\\$|CONOUT\\$)(\\..*)?")

    fun resolve(requested: String, creating: Boolean = false): Path =
        resolve(requested, creating, allowMissingParents = false)

    fun resolveWriteTarget(requested: String): Path =
        resolve(requested, creating = true, allowMissingParents = true)

    fun resolveHistorical(requested: String): Path = resolveWriteTarget(requested)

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
            val flags = Kernel32.INSTANCE.GetFileAttributes(path.win32MetadataPath())
            require(flags != -1 && flags and 0x400 == 0) { "Reparse project path denied" }
        }
        if (attrs.isRegularFile) ModelFileAccess.requireSingleLink(path)
    }

    fun <T> readChecked(path: Path, read: (Long) -> T): T = checked(path, MAX_BYTES, read)

    internal fun <T> readPageChecked(path: Path, read: (Long) -> T): T = checked(path, MAX_READ_BYTES, read)

    private fun <T> checked(path: Path, maxBytes: Int, read: (Long) -> T): T {
        resolve(path.toString())
        val before = requireNotNull(attributes(path)) { "File does not exist" }
        require(before.isRegularFile && before.size() <= maxBytes) {
            if (maxBytes == MAX_READ_BYTES) "File is too large" else "Only text files up to 1 MiB are supported"
        }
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
    fun revision(path: Path, charset: Charset = Charsets.UTF_8): Revision =
        readRevision(path, charset, ::decode)

    internal fun observationRevision(path: Path, charset: Charset): Revision =
        readRevision(path, charset, ::decodeObservation)

    private fun readRevision(path: Path, charset: Charset, validate: (ByteArray, Charset) -> String): Revision {
        resolve(path.toString(), true)
        val before = attributes(path) ?: return Revision(false, null, null, ByteArray(0), Charsets.UTF_8)
        require(before.isRegularFile && before.size() <= MAX_BYTES) { "Only bounded text files are supported" }
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        require(bytes.size <= MAX_BYTES) { "File is too large" }
        validate(bytes, charset)
        checkUnchanged(path, before)
        return Revision(true, before.fileKey(), before.lastModifiedTime(), bytes, charset)
    }

    fun matches(path: Path, expected: Revision): Boolean = runCatching {
        sameRevision(revision(path, expected.charset), expected)
    }.getOrDefault(false)

    internal fun matchesObservation(path: Path, expected: Revision): Boolean =
        sameRevision(observationRevision(path, expected.charset), expected)

    private fun sameRevision(current: Revision, expected: Revision) =
        current.exists == expected.exists && current.key == expected.key &&
            current.modified == expected.modified && current.bytes.contentEquals(expected.bytes)

    internal data class ParentPlan(val existing: Map<Path, Any>, val missing: List<Path>)

    private fun directoryKey(path: Path, attrs: BasicFileAttributes): Any {
        noLink(path, attrs)
        require(attrs.isDirectory && path.toRealPath() == path) { "A parent is not a local directory" }
        return localIdentity(path, attrs)
    }

    internal fun directoryIdentity(name: String): Any {
        val path = if (name == ".") root.also { validateRoot() } else resolve(name)
        return directoryKey(path, requireNotNull(attributes(path)))
    }

    internal fun fileIdentity(path: Path): Any {
        require(resolve(path.toString()) == path)
        val attrs = requireNotNull(attributes(path))
        noLink(path, attrs)
        require(attrs.isRegularFile)
        return localIdentity(path, attrs)
    }

    private fun localIdentity(path: Path, attrs: BasicFileAttributes): Any {
        attrs.fileKey()?.let { return it }
        val unavailable = if (attrs.isDirectory) "Directory identity is unavailable" else "File identity is unavailable"
        // BasicFileAttributes can omit the file key on Windows even on NTFS.
        require(System.getProperty("os.name").startsWith("Windows", true)) { unavailable }
        val kernel = Kernel32.INSTANCE
        val handle = kernel.CreateFile(path.win32MetadataPath(), WinNT.FILE_READ_ATTRIBUTES,
            WinNT.FILE_SHARE_READ or WinNT.FILE_SHARE_WRITE or WinNT.FILE_SHARE_DELETE, null,
            WinNT.OPEN_EXISTING, WinNT.FILE_FLAG_OPEN_REPARSE_POINT or
                (if (attrs.isDirectory) WinNT.FILE_FLAG_BACKUP_SEMANTICS else 0), null)
        require(handle != null && handle != WinBase.INVALID_HANDLE_VALUE) { unavailable }
        try {
            val info = WinBase.FILE_ID_INFO()
            require(kernel.GetFileInformationByHandleEx(handle, WinBase.FileIdInfo, info.pointer,
                WinDef.DWORD(info.size().toLong()))) { unavailable }
            // Compare the full volume serial number and 128-bit file ID by value.
            return info.pointer.getByteArray(0, info.size()).toList()
        } finally {
            kernel.CloseHandle(handle)
        }
    }

    private fun parentPlan(path: Path): ParentPlan {
        val keys = linkedMapOf<Path, Any>()
        val missing = mutableListOf<Path>()
        var parent = root
        keys[root] = directoryKey(root, requireNotNull(attributes(root)))
        for (part in root.relativize(path).toList().dropLast(1)) {
            parent = parent.resolve(part)
            val attrs = attributes(parent)
            if (attrs == null) {
                missing.add(parent)
            } else {
                require(missing.isEmpty()) { "Folder changed during preview" }
                keys[parent] = directoryKey(parent, attrs)
            }
        }
        require(missing.size <= 32) { "Too many new folders" }
        return ParentPlan(keys, missing)
    }

    private fun checkParents(path: Path, expected: ParentPlan) {
        resolve(path.toString(), creating = true, allowMissingParents = true)
        require(parentPlan(path) == expected) { "Folder changed after preview" }
    }

    fun createApprovedFile(mutation: Mutation, checkActive: () -> Unit) {
        require(!mutation.disk.exists)
        val plan = requireNotNull(mutation.parents)
        val created = linkedMapOf<Path, Any>()
        val bytes = encode(mutation.after)
        try {
            for (folder in plan.missing) {
                checkParents(mutation.path, ParentPlan(plan.existing + created, plan.missing.drop(created.size)))
                checkActive()
                Files.createDirectory(folder)
                created[folder] = directoryKey(folder, requireNotNull(attributes(folder)))
            }
            checkParents(mutation.path, ParentPlan(plan.existing + created, emptyList()))
            checkActive()
            Files.write(mutation.path, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)
        } catch (failure: Exception) {
            // Only remove empty directories still owned by this attempt.
            for (folder in created.keys.toList().asReversed()) {
                try {
                    resolve(folder.toString())
                    if (directoryKey(folder, requireNotNull(attributes(folder))) != created[folder]) break
                    Files.delete(folder)
                } catch (_: Exception) {
                    break
                }
            }
            throw failure
        }
    }

    fun capture(project: Project, requested: String, args: Any, creating: Boolean, replacement: (String) -> String): Mutation =
        captureBound(project, requested, creating) { before, _ -> args to replacement(before) }

    internal fun captureBound(project: Project, requested: String, creating: Boolean,
                              replacement: (String, Document?) -> Pair<Any, String>): Mutation {
        val path = resolve(requested, creating, allowMissingParents = creating)
        val parents = if (creating) parentPlan(path) else null
        if (parents != null && parents.missing.isNotEmpty()) {
            val (args, text) = replacement("", null)
            val after = normalizeText(text)
            encode(after)
            checkParents(path, parents)
            return Mutation(path, args, Revision(false, null, null, ByteArray(0), Charsets.UTF_8),
                null, null, "", after, parents)
        }
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
        val disk = revision(path, fileCharset(project, vf))
        require(creating || disk.exists) { "File does not exist" }
        require(disk.exists == (vf != null)) { "File changed while preparing approval" }
        val document = vf?.let { readNow { FileDocumentManager.getInstance().getDocument(it) } }
        require(!disk.exists || document != null) { "File cannot be edited as text" }
        val (before, stamp, localChanges) = readNow {
            require(document == null || !FileDocumentManager.getInstance().isDocumentUnsaved(document)) { DIRTY }
            require(document == null || document.textLength <= MAX_BYTES) { "File is too large" }
            Triple(document?.text.orEmpty(), document?.modificationStamp,
                vf != null && ChangeListManager.getInstance(project).getChange(vf) != null)
        }
        require(!disk.exists ||
            normalizeText(decode(disk.bytes, disk.charset)).removePrefix("\uFEFF") == before.removePrefix("\uFEFF")) {
            "File changed while preparing approval"
        }
        require(vf == null || vf.charset == disk.charset) { "File encoding changed while loading. Read the file again." }
        encode(before, disk.charset)
        val (args, text) = replacement(before, document)
        val after = normalizeText(text)
        encode(after, disk.charset)
        require(matches(path, disk)) { "File changed while preparing approval" }
        if (document != null) ee.carlrobert.codegpt.toolwindow.agent.EditDiagnostics.capture(project, path, document, before)
        return Mutation(path, args, disk, document, stamp, before, after, parents, localChanges)
    }

    internal class Mutation(val path: Path, private val args: Any, val disk: Revision, val document: Document?, val stamp: Long?, val before: String, val after: String, val parents: ParentPlan? = null, val localChanges: Boolean = false) {
        private val consumed = AtomicBoolean()
        fun claim(actual: Any): Boolean = actual === args && consumed.compareAndSet(false, true)
    }

    fun unchanged(mutation: Mutation): Boolean =
        (mutation.parents == null || runCatching { checkParents(mutation.path, mutation.parents) }.isSuccess) &&
            matches(mutation.path, mutation.disk) && readNow {
                mutation.document?.let {
                    val manager = FileDocumentManager.getInstance()
                    val file = manager.getFile(it)
                    file != null && file.isValid && file.toNioPath() == mutation.path &&
                        !manager.isDocumentUnsaved(it) && file.charset == mutation.disk.charset &&
                        it.modificationStamp == mutation.stamp && it.text == mutation.before
                } ?: !mutation.disk.exists
            }

    suspend fun confirmSaved(mutation: Mutation, allowed: (Path) -> Unit = {}): Int = withContext(Dispatchers.IO) {
        allowed(mutation.path)
        val saved = revision(mutation.path, mutation.disk.charset)
        require(saved.exists &&
            normalizeText(decode(saved.bytes, saved.charset)).removePrefix("\uFEFF") == mutation.after.removePrefix("\uFEFF") &&
            mutation.document?.let { document ->
                readNow {
                    val manager = FileDocumentManager.getInstance()
                    !manager.isDocumentUnsaved(document) && document.text == mutation.after &&
                        manager.getFile(document)?.let {
                            it.isValid && it.toNioPath() == mutation.path && it.charset == mutation.disk.charset
                        } == true
                }
            } != false) { SAVE_FAILED }
        require(matches(mutation.path, saved)) { SAVE_FAILED }
        val audit = coroutineContext[SaveAudit]
        if (audit != null) {
            val file = mutation.path
            val key = saved.key
            val modified = saved.modified
            val charset = saved.charset
            fun digest(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            val hash = digest(saved.bytes)
            val document = mutation.document
            val stamp = document?.let { readNow { it.modificationStamp } }
            audit.verified(file) {
                allowed(file)
                val current = revision(file, charset)
                current.exists && current.key == key && current.modified == modified &&
                    hash.contentEquals(digest(current.bytes)) && readNow {
                        val manager = FileDocumentManager.getInstance()
                        val vf = LocalFileSystem.getInstance().findFileByNioFile(file)
                        val editor = document ?: vf?.let { manager.getCachedDocument(it) }
                        (document == null || document.modificationStamp == stamp && manager.getFile(document) == vf) &&
                            (editor == null || !manager.isDocumentUnsaved(editor) &&
                                manager.getFile(editor)?.let { it.isValid && it.toNioPath() == file && it.charset == charset } == true)
                    }
            }
        }
        saved.bytes.size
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
        return decodeText(bytes, charset)
    }

    // UTF-16 and UTF-32 have zero bytes in ordinary text. Read checks for NUL after decoding.
    internal fun decodeObservation(bytes: ByteArray, charset: Charset): String =
        decodeText(bytes, charset).also { require('\u0000' !in it) { "Binary files are not supported" } }

    private fun decodeText(bytes: ByteArray, charset: Charset): String {
        return try {
            charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (failure: CharacterCodingException) {
            throw IllegalArgumentException("Cannot decode file as $charset. Check the file encoding in IntelliJ before retrying.", failure)
        }
    }

    companion object {
        private val excluded = setOf(".git", ".idea", ".proxyai", ".intrapilot", ".ai")
        fun protectedSegment(path: String) = path.split('/', '\\').any { it.lowercase() in excluded }

        const val MAX_BYTES = 1024 * 1024
        const val MAX_READ_BYTES = 16 * MAX_BYTES
        const val DIRTY = "Unsaved editor changes. Ask the user to save or resolve them before requesting a fresh preview."
        const val SAVE_FAILED = "The saved file could not be verified. Check the editor and disk before continuing. Do not retry automatically."

        fun exclusion(message: String): String? = when (message) {
            DIRTY, SAVE_FAILED, SessionWriteScope.DENIED -> message
            "File is ignored" -> "The project ignore rules exclude this file or a parent folder. Use a non-ignored project file."
            "Protected or invalid project path" -> "Protected metadata or invalid file name. Choose a regular project file."
            "IDE-owned configuration and state cannot enter model operations" ->
                "IDE configuration and state are excluded from model access."
            "Path is outside the project", "Traversal is not allowed" ->
                "Outside the project boundary. Use a project-relative path without traversal."
            "Linked model file paths are not permitted", "Reparse model file paths are not permitted",
            "Linked project paths are not supported", "Linked project path denied",
            "Hard-linked project files are not supported", "Hard-linked model files are not supported" ->
                "Linked paths are excluded. Select an unlinked file inside the project."
            "Binary files are not supported", "File cannot be edited as text" ->
                "This file is not supported as text. Choose a local text file."
            else -> null
        }

        internal fun observationCharset(bytes: ByteArray, configured: Charset): Charset =
            if (bytes.size >= 3 && bytes[0] == 0xef.toByte() && bytes[1] == 0xbb.toByte() && bytes[2] == 0xbf.toByte())
                Charsets.UTF_8 else configured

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
                    if (error is VirtualMachineError) throw error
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
                val handle = Kernel32.INSTANCE.CreateFile(path.win32MetadataPath(), WinNT.FILE_READ_ATTRIBUTES,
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
                val flags = Kernel32.INSTANCE.GetFileAttributes(part.win32MetadataPath())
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
