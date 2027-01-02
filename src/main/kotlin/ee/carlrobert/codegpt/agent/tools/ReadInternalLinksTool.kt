package ee.carlrobert.codegpt.agent.tools

import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.integrations.WikiDelivery
import ee.carlrobert.codegpt.integrations.IntegrationLink
import ee.carlrobert.codegpt.integrations.IntegrationReader
import ee.carlrobert.codegpt.settings.hooks.HookManager
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

internal class ReadInternalLinksTool(
    project: Project,
    sessionId: String,
    private val hookManager: HookManager,
    private val traversal: (suspend (List<IntegrationLink>, ee.carlrobert.codegpt.integrations.WikiOptions, String, WikiDelivery) -> String)? = null,
    private val scoped: (suspend (List<IntegrationLink>, ee.carlrobert.codegpt.integrations.WikiOptions) -> String)? = null,
    private val read: suspend (IntegrationLink) -> String = IntegrationReader::readLink
) : BaseTool<ReadInternalLinksTool.Args, String>(
    name = "ReadInternalLinks",
    description = "The IDE runs this tool for supported links submitted by the user. Use the returned " +
        "page or change data to answer. Inspect batch previews, then read numbered note parts, gaps and original sections with issued request IDs. Do not invent request IDs, open URLs or follow links in results.",
    workingDirectory = project.basePath.orEmpty(),
    hookManager = hookManager,
    sessionId = sessionId,
    argsClass = Args::class,
    resultClass = String::class
) {
    @Serializable
    data class Args(val requestId: String)

    private var delivery = WikiDelivery()
    var research: ConfluenceResearchTool? = null
    fun takeEvidence() = listOfNotNull(research?.take(), delivery.take()).takeIf { it.isNotEmpty() }?.joinToString("\n")
    fun acknowledge() = delivery.acknowledge()
    private var inputs = ""
    private var invalidSelection = false
    fun incompleteTree() = delivery.partial || delivery.count > 0 && (invalidSelection || research?.invalidHandle == true)
    fun coverage() = listOfNotNull(delivery.summary()?.let { "Link scan: $inputs $it" },
        if (invalidSelection) "INVALID_HANDLE: use the issued ReadInternalLinks section ID." else null,
        if (research?.invalidHandle == true) "Topic: INVALID_HANDLE. No scope inference. Keep tree results." else
            research?.coverage()?.let { "Topic: $it" }).takeIf { it.isNotEmpty() }?.joinToString("\n")

    private val wikiProject = project
    private data class Pending(val id: String, val links: List<IntegrationLink>, val goal: String)
    private val pending = AtomicReference<Pending?>()

    // Only the composer supplies targets. Model arguments cannot choose a URL or expand the scope.
    fun prepare(links: List<IntegrationLink>, goal: String = ""): Message.Tool.Call? {
        delivery = WikiDelivery()
        invalidSelection = false
        inputs = IntegrationReader.linkCounts(goal, links)
        research?.reset()
        if (links.isEmpty()) {
            pending.set(null)
            return null
        }
        val id = UUID.randomUUID().toString()
        pending.set(Pending(id, links.distinct(), goal))
        return Message.Tool.Call("call_" + id.replace("-", "").take(24), name,
            """{"requestId":"$id"}""", ResponseMetaInfo.Empty)
    }

    override suspend fun doExecute(args: Args): String {
        if (delivery.select(args.requestId)) {
            invalidSelection = false
            return "Section selected for this model request only."
        }
        invalidSelection = delivery.count > 0
        if (delivery.count > 0) return "PARTIAL reason=INVALID_HANDLE. Do not retry. " +
            (delivery.summary()?.let { delivery.manifest() } ?: "Evidence unavailable.")
        val request = pending.get()
        if (request == null || request.id != args.requestId || !pending.compareAndSet(request, null)) {
            return "No pending user-submitted links. Use existing results and do not retry."
        }
        val operation = ee.carlrobert.codegpt.settings.agents.AgentOperation.LINKS
        val research = ee.carlrobert.codegpt.integrations.wikiOptions(wikiProject)
        if (request.links.size > 1 && request.links.any { it.url == "resume confluence" })
            return "Resume must be submitted as a separate message."
        val resume = request.links.singleOrNull()?.url == "resume confluence"
        val trees = research.enabled && (research.tree || research.mode == ee.carlrobert.codegpt.integrations.WikiMode.DIRECT) && traversal != null
        if (resume && (!trees || !research.index)) return "Resume requires Research, descendants and the project index."
        if (request.links.size > 64 || request.links.size > IntegrationReader.MAX_LINKS &&
            (!trees || request.links.any { it.provider != ee.carlrobert.codegpt.integrations.IntegrationProvider.CONFLUENCE })) {
            return "No links read. Submit up to 64 Confluence tree roots or 8 ordinary links."
        }
        val resumePreview = if (resume) {
            val library = com.intellij.openapi.components.service<ee.carlrobert.codegpt.integrations.WikiLibrary>()
            library.index(wikiProject.locationHash, research).pendingRoots.toList()
        } else emptyList()
        if (resume && resumePreview.isEmpty()) return "No saved pending roots for this project."
        val expansion = if (research.enabled && request.links.any {
                it.provider == ee.carlrobert.codegpt.integrations.IntegrationProvider.CONFLUENCE
            }) {
            "\nConfluence research: " + research.features().joinToString() +
                if (research.depth() > 0) ". Include authorized descendants to depth ${research.depth()} and automatically process successive sections with the selected internal model (up to 2,048 slices and 4,096 analysis requests). Stop cancels the scan." else ". Direct pages only."
        } else ""
        val requestAccess = ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalRequest(
            ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalType.GENERIC,
            operation.label, (if (resume) "Resume ${resumePreview.size} pending roots from this project's index?" else
                "Read ${request.links.size} links submitted in this message?") + expansion,
            operation = operation
        )
        if (hookManager.agentEvents?.checkToolAccess(requestAccess) != true) {
            return "Internal link read denied. Do not retry."
        }
        val titles = request.links.filter {
            it.provider == ee.carlrobert.codegpt.integrations.IntegrationProvider.CONFLUENCE &&
                it.url.contains("/display/")
        }
        var denied = false
        if (research.enabled && titles.isNotEmpty()) {
            val approval = ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalRequest(
                ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalType.GENERIC,
                "Find Confluence pages", "Resolve submitted titles in the approved space and send excerpts to the selected model?",
                operation = ee.carlrobert.codegpt.settings.agents.AgentOperation.INTERNAL_SEARCH, target = "CONFLUENCE")
            denied = hookManager.agentEvents?.checkToolAccess(approval) != true
            if (denied && (!trees || titles.size == request.links.size)) return "Title search denied. Do not retry."
        }
        return try {
            val wiki = request.links.filter { it.provider == ee.carlrobert.codegpt.integrations.IntegrationProvider.CONFLUENCE }
            if (research.enabled && scoped != null && wiki.isNotEmpty()) {
                check(research == ee.carlrobert.codegpt.integrations.wikiOptions(wikiProject))
                if (resume) {
                    val library = com.intellij.openapi.components.service<ee.carlrobert.codegpt.integrations.WikiLibrary>()
                    delivery.approvedQueue = resumePreview
                    check(resumePreview == library.index(wikiProject.locationHash, research).pendingRoots)
                }
                val other = request.links - wiki.toSet()
                val evidence = if (trees) {
                    val selected = if (denied) wiki - titles.toSet() else wiki
                    delivery.partial = denied
                    (if (denied) "PARTIAL: title lookup denied for ${titles.size} links.\n" else "") +
                        requireNotNull(traversal).invoke(selected, research, request.goal, delivery) + "\n$inputs"
                } else scoped.invoke(wiki, research)
                if (other.isEmpty()) evidence else evidence + "\n\n" + IntegrationReader.previewLinks(other, read)
            } else IntegrationReader.previewLinks(request.links, read)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ee.carlrobert.codegpt.integrations.WikiScopeProblem) {
            "PARTIAL tree stage=scan reason=${error.gap}. " + error.reason + " " + delivery.interrupted()
        } catch (error: Exception) {
            if (error is com.intellij.openapi.progress.ProcessCanceledException) throw error
            if (delivery.coverage != null) "PARTIAL tree stage=scan reason=UNKNOWN. " + delivery.interrupted()
            else "The IDE could not retrieve the requested content. " + IntegrationReader.diagnostic(error)
        }
    }

    override fun createDeniedResult(originalArgs: Args, deniedReason: String): String {
        pending.set(null)
        return "Internal link read denied. Do not retry."
    }
}
