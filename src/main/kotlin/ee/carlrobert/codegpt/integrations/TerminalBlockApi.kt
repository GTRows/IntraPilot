package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.project.Project
import com.intellij.ui.content.Content
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.StateFlow
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

// The 252 terminal plugin has no public block API. Resolve the complete contract
// before reading a tab, including the methods needed for an approved selection.
internal class TerminalBlockApi private constructor(private val loader: ClassLoader) {
    private fun type(name: String) = Class.forName(name, false, loader)
    private val frontend = "com.intellij.terminal.frontend."
    private val terminal = "org.jetbrains.plugins.terminal.view."
    private val shell = terminal + "shellIntegration."
    private val manager = type(frontend + "toolwindow.TerminalToolWindowTabsManager")
    private val instance = manager.getMethod("getInstance", Project::class.java)
    private val tabs = manager.getMethod("getTabs")
    private val tab = type(frontend + "toolwindow.TerminalToolWindowTab")
    private val content = tab.getMethod("getContent")
    private val view = tab.getMethod("getView")
    private val integration = view.returnType.getMethod("getShellIntegrationDeferred")
    private val outputs = view.returnType.getMethod("getOutputModels")
    private val active = outputs.returnType.getMethod("getActive")
    private val regular = outputs.returnType.getMethod("getRegular")
    private val first = regular.returnType.getMethod("getStartOffset")
    private val last = regular.returnType.getMethod("getEndOffset")
    private val offset = first.returnType
    private val absolute = offset.getMethod("toAbsolute")
    private val minus = offset.getMethod("minus", Long::class.javaPrimitiveType)
    private val text = regular.returnType.getMethod("getText", offset, offset)
    private val blocksModel = type(shell + "TerminalShellIntegration").getMethod("getBlocksModel")
    private val blocks = blocksModel.returnType.getMethod("getBlocks")
    private val command = type(shell + "TerminalCommandBlock")
    private val directory = command.getMethod("getWorkingDirectory")
    private val code = command.getMethod("getExitCode")
    private val identifier = command.getMethod("getId")
    private val start = command.getMethod("getStartOffset")
    private val end = command.getMethod("getEndOffset")
    private val output = command.getMethod("getOutputStartOffset")
    private val prompt = command.getMethod("getCommandStartOffset")
    private val executed = command.getMethod("getExecutedCommand")
    private val selection = view.returnType.getMethod("getTextSelectionModel")
    private val range = type(frontend + "view.TerminalTextSelection")
    private val companion = range.getField("Companion")
    private val create = companion.type.getMethod("of", offset, offset)
    private val update = selection.returnType.getMethod("updateSelection", range)

    private fun Method.call(receiver: Any?, vararg args: Any): Any? = try {
        invoke(receiver, *args)
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }

    fun selected(project: Project): Any? {
        val all = tabs.call(instance.call(null, project)) as List<*>
        return all.filterNotNull().singleOrNull { selectedTab(it) }
    }

    fun selectedTab(value: Any): Boolean {
        val item = content.call(value) as Content
        return item.manager?.isSelected(item) == true
    }

    fun view(tab: Any) = view.call(tab)!!
    fun integration(view: Any) = integration.call(view) as Deferred<*>
    fun regular(view: Any) = regular.call(outputs.call(view))!!
    fun active(view: Any) = (active.call(outputs.call(view)) as StateFlow<*>).value
    fun recent(integration: Any) = (blocks.call(blocksModel.call(integration)) as List<*>)
        .asReversed().take(40).filterNotNull().filter(command::isInstance)
    fun directory(block: Any) = directory.call(block) as String?
    fun exit(block: Any) = code.call(block) as Int?
    fun id(block: Any) = identifier.call(block)!!
    fun start(block: Any) = start.call(block)!!
    fun end(block: Any) = end.call(block)!!
    fun output(block: Any) = output.call(block)
    fun prompt(block: Any) = prompt.call(block)
    fun executed(block: Any) = executed.call(block) as String?
    fun position(value: Any) = absolute.call(value) as Long
    fun first(model: Any) = position(first.call(model)!!)
    fun last(model: Any) = position(last.call(model)!!)
    fun before(value: Any, length: Long) = minus.call(value, length)!!
    fun text(model: Any, from: Any, to: Any) = (text.call(model, from, to) as CharSequence).toString()
    fun select(view: Any, from: Any, to: Any) {
        update.call(selection.call(view), create.call(companion.get(null), from, to)!!)
    }

    companion object {
        fun resolve(loader: ClassLoader): TerminalBlockApi? = try {
            TerminalBlockApi(loader)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }
}
