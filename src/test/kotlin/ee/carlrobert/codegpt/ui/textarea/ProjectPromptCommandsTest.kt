package ee.carlrobert.codegpt.ui.textarea

import ee.carlrobert.codegpt.ui.textarea.ProjectPromptCommands.Command
import ee.carlrobert.codegpt.ui.textarea.ProjectPromptCommands.Failure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class ProjectPromptCommandsTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `only local project command names are listed`() {
        val first = project("first", "test-plan.md" to "Plan {{arguments}}", "review.md" to "Review")
        val second = project("second", "test-plan.md" to "Different project")
        Files.writeString(first.resolve(".intrapilot/commands/notes.txt"), "Unrelated")

        assertEquals(listOf("test-plan"), catalog(first).names("TEST"))
        assertEquals("Plan Service", (catalog(first).load("test-plan") as Command).expand("Service"))
        assertEquals("Different project", (catalog(second).load("test-plan") as Command).expand(""))
        assertEquals(Failure.INVALID_NAME, catalog(first).load("../test-plan"))
    }

    @Test
    fun `substitution treats arguments as text and preserves surrounding lines`() {
        val root = project("project", "test-plan.md" to "Plan {{arguments}}\r\nAdd tests for {{arguments}}.")
        val command = catalog(root).load("test-plan") as Command
        val arguments = "$" + "(example) @file {{arguments}}"

        assertTrue(command.hasParameters)
        assertEquals("Plan $arguments\nAdd tests for $arguments.", command.expand(arguments))
        assertEquals("Plan \nAdd tests for .", command.expand("   "))
    }

    @Test
    fun emptyInputSkipsLearnArgumentWithoutDroppingInstructions() {
        val root = project("commands", "learn.md" to "Learn from the current conversation.\n{{arguments}}")
        val command = catalog(root).load("learn") as Command
        assertTrue(command.validArgument(""))
        assertTrue(command.validArgument("   "))
        assertEquals("Learn from the current conversation.", command.expand(""))
        assertEquals("Learn from the current conversation.", command.expand("   "))
        assertEquals("Learn from the current conversation.\nParsing", command.expand(" Parsing "))
        assertNull(command.expandNamed(emptyMap()))
        assertEquals("", Command("{{arguments}}").expand(""))
    }

    @Test
    fun optionalValuesStillRespectValidationAndCancellation() {
        val command = Command("{{topic}}Review {{module}}.{{topic}}")
        assertEquals("Review core.", command.expandNamed(mapOf("topic" to "", "module" to "core")))
        assertNull(command.expandNamed(mapOf("topic" to "")))
        for (invalid in listOf("x".repeat(2049), "\t", "a\nb", "\u0000")) {
            assertFalse(command.validArgument(invalid))
            assertNull(command.expandNamed(mapOf("topic" to invalid, "module" to "core")))
        }
        assertTrue(command.validArgument("x".repeat(2048)))
    }

    @Test
    fun `bounds and file boundary are checked before constructing a draft`() {
        val root = project("project", "review.md" to "Review", "denied.md" to "Private")
        val directory = root.resolve(".intrapilot/commands")
        Files.write(directory.resolve("invalid.md"), byteArrayOf(0xC3.toByte()))
        Files.writeString(directory.resolve("large.md"), "x".repeat(32 * 1024 + 1))
        Files.writeString(directory.resolve("blank.md"), "\n \n")
        val catalog = ProjectPromptCommands(root) { path ->
            require(path.fileName.toString() != "denied.md")
        }

        assertFalse((catalog.load("review") as Command).hasParameters)
        assertEquals(Failure.DENIED, catalog.load("denied"))
        assertEquals(Failure.INVALID_UTF8, catalog.load("invalid"))
        assertEquals(Failure.TOO_LARGE, catalog.load("large"))
        assertEquals(Failure.EMPTY, catalog.load("blank"))
    }

    @Test
    fun listedHardLinkRemainsDeniedByTheRealFileGuard() {
        val root = project("guarded", "valid-name.md" to "Review")
        val dir = root.resolve(".intrapilot/commands")
        val source = Files.writeString(folder.root.toPath().resolve("outside.md"), "Synthetic content")
        Files.createLink(dir.resolve("linked-name.md"), source)
        val commands = ProjectPromptCommands(root) { path ->
            ee.carlrobert.codegpt.agent.tools.ModelFileAccess.requireAllowed(path.toString())
        }
        assertEquals(listOf("linked-name", "valid-name"), commands.names(""))
        assertEquals(Failure.DENIED, commands.load("linked-name"))
        assertEquals("Review", (commands.load("valid-name") as Command).expand(""))
    }

    @Test
    fun commandEncodingAndByteLimitsAreStrict() {
        val body = "Review \u0130\u0131\u011e\u011f\u015e\u015f\u00e7\u00fc\u00f6"
        val root = project("commands", "local-plan.md" to "\uFEFF$body\r\n\tNext", "blank.md" to "\uFEFF \r\n")
        val dir = root.resolve(".intrapilot/commands")
        val commands = catalog(root)
        assertEquals("$body\n\tNext", (commands.load("local-plan") as Command).expand(""))
        assertEquals(Failure.EMPTY, commands.load("blank"))
        for (text in listOf("\u000bStart", "inside\u0000body", "end\u001c")) {
            Files.writeString(dir.resolve("control.md"), text)
            assertEquals(Failure.CONTROL, commands.load("control"))
        }
        val exact = "\u011f".repeat(16384)
        Files.writeString(dir.resolve("limit.md"), exact)
        assertEquals(exact, (commands.load("limit") as Command).expand(""))
        Files.writeString(dir.resolve("limit.md"), exact + "x")
        assertEquals(Failure.TOO_LARGE, commands.load("limit"))
        Files.write(dir.resolve("broken.md"), byteArrayOf(0xC3.toByte(), 0x28))
        assertEquals(Failure.INVALID_UTF8, commands.load("broken"))
    }

    @Test
    fun commandChangedDuringReadMustNotProduceDraft() {
        val root = project("change", "review.md" to "Original")
        var checks = 0
        val commands = ProjectPromptCommands(root) {
            if (++checks == 2) Files.writeString(it, "Updated after reading")
        }
        assertEquals(Failure.CHANGED, commands.load("review"))
        assertEquals(2, checks)
        assertEquals("Updated after reading", (commands.load("review") as Command).expand(""))
        var attempts = 0
        val unavailable = ProjectPromptCommands(root) {
            if (++attempts == 2) throw java.nio.file.NoSuchFileException("private")
        }
        assertEquals(Failure.CHANGED, unavailable.load("review"))
    }

    @Test
    fun commandFailuresDoNotExposePathsOrFileData() {
        val root = project("errors", "review.md" to "Private content")
        val commands = catalog(root)
        assertEquals(Failure.MISSING, commands.load("missing"))
        Files.createDirectory(root.resolve(".intrapilot/commands/folder.md"))
        assertEquals(Failure.DENIED, commands.load("folder"))
        for (exception in listOf(SecurityException("private"), java.nio.file.AccessDeniedException("private"))) {
            val denied = ProjectPromptCommands(root) { throw exception }
            assertEquals(Failure.DENIED, denied.load("review"))
            assertTrue(denied.names("").isEmpty())
        }
        val io = ProjectPromptCommands(root) { throw java.io.IOException("private") }
        assertEquals(Failure.IO, io.load("review"))
        assertEquals(Failure.entries.size, Failure.entries.map { it.messageKey }.distinct().size)
    }

    private fun catalog(root: Path) = ProjectPromptCommands(root) { path ->
        require(path.startsWith(root))
    }

    private fun project(name: String, vararg commands: Pair<String, String>): Path {
        val root = folder.newFolder(name).toPath()
        val directory = Files.createDirectories(root.resolve(".intrapilot/commands"))
        commands.forEach { (file, body) -> Files.writeString(directory.resolve(file), body) }
        return root
    }
}
