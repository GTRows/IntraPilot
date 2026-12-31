// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.util

import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.diff.impl.patch.IdeaTextPatchBuilder
import com.intellij.openapi.diff.impl.patch.UnifiedDiffWriter
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.toNioPathOrNull
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeListManager
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.codecompletions.truncateText
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryManager
import java.io.StringWriter
import kotlin.Throws

object GitUtil {

    private val logger = thisLogger()
    private val revisionPattern = Regex("[0-9a-f]{40}|[0-9a-f]{64}")

    data class CommitSummary(val hash: String, val subject: String, val fullMessage: String)

    internal fun requireLocalRepository(repository: GitRepository) {
        ModelFileAccess.requireAllowed(repository.root)
        ModelFileAccess.requireAllowed(repository.root.toNioPath().resolve(".git").toString())
        val files = repository.repositoryFiles
        ModelFileAccess.requireAllowed(files.headFile.path)
        ModelFileAccess.requireAllowed(files.configFile.path)
    }

    internal fun onRevision(
        connection: com.intellij.util.messages.MessageBusConnection,
        changed: (String, String?, String?) -> Unit
    ) {
        connection.subscribe(GitRepository.GIT_REPO_CHANGE, git4idea.repo.GitRepositoryChangeListener { repo ->
            changed(repo.root.path, repo.currentBranchName, repo.currentRevision)
        })
    }

    internal fun roots(project: Project): Map<String, GitRepository> {
        val base = project.basePath?.toNioPathOrNull() ?: return emptyMap()
        return project.service<GitRepositoryManager>().repositories.mapNotNull { repo ->
            val path = repo.root.toNioPath()
            if (!path.startsWith(base) || path != base && ModelFileAccess.projectPath(project, path.toString()) == null)
                return@mapNotNull null
            base.relativize(path).joinToString("/").ifEmpty { "." } to repo
        }.toMap().toSortedMap()
    }

    internal fun owner(roots: Collection<java.nio.file.Path>, path: java.nio.file.Path) =
        roots.filter { path.startsWith(it) }.maxByOrNull { it.nameCount }

    @JvmStatic
    fun getProjectRepository(project: Project): GitRepository? = roots(project).values.singleOrNull()

    internal fun selectedRoot(project: Project, name: String?): GitRepository? =
        if (name == null) getProjectRepository(project) else roots(project)[name]

    internal fun groupChanges(project: Project, changes: Collection<Change>): Map<String, List<Change>> {
        val roots = roots(project).entries.associate { it.value.root.toNioPath() to it.key }
        return changes.groupBy { change ->
            val owners = listOfNotNull(change.beforeRevision, change.afterRevision).map {
                roots[owner(roots.keys, java.nio.file.Path.of(it.file.path))]
            }.distinct()
            owners.singleOrNull() ?: throw VcsException("Select changes within mapped project Git roots.")
        }.toSortedMap()
    }

    fun getCurrentChanges(project: Project) = getCurrentChanges(project, null)

    fun getCurrentChanges(project: Project, root: String?): String? {
        try {
            val repoRootPath = project.basePath?.toNioPathOrNull() ?: return null
            val allChanges = ChangeListManager.getInstance(project).allChanges
                .filter { change ->
                    change.virtualFile?.let { !it.fileType.isBinary } ?: false
                }

            val changes = if (root == null) allChanges else {
                val selected = selectedRoot(project, root) ?: return null
                val vcs = com.intellij.openapi.vcs.ProjectLevelVcsManager.getInstance(project)
                allChanges.filter { change ->
                    listOfNotNull(change.beforeRevision, change.afterRevision).all { vcs.getVcsRootFor(it.file) == selected.root }
                }
            }
            requireProjectChanges(project, changes)

            val patches = IdeaTextPatchBuilder.buildPatch(
                project, changes, repoRootPath, false, true
            ).sortedByDescending { patch ->
                patch.afterVersionId?.let {
                    it.substringAfter("(date ")
                        .substringBefore(")")
                        .toLongOrNull() ?: 0L
                } ?: 0L
            }
            val diffWriter = StringWriter()
            UnifiedDiffWriter.write(
                null, repoRootPath, patches, diffWriter, "\n\n", null, null
            )
            return diffWriter.toString().truncateText(16_000, true)
        } catch (e: VcsException) {
            logger.error("Failed to get git context", e)
            return null
        }
    }

