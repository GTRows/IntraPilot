// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor

import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.icons.AllIcons
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.Icons
import ee.carlrobert.codegpt.agent.ToolName
import ee.carlrobert.codegpt.agent.tools.*
import ee.carlrobert.codegpt.diagnostics.DiagnosticsFilter
import ee.carlrobert.codegpt.toolwindow.agent.ui.AgentUiConfig
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.DiffViewAction
import ee.carlrobert.codegpt.toolwindow.agent.ui.renderer.ChangeColors
import ee.carlrobert.codegpt.toolwindow.agent.ui.renderer.DiffBadgeText
import ee.carlrobert.codegpt.toolwindow.agent.ui.renderer.diffBadgeText
import ee.carlrobert.codegpt.ui.UIUtil
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import javax.swing.*
import kotlin.math.absoluteValue

object ToolCallDescriptorFactory {

    private val logger = thisLogger()

    fun create(
        project: Project,
        toolName: String,
        args: Any,
        result: Any? = null,
        overrideKind: ToolKind? = null,
        summary: String? = null
    ): ToolCallDescriptor {
        if (toolName == "IntelliJ") {
            val input = args as? IdeTool.Args
            val icon = when (input?.action) {
                "git", "show_shelf", "show_log", "show_changes", "shelves", "shelf_files", "shelf_diff", "shelve", "shelf_copy", "unshelve",
                "local_diff", "changelists", "create_changelist", "activate_changelist", "move_change" -> AllIcons.Vcs.CommitNode
                "configurations", "run" -> ee.carlrobert.codegpt.ui.PilotIcon.RUN
                "open" -> AllIcons.Actions.Search
                else -> AllIcons.Actions.StartDebugger
            }
            val action = input?.action.orEmpty().replace('_', ' ').replaceFirstChar { it.uppercase() }
            val label = if (input?.action in listOf("open", "add_breakpoint", "remove_breakpoint") && input != null)
                action + " / " + input.file.substringAfterLast('/').substringAfterLast('\\').takeLast(56) + ":" + input.line
            else if (input != null && input.file.isNotBlank()) action + " / " + input.file.takeLast(64)
            else action.ifBlank { "IDE action" }
            return ToolCallDescriptor(ToolKind.OTHER, icon, "IntelliJ", label, null,
                args = label, result = null, projectId = project.locationHash)
        }
        if (toolName == "Workflow") {
            val input = args as? ee.carlrobert.codegpt.integrations.WorkflowTool.Args
            val action = input?.action.orEmpty()
            val icon = when (action) {
                "schedule" -> ee.carlrobert.codegpt.ui.PilotIcon.HISTORY
                "terminal", "background", "output", "jobs" -> ee.carlrobert.codegpt.ui.PilotIcon.RUN
                "stop" -> ee.carlrobert.codegpt.ui.PilotIcon.STOP
                "worktrees", "worktree_create", "worktree_remove" -> AllIcons.Vcs.Branch
                else -> AllIcons.General.Web
            }
            return ToolCallDescriptor(ToolKind.OTHER, icon, "Workflow",
                when (action) {
                    "terminal" -> "Terminal"
                    "background" -> "Start background command"
                    "output" -> "Read job output"
                    "jobs" -> "Background commands"
                    "stop" -> "Stop background command"
                    "worktrees" -> "Git worktrees"
                    "worktree_create" -> "Create Git worktree"
                    "worktree_remove" -> "Remove Git worktree"
                    "get", "post", "put", "patch" -> action.uppercase() + " " + input?.app.orEmpty().take(40)
                    "schedule" -> "Schedule"
                    else -> "Request"
                }, null, args = args, result = result, projectId = project.locationHash)
        }
        val name = ToolName.entries.find { it.id == toolName || it.aliases.contains(toolName) }
        val kind = overrideKind ?: detectToolKind(name, args, result)
        if (kind == ToolKind.OTHER) {
            logger.warn("Unrecognized tool descriptor toolName=$toolName}")
        }

        val projectId = project.locationHash
        return when (kind) {
            ToolKind.SEARCH -> createSearchDescriptor(args, result, projectId)
            ToolKind.READ -> createReadDescriptor(project, args, result, projectId)
            ToolKind.WRITE -> createWriteDescriptor(project, args, result, projectId)
            ToolKind.EDIT -> createEditDescriptor(project, args, result, projectId)

            ToolKind.BASH,
            ToolKind.BASH_OUTPUT,
            ToolKind.KILL_SHELL -> createBashDescriptor(args, result, projectId)

            ToolKind.TASK -> createTaskDescriptor(args, result, projectId, summary)
            ToolKind.TODO_WRITE -> createTodoWriteDescriptor(args, result, projectId)

            ToolKind.SKILL -> createSkillDescriptor(args, result, projectId)
            ToolKind.ASK_QUESTION -> createAskDescriptor(args, result, projectId)
            ToolKind.EXIT -> createExitDescriptor(args, result, projectId)
            ToolKind.DIAGNOSTICS -> createDiagnosticsDescriptor(project, args, result, projectId)
            ToolKind.OTHER -> createOtherDescriptor(toolName, args, result, projectId)
        }
    }

