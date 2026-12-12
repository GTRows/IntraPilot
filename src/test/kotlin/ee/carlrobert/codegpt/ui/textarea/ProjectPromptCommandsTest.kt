package ee.carlrobert.codegpt.ui.textarea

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
        assertEquals("Plan Service", catalog(first).load("test-plan")?.expand("Service"))
        assertEquals("Different project", catalog(second).load("test-plan")?.expand(""))
        assertNull(catalog(first).load("../test-plan"))
    }

    @Test
    fun `substitution treats arguments as text and preserves surrounding lines`() {
        val root = project("project", "test-plan.md" to "Plan {{arguments}}\r\nAdd tests for {{arguments}}.")
        val command = requireNotNull(catalog(root).load("test-plan"))
        val arguments = "$" + "(example) @file {{arguments}}"

        assertTrue(command.requiresArguments)
        assertEquals("Plan $arguments\nAdd tests for $arguments.", command.expand(arguments))
        assertNull(command.expand("   "))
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

        assertFalse(requireNotNull(catalog.load("review")).requiresArguments)
        assertNull(catalog.load("denied"))
        assertNull(catalog.load("invalid"))
        assertNull(catalog.load("large"))
        assertNull(catalog.load("blank"))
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