    internal fun requireProjectChanges(project: Project, changes: Collection<Change>) {
        for (change in changes) {
            for (revision in listOfNotNull(change.beforeRevision, change.afterRevision)) {
                requireProjectPath(project, revision.file.path)
            }
        }
    }

    private fun requireProjectPath(project: Project, path: String) {
        if (runCatching { ProjectFileAccess(project.basePath).resolveHistorical(path) }.isFailure) {
            throw VcsException("The Git change is outside the allowed project files.")
        }
    }

    @Throws(VcsException::class)
    fun getCommitsForHashes(
        project: Project,
        repository: GitRepository,
        commitHashes: List<String>,
    ): List<CommitSummary> {
        if (commitHashes.isEmpty()) return emptyList()
        commitHashes.forEach(::requireRevision)
        return readCommitSummaries(project, repository, GitCommand.SHOW, commitHashes)
    }

    @Throws(VcsException::class)
    fun getCommitDiffs(
        project: Project,
        gitRepository: GitRepository,
        commitHash: String,
    ): List<String> {
        requireRevision(commitHash)
        val diffFormat = listOf("--format=", "--no-renames", "--cc")
        val files = runLocalGit(
            project, gitRepository, GitCommand.SHOW,
            diffFormat + listOf("--name-only", "-z", commitHash)
        )
        val root = gitRepository.root.toNioPath()
        for (file in nulFields(files)) {
            requireProjectPath(project, root.resolve(file).toString())
        }
        return runLocalGit(
            project, gitRepository, GitCommand.SHOW,
            diffFormat + listOf("--unified=2", "--no-prefix", commitHash)
        )
    }

    fun getAllRecentCommits(
        project: Project,
        repository: GitRepository,
        searchText: String? = "",
        limit: Int = 250,
    ): List<CommitSummary> {
        return try {
            val commits = readCommitSummaries(project, repository, GitCommand.LOG, listOf("-n", "$limit", "HEAD"))
            if (searchText.isNullOrEmpty()) commits else commits.filter { commit ->
                commit.hash.contains(searchText, true) || commit.fullMessage.contains(searchText, true)
            }
        } catch (_: VcsException) {
            emptyList()
        }
    }

    private fun requireRevision(hash: String) {
        if (!revisionPattern.matches(hash)) throw VcsException("The Git revision is not a full commit ID.")
    }

    private fun readCommitSummaries(
        project: Project,
        repository: GitRepository,
        command: GitCommand,
        revisions: List<String>,
    ): List<CommitSummary> {
        val output = runLocalGit(
            project, repository, command,
            listOf("--no-patch", "--no-decorate", "-z", "--format=%H%x00%s%x00%B") + revisions
        )
        return parseCommitSummaries(output)
    }

    internal fun parseCommitSummaries(output: List<String>): List<CommitSummary> {
        return nulFields(output).chunked(3).map { fields ->
            if (fields.size != 3) throw VcsException("The local Git commit record is incomplete.")
            val (hash, subject, message) = fields
            requireRevision(hash)
            CommitSummary(hash, subject, message.trimEnd('\n', '\r'))
        }
    }

    private fun nulFields(output: List<String>): List<String> {
        val text = output.joinToString("\n")
        if (text.isEmpty()) return emptyList()
        if (!text.endsWith('\u0000')) throw VcsException("The local Git record is incomplete.")
        return text.dropLast(1).split('\u0000')
    }

    private fun runLocalGit(
        project: Project,
        repository: GitRepository,
        command: GitCommand,
        arguments: List<String>,
    ): List<String> {
        try {
            requireLocalRepository(repository)
        } catch (_: IllegalArgumentException) {
            throw VcsException("The Git repository must be on an allowed local path.")
        }
        val handler = GitLineHandler(project, repository.root, command)
        handler.setSilent(true)
        handler.addCustomEnvironmentVariable("GIT_NO_LAZY_FETCH", "1")
        handler.addCustomEnvironmentVariable("GIT_ALLOW_PROTOCOL", "")
        handler.addCustomEnvironmentVariable("GIT_TERMINAL_PROMPT", "0")
        handler.addCustomEnvironmentVariable("GIT_OPTIONAL_LOCKS", "0")
        handler.addParameters(
            "--no-show-signature", "--no-notes", "--no-ext-diff", "--no-textconv", "--no-color", "--submodule=short"
        )
        handler.addParameters(arguments)
        handler.endOptions()
        val result = Git.getInstance().runCommand(handler)
        if (!result.success()) throw VcsException("Only locally available Git data can be used.")
        return result.output
    }
}
