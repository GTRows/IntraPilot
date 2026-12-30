package ee.carlrobert.codegpt.toolwindow.agent

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.LocalFileSystem
import ee.carlrobert.codegpt.agent.rollback.RollbackDiffData
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.toolwindow.agent.ui.ChangeExcerpt
import ee.carlrobert.codegpt.toolwindow.agent.ui.ChangeExcerptDialog
import git4idea.commands.GitBinaryHandler
import git4idea.commands.GitCommand
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.*
import java.nio.file.Path

internal data class GitFilePair(val path: String, val before: String?, val after: String?, val working: Boolean = false)

internal object GitReviewData {
    private val digest = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
    private val mode = setOf("100644", "100755", "000000")

    fun hash(text: String): String = text.also { require(digest.matches(it)) }

    fun path(text: String): String = text.also {
        require(it.length in 1..1024 && it.none { char -> char.isISOControl() || char == '\\' || char == ':' } &&
            it.split('/').none { part -> part.isBlank() || part == "." || part == ".." })
    }

    fun raw(data: String): List<GitFilePair> {
        if (data.isEmpty()) return emptyList()
        require(data.length <= 1_048_576 && data.endsWith('\u0000'))
        val parts = data.dropLast(1).split('\u0000')
        require(parts.size <= 4000 && parts.size % 2 == 0)
        return parts.chunked(2).mapNotNull { (record, file) ->
            require(record.startsWith(':'))
            val fields = record.drop(1).split(' ')
            require(fields.size == 5)
            if (fields[0] !in mode || fields[1] !in mode || fields[4] !in setOf("A", "M", "D")) return@mapNotNull null
            fun blob(value: String) = hash(value).takeUnless { it.all { c -> c == '0' } }
            GitFilePair(path(file), blob(fields[2]), blob(fields[3]))
        }
    }

    fun tree(data: String, expected: String): String? {
        if (data.isEmpty()) return null
        require(data.endsWith('\u0000') && data.dropLast(1).substringAfter('\t') == expected)
        val fields = data.substringBefore('\t').split(' ')
        require(fields.size == 3 && fields[0] in mode && fields[1] == "blob")
        return hash(fields[2])
    }
}

internal class GitPlanReview(private val project: Project, private val openPlan: (String) -> Unit) {
    private lateinit var repository: GitRepository
    private val root get() = repository.root.toNioPath()

    private suspend fun git(command: GitCommand, vararg args: String): ByteArray {
        currentCoroutineContext().ensureActive()
        require(!project.isDisposed && TrustedProjects.isProjectTrusted(project))
        ModelFileAccess.requireAllowed(repository.root)
        ModelFileAccess.requireAllowed(repository.gitDir)
        val handler = GitBinaryHandler(project, repository.root, command)
        handler.setSilent(true)
        handler.setStdoutSuppressed(true)
        handler.setStderrSuppressed(true)
        handler.addCustomEnvironmentVariable("GIT_NO_LAZY_FETCH", "1")
        handler.addCustomEnvironmentVariable("GIT_ALLOW_PROTOCOL", "")
        handler.addCustomEnvironmentVariable("GIT_TERMINAL_PROMPT", "0")
        handler.addCustomEnvironmentVariable("GIT_OPTIONAL_LOCKS", "0")
        handler.addCustomEnvironmentVariable("GIT_LITERAL_PATHSPECS", "1")
        handler.addCustomEnvironmentVariable("GIT_CONFIG_COUNT", "1")
        handler.addCustomEnvironmentVariable("GIT_CONFIG_KEY_0", "core.fsmonitor")
        handler.addCustomEnvironmentVariable("GIT_CONFIG_VALUE_0", "false")
        handler.addParameters(args.toList())
        return handler.run().also { currentCoroutineContext().ensureActive() }
    }

    private suspend fun changes(from: String, to: String? = null): List<GitFilePair> {
        val revision = if (to == null) arrayOf("--cached", GitReviewData.hash(from))
            else arrayOf(GitReviewData.hash(from), GitReviewData.hash(to))
        val raw = git(GitCommand.DIFF, "--raw", "--no-abbrev", "-z", "--no-renames", "--no-ext-diff",
            "--no-textconv", "--no-color", "--ignore-submodules=all", *revision, "--")
        return GitReviewData.raw(raw.decodeToString(throwOnInvalidSequence = true)).filter { allowed(it.path) }
    }

    private fun allowed(path: String) =
        feedbackPath(project, root.resolve(GitReviewData.path(path)).toString(), historical = true) != null

    private fun workingTree(): List<GitFilePair> {
        val entries = ChangeListManager.getInstance(project).allChanges
        require(entries.size <= 2000)
        val roots = project.service<GitRepositoryManager>().repositories.map { it.root.toNioPath() }
        return entries.flatMap { listOfNotNull(it.beforeRevision?.file, it.afterRevision?.file) }
            .filter { !it.isDirectory }.map { Path.of(it.path) }
            .filter { ee.carlrobert.codegpt.util.GitUtil.owner(roots, it) == root }.map { root.relativize(it).joinToString("/") }
            .distinct().filter(::allowed).map { GitFilePair(it, null, null, true) }
    }