    private fun detectToolKind(toolName: ToolName?, args: Any, result: Any?): ToolKind {
        return when {
            toolName == ToolName.INTELLIJ_SEARCH || args is IntelliJSearchTool.Args -> ToolKind.SEARCH
            toolName == ToolName.READ || args is ReadTool.Args -> ToolKind.READ
            toolName == ToolName.WRITE || args is WriteTool.Args -> ToolKind.WRITE
            toolName == ToolName.EDIT || args is EditTool.Args || args is MultiEditTool.Args ||
                    args is EditSymbolTool.Args -> ToolKind.EDIT
            toolName == ToolName.BASH || args is BashTool.Args -> ToolKind.BASH
            toolName == ToolName.BASH_OUTPUT || args is BashOutputTool.Args -> ToolKind.BASH_OUTPUT
            toolName == ToolName.KILL_SHELL || args is KillShellTool.Args -> ToolKind.KILL_SHELL
            toolName == ToolName.TASK || args is TaskTool.Args -> ToolKind.TASK
            toolName == ToolName.TODO_WRITE || args is TodoWriteTool.Args -> ToolKind.TODO_WRITE
            toolName == ToolName.LOAD_SKILL || args is LoadSkillTool.Args -> ToolKind.SKILL
            toolName == ToolName.ASK_USER_QUESTION || args is AskUserQuestionTool.Args -> ToolKind.ASK_QUESTION
            toolName == ToolName.EXIT -> ToolKind.EXIT
            toolName == ToolName.DIAGNOSTICS || args is DiagnosticsTool.Args -> ToolKind.DIAGNOSTICS
            else -> ToolKind.OTHER
        }
    }


    private fun createSkillDescriptor(
        args: Any,
        result: Any?,
        projectId: String?
    ): ToolCallDescriptor {
        val skillName = (args as? LoadSkillTool.Args)?.skillName.orEmpty()
        val actions = when (result) {
            is LoadSkillTool.Result.Success -> listOf(
                ToolAction("View Content", AllIcons.Actions.Show) {
                    showTextDialog(result.loadedContent, "Skill Content: ${result.name}")
                }
            )

            else -> emptyList()
        }
        return ToolCallDescriptor(
            kind = ToolKind.SKILL,
            icon = AllIcons.Nodes.Template,
            titlePrefix = "Skill:",
            titleMain = skillName,
            tooltip = "Load reusable project skill",
            args = args,
            result = result,
            projectId = projectId,
            actions = actions
        )
    }

    private fun createAskDescriptor(
        args: Any,
        result: Any?,
        projectId: String?
    ): ToolCallDescriptor {
        return ToolCallDescriptor(
            kind = ToolKind.ASK_QUESTION,
            icon = AllIcons.General.ContextHelp,
            titlePrefix = "Clarify Requirements",
            titleMain = "",
            tooltip = "Ask the user clarifying questions",
            args = args,
            result = result,
            projectId = projectId
        )
    }

    private fun createExitDescriptor(
        args: Any,
        result: Any?,
        projectId: String?
    ): ToolCallDescriptor {
        return ToolCallDescriptor(
            kind = ToolKind.EXIT,
            icon = AllIcons.Actions.Exit,
            titlePrefix = "Exit",
            titleMain = "",
            tooltip = "Agent task completed",
            args = args,
            result = result,
            projectId = projectId
        )
    }

    private fun createScrollPaneWithBorder(textArea: JTextArea): JScrollPane {
        return JScrollPane(textArea).apply {
            preferredSize = JBUI.size(700, 400)
            border = JBUI.Borders.customLine(
                JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground()
            )
        }
    }

