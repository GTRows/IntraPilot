package ee.carlrobert.codegpt.agent.context

import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.ui.textarea.ProjectPromptCommands
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CancellationException

internal object ContextProfile {
    val commands = listOf("analyze", "handoff", "impact", "init-project", "learn", "plan", "resume", "review", "start")
    private val folderName = Regex("[a-z][a-z0-9-]{0,47}-local")
    private const val CAPABILITIES = "Context 03 features | reviewed recall | one-shot background lesson"
    private const val CONTINUOUS = "Context 04 features | continuous learning | local file relationships"
    private const val SEMANTIC = "Context 05 features | semantic facts | conflict detection | confidence"
    private const val EVIDENCE = "Context 06 features | evidence memory | scoped recall | change detection"
    private fun version(profile: String) = when {
        EVIDENCE in profile.lines() -> "06"
        SEMANTIC in profile.lines() -> "05"
        CONTINUOUS in profile.lines() -> "04"
        CAPABILITIES in profile.lines() -> "03"
        else -> "02"
    }

    private val profileReference = Regex("""(?<!\S)(\S+/PROFILE\.md)(?=\s|$|[.,;:](?:\s|$))""")
    private val commandVersion = Regex("""(?<!\S)workflow v[0-9]+ · context [0-9]+(?=\s|$|[.,;:](?:\s|$))""")

    fun compatible(folder: String, root: String?, fallback: String?, headers: List<String>): Boolean {
        if (!folderName.matches(folder) || headers.size != commands.size) return false
        val active = fallback ?: root ?: return false
        val revision = version(active)
        val label = if (revision == "06") "workflow v3 · context 06" else "workflow v2 · context $revision"
        val flags = listOfNotNull(root, fallback).flatMap { it.lines() }
            .filter { it.trim().matches(Regex("Context [0-9]+ features.*", RegexOption.IGNORE_CASE)) }
        val expected = when (revision) {
            "03" -> listOf(CAPABILITIES)
            "04" -> listOf(CONTINUOUS)
            "05" -> listOf(SEMANTIC)
            "06" -> listOf(EVIDENCE)
            else -> emptyList()
        }
        if (flags != expected) return false
        val marker = "IntraPilot Context $revision | $folder"
        val profiles = listOfNotNull(root, fallback)
        val markers = profiles.flatMap { it.lines() }.filter { it.trim().startsWith("IntraPilot Context ", true) }
        if (markers != listOf(marker)) return false
        if (marker !in active.lines() || !active.lineSequence().first().endsWith(label)) return false
        if (fallback != null && root?.contains(Regex("workflow v[0-9]+", RegexOption.IGNORE_CASE)) == true) return false
        if (revision == "06" && commandVersion.findAll(active.lineSequence().first()).count() != 1) return false
        return headers.all { header ->
            commandVersion.findAll(header).singleOrNull()?.value == label &&
                profileReference.findAll(header).singleOrNull()?.groupValues?.get(1) == "$folder/PROFILE.md"
        }
    }

    fun discover(project: Project) = validate(project, null)

    fun inspect(project: Project, folder: String) = validate(project, folder)?.second

    private fun validate(project: Project, requested: String?): Pair<String, String>? {
        if (requested != null && !folderName.matches(requested)) return null
        return try {
            val gate = ContextReadGate.create(project) ?: return null
            val base = Path.of(requireNotNull(project.basePath))
            val access = ProjectFileAccess(project.basePath)
            val digest = MessageDigest.getInstance("SHA-256")
            fun check(path: Path) {
                val relative = base.relativize(path).joinToString("/")
                require(gate.allows(relative))
                ModelFileAccess.requireAllowed(path.toString())
                require(path.toRealPath().toString() == path.toString())
                val vf = LocalFileSystem.getInstance().findFileByNioFile(path)
                require(vf == null || runReadAction { !FileDocumentManager.getInstance().isFileModified(vf) })
            }
            fun profile(relative: String): String? {
                val path = base.resolve(relative)
                if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null
                check(path)
                val rev = access.revision(path)
                require(rev.exists && rev.bytes.size <= 32768)
                check(path)
                digest.update(relative.toByteArray())
                digest.update(rev.bytes)
                return access.decode(rev.bytes).removePrefix("\uFEFF")
            }
            val loader = ProjectPromptCommands(base, ::check)
            val folder = requested ?: run {
                val learn = loader.load("learn") as? ProjectPromptCommands.Command ?: return null
                val header = learn.template.lineSequence().first()
                val reference = profileReference.findAll(header).singleOrNull() ?: return null
                reference.groupValues[1].removeSuffix("/PROFILE.md").takeIf(folderName::matches) ?: return null
            }
            val root = profile("AGENTS.md")
            val other = profile("$folder/PROFILE.md")
            val headers = commands.map { name ->
                val command = loader.load(name) as? ProjectPromptCommands.Command ?: return null
                if (name == "learn" && (command.parameters != listOf("arguments") ||
                    command.template.split("{{arguments}}").size != 2)) return null
                digest.update(0.toByte())
                digest.update(command.template.toByteArray())
                command.template.lineSequence().first()
            }
            if (!compatible(folder, root, other, headers)) return null
            folder to version(requireNotNull(other ?: root)) + ":" + HexFormat.of().formatHex(digest.digest())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cancelled: ProcessCanceledException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}
