// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.history

import ee.carlrobert.codegpt.toolwindow.history.HistoryFolders
import ai.koog.agents.snapshot.feature.AgentCheckpointData
import ai.koog.agents.snapshot.feature.isTombstone
import ai.koog.agents.snapshot.providers.file.JVMFilePersistenceStorageProvider
import ai.koog.agents.snapshot.providers.filters.AgentCheckpointPredicateFilter
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.toolwindow.agent.AgentSession
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import ai.koog.prompt.message.Message as PromptMessage

@Service(Service.Level.PROJECT)
@State(name = "IntraPilotAgentTabTitles", storages = [Storage(StoragePathMacros.CACHE_FILE)])
class AgentCheckpointHistoryService(private val project: Project) : PersistentStateComponent<AgentCheckpointHistoryService.TabTitles> {

    private val folders = HistoryFolders.forProject(project)

    class TabTitles {
        var automatic = linkedMapOf<String, String>()
        var manual = linkedMapOf<String, String>()
    }

    private val names = TabTitles()
    @Volatile internal var titleRevision = 0L
        private set

    @Synchronized
    override fun getState() = TabTitles().also {
        it.automatic.putAll(names.automatic)
        it.manual.putAll(names.manual)
    }

    @Synchronized
    override fun loadState(state: TabTitles) {
        names.automatic = LinkedHashMap(state.automatic)
        names.manual = LinkedHashMap(state.manual)
        titleRevision++
    }

    @Synchronized
    internal fun tabTitle(id: String): String? = names.manual[id] ?: names.automatic[id]

    @Synchronized
    internal fun manuallyNamed(id: String) = id in names.manual

    @Synchronized
    internal fun rememberTitle(id: String, title: String, manual: Boolean) {
        if (id.startsWith(AgentSession.TEMPORARY_AGENT_PREFIX) || isDeleting(id) || title.isBlank()) return
        if (!manual && id in names.manual) return
        val target = if (manual) names.manual else names.automatic
        if (manual) names.automatic.remove(id)
        if (target.put(id, title) != title) titleRevision++
    }

    @Synchronized
    private fun forgetTitle(id: String) {
        names.automatic.remove(id)
        names.manual.remove(id)
        titleRevision++
    }

    companion object {
        private val logger = thisLogger()
    }

    private val root = java.nio.file.Path.of(com.intellij.openapi.application.PathManager.getSystemPath(), "intrapilot", "agent-history",
        java.security.MessageDigest.getInstance("SHA-256").digest(requireNotNull(project.basePath).toByteArray()).joinToString("") { "%02x".format(it) })
    private val checkpointsRoot = root.resolve("checkpoints")
    private val pinnedRoot = root.resolve("pinned")
    private val archivedRoot = root.resolve("archived")
    private val childToolsRoot = root.resolve("child-tools")
    private data class FileStamp(val name: String, val size: Long, val modified: java.nio.file.attribute.FileTime)
    private data class CachedSummary(val files: Set<FileStamp>, val summary: AgentHistoryThreadSummary)
    private val summaries = ConcurrentHashMap<String, CachedSummary>()
    private val listLock = Mutex()
    private val deleting = ConcurrentHashMap.newKeySet<String>()
    internal val checkpointStorage = JVMFilePersistenceStorageProvider(root)

    suspend fun listThreads(
        limit: Int? = null,
        archived: Boolean = false,
        onFirstRows: ((List<AgentHistoryThreadSummary>) -> Unit)? = null
    ): List<AgentHistoryThreadSummary> =
        withContext(Dispatchers.IO) {
            val summaries = loadThreadSummaries(archived, onFirstRows)

            return@withContext if (limit == null) summaries else summaries.take(limit)
        }