    private fun createFooterButtonPanel(vararg buttons: JButton): JPanel {
        return JPanel(FlowLayout(FlowLayout.RIGHT)).apply {
            isOpaque = false
            for (button in buttons) {
                add(button)
            }
        }
    }

    private fun createDialogFooterPanel(dialog: JDialog): JPanel {
        return createFooterButtonPanel(
            JButton(CodeGPTBundle.get("tagPopupMenuItem.close")).apply { addActionListener { dialog.dispose() } }
        )
    }

    private fun createDialogFooterPanelWithCopy(dialog: JDialog, content: String): JPanel {
        return createFooterButtonPanel(
            JButton(CodeGPTBundle.get("shared.copy")).apply {
                addActionListener {
                    val selection = StringSelection(content)
                    Toolkit.getDefaultToolkit().systemClipboard.setContents(
                        selection,
                        null
                    )
                }
            },
            JButton(CodeGPTBundle.get("tagPopupMenuItem.close")).apply { addActionListener { dialog.dispose() } }
        )
    }

    private fun showDialog(dialog: JDialog, scrollPane: JScrollPane, footerPanel: JPanel) {
        dialog.contentPane = BorderLayoutPanel().apply {
            add(scrollPane, BorderLayout.CENTER)
            add(footerPanel, BorderLayout.SOUTH)
        }
        dialog.pack()
        dialog.setLocationRelativeTo(null)
        dialog.isVisible = true
    }

    private fun showTextDialog(content: String, title: String) {
        val dialog = JDialog().apply {
            this.title = title
            isModal = true
        }
        val textArea = UIUtil.createReadOnlyTextArea(content)
        val scrollPane = createScrollPaneWithBorder(textArea)
        val footer = createDialogFooterPanelWithCopy(dialog, content)
        showDialog(dialog, scrollPane, footer)
    }

    private fun readFailure(error: String): String = when {
        error.startsWith("File not found") -> "File not found"
        error.startsWith("Path is a directory") -> "Directory, use list"
        error.startsWith("Protected metadata") || error.startsWith("IDE configuration") -> "Protected path"
        error.startsWith("Outside the project") -> "Outside project"
        error.startsWith("The project ignore") -> "Ignored path"
        error.startsWith("Linked paths") -> "Linked path"
        error.startsWith("Too little context") -> "Context full"
        error.startsWith("Read supports text files") -> "File too large"
        error.startsWith("Cannot decode") -> "Encoding error"
        error.startsWith("This file is not supported") -> "Unsupported file"
        error.startsWith("File changed") -> "File changed"
        error.startsWith("Use column") -> "Invalid range"
        error.startsWith("Access denied") || error.startsWith("Read permission") ||
            error.startsWith("File access denied") -> "Access denied"
        else -> "Read failed"
    }

    private fun createReadDescriptor(
        project: Project,
        args: Any,
        result: Any?,
        projectId: String?
    ): ToolCallDescriptor {
        val filePath = (args as? ReadTool.Args)?.filePath.orEmpty()
        val fileName = extractBaseName(filePath)
        val linkPath = projectLink(project, (result as? ReadTool.Result.Success)?.filePath ?: filePath)

        val lineBadge = when (result) {
            is ReadTool.Result.Success -> {
                val first = result.startLine ?: 1
                val label = when (result.lineCount) {
                    0 -> "[0 lines]"
                    1 -> "[L$first]"
                    else -> "[L$first-L${first + result.lineCount - 1}]"
                }
                Badge(label, action = { showTextDialog(result.content, "File Content: $fileName") })
            }

            is ReadTool.Result.Error -> Badge(readFailure(result.error), JBColor.RED, result.error,
                action = { showTextDialog(result.error, "Read: $fileName") })
            else -> null
        }

        return ToolCallDescriptor(
            kind = ToolKind.READ,
            icon = AllIcons.FileTypes.Text,
            titlePrefix = "Read:",
            titleMain = fileName,
            tooltip = when (result) {
                is ReadTool.Result.Error -> result.error
                is ReadTool.Result.Success -> listOfNotNull("Read file: $filePath", result.encoding,
                    "Unsaved editor text".takeIf { result.unsaved }, "Long line clipped".takeIf { result.clipped })
                    .joinToString(" | ")
                else -> "Read file: $filePath"
            },
            fileLink = FileLink(
                path = linkPath,
                displayName = fileName,
                enabled = true,
                line = (result as? ReadTool.Result.Success)?.takeIf { it.lineCount > 0 }?.let { it.startLine ?: 1 }
            ),
            secondaryBadges = listOfNotNull(lineBadge),
            args = args,
            result = result,
            projectId = projectId
        )
    }

