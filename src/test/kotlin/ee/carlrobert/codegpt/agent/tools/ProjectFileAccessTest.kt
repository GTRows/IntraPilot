package ee.carlrobert.codegpt.agent.tools

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class ProjectFileAccessTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `paths deny outside traversal network and metadata before IO`() {
        val root = folder.newFolder("project").toPath()
        val access = ProjectFileAccess(root.toString())
        val ownedConfig = com.intellij.openapi.application.PathManager.getConfigPath()
        assertThrows(Exception::class.java) { ProjectFileAccess(ownedConfig) }
        assertThrows(Exception::class.java) { ModelFileAccess.requireAllowed(java.nio.file.Path.of(ownedConfig, "intrapilot", "approved-connections.json").toString()) }
        for (path in listOf("../outside.txt", "sub/../inside.txt", "//server/share/file", "\\\\server\\share\\file", ".git/config", ".idea/workspace.xml", ".proxyai/checkpoints/a", ".intrapilot/state", "NUL.txt", "COM\u00b9.txt", "LPT\u00b2.log", "a:stream")) {
            assertTrue(path, runCatching { access.resolve(path, true) }.isFailure)
        }
        assertTrue(runCatching { access.resolve(folder.root.toPath().resolve("outside.txt").toString(), true) }.isFailure)
        assertEquals(root.resolve("new.txt"), access.resolve("new.txt", true))
        assertFalse(Files.exists(root.resolve("new.txt")))
        assertTrue(runCatching { access.resolve("missing/new.txt", true) }.isFailure)
    }

    @Test fun `revision rejects changed existing and newly appeared targets`() {
        val root = folder.newFolder("project").toPath()
        val access = ProjectFileAccess(root.toString())
        val file = root.resolve("a.txt")
        Files.writeString(file, "before")
        val before = access.revision(file)
        assertTrue(access.matches(file, before))
        Files.writeString(file, "after!")
        assertFalse(access.matches(file, before))
        val target = root.resolve("new.txt")
        val missing = access.revision(target)
        Files.writeString(target, "appeared")
        assertFalse(access.matches(target, missing))
    }

    @Test fun `mutation approval is identity bound and single use`() {
        val root = folder.newFolder("project").toPath()
        val path = root.resolve("new.txt")
        val access = ProjectFileAccess(root.toString())
        val args = Any()
        val mutation = ProjectFileAccess.Mutation(path, args, access.revision(path), null, null, "", "after")
        assertFalse(mutation.claim(Any()))
        assertTrue(mutation.claim(args))
        assertFalse(mutation.claim(args))
    }

    @Test fun `text encoding rejects binary malformed and oversized input`() {
        val access = ProjectFileAccess(folder.newFolder("project").absolutePath)
        assertTrue(runCatching { access.encode("a\u0000b") }.isFailure)
        assertTrue(runCatching { access.encode("\uD800") }.isFailure)
        assertTrue(runCatching { access.decode(byteArrayOf(0xc3.toByte(), 0x28)) }.isFailure)
        assertTrue(runCatching { access.encode("a".repeat(ProjectFileAccess.MAX_BYTES + 1)) }.isFailure)
        assertEquals("text", access.decode(access.encode("text")))
    }

    @Test fun `existing hard link cannot expose an outside file`() {
        val root = folder.newFolder("project").toPath()
        val outside = folder.root.toPath().resolve("outside.txt")
        Files.writeString(outside, "outside content")
        val alias = Files.createLink(root.resolve("alias.txt"), outside)
        assertTrue(Files.isSameFile(alias, outside))
        val access = ProjectFileAccess(root.toString())
        assertTrue(runCatching { access.resolve(alias.toString()) }.isFailure)
        assertTrue(runCatching { access.revision(alias) }.isFailure)
        assertEquals("outside content", Files.readString(outside))
    }

}