    internal fun page(
        summaries: List<AgentHistoryThreadSummary>,
        query: String,
        offset: Int,
        limit: Int,
    ): AgentHistoryPage {
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceAtLeast(1)
        val filtered = filterSummaries(summaries, query)
        if (safeOffset >= filtered.size) {
            return AgentHistoryPage(emptyList(), false, filtered.size)
        }
        val endIndex = (safeOffset + safeLimit).coerceAtMost(filtered.size)
        return AgentHistoryPage(
            items = filtered.subList(safeOffset, endIndex),
            hasMore = endIndex < filtered.size,
            total = filtered.size
        )
    }

    suspend fun loadCheckpoint(ref: CheckpointRef): AgentCheckpointData? =
        withContext(Dispatchers.IO) {
            val checkpoints = getCheckpoints(ref.agentId)
            checkpoints.firstOrNull { it.checkpointId == ref.checkpointId }
        }

    internal suspend fun loadDisplayHistory(agentId: String, checkpoint: AgentCheckpointData): List<PromptMessage> =
        withContext(Dispatchers.IO) {
            val history = checkpoint.messageHistory
            if (history.none(::isCompactedContextSummary)) return@withContext history
            val earlier = getCheckpoints(agentId)
                .filter { it.createdAt < checkpoint.createdAt }
                .sortedBy { it.createdAt }
                .map { it.messageHistory }
            AgentContextCompaction.recoverDisplayHistory(history, earlier)
        }

    suspend fun loadResumeCheckpoint(ref: CheckpointRef): AgentCheckpointData? =
        withContext(Dispatchers.IO) {
            val checkpoints = getCheckpoints(ref.agentId)
                .sortedByDescending { it.createdAt }
            if (checkpoints.isEmpty()) return@withContext null

            val preferred = checkpoints.firstOrNull { it.checkpointId == ref.checkpointId }
            if (preferred == null) {
                return@withContext checkpoints.firstOrNull { it.isSafeResumeCheckpoint() }
                    ?: checkpoints.firstOrNull { it.isResumableNode() }
            }
            if (preferred.isSafeResumeCheckpoint()) {
                return@withContext preferred
            }

            checkpoints
                .asSequence()
                .filter { it.createdAt <= preferred.createdAt }
                .firstOrNull { it.isSafeResumeCheckpoint() }
                ?: checkpoints
                    .asSequence()
                    .filter { it.createdAt <= preferred.createdAt }
                    .firstOrNull { it.isResumableNode() }
                ?: checkpoints.firstOrNull { it.isResumableNode() }
        }

    suspend fun loadLatestResumeCheckpoint(agentId: String): AgentCheckpointData? =
        withContext(Dispatchers.IO) {
            val checkpoints = getCheckpoints(agentId)
            checkpoints
                .filter { it.isSafeResumeCheckpoint() }
                .maxByOrNull { it.createdAt }
                ?: checkpoints
                    .filter { it.isResumableNode() }
                    .maxByOrNull { it.createdAt }
                ?: checkpoints.maxByOrNull { it.createdAt }
        }

    suspend fun listCheckpoints(agentId: String): List<AgentCheckpointData> =
        withContext(Dispatchers.IO) {
            getCheckpoints(agentId)
                .sortedByDescending { it.createdAt }
        }

