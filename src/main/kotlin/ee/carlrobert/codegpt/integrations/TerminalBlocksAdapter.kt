package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.project.Project
import com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager
import com.intellij.terminal.frontend.view.TerminalTextSelection
import ee.carlrobert.codegpt.agent.context.contextDigest
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import org.jetbrains.plugins.terminal.view.shellIntegration.TerminalCommandBlock
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class TerminalBlocksAdapter(private val project: Project) : NativeTerminal {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override suspend fun inspect(action: String, id: String): NativePreview? {
        val tab = TerminalToolWindowTabsManager.getInstance(project).tabs.singleOrNull {
            it.content.manager?.isSelected(it.content) == true
        } ?: return null
        val view = tab.view
        val ready = view.shellIntegrationDeferred
        if (!ready.isCompleted || ready.isCancelled) return null
        val integration = ready.getCompleted()
        val model = view.outputModels.regular
        if (model !== view.outputModels.active.value) return null
        val directories = integration.blocksModel.blocks.asReversed().take(40)
            .filterIsInstance<TerminalCommandBlock>().mapNotNull { it.workingDirectory }.toSet()
        val visible = withContext(Dispatchers.IO) {
            val base = Path.of(requireNotNull(project.basePath))
            val access = ProjectFileAccess(project.basePath)
            val settings = project.getService(ProxyAISettingsService::class.java)
            directories.filterTo(hashSetOf()) { path ->
                runCatching {
                    val local = Path.of(path)
                    if (!local.isAbsolute || !local.startsWith(base) || local.normalize() != local) return@runCatching false
                    val dir = if (local == base) base else access.resolve(path)
                    settings.isPathVisible(dir.toString()) && !settings.isWritePathIgnored(dir, base)
                }.getOrDefault(false)
            }
        }
        if (project.isDisposed || tab.content.manager?.isSelected(tab.content) != true ||
            view !== tab.view || model !== view.outputModels.active.value) return null
        val blocks = integration.blocksModel.blocks.asReversed().asSequence().take(40)
            .filterIsInstance<TerminalCommandBlock>().filter { block ->
                val path = block.workingDirectory ?: return@filter false
                block.exitCode != null && block.outputStartOffset != null &&
                    block.startOffset >= model.startOffset && block.endOffset <= model.endOffset &&
                    path in visible
            }.take(10).toList()
        if (blocks.isEmpty()) return null
        fun key(block: TerminalCommandBlock) = contextDigest(
            System.identityHashCode(view).toString() + ":" + block.startOffset.toAbsolute() + ":" + block.id.hashCode()).take(16)
        fun label(block: TerminalCommandBlock) = key(block) + " exit=" + block.exitCode
        if (action == "terminal_blocks") return NativePreview(blocks.joinToString("\n", transform = ::label), view to blocks.map { it.id })
        val block = blocks.singleOrNull { key(it) == id } ?: return null
        val end = block.endOffset
        val output = block.outputStartOffset ?: return null
        val command = block.commandStartOffset
        // Shell integration can attach the next prompt offset to a completed block.
        val start = if (output == end && command != null && command > end && end - block.startOffset in 1L..65536L) {
            val rendered = model.getText(block.startOffset, end).toString()
            end - NativeWorkspace.recoveredOutputLength(block.executedCommand, rendered)
        } else output
        if (start < model.startOffset || start > end) return null
        val identity = Triple(view, block.id, start.toAbsolute() to end.toAbsolute())
        if (action == "terminal_select") return NativePreview(label(block), identity) {
            view.textSelectionModel.updateSelection(TerminalTextSelection.of(start, end))
            com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Terminal")?.activate(null)
        }
        val clipped = end - start > 4096
        if (end - start > 65536) return null
        val raw = model.getText(start, end).toString()
        return NativePreview(label(block) + (if (clipped) " (tail)" else "") + "\n" + NativeWorkspace.cleanOutput(raw), identity)
    }
}
