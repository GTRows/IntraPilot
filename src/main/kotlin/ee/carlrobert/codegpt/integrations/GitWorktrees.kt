package ee.carlrobert.codegpt.integrations

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.util.GitUtil
import git4idea.commands.GitBinaryHandler
import git4idea.commands.GitCommand
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID

internal class GitWorktrees(private val project: Project) {
    companion object {
        fun valid(name: String) = name.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_-]{0,47}")) &&
            !name.matches(Regex("(?i)CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9]"))
    }

    private val base = Path.of(requireNotNull(project.basePath))
    private val home = base.resolve(".intrapilot/worktrees")

    fun roots() = GitUtil.roots(project).filter { (key, repo) ->
        !repo.root.toNioPath().startsWith(home) && key.none { it.isISOControl() || it.category == CharCategory.FORMAT }
    }.keys.toList()

    fun target(root: String, name: String): Path {
        require(valid(name))
        return home.resolve(UUID.nameUUIDFromBytes(root.toByteArray()).toString()).resolve(name).also {
            ModelFileAccess.requireAllowed(it.toString())
        }
    }

    private suspend fun git(folder: VirtualFile, command: GitCommand, vararg args: String): String {
        currentCoroutineContext().ensureActive()
        check(!project.isDisposed && TrustedProjects.isProjectTrusted(project))
        ModelFileAccess.requireAllowed(folder)
        val handler = GitBinaryHandler(project, folder, command)
        handler.setSilent(true)
        handler.setStdoutSuppressed(true)
        handler.setStderrSuppressed(true)
        val empty = if (com.intellij.openapi.util.SystemInfo.isWindows) "NUL" else "/dev/null"
        mapOf("GIT_CONFIG_GLOBAL" to empty, "GIT_CONFIG_NOSYSTEM" to "1", "GIT_ALLOW_PROTOCOL" to "",
            "GIT_NO_LAZY_FETCH" to "1", "GIT_TERMINAL_PROMPT" to "0", "GIT_OPTIONAL_LOCKS" to "0",
            "GIT_CONFIG_COUNT" to "4", "GIT_CONFIG_KEY_0" to "core.hooksPath", "GIT_CONFIG_VALUE_0" to empty,
            "GIT_CONFIG_KEY_1" to "core.fsmonitor", "GIT_CONFIG_VALUE_1" to "false",
            "GIT_CONFIG_KEY_2" to "submodule.recurse", "GIT_CONFIG_VALUE_2" to "false",
            "GIT_CONFIG_KEY_3" to "core.symlinks", "GIT_CONFIG_VALUE_3" to "false"
        ).forEach { (key, value) -> handler.addCustomEnvironmentVariable(key, value) }
        handler.addParameters(args.toList())
        return handler.run().toString(Charsets.UTF_8).also { currentCoroutineContext().ensureActive() }
    }

    private suspend fun source(root: String): VirtualFile {
        require(root in roots())
        val repo = GitUtil.roots(project).getValue(root)
        ModelFileAccess.requireAllowed(repo.gitDir)
        val keys = git(repo.root, GitCommand.CONFIG, "--no-includes", "--name-only", "--list", "-z")
        require(keys.lowercase().split('\u0000').none {
            it.startsWith("include") || it.startsWith("filter.") || it.startsWith("remote.") && it.endsWith(".promisor") ||
                it in setOf("extensions.partialclone", "extensions.worktreeconfig", "core.worktree", "core.sparsecheckout")
        })
        return repo.root
    }

    internal data class ShelfRoot(val key: String, val head: String, val paths: Map<String, String>,
                                 val blobs: Map<String, String>, val staged: Map<String, String>)

    internal suspend fun shelfRoots(files: Collection<String>): List<ShelfRoot> {
        val repos = GitUtil.roots(project)
        val owners = repos.values.map { it.root.toNioPath() }
        return files.groupBy { requireNotNull(GitUtil.owner(owners, base.resolve(it))) }.map { (owner, names) ->
            val key = repos.entries.single { it.value.root.toNioPath() == owner }.key
            val folder = source(key)
            val paths = names.associateBy { owner.relativize(base.resolve(it)).joinToString("/") }
            val specs = paths.keys.map { ":(literal)$it" }.toTypedArray()
            val head = git(folder, GitCommand.REV_PARSE, "--verify", "HEAD").trim()
            require(head.matches(Regex("[a-f0-9]{40}|[a-f0-9]{64}")))
            fun parse(output: String, index: Boolean): Map<String, String> {
                val entries = mutableMapOf<String, String>()
                for (line in output.split('\u0000').filter { it.isNotEmpty() }) {
                    val path = paths.getValue(line.substringAfter('\t'))
                    val fields = line.substringBefore('\t').split(' ')
                    require(fields.first() == "100644" || fields.first() == "100755")
                    require(if (index) fields.last() == "0" else fields[1] == "blob")
                    val blob = fields[if (index) 1 else 2]
                    require(blob.length == head.length && blob.all { it in "0123456789abcdef" })
                    require(entries.put(path, fields.first() + ":" + blob) == null)
                }
                return entries
            }
            val blobs = parse(git(folder, GitCommand.LS_TREE, "-z", head, "--", *specs), false)
            val staged = parse(git(folder, GitCommand.LS_FILES, "-z", "--stage", "--", *specs), true)
            ShelfRoot(key, head, paths, blobs, staged)
        }
    }

    internal suspend fun restoreShelfRoot(root: ShelfRoot) {
        val folder = source(root.key)
        require(git(folder, GitCommand.REV_PARSE, "--verify", "HEAD").trim() == root.head)
        val source = "--source=" + root.head
        git(folder, GitCommand.RESTORE, source, "--staged", "--worktree", "--",
            *root.paths.keys.map { ":(literal)$it" }.toTypedArray())
    }

    internal suspend fun trackedText(path: Path): Pair<String, String> {
        val roots = GitUtil.roots(project)
        val owner = requireNotNull(GitUtil.owner(roots.values.map { it.root.toNioPath() }, path))
        val folder = source(roots.entries.single { it.value.root.toNioPath() == owner }.key)
        val relative = owner.relativize(path).joinToString("/")
        val head = git(folder, GitCommand.REV_PARSE, "--verify", "HEAD").trim()
        require(head.matches(Regex("[a-f0-9]{40}|[a-f0-9]{64}")))
        val blob = git(folder, GitCommand.REV_PARSE, "--verify", "$head:$relative").trim()
        require(blob.matches(Regex("[a-f0-9]{40}|[a-f0-9]{64}")))
        require(git(folder, GitCommand.REV_PARSE, "--verify", ":$relative").trim() == blob)
        require(git(folder, GitCommand.CAT_FILE, "-s", blob).trim().toLong() in 1..1048576)
        val content = git(folder, GitCommand.CAT_FILE, "blob", blob)
        require('\u0000' !in content && '\uFFFD' !in content)
        return head to content.replace("\r\n", "\n").removePrefix("\uFEFF")
    }

    suspend fun copies(root: String): List<String> {
        val output = git(source(root), GitCommand.WORKTREE, "list", "--porcelain", "-z")
        return output.split("\u0000\u0000").mapNotNull { record ->
            val fields = record.split('\u0000')
            val name = fields.singleOrNull { it.startsWith("branch refs/heads/intrapilot/") }
                ?.substringAfter("branch refs/heads/intrapilot/") ?: return@mapNotNull null
            if (!valid(name) || fields.any { it.startsWith("locked") || it.startsWith("prunable") }) return@mapNotNull null
            val path = Path.of(fields.first().removePrefix("worktree "))
            name.takeIf { path == target(root, name) && Files.isRegularFile(path.resolve(".git"), LinkOption.NOFOLLOW_LINKS) }
        }
    }

    private fun inUse(path: Path): Boolean {
        fun inside(file: VirtualFile?) = file != null && file.isInLocalFileSystem && file.toNioPath().startsWith(path)
        val docs = FileDocumentManager.getInstance()
        return docs.unsavedDocuments.any { inside(docs.getFile(it)) } ||
            ProjectManager.getInstance().openProjects.any { opened ->
                opened.basePath?.let { Path.of(it).startsWith(path) } == true ||
                    FileEditorManager.getInstance(opened).openFiles.any(::inside)
            }
    }

    suspend fun request(action: String, root: String, name: String, enabled: () -> Boolean,
                        confirm: suspend (String, String) -> Boolean): String {
        check(enabled())
        if (action == "worktrees") return roots().map { key -> key + ": " +
            try { copies(key).joinToString().ifEmpty { "No managed copies" } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { "Unavailable" }
        }.joinToString("\n").ifEmpty { "No project repositories." }
        require(action == "worktree_create" || action == "worktree_remove")
        val create = action == "worktree_create"
        val path = target(root, name)
        val branch = "intrapilot/$name"
        val folder = source(root)
        suspend fun revision(): String? {
            check(enabled() && source(root) == folder && target(root, name) == path)
            val checkout = if (create) {
                if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null
                folder
            } else {
                if (name !in copies(root) || inUse(path)) return null
                val tree = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) ?: return null
                if (git(tree, GitCommand.STATUS, "--porcelain=v1", "-z", "--untracked-files=all", "--ignored",
                        "--ignore-submodules=none").isNotEmpty()) return null
                if (git(tree, GitCommand.LS_FILES, "-v", "-z").split('\u0000').any { it.isNotEmpty() && !it.startsWith("H ") }) return null
                tree
            }
            return git(checkout, GitCommand.REV_PARSE, "--verify", "HEAD").trim().also {
                require(it.matches(Regex("[a-f0-9]{40}|[a-f0-9]{64}")))
            }
        }
        val sha = revision() ?: return if (create) "Destination exists." else "Removal refused. Check the copy, open editors and local changes."
        val note = if (create) "Only committed files will be copied. Open the new project from Workspace."
            else "The clean checkout will be removed. The branch will remain."
        if (!confirm(if (create) "Create Git worktree?" else "Remove Git worktree?",
                "Repository: $root\nBranch: $branch\nRevision: $sha\nFolder: $path\n\n$note")) return "Declined. Do not retry."
        if (revision() != sha || !enabled()) return "Workspace changed. No action taken."
        if (create) {
            git(folder, GitCommand.WORKTREE, "add", "-b", branch, path.toString(), sha)
            check(name in copies(root))
            return "Created $branch from $sha. Open it in Workspace > Git worktrees."
        }
        git(folder, GitCommand.WORKTREE, "remove", path.toString())
        check(Files.notExists(path, LinkOption.NOFOLLOW_LINKS))
        return "Removed checkout. Kept $branch."
    }
}