    private suspend fun blob(hash: String?): String {
        if (hash == null) return ""
        val size = git(GitCommand.CAT_FILE, "-s", GitReviewData.hash(hash)).decodeToString().trim().toInt()
        require(size in 0..250_000)
        val bytes = git(GitCommand.CAT_FILE, "blob", hash)
        require(bytes.size == size)
        return ProjectFileAccess.normalizeText(ProjectFileAccess(project.basePath).decode(bytes))
    }

    private suspend fun load(file: GitFilePair, head: String): RollbackDiffData {
        require(allowed(file.path) && repository.currentRevision == head)
        if (!file.working) return RollbackDiffData(file.path, blob(file.before), blob(file.after))
        val old = GitReviewData.tree(git(GitCommand.LS_TREE, "-z", head, "--", file.path)
            .decodeToString(throwOnInvalidSequence = true), file.path)
        val path = root.resolve(file.path)
        val access = ProjectFileAccess(project.basePath)
        val local = LocalFileSystem.getInstance().findFileByNioFile(path)
        val content = runReadAction {
            local?.let { FileDocumentManager.getInstance().getCachedDocument(it) }?.let { document ->
                require(document.textLength <= 250_000)
                document.text
            }
        } ?: if (java.nio.file.Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) "" else {
            val disk = access.revision(path)
            require(disk.exists && disk.bytes.size <= 250_000)
            ProjectFileAccess.normalizeText(access.decode(disk.bytes))
        }
        return RollbackDiffData(file.path, blob(old), content)
    }

    private suspend fun chooseOne(heading: String, choices: List<String>): Int = withContext(Dispatchers.EDT) {
        ensureActive()
        if (choices.isEmpty()) {
            Messages.showInfoMessage(project, "No eligible entries.", heading)
            -1
        } else Messages.showChooseDialog(project, heading, "Git review", null,
            choices.toTypedArray(), choices.first())
    }

    suspend fun choose() {
        val base = Path.of(requireNotNull(project.basePath))
        val repos = ee.carlrobert.codegpt.util.GitUtil.roots(project).values.toList()
        repository = repos.singleOrNull() ?: repos.getOrNull(chooseOne("Choose a local repository",
            repos.map { "Root | " + base.relativize(it.root.toNioPath()).toString().ifBlank { "." } })) ?: return
        val head = GitReviewData.hash(requireNotNull(repository.currentRevision))
        val branches = repository.branches
        val targets = branches.localBranches.mapNotNull { branch ->
            branches.getHash(branch)?.asString()?.takeIf { it != head }?.let { branch.name to it }
        }.sortedBy { it.first }
        val target = if (targets.isEmpty()) null else targets.getOrNull(
            chooseOne("Target for comparison", listOf("No target") + targets.map { "Branch | " + it.first }).let {
                if (it < 0) return
                it - 1
            })
        val staged = changes(head)
        val working = workingTree()
        val against = target?.let { changes(it.second, head) }.orEmpty()
        val groups = listOf(staged, working, against)
        val labels = listOf("Staged vs HEAD", "Working tree vs HEAD (IDE changes)",
            target?.let { "HEAD vs " + it.first } ?: "Target branch not selected")
        val index = chooseOne("Eligible changed files", labels.mapIndexed { i, label ->
            label + " | " + groups[i].size + " files"
        })
        val group = groups.getOrNull(index) ?: return
        val selected = group.getOrNull(chooseOne("Select a file", group.map { "File | " + it.path })) ?: return
        val diff = load(selected, head)
        val excerpts = ChangeExcerpt.split(diff)
        val draft = withContext(Dispatchers.EDT) {
            ensureActive()
            if (excerpts.isEmpty()) {
                Messages.showInfoMessage(project, "No supported text hunks for this file.", "Git review")
                return@withContext null
            }
            val dialog = ChangeExcerptDialog(project, selected.path, excerpts)
            if (dialog.showAndGet()) dialog.draft() else null
        } ?: return
        val fresh = when (index) {
            0 -> changes(head)
            1 -> workingTree()
            else -> {
                val branch = repository.branches.localBranches.single { it.name == requireNotNull(target).first }
                val revision = requireNotNull(repository.branches.getHash(branch)).asString()
                require(revision == requireNotNull(target).second)
                changes(revision, head)
            }
        }
        require(selected in fresh && diff == load(selected, head))
        withContext(Dispatchers.EDT) {
            ensureActive()
            if (allowed(selected.path) && repository.currentRevision == head)
                openPlan(("Review these selected changes without writing. Repository: " + base.relativize(root).joinToString("/").ifEmpty { "." } + "\nScope: " + labels[index] + "\n" + draft)
                    .replace(Regex("(?i)https?://"), "[link omitted] "))
        }
    }
}
