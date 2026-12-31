// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.ui.textarea

import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import ee.carlrobert.codegpt.EncodingManager
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.completions.CompletionRequestUtil
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.conversations.ConversationsState
import ee.carlrobert.codegpt.conversations.message.Message
import ee.carlrobert.codegpt.diagnostics.ProjectDiagnosticsService
import ee.carlrobert.codegpt.diagnostics.DIAGNOSTICS_ACCESS_DENIED
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.toolwindow.chat.ChatContextSupport
import ee.carlrobert.codegpt.ui.textarea.header.tag.*
import ee.carlrobert.codegpt.ui.textarea.lookup.action.HistoryActionItem
import ee.carlrobert.codegpt.util.GitUtil
import java.util.*

object TagProcessorFactory {

    fun getProcessor(project: Project, tagDetails: TagDetails): TagProcessor {
        return when (tagDetails) {
            is FileTagDetails -> FileTagProcessor(project, tagDetails)
            is SelectionTagDetails -> if (!tagDetails.exactRange) {
                selectionProcessor(project, tagDetails.virtualFile, tagDetails.selectedText, tagDetails.lines)
            } else TagProcessor { message, builder ->
                if (tagDetails.selected) {
                    val fresh = try {
                        explicitLines(project, tagDetails.virtualFile, requireNotNull(tagDetails.lines))
                    } catch (e: com.intellij.openapi.progress.ProcessCanceledException) {
                        throw e
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: IllegalArgumentException) { null }
                    if (fresh == null || fresh.selectedText != tagDetails.selectedText) {
                        builder.appendLine("[Selected file lines unavailable or changed. Ask for a new selection.]")
                    } else selectionProcessor(project, fresh.virtualFile, fresh.selectedText, fresh.lines).process(message, builder)
                }
            }
            is EditorSelectionTagDetails -> selectionProcessor(project, tagDetails.virtualFile, tagDetails.selectedText, tagDetails.lines)
            is ComposerSymbolTagDetails -> TagProcessor { _, builder ->
                if (tagDetails.selected) builder.append(renderComposerSymbol(project, tagDetails))
            }
            is HistoryTagDetails -> ConversationTagProcessor(project, tagDetails)
            is PersonaTagDetails -> PersonaTagProcessor(tagDetails)
            is FolderTagDetails -> FolderTagProcessor(project, tagDetails)
            is WebTagDetails -> WebTagProcessor()
            is GitCommitTagDetails -> GitCommitTagProcessor(project, tagDetails)
            is CurrentGitChangesTagDetails -> CurrentGitChangesTagProcessor(project, tagDetails.repository)
            is EditorTagDetails -> EditorTagProcessor(project, tagDetails)
            is ImageTagDetails -> ImageTagProcessor(tagDetails)
            is EmptyTagDetails -> TagProcessor { _, _ -> }
            is CodeAnalyzeTagDetails -> TagProcessor { _, _ -> }
            is DiagnosticsTagDetails -> DiagnosticsTagProcessor(project, tagDetails)
            is SelectedProblemTagDetails -> TagProcessor { _, builder ->
                val diagnostics = project.service<ProjectDiagnosticsService>()
                if (tagDetails.selected && diagnostics.selectedProblemPath(tagDetails.virtualFile) == tagDetails.relativePath) {
                    builder.append("\n## Selected IDE Problem\n")
                        .append("Location: ").append(tagDetails.location).append('\n')
                    tagDetails.severity?.let { builder.append("Severity: ").append(it).append('\n') }
                    builder.append("Message: ").append(tagDetails.description).append('\n')
                }
            }
        }
    }

    private fun selectionProcessor(project: Project, file: VirtualFile, selectedText: String?, lines: IntRange?) =
        TagProcessor { _, builder ->
            if (!selectedText.isNullOrEmpty() && file.isValid && file.isInLocalFileSystem &&
                project.service<ProxyAISettingsService>().isVirtualFileVisible(file) &&
                ModelFileAccess.projectPath(project, file.path) != null
            ) {
                if (lines != null) {
                    builder.append("Selected lines ").append(lines.first).append('-').append(lines.last).append("\n")
                }
                builder.append(CompletionRequestUtil.formatCode(selectedText, file.path))
            }
        }

    internal fun appendReferencedFilePaths(
        project: Project,
        message: Message,
        virtualFiles: List<VirtualFile>
    ) {
        val referencedPaths = ChatContextSupport.collectVisibleFiles(project, virtualFiles)
            .map(VirtualFile::getPath)
        if (referencedPaths.isEmpty()) {
            return
        }
        if (message.referencedFilePaths == null) {
            message.referencedFilePaths = mutableListOf()
        }
        message.referencedFilePaths?.addAll(referencedPaths)
    }
}

class FileTagProcessor(
    private val project: Project,
    private val tagDetails: FileTagDetails,
) : TagProcessor {
    override fun process(message: Message, promptBuilder: StringBuilder) {
        TagProcessorFactory.appendReferencedFilePaths(project, message, listOf(tagDetails.virtualFile))
    }
}

class EditorTagProcessor(
    private val project: Project,
    private val tagDetails: EditorTagDetails,
) : TagProcessor {
    override fun process(message: Message, promptBuilder: StringBuilder) {
        TagProcessorFactory.appendReferencedFilePaths(project, message, listOf(tagDetails.virtualFile))
    }
}

class PersonaTagProcessor(
    private val tagDetails: PersonaTagDetails,
) : TagProcessor {
    override fun process(message: Message, promptBuilder: StringBuilder) {
        message.personaName = tagDetails.personaDetails.name
    }
}