    private suspend fun buildSummary(agentId: String): AgentHistoryThreadSummary? {
        val checkpoints = getCheckpoints(agentId)
        if (checkpoints.isEmpty()) {
            return null
        }

        val latest = checkpoints.maxBy { it.createdAt }
        val status = when (latest.nodePath.substringAfterLast('/')) {
            "__finish__" -> ThreadStatus.COMPLETED
            "__start__" -> ThreadStatus.UNKNOWN
            else -> ThreadStatus.PARTIAL
        }

        val title = extractThreadTitle(latest.messageHistory)

        val recentPrompts = buildString {
            for (message in latest.messageHistory.asReversed()) {
                if (message !is PromptMessage.User || shouldHideInAgentToolWindow(message)) continue
                if (isNotEmpty()) append('\n')
                append(message.content.take(4096 - length))
                if (length == 4096) break
            }
        }
        val lastAssistant = latest.messageHistory
            .asReversed()
            .firstNotNullOfOrNull { msg ->
                when (msg) {
                    is PromptMessage.Assistant -> toSingleLine(msg.content).takeIf { it.isNotBlank() }
                    is PromptMessage.Reasoning -> toSingleLine(msg.content).takeIf { it.isNotBlank() }
                    else -> null
                }
            } ?: ""

        return AgentHistoryThreadSummary(
            agentId = agentId,
            latest = CheckpointRef(agentId, latest.checkpointId),
            latestCreatedAt = latest.createdAt,
            status = status,
            runCount = checkpoints.size,
            title = title.take(80),
            preview = lastAssistant.take(160),
            searchText = recentPrompts,
            pinned = marked(pinnedRoot, agentId)
        )
    }

    private fun extractThreadTitle(history: List<PromptMessage>): String {
        val todoWriteTitle = history
            .asReversed()
            .firstNotNullOfOrNull { message ->
                if (message !is PromptMessage.Tool.Call || !isTodoWriteTool(message.tool)) {
                    return@firstNotNullOfOrNull null
                }
                extractTodoWriteTitle(message.content)
            }

        if (!todoWriteTitle.isNullOrBlank()) {
            return toSingleLine(todoWriteTitle)
        }

        return history
            .asReversed()
            .firstNotNullOfOrNull { message ->
                val user = message as? PromptMessage.User ?: return@firstNotNullOfOrNull null
                if (shouldHideInAgentToolWindow(user)) {
                    return@firstNotNullOfOrNull null
                }
                user.content
                    .let(::toSingleLine)
                    .takeIf { it.isNotBlank() }
            } ?: "Recovered conversation"
    }

    private fun isTodoWriteTool(toolName: String): Boolean {
        return toolName.equals("TodoWrite", ignoreCase = true) ||
                toolName.equals("TodoWriteTool", ignoreCase = true)
    }

