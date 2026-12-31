package ee.carlrobert.codegpt.agent.learning

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.agent.context.CompanionRanking
import ee.carlrobert.codegpt.agent.context.ContextRequestBudget
import ee.carlrobert.codegpt.agent.context.contextDigest
import kotlinx.coroutines.Dispatchers
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.MessageWithContext
import ee.carlrobert.codegpt.agent.clients.ContextModelRequest
import ee.carlrobert.codegpt.agent.context.ContextPurpose
import ee.carlrobert.codegpt.agent.context.DecisionCatalog
import ee.carlrobert.codegpt.agent.context.DecisionSnapshot
import ee.carlrobert.codegpt.agent.context.LessonArrangement
import ee.carlrobert.codegpt.agent.context.IndexCoordinator
import ee.carlrobert.codegpt.agent.context.checkContext
import ee.carlrobert.codegpt.agent.context.sourceStamps
import ee.carlrobert.codegpt.toolwindow.agent.AgentSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

@Service(Service.Level.PROJECT)
internal class LearningCoordinator(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private data class Pending(
        val evidence: TurnEvidence, val item: LessonCandidate, val created: Long
    )

    private val queue = LessonQueue()
    private var automatic: Job? = null
    private var budget: ContextRequestBudget? = null
    @Volatile private var last = "No automatic observations yet."
    private var pending: Pending? = null
    private var expiry: Job? = null
    private var owner: String? = null
    private var serial = 0L
    private var changes = 0L

    @Synchronized
    fun clear() {
        serial++
        owner = null
        budget = null
        invalidateSources()
    }

    @Synchronized
    fun invalidateSources() {
        queue.cancel()
        discardReceipts()
    }

    private fun discardReceipts() {
        automatic?.cancel()
        automatic = null
        changes++
        pending = null
        expiry?.cancel()
        expiry = null
    }

    @Synchronized
    fun stop(sessionId: String) {
        queue.cancel(sessionId)
        if (sessionId == owner) clear()
    }

    fun submitted(session: AgentSession, message: MessageWithContext): Long? {
        val allowed = !project.isDisposed && TurnEvidence.eligible(session, message) &&
            (project.getServiceIfCreated(IndexCoordinator::class.java)?.learningEpoch() != null ||
                project.basePath?.let { service<ContinuousMemory>().saved(
                    contextDigest(it.replace('\\', '/').trimEnd('/')))?.scope?.learn } == true)
        return synchronized(this) {
            queue.submitted(session.sessionId, session.contextBudget, allowed)
            serial++
            owner = null
            discardReceipts()
            budget = if (allowed) session.contextBudget else null
            if (!allowed) return@synchronized null
            owner = session.sessionId
            serial
        }
    }

    @Synchronized
    private fun matches(sessionId: String, ticket: Long) = owner == sessionId && serial == ticket

    fun begin(session: AgentSession, message: MessageWithContext, ticket: Long?): TurnEvidence? {
        if (ticket == null || project.isDisposed || !TurnEvidence.eligible(session, message)) return null
        val sessionId = session.sessionId
        if (!matches(sessionId, ticket)) return null
        val index = project.service<IndexCoordinator>()
        if (index.selection() == null && index.savedContext()?.scope?.learn == true) index.restore()
        val epoch = index.learningEpoch() ?: return null
        if (!matches(sessionId, ticket)) return null
        return TurnEvidence(sessionId, message.id, epoch, {
            !project.isDisposed && matches(sessionId, ticket) && index.learningEpoch() == epoch
        }, { synchronized(this) { changes } }, index.continuousGrant(epoch)?.semantic == true,
            index.continuousGrant(epoch)?.evidence == true) { path -> checkContext { revision(index, path, epoch) } }
    }

    private fun revision(index: IndexCoordinator, name: String, epoch: Long): SourceRevision? {
        if (project.isDisposed) return null
        val root = Path.of(project.basePath ?: return null)
        val path = try {
            root.resolve(name)
        } catch (_: java.nio.file.InvalidPathException) {
            return null
        }
        if (!path.startsWith(root) || path != path.normalize() || path == root) return null
        val relative = root.relativize(path).joinToString("/")
        if (index.learningEpoch() != epoch) return null
        val ownerRoot = index.currentOwner(relative) ?: return null
        val stamp = sourceStamps(project, listOf(relative), epoch)?.get(relative) ?: return null
        return SourceRevision(relative, ownerRoot, stamp)
    }

    suspend fun publish(evidence: TurnEvidence) {
        val revision = synchronized(this) { changes }
        val index = project.getServiceIfCreated(IndexCoordinator::class.java)
        val grant = index?.continuousGrant(evidence.epoch)
        currentCoroutineContext().ensureActive()
        if (grant?.evidence == true) {
            val reads = evidence.takeSources()
            if (reads.isNotEmpty()) index.rememberSources(evidence.epoch, reads)
        }
        val item = evidence.seal() ?: return
        val context = currentCoroutineContext()
        context.ensureActive()
        synchronized(this) {
            if (revision != changes || pending != null || owner != evidence.sessionId ||
                project.isDisposed || !context.job.isActive) return
            pending = Pending(evidence, item, System.nanoTime())
            queue.published(evidence.sessionId, item.id)
            val turnBudget = budget
            if (grant != null && turnBudget != null) {
                val ticket = turnBudget.ticket()
                automatic = scope.launch(Dispatchers.IO) {
                    checkContext { collect(index, grant, evidence, item, turnBudget, ticket) }
                }
            }
            expiry = scope.launch {
                delay(TimeUnit.MINUTES.toMillis(30))
                dismiss(evidence.sessionId, item.id)
            }
        }
    }

    private suspend fun collect(
        index: IndexCoordinator, grant: LearningGrant, evidence: TurnEvidence, item: LessonCandidate,
        budget: ContextRequestBudget, ticket: Long
    ) {
        val memory = service<ContinuousMemory>()
        val epoch = evidence.epoch
        val job = currentCoroutineContext().job
        val ownerId = evidence.sessionId
        var ranking = "local"
        val recorded = ContinuousWorker.collect(item, budget, ticket, semantic = grant.semantic,
            idle = { !project.isDisposed && index.continuousIdle(epoch) },
            fresh = { review(ownerId)?.id == item.id && index.continuousGrant(epoch) == grant },
            observe = observe@{ paths ->
                val root = index.currentOwner(paths.first()) ?: return@observe null
                paths.map { path ->
                    index.observation(epoch, path, root, expectedRead = item.completeReads[path]) ?: return@observe null
                }
            },
            rank = if (grant.model == "-") null else { paths, valid ->
                ranking = "local, model unavailable or abstained"
                val request = ContextModelRequest.prepare(CompanionRanking.prepare(paths, item.changed))
                if (request.approvalStamp == grant.model && valid() && memory.reserve(grant)) {
                    request.send(valid)?.also { ranking = "model ranked" }
                } else null
            },
            publish = { files, origin, preferred ->
                synchronized(this) {
                    job.isActive && pending?.item?.id == item.id && owner == ownerId &&
                        memory.record(grant, files, origin, preferred)
                }
            })
        synchronized(this) {
            if (job.isActive && pending?.item?.id == item.id) {
                last = if (recorded) "Last observation saved ($ranking)." else "No eligible fresh evidence."
            }
        }
    }

    fun review(sessionId: String): LessonCandidate? {
        val value = synchronized(this) { pending?.takeIf { owner == sessionId } } ?: return null
        if (System.nanoTime() - value.created >= TimeUnit.MINUTES.toNanos(30) || !value.evidence.fresh()) {
            dismiss(sessionId, value.item.id)
            return null
        }
        return synchronized(this) { value.item.takeIf { pending === value } }
    }

    @Synchronized
    fun dismiss(sessionId: String, id: UUID) {
        if (owner == sessionId && pending?.item?.id == id) clear()
    }

    @Synchronized fun finished(sessionId: String, ticket: Long?) {
        if (ticket != null && matches(sessionId, ticket)) queue.finished(sessionId)
    }

    @Synchronized fun cancelBackground(sessionId: String) {
        queue.cancel(sessionId)
        if (owner == sessionId) automatic?.cancel()
    }

    @Synchronized fun automaticStatus() =
        if (automatic?.isActive == true) "Learning from the latest Build." else last
    fun backgroundStatus(sessionId: String) = queue.status(sessionId)
    fun arrangement(sessionId: String, receipt: UUID) = queue.suggestion(sessionId, receipt)

    fun schedule(
        session: AgentSession, ticket: Long, snapshot: DecisionSnapshot, receipt: UUID?,
        request: ContextModelRequest<LessonArrangement>
    ): Boolean {
        val index = project.getServiceIfCreated(IndexCoordinator::class.java) ?: return false
        val catalog = project.getServiceIfCreated(DecisionCatalog::class.java) ?: return false
        val id = session.sessionId
        val epoch = snapshot.epoch
        if (request.purpose != ContextPurpose.BACKGROUND || index.selection()?.background != true ||
            index.learningEpoch() != epoch || catalog.snapshot(epoch) !== snapshot) return false
        return synchronized(this) {
            if (receipt != null && (owner != id || pending?.item?.id != receipt)) return@synchronized false
            queue.enqueue(scope, id, session.contextBudget, ticket, receipt, idle = {
                !project.isDisposed && index.backgroundReady(epoch) && catalog.snapshot(epoch) === snapshot &&
                    !session.scheduled && !session.conversation.isTemporary && session.delegation.primary == null
            }, fresh = { review(id)?.id == it }, execute = { valid -> request.send(valid) })
        }
    }

    override fun dispose() = clear()
}
