package ee.carlrobert.codegpt.ui.textarea

import com.intellij.ide.util.gotoByName.*
import com.intellij.openapi.application.readAction
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VFileProperty
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFileSystemItem
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.Processor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class FileSearchSource {
    NATIVE,
    OPEN,
    RECENT
}

data class FileSearchCandidate(
    val file: VirtualFile,
    val source: FileSearchSource
)

internal fun VirtualFile.isHiddenFileOrInHiddenDirectory(projectRoot: String? = null): Boolean {
    var current: VirtualFile? = this
    while (current != null) {
        if (current.name.startsWith(".") || current.`is`(VFileProperty.HIDDEN)) {
            return true
        }
        if (projectRoot != null && current.path == projectRoot) break
        current = current.parent
    }
    return false
}

interface FileSearchProvider {
    suspend fun search(searchText: String, limit: Int): List<FileSearchCandidate>
}

class NativeFileSearchProvider(private val project: Project) : FileSearchProvider {
    override suspend fun search(
        searchText: String,
        limit: Int
    ): List<FileSearchCandidate> {
        val normalizedSearchText = searchText.trim()
        if (normalizedSearchText.isEmpty()) {
            return emptyList()
        }

        return withContext(Dispatchers.Default) {
            readAction {
                val fileModel = GotoFileModel(project)
                val provider = fileModel.getItemProvider(null)
                val viewModel = object : ChooseByNameViewModel {
                    override fun getProject(): Project = this@NativeFileSearchProvider.project
                    override fun getModel() = fileModel
                    override fun isSearchInAnyPlace(): Boolean = false
                    override fun transformPattern(pattern: String): String {
                        return ChooseByNamePopup.getTransformedPattern(pattern, fileModel)
                    }

                    override fun canShowListForEmptyPattern(): Boolean = false
                    override fun getMaximumListSizeLimit(): Int = limit
                }
                val searchScope = GlobalSearchScope.projectScope(project)
                val progressIndicator = EmptyProgressIndicator()
                val seenPaths = LinkedHashSet<String>()
                val matches = mutableListOf<FileSearchCandidate>()

                fun appendCandidate(file: VirtualFile): Boolean {
                    if (!seenPaths.add(file.path)) {
                        return true
                    }
                    matches.add(
                        FileSearchCandidate(
                            file = file,
                            source = FileSearchSource.NATIVE
                        )
                    )
                    return matches.size < limit
                }

                provider.filterElements(viewModel, normalizedSearchText, false, progressIndicator, Processor { item ->
                    ProgressManager.checkCanceled()
                    val file = item.toVirtualFile() ?: return@Processor true
                    !searchScope.contains(file) || appendCandidate(file)
                })

                matches
            }
        }
    }
}

private fun Any?.toVirtualFile(): VirtualFile? {
    return when (this) {
        is VirtualFile -> this
        is PsiFileSystemItem -> virtualFile
        else -> null
    }
}