    private fun createWriteDescriptor(
        project: Project,
        args: Any,
        result: Any?,
        projectId: String?
    ): ToolCallDescriptor {
        val writeArgs = args as? WriteTool.Args
        val success = result as? WriteTool.Result.Success
        val target = success?.filePath ?: (result as? WriteTool.Result.Error)?.filePath ?: writeArgs?.filePath.orEmpty()
        val fileName = extractBaseName(target)

        val badges = mutableListOf<Badge>()
        val actions = mutableListOf<ToolAction>()

        if (result is WriteTool.Result && writeArgs != null) {
            when (result) {
                is WriteTool.Result.Success -> {
                    if (result.appliedIndices.isNotEmpty()) {
                        val count = result.appliedIndices.size
                        val total = writeArgs.additionalFiles.size + 1
                        badges.add(Badge("[$count of $total files]", JBColor.GREEN, result.message))
                    } else badges.add(Badge("[${writeArgs.content.lines().size} lines]", JBColor.GREEN))
                    if (result.isNewFile) {
                        actions.add(ToolAction("View Written Text", AllIcons.Actions.Diff) {
                            DiffViewAction.showDiff(writeArgs.filePath, "", writeArgs.content, "New file: $fileName", project)
                        })
                    }
                }


                is WriteTool.Result.Error -> {
                    badges.add(Badge("Error: " + result.error.substringBefore(". "), JBColor.RED, result.error))
                }
            }
        }

        return ToolCallDescriptor(
            kind = ToolKind.WRITE,
            icon = AllIcons.FileTypes.Text,
            titlePrefix = "Write:",
            titleMain = fileName,
            tooltip = (result as? WriteTool.Result.Error)?.error ?: success?.message ?: "Write file: ${writeArgs?.filePath ?: ""}",
            secondaryBadges = badges,
            fileLink = FileLink(
                path = projectLink(project, target),
                displayName = fileName,
                enabled = result != null
            ),
            actions = actions,
            args = args,
            result = result,
            projectId = projectId
        )
    }

    private fun createEditDescriptor(
        project: Project,
        args: Any,
        result: Any?,
        projectId: String?
    ): ToolCallDescriptor {
        val structured = when (args) {
            is MultiEditTool.Args -> MultiEditTool.NAME to args.filePath
            is EditSymbolTool.Args -> EditSymbolTool.NAME to args.filePath
            else -> null
        }
        if (structured != null) {
            val success = result as? EditTool.Result.Success
            val path = success?.filePath ?: (result as? EditTool.Result.Error)?.filePath ?: structured.second
            val badges = if (result is EditTool.Result.Error) {
                listOf(Badge(EditTool.issue(result.error).badge, JBColor.RED, result.error))
            } else if (args is MultiEditTool.Args && success != null && success.appliedIndices.isNotEmpty()) {
                val total = args.edits.map { it.filePath ?: args.filePath }.distinct().size
                listOf(Badge("[${success.appliedIndices.size} of $total files]", JBColor.GREEN, success.message))
            } else emptyList()
            val file = extractBaseName(path)
            val error = (result as? EditTool.Result.Error)?.error
            return ToolCallDescriptor(
                kind = ToolKind.EDIT,
                icon = if (error == null) AllIcons.Actions.Edit else AllIcons.General.Warning,
                titlePrefix = structured.first + ":",
                titleMain = file,
                tooltip = error ?: success?.message ?: structured.first,
                secondaryBadges = badges,
                fileLink = FileLink(path = projectLink(project, path), displayName = file,
                    enabled = result is EditTool.Result.Success),
                args = args, result = result, projectId = projectId
            )
        }
        val editArgs = args as? EditTool.Args ?: return ToolCallDescriptor(
            kind = ToolKind.EDIT,
            icon = AllIcons.General.Warning,
            titlePrefix = "Edit:",
            titleMain = "Invalid arguments. No file changed.",
            tooltip = ee.carlrobert.codegpt.agent.INVALID_EDIT_HINT,
            args = Unit,
            projectId = projectId
        )
        val displayName = extractBaseName(editArgs.filePath)
        val badges = mutableListOf<Badge>()
        val actions = mutableListOf<ToolAction>()
        when (result) {
            is EditTool.Result.Success -> {
                val oldLines = editArgs.oldString.split('\n').size
                val newLines = editArgs.newString.split('\n').size
                val changedPer = minOf(oldLines, newLines)
                val addedPer = (newLines - oldLines).coerceAtLeast(0)
                val deletedPer = (oldLines - newLines).coerceAtLeast(0)
                val changed = changedPer * result.replacementsMade
                val inserted = addedPer * result.replacementsMade
                val deleted = deletedPer * result.replacementsMade

                val texts = diffBadgeText(inserted, deleted, changed)
                badges.addAll(getDiffBadges(texts))
                actions.add(
                    ToolAction("View Replacement", AllIcons.Actions.Diff) {
                        DiffViewAction.showDiff(
                            editArgs.filePath,
                            result.adjustedOld ?: editArgs.oldString,
                            result.adjustedNew ?: editArgs.newString,
                            "Replacement in $displayName",
                            project
                        )
                    }
                )
            }

            is EditTool.Result.Error -> {
                val issue = EditTool.issue(result.error)
                badges.add(Badge(issue.badge, JBColor.RED, result.error))
            }
        }

        val editLocations = when (result) {
            is EditTool.Result.Success -> result.editLocations
            else -> emptyList()
        }

        val firstLocation = editLocations.firstOrNull()
        return ToolCallDescriptor(
            kind = ToolKind.EDIT,
            icon = AllIcons.Actions.Edit,
            titlePrefix = "Edit:",
            titleMain = displayName,
            tooltip = if (result is EditTool.Result.Error) result.error else "Edit file: ${editArgs.filePath}",
            secondaryBadges = badges,
            fileLink = FileLink(
                path = projectLink(project, (result as? EditTool.Result.Success)?.filePath ?: editArgs.filePath),
                displayName = displayName,
                enabled = editArgs.filePath.isNotBlank(),
                line = firstLocation?.line,
                column = firstLocation?.column
            ),
            actions = actions,
            args = args,
            result = result,
            projectId = projectId,
        )
    }

