package ee.carlrobert.codegpt.integrations

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.*
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.AgentService
import ee.carlrobert.codegpt.agent.MessageWithContext
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

internal class CronRule(expression: String) {
    private val fields = expression.trim().split(Regex("\\s+")).also {
        require(expression.length <= 100 && it.size == 5)
    }
    private fun values(index: Int, min: Int, max: Int): Set<Int> = buildSet {
        for (part in fields[index].split(',')) {
            require(part.matches(Regex("(?:\\*|[0-9]{1,2}(?:-[0-9]{1,2})?)(?:/[0-9]{1,2})?")))
            val range = part.substringBefore('/')
            val step = part.substringAfter('/', "1").toInt()
            val from = if (range == "*") min else range.substringBefore('-').toInt()
            val to = if (range == "*" || '/' in part && '-' !in range) max else range.substringAfter('-').toInt()
            require(from in min..max && to in from..max && step > 0)
            addAll(from..to step step)
        }
    }
    private val minutes = values(0, 0, 59).sorted()
    private val hours = values(1, 0, 23).sorted()
    private val days = values(2, 1, 31)
    private val months = values(3, 1, 12)
    private val weekdays = values(4, 0, 7).map { it % 7 }.toSet()

    fun next(after: ZonedDateTime): Long {
        var day = after.toLocalDate()
        repeat(366 * 8) {
            val byDay = day.dayOfMonth in days
            val byWeek = day.dayOfWeek.value % 7 in weekdays
            val matches = if (fields[2] == "*" || fields[4] == "*") byDay && byWeek else byDay || byWeek
            if (day.monthValue in months && matches) {
                for (hour in hours) for (minute in minutes) {
                    val local = day.atTime(hour, minute)
                    if (local <= after.toLocalDateTime()) continue
                    val candidate = local.atZone(after.zone)
                    if (candidate.toLocalDateTime() == local && candidate.isAfter(after)) return candidate.toEpochSecond()
                }
            }
            day = day.plusDays(1)
        }
        error("No matching calendar date")
    }
}

@Serializable
internal data class ScheduledPrompt(
    val name: String, val cron: String, val prompt: String, val category: String, val zone: String,
    val next: Long, val missed: Int = 0, val enabled: Boolean = true, val last: String = ""
) {
    fun validate() {
        require(name.isNotBlank() && name.length <= 60 && category.length <= 40)
        require((name + category).none { it.isISOControl() || it == '<' || it == '>' || it.category == CharCategory.FORMAT })
        require(prompt.isNotBlank() && prompt.length <= 4096 && prompt.none { it.isISOControl() && it != '\n' })
        require(cron.all { it.isDigit() || it in " *,/-" })
    }

    fun advance(now: Long): Pair<ScheduledPrompt, Boolean>? {
        if (!enabled || now < next) return null
        val due = now - next < 60
        val following = CronRule(cron).next(Instant.ofEpochSecond(now).atZone(ZoneId.of(zone)))
        return copy(next = following, missed = if (due) missed else missed + 1,
            last = if (due) "Due" else "Missed") to due
    }

    override fun toString(): String {
        val at = Instant.ofEpochSecond(next).atZone(ZoneId.of(zone))
        return "$name   " + (if (enabled) "$at" else "Paused") + "   $last   Missed: $missed"
    }
}

@Serializable
internal data class WorkflowOptions(
    val terminal: Boolean = false, val scheduling: Boolean = false,
    val apps: List<NamedApp> = emptyList(), val jobs: List<ScheduledPrompt> = emptyList(),
    val ide: Boolean = false,
    val worktrees: Boolean = false,
    val background: Boolean = false,
    val parallelReaders: Int = 1,
    val parallelWriters: Boolean = false
) {
    fun signature() = copy(jobs = emptyList())
}

internal class WorkflowState : BaseState() {
    var records by string()
}

@Service
@State(name = "IntraPilotWorkflows", storages = [Storage("IntraPilotWorkflows.xml", roamingType = RoamingType.DISABLED)])
internal class LocalWorkflows : SimplePersistentStateComponent<WorkflowState>(WorkflowState()) {
    private var cached: String? = null
    private var parsed = emptyMap<String, WorkflowOptions>()

    private fun all(): Map<String, WorkflowOptions> {
        val data = state.records
        if (data != cached) {
            parsed = data?.let { Json.decodeFromString<Map<String, WorkflowOptions>>(it) }.orEmpty()
            cached = data
        }
        return parsed
    }

    @Synchronized
    fun forProject(project: Project) = all()[project.locationHash] ?: WorkflowOptions()

    @Synchronized
    fun update(project: Project, transform: (WorkflowOptions) -> WorkflowOptions) {
        val records = all()
        val key = project.locationHash
        val before = records[key] ?: WorkflowOptions()
        val next = transform(before)
        if (next != before) state.records = Json.encodeToString(records + (key to next))
    }
}

@Service(Service.Level.PROJECT)
internal class PromptScheduler(private val project: Project, private val scope: CoroutineScope) {
    private val active = mutableMapOf<String, String>()
    private var started = false
    private var openedAt = 0L

    @Synchronized
    fun start() {
        if (started) return
        started = true
        openedAt = Instant.now().epochSecond
        scope.launch {
            while (isActive) {
                delay(10_000)
                withContext(Dispatchers.EDT) { tick(Instant.now().epochSecond) }
            }
        }
    }

    internal fun tick(now: Long) {
        if (project.isDisposed) return
        val store = service<LocalWorkflows>()
        val options = store.forProject(project)
        if (!options.scheduling || options.jobs.none { it.enabled && it.next <= now }) return
        val pending = mutableListOf<ScheduledPrompt>()
        store.update(project) { current ->
            if (!current.scheduling) current else current.copy(jobs = current.jobs.map { task ->
                val (next, due) = task.advance(now) ?: return@map task
                if (due && task.next < openedAt) next.copy(last = "Missed", missed = next.missed + 1)
                else {
                    if (due) pending.add(next)
                    next
                }
            })
        }
        pending.forEach { launchTask(it, false) }
    }

    fun launchTask(task: ScheduledPrompt, manual: Boolean): Boolean {
        val store = service<LocalWorkflows>()
        val current = store.forProject(project)
        if (!current.scheduling || task !in current.jobs || !task.enabled || project.isDisposed) return false
        val launched = try {
            val busy = active[task.name]?.let { project.service<AgentService>().isSessionRunning(it) } == true
            if (busy || !TrustedProjects.isProjectTrusted(project) ||
                service<ModelSettings>().getTabModelSelection(FeatureType.AGENT, null) == null) false
            else {
                val manager = project.service<AgentToolWindowContentManager>()
                val window = com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("ProxyAI")
                val host = window?.contentManager?.contents?.map { it.component }
                    ?.filterIsInstance<ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowPanel>()?.firstOrNull()
                check(host != null)
                val panel = manager.createNewAgentTab(select = manual)
                val session = panel.getAgentSession()
                session.initialCategory = task.category
                session.scheduled = true
                manager.updateTitle(session, task.name, true)
                active[task.name] = session.sessionId
                panel.submitMessage(MessageWithContext(task.prompt))
                project.service<AgentService>().isSessionRunning(session.sessionId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { false }
        store.update(project) { options ->
            options.copy(jobs = options.jobs.map {
                if (it != task) it else it.copy(last = if (launched) "Started" else "Not started",
                    missed = when {
                        !manual && !launched -> it.missed + 1
                        manual && launched -> (it.missed - 1).coerceAtLeast(0)
                        else -> it.missed
                    })
            })
        }
        return launched
    }
}