class FolderTagProcessor(
    private val project: Project,
    private val tagDetails: FolderTagDetails,
) : TagProcessor {
    override fun process(
        message: Message,
        promptBuilder: StringBuilder
    ) {
        TagProcessorFactory.appendReferencedFilePaths(project, message, listOf(tagDetails.folder))
    }
}

class WebTagProcessor : TagProcessor {
    override fun process(
        message: Message,
        promptBuilder: StringBuilder
    ) {
        message.isWebSearchIncluded = true
    }
}

class GitCommitTagProcessor(
    private val project: Project,
    private val tagDetails: GitCommitTagDetails,
) : TagProcessor {
    override fun process(message: Message, promptBuilder: StringBuilder) {
        promptBuilder
            .append("\n```shell\n")
            .append(getDiffString(project, tagDetails.commitHash))
            .append("\n```\n")
    }

    private fun getDiffString(project: Project, commitHash: String): String {
        return ProgressManager.getInstance().runProcessWithProgressSynchronously<String, Exception>(
            {
                val repository = GitUtil.selectedRoot(project, tagDetails.repository)
                    ?: return@runProcessWithProgressSynchronously "[Git root unavailable. Select the commit again.]"

                val diff = GitUtil.getCommitDiffs(project, repository, commitHash)
                    .joinToString("\n")

                (tagDetails.repository?.let { "Repository: $it\n" } ?: "") + service<EncodingManager>().truncateText(diff, 8192, true)
            },
            "Getting Commit Diff",
            true,
            project
        )
    }
}

class CurrentGitChangesTagProcessor(
    private val project: Project,
    private val repository: String?,
) : TagProcessor {

    override fun process(
        message: Message,
        promptBuilder: StringBuilder
    ) {
        ProgressManager.getInstance().runProcessWithProgressSynchronously<Unit, Exception>(
            {
                GitUtil.getCurrentChanges(project, repository)?.let {
                    repository?.let { root -> promptBuilder.appendLine("Repository: $root") }
                    promptBuilder
                        .append("\n```shell\n")
                        .append(it)
                        .append("\n```\n")
                }
            },
            "Getting Current Changes",
            true,
            project
        )
    }
}



class ImageTagProcessor(
    private val tagDetails: ImageTagDetails
) : TagProcessor {
    override fun process(message: Message, promptBuilder: StringBuilder) {
        message.imageFilePath = tagDetails.imagePath
    }
}

class ConversationTagProcessor(
    private val project: Project,
    private val tagDetails: HistoryTagDetails
) : TagProcessor {

    companion object {
        fun getConversation(project: Project, conversationId: UUID): Conversation? =
            ConversationsState.getCurrentConversation(project)?.takeIf { it.id == conversationId }
                ?: ee.carlrobert.codegpt.conversations.ConversationService.getInstance()
                    .findForProject(project, conversationId)

        fun formatConversation(conversation: Conversation): String {
            val stringBuilder = StringBuilder()
            stringBuilder.append(
                "# History\n\n"
            )
            stringBuilder.append(
                "## Conversation: ${HistoryActionItem.getConversationTitle(conversation)}\n\n"
            )

            conversation.messages.forEachIndexed { index, msg ->
                stringBuilder.append("**User**: ${msg.prompt}\n\n")
                stringBuilder.append("**Assistant**: ${msg.response}\n\n")
                stringBuilder.append("\n")
            }
            return stringBuilder.toString()
        }
    }

    override fun process(message: Message, stringBuilder: StringBuilder) {
        if (!tagDetails.selected || getConversation(project, tagDetails.conversationId) == null) return
        if (message.conversationsHistoryIds == null) {
            message.conversationsHistoryIds = mutableListOf()
        }
        message.conversationsHistoryIds?.add(tagDetails.conversationId)
    }
}

class DiagnosticsTagProcessor(
    private val project: Project,
    private val tagDetails: DiagnosticsTagDetails,
) : TagProcessor {
    private val diagnosticsService = project.service<ProjectDiagnosticsService>()

    override fun process(message: Message, promptBuilder: StringBuilder) {
        val diagnostics = diagnosticsService.collect(tagDetails.virtualFile, tagDetails.filter)
        if (diagnostics.error == DIAGNOSTICS_ACCESS_DENIED) return
        if (diagnostics.content.isBlank() && diagnostics.error == null) {
            return
        }

        promptBuilder
            .append("\n## ${tagDetails.virtualFile.name} Problems (${tagDetails.filter.displayName})\n")
            .append(diagnostics.error ?: diagnostics.content)
            .append("\n")
    }
}

internal fun explicitLines(project: Project, file: VirtualFile, range: IntRange): SelectionTagDetails {
    require(range.first > 0 && !range.isEmpty() && range.last - range.first < 500)
    require(file.isValid && file.isInLocalFileSystem && !file.fileType.isBinary &&
        project.service<ProxyAISettingsService>().isVirtualFileVisible(file) &&
        ModelFileAccess.projectPath(project, file.path) != null)
    return ee.carlrobert.codegpt.util.readNow {
        val doc = requireNotNull(com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(file))
        require(range.last <= doc.lineCount)
        val from = doc.getLineStartOffset(range.first - 1)
        val to = doc.getLineEndOffset(range.last - 1)
        require(to - from in 1..24000)
        SelectionTagDetails(file, doc.getText(com.intellij.openapi.util.TextRange(from, to)), range, true)
    }
}