    private fun getDiffBadges(texts: DiffBadgeText): List<Badge> {
        return listOf(
            Badge(texts.inserted, ChangeColors.inserted),
            Badge(texts.deleted, ChangeColors.deleted),
            Badge(texts.changed, ChangeColors.modified)
        )
    }

    private fun createBashDescriptor(
        args: Any,
        result: Any?,
        projectId: String?
    ): ToolCallDescriptor {
        val command = when (args) {
            is BashTool.Args -> args.command

            is BashOutputTool.Args -> args.bashId
            is KillShellTool.Args -> "kill_shell"
            else -> null
        }
        val isGenericBashPreview = false
        val titleMain = if (command == null || isGenericBashPreview)
            "Pending command" else truncateCommand(command)
        val tooltip = if (isGenericBashPreview) "Command pending approval" else "Command: $command"

        return ToolCallDescriptor(
            kind = ToolKind.BASH,
            icon = AllIcons.Nodes.Console,
            titlePrefix = "Bash:",
            titleMain = titleMain,
            tooltip = tooltip,
            supportsStreaming = true,
            args = args,
            result = result,
            projectId = projectId
        )
    }

    private fun buildSearchBadges(result: Any?): List<Badge> {
        return if (result is IntelliJSearchTool.Result) {
            val label = when (result.status) {
                IntelliJSearchTool.Status.TIMED_OUT -> if (IntelliJSearchTool.Limit.INDEXING in result.limits) "Index not ready"
                    else if (result.matches.isEmpty()) "Timed out"
                    else if (result.matches.size == 1) "1 lead, partial scan"
                    else result.matches.size.toString() + " leads, partial scan"
                IntelliJSearchTool.Status.FAILED -> "Search failed"
                IntelliJSearchTool.Status.DENIED ->
                    if (result.output == IntelliJSearchTool.PROTECTED_SCOPE) "Protected path" else "Denied"
                IntelliJSearchTool.Status.COMPLETE -> when {
                    IntelliJSearchTool.Limit.DECODING in result.limits -> result.matches.size.toString() + " returned, encoding error"
                    IntelliJSearchTool.Limit.SIZE in result.limits -> result.matches.size.toString() + " returned, size limit"
                    IntelliJSearchTool.Limit.INDEXING in result.limits -> result.matches.size.toString() + " candidates, indexing"
                    IntelliJSearchTool.Limit.TEXT_CANDIDATE in result.limits -> result.matches.size.toString() + " text candidates"
                    result.displayClipped -> "${result.matches.size} returned, clipped"
                    result.coverage != IntelliJSearchTool.Coverage.COMPLETE -> "${result.matches.size} returned, ${result.coverage.name.lowercase()} coverage"
                    else -> "${result.totalMatches} matches"
                }
            }
            listOf(Badge(
                "[$label]",
                if (result.status == IntelliJSearchTool.Status.COMPLETE) JBColor.BLUE else JBColor.ORANGE,
                action = { showTextDialog(result.output, "Search Results") }
            ))
        } else {
            emptyList()
        }
    }

