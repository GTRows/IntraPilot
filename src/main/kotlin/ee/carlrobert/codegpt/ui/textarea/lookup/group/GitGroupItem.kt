package ee.carlrobert.codegpt.ui.textarea.lookup.group

import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.Icons
import ee.carlrobert.codegpt.ui.textarea.lookup.DynamicLookupGroupItem
import ee.carlrobert.codegpt.ui.textarea.lookup.LookupActionItem
import ee.carlrobert.codegpt.ui.textarea.lookup.action.git.GitCommitActionItem
import ee.carlrobert.codegpt.ui.textarea.lookup.action.git.IncludeCurrentChangesActionItem
import ee.carlrobert.codegpt.util.GitUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import javax.swing.Icon

class GitGroupItem(private val project: Project) : AbstractLookupGroupItem(), DynamicLookupGroupItem {

    override val displayName: String = CodeGPTBundle.get("suggestionGroupItem.git.displayName")
    override val icon: Icon = Icons.VCS

    override suspend fun getLookupItems(searchText: String): List<LookupActionItem> {
        return withContext(Dispatchers.IO) {
            val roots = GitUtil.roots(project)
            val matching = roots.filterKeys { it.contains(searchText, ignoreCase = true) }
            val selected = matching.ifEmpty { roots }
            val changes = matching.keys.map { IncludeCurrentChangesActionItem(it) }
            val history = selected.entries.take(12).map { (name, repo) ->
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val query = if (name in matching) "" else searchText
                GitUtil.getAllRecentCommits(project, repo, query, if (query.isBlank()) 10 else 250)
                    .take(10).map { GitCommitActionItem(it, name) }
            }
            changes + (0 until 10).flatMap { index -> history.mapNotNull { it.getOrNull(index) } }.take(36)
        }
    }
}