    private fun extractTodoWriteTitle(rawArgs: String): String? {
        val args = runCatching {
            Json.parseToJsonElement(rawArgs).jsonObject
        }.getOrNull() ?: return null

        return args["title"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun toSingleLine(value: String): String {
        return value.replace("\\s+".toRegex(), " ").trim()
    }

    private fun AgentCheckpointData.isResumableNode(): Boolean {
        return nodePath.substringAfterLast('/') != "__finish__"
    }

    private fun AgentCheckpointData.isSafeResumeCheckpoint(): Boolean {
        return isResumableNode() &&
                AgentMessageHistorySanitizer.isSafeForNewUserTurn(messageHistory)
    }

    private fun isDeleting(agentId: String): Boolean = agentId in deleting

    suspend fun isActive(agentId: String): Boolean = withContext(Dispatchers.IO) {
        !isDeleting(agentId) && !marked(archivedRoot, agentId) &&
            Files.isDirectory(checkedThreadPath(checkpointsRoot, agentId), NOFOLLOW_LINKS)
    }

    suspend fun setPinned(agentId: String, pinned: Boolean) =
        withContext(Dispatchers.IO) { setMarker(pinnedRoot, agentId, pinned) }

    suspend fun setArchived(agentId: String, archived: Boolean) =
        withContext(Dispatchers.IO) { setMarker(archivedRoot, agentId, archived) }

    suspend fun permanentlyDelete(agentId: String) = withContext(Dispatchers.IO) {
        val directory = checkedThreadPath(checkpointsRoot, agentId)
        if (!deleting.add(agentId)) return@withContext
        try {
            require(!Files.isSymbolicLink(root) && Files.isDirectory(checkpointsRoot, NOFOLLOW_LINKS))
            if (Files.exists(directory, NOFOLLOW_LINKS)) {
                removeOwnedFiles(directory)
            }
            val childDirectory = checkedThreadPath(childToolsRoot, agentId)
            require(!Files.isSymbolicLink(childToolsRoot))
            if (Files.exists(childDirectory, NOFOLLOW_LINKS)) removeOwnedFiles(childDirectory)
            setMarker(archivedRoot, agentId, false)
            setMarker(pinnedRoot, agentId, false)
            forgetTitle(agentId)
            folders.clear(agentId)
        } finally {
            summaries.remove(agentId)
            deleting.remove(agentId)
        }
    }

    private fun removeOwnedFiles(directory: Path) {
        require(Files.isDirectory(directory, NOFOLLOW_LINKS))
        Files.newDirectoryStream(directory).use { entries ->
            val files = entries.toList()
            require(files.all { Files.isRegularFile(it, NOFOLLOW_LINKS) })
            files.forEach { Files.delete(it) }
        }
        Files.delete(directory)
    }

    suspend fun recordChildTools(agentId: String, callId: String, tools: List<String>) = withContext(Dispatchers.IO) {
        if (tools.isEmpty() || isDeleting(agentId) || agentId.startsWith(AgentSession.TEMPORARY_AGENT_PREFIX)) return@withContext
        val directory = checkedThreadPath(childToolsRoot, agentId)
        require(!Files.isSymbolicLink(root) && !Files.isSymbolicLink(childToolsRoot) && !Files.isSymbolicLink(directory))
        val path = directory.resolve(toolCallKey(callId))
        require(!Files.isSymbolicLink(path))
        Files.createDirectories(directory)
        Files.writeString(path, tools.take(100).joinToString("\n"))
    }

    suspend fun loadChildTools(agentId: String, callIds: Collection<String>): Map<String, List<String>> =
        withContext(Dispatchers.IO) {
            if (agentId.startsWith(AgentSession.TEMPORARY_AGENT_PREFIX) || isDeleting(agentId)) return@withContext emptyMap()
            val directory = checkedThreadPath(childToolsRoot, agentId)
            if (!Files.isDirectory(childToolsRoot, NOFOLLOW_LINKS) ||
                !Files.isDirectory(directory, NOFOLLOW_LINKS) || Files.isSymbolicLink(root)) return@withContext emptyMap()
            buildMap {
                for (id in callIds) {
                    val path = directory.resolve(toolCallKey(id))
                    if (Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) <= 8192) {
                        val tools = Files.readAllLines(path).filter { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) }
                        if (tools.isNotEmpty()) put(id, tools)
                    }
                }
            }
        }

