package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.context.contextDigest
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class TerminalBlocksAdapter(private val project: Project) : NativeTerminal {
    private val api = TerminalBlockApi.resolve(javaClass.classLoader)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override suspend fun inspect(action: String, id: String): NativePreview? {
        val bridge = api ?: return null
        val tab = bridge.selected(project) ?: return null
        val view = bridge.view(tab)
        val ready = bridge.integration(view)
        if (!ready.isCompleted || ready.isCancelled) return null
        val integration = ready.getCompleted() ?: return null
        val model = bridge.regular(view)
        if (model !== bridge.active(view)) return null
        val directories = bridge.recent(integration).mapNotNull(bridge::directory).toSet()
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
        if (project.isDisposed || !bridge.selectedTab(tab) ||
            view !== bridge.view(tab) || model !== bridge.active(view)) return null
        val blocks = bridge.recent(integration).filter { block ->
            val path = bridge.directory(block) ?: return@filter false
            bridge.exit(block) != null && bridge.output(block) != null &&
                bridge.position(bridge.start(block)) >= bridge.first(model) &&
                bridge.position(bridge.end(block)) <= bridge.last(model) && path in visible
        }.take(10)
        if (blocks.isEmpty()) return null
        fun key(block: Any) = contextDigest(
            System.identityHashCode(view).toString() + ":" + bridge.position(bridge.start(block)) + ":" + bridge.id(block).hashCode()).take(16)
        fun label(block: Any) = key(block) + " exit=" + bridge.exit(block)
        if (action == "terminal_blocks") return NativePreview(blocks.joinToString("\n", transform = ::label), view to blocks.map(bridge::id))
        val block = blocks.singleOrNull { key(it) == id } ?: return null
        val end = bridge.end(block)
        val endAt = bridge.position(end)
        val output = bridge.output(block) ?: return null
        val command = bridge.prompt(block)
        val beginning = bridge.start(block)
        // Shell integration can attach the next prompt offset to a completed block.
        val start = if (bridge.position(output) == endAt && command != null &&
            bridge.position(command) > endAt && endAt - bridge.position(beginning) in 1L..65536L) {
            val rendered = bridge.text(model, beginning, end)
            bridge.before(end, NativeWorkspace.recoveredOutputLength(bridge.executed(block), rendered))
        } else output
        val startAt = bridge.position(start)
        if (startAt < bridge.first(model) || startAt > endAt) return null
        val identity = Triple(view, bridge.id(block), startAt to endAt)
        if (action == "terminal_select") return NativePreview(label(block), identity) {
            bridge.select(view, start, end)
            com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("Terminal")?.activate(null)
        }
        if (endAt - startAt > 65536) return null
        val raw = bridge.text(model, start, end)
        return NativePreview(label(block) + (if (endAt - startAt > 4096) " (tail)" else "") + "\n" + NativeWorkspace.cleanOutput(raw), identity)
    }
}
