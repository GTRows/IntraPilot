package ee.carlrobert.codegpt.ui.textarea

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import org.jetbrains.annotations.PropertyKey

internal class ProjectPromptCommands(root: Path, private val checkPath: (Path) -> Unit) {
    private val directory = root.resolve(".intrapilot/commands")

    fun names(prefix: String): List<String> = try {
        checkPath(directory)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) emptyList() else listNames(prefix)
    } catch (_: IOException) {
        emptyList()
    } catch (_: DirectoryIteratorException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    } catch (_: SecurityException) {
        emptyList()
    }

    private fun listNames(prefix: String): List<String> {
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
        return names
    }

    sealed interface LoadResult

    enum class Failure(@PropertyKey(resourceBundle = "messages.codegpt") val messageKey: String) : LoadResult {
        NO_PROJECT("ui.command.noProject"),
        INVALID_NAME("ui.command.invalidName"),
        MISSING("ui.command.missing"),
        DENIED("ui.command.denied"),
        TOO_LARGE("ui.command.tooLarge"),
        CHANGED("ui.command.changed"),
        INVALID_UTF8("ui.command.invalidUtf8"),
        EMPTY("ui.command.empty"),
        CONTROL("ui.command.control"),
        IO("ui.command.io")
    }

    fun load(name: String): LoadResult {
        if (!validName.matches(name)) return Failure.INVALID_NAME
        val file = directory.resolve("$name.md")
        var observed = false
        return try {
            checkPath(file)
            val before = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!before.isRegularFile) return Failure.DENIED
            if (before.size() > MAX_BYTES) return Failure.TOO_LARGE
            observed = true
            val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
            checkPath(file)
            val after = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!after.isRegularFile || before.fileKey() != after.fileKey() ||
                before.lastModifiedTime() != after.lastModifiedTime() || before.size() != after.size() ||
                bytes.size.toLong() != before.size()) return Failure.CHANGED
            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                .removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
            if (text.any { it.isISOControl() && it != '\n' && it != '\t' }) return Failure.CONTROL
            if (text.isBlank()) return Failure.EMPTY
            Command(text.trim())
        } catch (_: CharacterCodingException) {
            Failure.INVALID_UTF8
        } catch (_: NoSuchFileException) {
            if (observed) Failure.CHANGED else Failure.MISSING
        } catch (_: AccessDeniedException) {
            Failure.DENIED
        } catch (_: SecurityException) {
            Failure.DENIED
        } catch (_: IllegalArgumentException) {
            Failure.DENIED
        } catch (_: IOException) {
            Failure.IO
        }
    }

    class Command(internal val template: String) : LoadResult {
        val parameters = argumentMarker.findAll(template).map { it.groupValues[1] }.distinct().take(9).toList()
        val requiresArguments get() = parameters.isNotEmpty()

        fun expand(arguments: String): String? = expandNamed(mapOf("arguments" to arguments))

        fun expandNamed(values: Map<String, String>): String? {
            if (parameters.size > 8) return null
            if (!requiresArguments) return template
            val checked = parameters.associateWith { parameter ->
                val value = values[parameter]?.trim() ?: return null
                if (!validArgument(value)) return null
                value
            }
            var length = template.length
            for (marker in argumentMarker.findAll(template)) {
                length += checked.getValue(marker.groupValues[1]).length - marker.value.length
                if (length > MAX_BYTES) return null
            }
            val expanded = argumentMarker.replace(template) { checked.getValue(it.groupValues[1]) }
            return expanded.takeIf { it.toByteArray().size <= MAX_BYTES }
        }

        fun validArgument(value: String) = value.isNotBlank() && value.length <= 2048 && value.none(Char::isISOControl)
    }

    private companion object {
        const val MAX_BYTES = 32 * 1024
        val argumentMarker = Regex("""\{\{([a-z][a-z0-9_-]{0,31})}}""")
        val validName = Regex("[a-z0-9][a-z0-9_-]{0,63}")
        val commandFile = Regex("(${validName.pattern})\\.md")
    }
}