    private fun createSearchDescriptor(
        args: Any,
        result: Any?,
        projectId: String?
    ): ToolCallDescriptor {
        val searchArgs = args as? IntelliJSearchTool.Args

        val pattern=searchArgs?.pattern.orEmpty()
        val scopeOrPath=searchArgs?.path?.let(::extractBaseName) ?: searchArgs?.scope.orEmpty()
        val titleMain=if(pattern.isBlank())scopeOrPath.ifBlank {"Pending query"} else buildSearchDisplay(truncatePattern(pattern),scopeOrPath)

        return ToolCallDescriptor(
            kind = ToolKind.SEARCH,
            icon = AllIcons.Actions.Search,
            titlePrefix = "Search:",
            titleMain = titleMain,
            tooltip = if (pattern.isBlank()) {
                searchArgs?.path?.let { "Search in $it" }
                    ?: "Search query pending"
            } else if (scopeOrPath.isBlank()) {
                "Search: \"$pattern\""
            } else {
                "Search: \"$pattern\" in $scopeOrPath"
            },
            secondaryBadges = buildSearchBadges(result),
            actions = emptyList(),
            args = args,
            result = result,
            projectId = projectId
        )
    }


    private fun jsonObjectString(obj: JsonObject, vararg keys: String): String? {
        return keys.firstNotNullOfOrNull { key ->
            (obj[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        } ?: (obj["action"] as? JsonObject)?.let { action ->
            keys.firstNotNullOfOrNull { key ->
                (action[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            }
        }
    }

    private fun mapString(map: Map<*, *>, vararg keys: String): String? {
        return keys.firstNotNullOfOrNull { key ->
            (map[key] as? String)?.takeIf { it.isNotBlank() }
        } ?: (map["action"] as? Map<*, *>)?.let { action ->
            keys.firstNotNullOfOrNull { key ->
                (action[key] as? String)?.takeIf { it.isNotBlank() }
            }
        }
    }

    private fun createTaskDescriptor(
        args: Any,
        result: Any?,
        projectId: String?,
        summary: String? = null
    ): ToolCallDescriptor {
        val description = when (args) {
            is TaskTool.Args -> args.description
            else -> "Unknown"
        }

        val titlePrefix: String
        val prefixColor: JBColor?

        if (args is TaskTool.Args) {
            val subagentType = args.subagentType
            titlePrefix = "[$subagentType]"
            prefixColor = getSubagentColor(subagentType)
        } else {
            titlePrefix = "Task:"
            prefixColor = null
        }

        val taskSummary = when {
            summary != null -> summary
            result is TaskTool.Result -> formatTaskSummary(result)
            else -> null
        }

        val actions = when (result) {
            is TaskTool.Result -> listOf(
                ToolAction("View Content", AllIcons.Actions.Show) {
                    showTextDialog(result.output, "Subagent Output: ${result.description}")
                }
            )

            else -> emptyList()
        }

        return ToolCallDescriptor(
            kind = ToolKind.TASK,
            icon = AllIcons.Actions.Execute,
            titlePrefix = titlePrefix,
            titleMain = description,
            tooltip = "Task: $description",
            args = args,
            result = result,
            projectId = projectId,
            prefixColor = prefixColor,
            summary = taskSummary,
            actions = actions
        )
    }

    private fun createTodoWriteDescriptor(
        args: Any,
        result: Any?,
        projectId: String?
    ): ToolCallDescriptor {
        val description = when (args) {
            is TodoWriteTool.Args -> todoWriteLabel(args)
            is JsonObject -> extractTodoWriteLabel(args) ?: "Updated task list"
            else -> "Updated task list"
        }
        val summary = when (args) {
            is TodoWriteTool.Args -> todoWriteSummary(args)
            is JsonObject -> extractTodoWriteSummary(args)
            else -> null
        }

        return ToolCallDescriptor(
            kind = ToolKind.TODO_WRITE,
            icon = AllIcons.Actions.Checked,
            titlePrefix = "Tasks:",
            titleMain = description,
            tooltip = "Update the session task list",
            args = args,
            result = result,
            projectId = projectId,
            summary = summary
        )
    }

    private fun formatTaskSummary(result: TaskTool.Result): String? {
        val parts = mutableListOf<String>()
        if (result.totalTokens > 0) {
            parts.add("~${formatTokens(result.totalTokens)} tokens cumulative")
        }
        return if (parts.isNotEmpty()) parts.joinToString(" · ") else null
    }

    private fun formatTokens(tokens: Long): String {
        return if (tokens >= 1000) {
            "${tokens / 1000}K"
        } else {
            tokens.toString()
        }
    }

    private fun getSubagentColor(subagentType: String): JBColor {
        val hue = subagentType.hashCode().absoluteValue % 360
        val hueNormalized = hue.toFloat() / 360f

        val lightRgb = hslToRgb(hueNormalized, 0.75f, 0.45f)
        val lightColor = Color(lightRgb[0], lightRgb[1], lightRgb[2])

        val darkRgb = hslToRgb(hueNormalized, 0.70f, 0.70f)
        val darkColor = Color(darkRgb[0], darkRgb[1], darkRgb[2])

        return JBColor(lightColor, darkColor)
    }

    private fun hslToRgb(h: Float, s: Float, l: Float): IntArray {
        val r: Float
        val g: Float
        val b: Float

        if (s == 0f) {
            r = l
            g = l
            b = l
        } else {
            val q = if (l < 0.5f) l * (1 + s) else l + s - l * s
            val p = 2 * l - q
            r = hueToRgb(p, q, h + 1f / 3f)
            g = hueToRgb(p, q, h)
            b = hueToRgb(p, q, h - 1f / 3f)
        }

        return intArrayOf((r * 255).toInt(), (g * 255).toInt(), (b * 255).toInt())
    }

    private fun hueToRgb(p: Float, q: Float, t: Float): Float {
        var t = t
        if (t < 0f) t += 1f
        if (t > 1f) t -= 1f
        if (t < 1f / 6f) return p + (q - p) * 6 * t
        if (t < 1f / 2f) return q
        if (t < 2f / 3f) return p + (q - p) * (2f / 3f - t) * 6f
        return p
    }

    private fun todoWriteLabel(args: TodoWriteTool.Args): String {
        val inProgress =
            args.todos.firstOrNull { it.status == TodoWriteTool.TodoStatus.IN_PROGRESS }
        if (inProgress != null && inProgress.activeForm.isNotBlank()) {
            return inProgress.activeForm
        }
        val completed = args.todos.firstOrNull { it.status == TodoWriteTool.TodoStatus.COMPLETED }
        if (completed != null && completed.content.isNotBlank()) {
            return "Marked task done: ${completed.content}"
        }
        if (args.title.isNotBlank()) return "Updated task list: ${args.title}"
        return "Updated task list"
    }

    private fun extractTodoWriteLabel(args: JsonObject): String? {
        val todos = args["todos"] as? JsonArray ?: return null
        val inProgress =
            todos.firstOrNull { it.stringValue("status")?.equals("in_progress", true) == true }
        val inProgressLabel = inProgress?.stringValue("activeForm")?.trim().orEmpty()
        if (inProgressLabel.isNotBlank()) return inProgressLabel
        val title = args.stringValue("title")?.trim().orEmpty()
        if (title.isNotBlank()) return "Updated task list: $title"
        return "Updated task list"
    }

    private fun todoWriteSummary(args: TodoWriteTool.Args): String {
        val pending = args.todos.count { it.status == TodoWriteTool.TodoStatus.PENDING }
        val inProgress = args.todos.count { it.status == TodoWriteTool.TodoStatus.IN_PROGRESS }
        val completed = args.todos.count { it.status == TodoWriteTool.TodoStatus.COMPLETED }
        return buildTodoWriteSummary(pending, inProgress, completed)
    }

    private fun extractTodoWriteSummary(args: JsonObject): String? {
        val todos = args["todos"] as? JsonArray ?: return null
        val pending = todos.count {
            (it as? JsonObject)?.stringValue("status")?.equals("pending", true) == true
        }
        val inProgress = todos.count {
            (it as? JsonObject)?.stringValue("status")?.equals("in_progress", true) == true
        }
        val completed = todos.count {
            (it as? JsonObject)?.stringValue("status")?.equals("completed", true) == true
        }
        return buildTodoWriteSummary(pending, inProgress, completed)
    }

    private fun buildTodoWriteSummary(pending: Int, inProgress: Int, completed: Int): String {
        return listOf(
            "$pending pending",
            "$inProgress active",
            "$completed done"
        ).joinToString(" · ")
    }

    private fun JsonObject.stringValue(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonArray.firstOrNull(predicate: (JsonObject) -> Boolean): JsonObject? {
        for (element in this) {
            val obj = element as? JsonObject ?: continue
            if (predicate(obj)) return obj
        }
        return null
    }


    private fun createDiagnosticsDescriptor(
        project: Project,
        args: Any,
        result: Any?,
        projectId: String?
    ): ToolCallDescriptor {
        val diagnosticsArgs = args as? DiagnosticsTool.Args
        val filePath = diagnosticsArgs?.filePath ?: ""
        val fileName = extractBaseName(filePath)
        val filterLabel = when (diagnosticsArgs?.filter) {
            DiagnosticsFilter.ALL -> "all"
            else -> "errors"
        }

        val badges = mutableListOf<Badge>()
        val actions = mutableListOf<ToolAction>()

        if (result is DiagnosticsTool.Result) {
            when {
                result.error != null -> badges.add(Badge("Error", JBColor.RED))
                else -> {
                    badges.add(Badge("[${result.diagnosticCount} $filterLabel]", JBColor.BLUE))
                    if (result.output.isNotBlank()) {
                        actions.add(
                            ToolAction("View Diagnostics", AllIcons.Actions.Show) {
                                showTextDialog(result.output, "Diagnostics: $fileName")
                            }
                        )
                    }
                }
            }
        }

        return ToolCallDescriptor(
            kind = ToolKind.DIAGNOSTICS,
            icon = AllIcons.General.InspectionsOK,
            titlePrefix = "Diagnostics:",
            titleMain = fileName,
            tooltip = "Diagnostics: $filePath ($filterLabel)",
            fileLink = FileLink(
                path = projectLink(project, filePath),
                displayName = fileName,
                enabled = filePath.isNotBlank()
            ),
            secondaryBadges = badges,
            actions = actions,
            args = args,
            result = result,
            projectId = projectId
        )
    }

    private fun createOtherDescriptor(
        toolName: String,
        args: Any,
        result: Any?,
        projectId: String?
    ): ToolCallDescriptor {
        return ToolCallDescriptor(
            kind = ToolKind.OTHER,
            icon = AllIcons.Actions.Execute,
            titlePrefix = "",
            titleMain = toolName,
            tooltip = toolName,
            args = args,
            result = result,
            projectId = projectId
        )
    }

    private fun extractBaseName(filePath: String): String =
        filePath.substringAfterLast('/').substringAfterLast('\\')

    private fun projectLink(project: Project, filePath: String): String {
        if (filePath.isBlank()) return ""
        val root = project.basePath?.let { Path.of(it) } ?: return ""
        val target = try {
            root.resolve(filePath).normalize()
        } catch (_: java.nio.file.InvalidPathException) {
            return ""
        }
        return if (target != root && target.startsWith(root)) target.toString().replace('\\', '/') else ""
    }

    private fun truncatePattern(pattern: String): String {
        return if (pattern.length > AgentUiConfig.GREP_PATTERN_MAX) {
            pattern.take(AgentUiConfig.GREP_PATTERN_MAX) + "..."
        } else {
            pattern
        }
    }

    private fun truncateQuery(query: String): String {
        return if (query.length > AgentUiConfig.WEB_QUERY_MAX) {
            query.take(AgentUiConfig.WEB_QUERY_MAX) + "..."
        } else {
            query
        }
    }

    private fun truncateCommand(command: String): String {
        return if (command.length > AgentUiConfig.BASH_CMD_MAX) {
            command.take(AgentUiConfig.BASH_CMD_MAX) + "..."
        } else {
            command
        }
    }

    private fun buildSearchDisplay(pattern: String, scope: String?): String {
        return if (scope.isNullOrBlank()) {
            "\"$pattern\""
        } else {
            "\"$pattern\" in $scope"
        }
    }


    private fun extractFirstUrl(text: String): String? {
        return URL_REGEX.find(text)?.value
    }

    private val URL_REGEX = Regex("""https?://[^\s"'<>]+""")
}
