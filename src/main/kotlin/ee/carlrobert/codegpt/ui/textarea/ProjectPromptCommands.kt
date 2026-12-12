package ee.carlrobert.codegpt.ui.textarea

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

internal class ProjectPromptCommands(root: Path, private val checkPath: (Path) -> Unit) {
    private val directory = root.resolve(".intrapilot/commands")

    fun names(prefix: String): List<String> = readLocal {
        checkPath(directory)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return@readLocal emptyList()
        val names = Files.newDirectoryStream(directory).use { entries ->
            entries.asSequence()
                .take(256)
                .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .mapNotNull { commandFile.matchEntire(it.fileName.toString())?.groupValues?.get(1) }
                .filter { it.startsWith(prefix, ignoreCase = true) }
                .sorted()
                .toList()
        }
        checkPath(directory)
        names
    }.orEmpty()

    fun load(name: String): Command? = readLocal {
        require(validName.matches(name))
        val file = directory.resolve("$name.md")
        checkPath(file)
        val before = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(before.isRegularFile && before.size() <= MAX_BYTES)
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        checkPath(file)
        val after = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(bytes.size <= MAX_BYTES && after.isRegularFile && before.fileKey() == after.fileKey() &&
            before.lastModifiedTime() == after.lastModifiedTime() && before.size() == after.size())
        val template = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            .replace("\r\n", "\n").replace('\r', '\n').trim()
        require(template.isNotEmpty() && template.none { it.isISOControl() && it != '\n' && it != '\t' })
        Command(template)
    }

    internal class Command(private val template: String) {
        private val argumentSlots = argumentMarker.findAll(template).count()
        val requiresArguments = argumentSlots != 0

        fun expand(arguments: String): String? {
            if (!requiresArguments) return template
            val value = arguments.trim()
            if (value.isEmpty() || value.length > 2048 || value.any(Char::isISOControl)) return null
            if (template.length + argumentSlots * (value.length - ARGUMENTS.length) > MAX_BYTES) return null
            return template.replace(ARGUMENTS, value)
        }
    }

    private inline fun <T> readLocal(read: () -> T): T? = try {
        read()
    } catch (_: IOException) {
        null
    } catch (_: DirectoryIteratorException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        const val MAX_BYTES = 32 * 1024
        const val ARGUMENTS = "{{arguments}}"
        val argumentMarker = Regex.fromLiteral(ARGUMENTS)
        val validName = Regex("[a-z0-9][a-z0-9_-]{0,63}")
        val commandFile = Regex("(${validName.pattern})\\.md")
    }
}