    private fun toolCallKey(callId: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(callId.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun checkedThreadPath(directory: Path, agentId: String): Path {
        require(agentId.isNotBlank() && agentId !in setOf(".", "..") &&
            agentId.all { it.isLetterOrDigit() || it in "-_." } &&
            !agentId.startsWith(AgentSession.TEMPORARY_AGENT_PREFIX))
        return directory.resolve(agentId)
    }

    private fun marked(directory: Path, agentId: String): Boolean =
        Files.isDirectory(directory, NOFOLLOW_LINKS) &&
            Files.isRegularFile(checkedThreadPath(directory, agentId), NOFOLLOW_LINKS)

    private fun setMarker(directory: Path, agentId: String, enabled: Boolean) {
        val marker = checkedThreadPath(directory, agentId)
        require(!Files.isSymbolicLink(root) && !Files.isSymbolicLink(directory))
        if (enabled && !Files.exists(marker, NOFOLLOW_LINKS)) {
            Files.createDirectories(directory)
            Files.createFile(marker)
        } else if (!enabled) {
            Files.deleteIfExists(marker)
        }
    }

    private suspend fun getCheckpoints(agentId: String): List<AgentCheckpointData> {
        if (isDeleting(agentId)) return emptyList()
        val storage = if (agentId.startsWith(AgentSession.TEMPORARY_AGENT_PREFIX)) {
            project.service<AgentToolWindowContentManager>().getTemporaryStorage(agentId) ?: return emptyList()
        } else {
            checkpointStorage
        }
        return storage.getCheckpoints(agentId, object : AgentCheckpointPredicateFilter {
            override fun check(checkpointData: AgentCheckpointData) = !checkpointData.isTombstone()
        })
    }

    private fun stamps(directory: Path): Set<FileStamp> = Files.newDirectoryStream(directory).use { files ->
        files.mapTo(mutableSetOf()) { file ->
            val attrs = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            require(attrs.isRegularFile && !attrs.isSymbolicLink)
            FileStamp(file.fileName.toString(), attrs.size(), attrs.lastModifiedTime())
        }
    }

    private suspend fun loadThreadSummaries(
        archived: Boolean,
        onFirstRows: ((List<AgentHistoryThreadSummary>) -> Unit)?
    ): List<AgentHistoryThreadSummary> = listLock.withLock {
        if (!Files.isDirectory(checkpointsRoot, NOFOLLOW_LINKS)) {
            summaries.clear()
            return@withLock emptyList()
        }
        val agentIds = Files.list(checkpointsRoot).use { stream ->
            stream.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }
                .map { it.fileName.toString() }
                .filter { !it.startsWith(AgentSession.TEMPORARY_AGENT_PREFIX) }
                .toList()
        }
        summaries.keys.retainAll(agentIds.toSet())
        val order = compareByDescending<AgentHistoryThreadSummary> { it.pinned }.thenByDescending { it.latestCreatedAt }
        val early = mutableListOf<AgentHistoryThreadSummary>()
        val orderedIds = if (onFirstRows != null && agentIds.size > 5) {
            agentIds.map { id ->
                id to runCatching { Files.getLastModifiedTime(checkpointsRoot.resolve(id), NOFOLLOW_LINKS).toMillis() }
                    .getOrDefault(0L)
            }.sortedByDescending { it.second }.map { it.first }
        } else agentIds
        orderedIds.mapNotNull { agentId ->
            currentCoroutineContext().ensureActive()
            try {
                if (isDeleting(agentId) || marked(archivedRoot, agentId) != archived) return@mapNotNull null
                val directory = checkedThreadPath(checkpointsRoot, agentId)
                val files = stamps(directory)
                val cached = summaries[agentId]
                val item = if (cached != null && cached.files == files) {
                    cached.summary
                } else {
                    val fresh = buildSummary(agentId) ?: return@mapNotNull null
                    if (!isDeleting(agentId) && files == stamps(directory)) {
                        summaries[agentId] = CachedSummary(files, fresh)
                    }
                    fresh
                }
                if (isDeleting(agentId)) return@mapNotNull null
                val row = item.copy(
                    title = tabTitle(agentId) ?: item.title,
                    pinned = marked(pinnedRoot, agentId)
                )
                if (onFirstRows != null && early.size < 5 && agentIds.size > 5) {
                    early.add(row)
                    if (early.size == 5) onFirstRows(early.sortedWith(order))
                }
                row
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Exception) {
                logger.warn("Unable to load a history summary: ${throwable.javaClass.simpleName}")
                null
            }
        }.sortedWith(order)
    }

    private fun filterSummaries(
        summaries: List<AgentHistoryThreadSummary>,
        query: String
    ): List<AgentHistoryThreadSummary> {
        val normalized = query.trim()
        if (normalized.isBlank()) {
            return summaries
        }
        return summaries.filter { item ->
            item.title.contains(normalized, ignoreCase = true) ||
                    item.preview.contains(normalized, ignoreCase = true) ||
                    item.searchText.contains(normalized, ignoreCase = true) ||
                    folders.label(item.agentId).contains(normalized, ignoreCase = true) ||
                    item.agentId.contains(normalized, ignoreCase = true)
        }
    }
}
