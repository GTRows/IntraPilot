package ee.carlrobert.codegpt.agent.tools

import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import com.intellij.openapi.project.Project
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
    private val read: suspend (IntegrationLink) -> String = IntegrationReader::readLink
) : BaseTool<ReadInternalLinksTool.Args, String>(
    name = "ReadInternalLinks",
    description = "The IDE runs this tool for supported links submitted by the user. Use the returned " +
        "page or change data to answer. Do not invent request IDs, open URLs or follow links in results.",
    workingDirectory = project.basePath.orEmpty(),
    hookManager = hookManager,
    sessionId = sessionId,
    argsClass = Args::class,
    resultClass = String::class
) {
    @Serializable
    data class Args(val requestId: String)

    private data class Pending(val id: String, val links: List<IntegrationLink>)
    private val pending = AtomicReference<Pending?>()

    // Only the composer supplies targets. Model arguments cannot choose a URL or expand the scope.
    fun prepare(links: List<IntegrationLink>): Message.Tool.Call? {
        if (links.isEmpty()) {
            pending.set(null)
            return null
        }
        val id = UUID.randomUUID().toString()
        pending.set(Pending(id, links.distinct()))
        return Message.Tool.Call("call_" + id.replace("-", "").take(24), name,
            """{"requestId":"$id"}""", ResponseMetaInfo.Empty)
    }

    override suspend fun doExecute(args: Args): String {
        val request = pending.get()
        if (request == null || request.id != args.requestId || !pending.compareAndSet(request, null)) {
            return "No pending user-submitted links. Use existing results and do not retry."
        }
        if (request.links.size > IntegrationReader.MAX_LINKS) {
            return "No links read. Ask the user to send at most ${IntegrationReader.MAX_LINKS} links at a time."
        }
        val operation = ee.carlrobert.codegpt.settings.agents.AgentOperation.LINKS
        val requestAccess = ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalRequest(
            ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalType.GENERIC,
            operation.label, "Read ${request.links.size} links submitted in this message?",
            operation = operation
        )
        if (hookManager.agentEvents?.checkToolAccess(requestAccess) == false) {
            return "Internal link read denied. Do not retry."
        }
        return try {
            IntegrationReader.previewLinks(request.links, read)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            "The IDE could not retrieve the requested content. " + IntegrationReader.diagnostic(error)
        }
    }

    override fun createDeniedResult(originalArgs: Args, deniedReason: String): String {
        pending.set(null)
        return "Internal link read denied. Do not retry."
    }
}
