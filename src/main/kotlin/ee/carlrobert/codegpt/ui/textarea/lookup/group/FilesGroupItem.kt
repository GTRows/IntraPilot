// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.ui.textarea.lookup.group

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.configuration.ConfigurationSettings
import ee.carlrobert.codegpt.ui.textarea.FileSearchCandidate
import ee.carlrobert.codegpt.ui.textarea.FileSearchProvider
import ee.carlrobert.codegpt.ui.textarea.FileSearchSource
import ee.carlrobert.codegpt.ui.textarea.NativeFileSearchProvider
import ee.carlrobert.codegpt.ui.textarea.isHiddenFileOrInHiddenDirectory
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagManager
import ee.carlrobert.codegpt.ui.textarea.lookup.DynamicLookupGroupItem
import ee.carlrobert.codegpt.ui.textarea.lookup.LookupActionItem
import ee.carlrobert.codegpt.ui.textarea.lookup.LookupMatcher
import ee.carlrobert.codegpt.ui.textarea.lookup.LookupMatchers
import ee.carlrobert.codegpt.ui.textarea.lookup.action.FolderActionItem
import ee.carlrobert.codegpt.ui.textarea.lookup.action.files.FileActionItem
import ee.carlrobert.codegpt.ui.textarea.lookup.action.files.IncludeOpenFilesActionItem

class FilesGroupItem(
    private val project: Project,
    private val tagManager: TagManager,
    private val fileSearchProvider: FileSearchProvider = NativeFileSearchProvider(project)
) : AbstractLookupGroupItem(), DynamicLookupGroupItem {
    private val settingsService = project.service<ProxyAISettingsService>()

    override val displayName: String = CodeGPTBundle.get("suggestionGroupItem.files.displayName")
    override val icon = AllIcons.FileTypes.Any_type

    override suspend fun getLookupItems(searchText: String): List<LookupActionItem> =
        withContext(Dispatchers.Default) {
            val query = searchText.trim()
            val picker = ConfigurationSettings.getState().chatCompletionSettings
            val fileLimit = picker.contextPickerFileLimit.coerceIn(1, MAX_SEARCH_FILES)
            val folderLimit = picker.contextPickerFolderLimit.coerceIn(1, MAX_SEARCH_FOLDERS)
            val matches = if (query.isBlank()) emptyList() else fileSearchProvider.search(query, fileLimit)
            val folders = if (query.length >= 2 && !query.endsWith('/')) {
                fileSearchProvider.search("$query/", folderLimit)
            } else emptyList()

            val visible = settingsService.pickerVisibility()
            val matcher = createMatcher(query)
            readAction {
                val index = project.service<ProjectFileIndex>()
                fun available(file: VirtualFile): Boolean =
                    file.isValid && index.isInContent(file) && !file.isHiddenFileOrInHiddenDirectory(project.basePath) &&
                        !tagManager.containsTag(file) && visible(file)

                fun candidates(files: List<VirtualFile>, source: FileSearchSource, limit: Int) =
                    files.asSequence()
                        .filter { file -> !file.isDirectory && (query.isEmpty() ||
                            matcher.matchingDegree(file.name) != Int.MIN_VALUE ||
                            matcher.matchingDegree(file.path) != Int.MIN_VALUE) && available(file) }
                        .take(limit)
                        .map { FileSearchCandidate(it, source) }
                        .toList()

                val open = candidates(project.service<FileEditorManager>().openFiles.asList(), FileSearchSource.OPEN, fileLimit)
                val recent = if (query.isEmpty() || open.isEmpty()) {
                    candidates(EditorHistoryManager.getInstance(project).fileList.asReversed(),
                        FileSearchSource.RECENT, minOf(MAX_DEFAULT_FILE_SUGGESTIONS, fileLimit))
                } else emptyList()
                val ordered = if (query.isEmpty()) {
                    buildDefaultCandidates(open, recent)
                } else {
                    (matches.filter { !it.file.isDirectory && available(it.file) } + open + recent)
                        .distinctBy { it.file.path }
                }

                val directories = if (query.isEmpty()) {
                    ordered.mapNotNull { it.file.parent } + ProjectRootManager.getInstance(project).contentRoots
                } else {
                    (matches + folders).map { it.file }.filter { it.isDirectory }
                }
                val limit = if (query.isEmpty()) minOf(MAX_DEFAULT_FOLDER_SUGGESTIONS, folderLimit) else folderLimit
                val folderItems = directories.asSequence().distinctBy { it.path }
                    .filter { it.isDirectory && available(it) }
                    .take(limit)
                    .map { FolderActionItem(project, it) }
                    .toList()
                ordered.take(fileLimit).toFileSuggestions(query) + folderItems
            }
        }

    companion object {
        private const val MAX_SEARCH_FILES = 200
        private const val MAX_DEFAULT_FILE_SUGGESTIONS = 25
        private const val MAX_SEARCH_FOLDERS = 200
        private const val MAX_DEFAULT_FOLDER_SUGGESTIONS = 10
        private const val MAX_OPEN_FILE_SUGGESTIONS = 15
    }

    private fun createMatcher(searchText: String): LookupMatcher {
        return LookupMatchers.createMatcher(searchText)
    }

    private fun buildDefaultCandidates(
        openFiles: List<FileSearchCandidate>,
        recentFiles: List<FileSearchCandidate>
    ): List<FileSearchCandidate> {
        val prioritizedOpenFiles = openFiles.take(MAX_OPEN_FILE_SUGGESTIONS)
        val openFilePaths = prioritizedOpenFiles.mapTo(mutableSetOf()) { it.file.path }
        val recentBackfill = recentFiles
            .filterNot { it.file.path in openFilePaths }
            .take(MAX_DEFAULT_FILE_SUGGESTIONS - prioritizedOpenFiles.size)

        return prioritizedOpenFiles + recentBackfill
    }

    private fun Iterable<FileSearchCandidate>.toFileSuggestions(searchText: String): List<LookupActionItem> {
        val fileItems = map { candidate ->
            FileActionItem(project, candidate.file, candidate.source)
        }

        val includeOpenFiles = if (searchText.isEmpty()) {
            listOf(IncludeOpenFilesActionItem())
        } else {
            val matcher = createMatcher(searchText)
            val item = IncludeOpenFilesActionItem()
            if (matcher.matchingDegree(item.displayName) != Int.MIN_VALUE) listOf(item) else emptyList()
        }

        return includeOpenFiles + fileItems
    }
}
