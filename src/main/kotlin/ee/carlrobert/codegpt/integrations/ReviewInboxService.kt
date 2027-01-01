package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.models.ModelSelection
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap

internal data class ReviewBinding(val connection: IntegrationConnection, val approvals: List<ApprovedIntegration>,
    val model: ModelSelection, val jira: NamedApp?, val digest: String, val description: String)

internal fun reviewBinding(project: Project, options: ReviewOptions): ReviewBinding {
    val connection = service<IntegrationSettings>().connection(IntegrationProvider.BITBUCKET)
    val approvals = IntegrationPolicy.inboxes(connection)
    val model = requireNotNull(service<ModelSettings>().getModelSelection(FeatureType.AGENT))
    require(service<ModelSettings>().getApprovedTabModels(FeatureType.AGENT).any { it.selectionId == model.selectionId })
    val app = if (options.jira.isBlank()) null else projectApp(project, options)
    if (app != null) require(approvals.all {
        it.inbox!!.jira == fingerprint(listOf(app.base, app.id, app.binding, options.jiraProject).joinToString("\n"))
    })
    val wiki = wikiOptions(project).takeIf { it.enabled && it.review }
    val research = wiki?.let {
        val scope = wikiBinding(project,it)
        require(it.binding == scope.digest)
        scope
    }
    val digest = fingerprint(listOf(project.locationHash, approvals.first().digest, connection, model.provider,
        model.serviceId, model.llmModel.id, app?.id, app?.binding,
        IntegrationPolicy.mapper.writeValueAsString(options.copy(authorization = ""))).joinToString("\n") + research?.digest.orEmpty())
    val description = approvals.first().base.toASCIIString() + " / " + approvals.first().inbox!!.user +
        "\n" + approvals.joinToString { it.scope } + "\nAgent: " + model.displayName +
        (if (app == null) "" else "\nJira: " + app.name + " / " + options.jiraProject) +
        (research?.let { "\nConfluence: " + it.grant.base + " / " + it.grant.scope } ?: "")
    return ReviewBinding(connection, approvals, model, app, digest, description)
}

private fun projectApp(project: Project, options: ReviewOptions) =
    service<LocalWorkflows>().forProject(project).apps.single { it.enabled && it.name == options.jira && it.oauth == null }

internal enum class InboxGroup(val title: String) {
    ATTENTION("Needs attention"), REVIEWING("Reviewing"), REVIEWED("Reviewed")
}

internal data class InboxResult(val snapshot: PrSnapshot, val report: ReviewReport,
    val previous: ReviewBaseline, val discussed: Set<Pair<String, Int>>, val evidenceDigest: String = "")

internal data class ReviewRow(val scope: String, val pr: AssignedPr, val group: InboxGroup, val message: String,
    val result: InboxResult? = null, val mayVote: Boolean = false) {
    val id = scope + "#" + pr.number
    override fun toString() = group.title + "   " + id + "   " + message + "   " +
        pr.description.lineSequence().first().take(90)
}

@Service(Service.Level.PROJECT)
internal class ReviewInboxService(private val project: Project, private val scope: CoroutineScope) {
    private val store get() = service<ReviewStore>()
    private val access = ReviewAccess(project) { _, _ -> false }
    private var timer: Job? = null
    @Volatile private var work: Job? = null
    @Volatile var rows = emptyList<ReviewRow>()
        private set
    @Volatile var message = "Off. Enable assigned reviews in PR Reviewer settings."
        private set
    val busy get() = work?.isActive == true

    @Synchronized fun start() {
        if (timer != null || store.options(project).mode == ReviewMode.OFF) return
        timer = scope.launch(Dispatchers.IO) {
            while (isActive) {
                synchronized(this@ReviewInboxService) {
                    if (isActive) launchReview { scan(null) }
                }
                delay(300_000)
            }
        }
    }

    @Synchronized fun stop() {
        timer?.cancel()
        timer = null
        work?.cancel()
        rows = emptyList()
        message = "Paused. Choose Refresh to resume."
    }

    @Synchronized fun restart() {
        stop()
        if (store.options(project).mode == ReviewMode.OFF) message = "Off. Enable assigned reviews in PR Reviewer settings."
        else start()
    }

    @Synchronized private fun launchReview(action: suspend Run.() -> Unit) {
        val options = store.options(project)
        if (busy || options.mode == ReviewMode.OFF) return
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                access.trusted()
                val binding = reviewBinding(project, options)
                check(binding.digest == options.authorization)
                Run(options, binding, currentCoroutineContext().job).action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isActive) {
                    rows = emptyList()
                    message = "Paused. Check trust, permissions, model and managed scopes. Re-enable after changes."
                }
            }
        }
        work = job
        job.start()
    }

    @Synchronized fun refresh(force: String? = null) {
        if (timer == null && force == null) start()
        else launchReview { scan(force) }
    }
    fun open(row: ReviewRow, vote: String? = null) = launchReview { preview(row, vote) }

    private inner class Run(val options: ReviewOptions, val binding: ReviewBinding, val job: Job) {
        fun checkActive() {
            job.ensureActive()
            access.trusted()
            check(store.options(project) == options && reviewBinding(project, options).digest == binding.digest)
        }

        fun api(entry: ApprovedIntegration, manual: Boolean = false, number: String? = null): InboxApi {
            val url = entry.base.toASCIIString() + "/projects/" + entry.scope.replace("/", "/repos/") + "/pull-requests"
            val target = if (number == null) url else "$url/$number"
            return IntegrationReader.inbox(binding.connection, entry) { write ->
                checkActive()
                access.background(AgentOperation.LINKS, target)
                if (write) access.checkPublish(target, manual)
            }
        }

        fun update(row: ReviewRow) {
            job.ensureActive()
            rows = rows.map { if (it.id == row.id) row else it }
        }

        suspend fun scan(force: String?) {
            message = "Checking assignments..."
            val found = mutableListOf<ReviewRow>()
            var failed = 0
            for (entry in binding.approvals) {
                try {
                    api(entry).list().forEach { pr ->
                        val existing = rows.firstOrNull { it.scope == entry.scope && it.pr == pr }
                        found.add(existing ?: ReviewRow(entry.scope, pr, InboxGroup.REVIEWING, "Waiting"))
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed++ }
            }
            checkActive()
            rows = found
            for (row in found) {
                val entry = binding.approvals.single { it.scope == row.scope }
                val identity = fingerprint(listOf(binding.connection.baseUrl, row.scope, row.pr.number,
                    entry.credentialVersion).joinToString("\n"))
                val key = fingerprint(project.locationHash + identity)
                val stamp = row.pr.stamp(binding.digest)
                if (force != row.id && store.completed(key) == stamp) {
                    if (row.result == null && row.group == InboxGroup.REVIEWING)
                        update(row.copy(group = if (store.reviewed(key)) InboxGroup.REVIEWED else InboxGroup.ATTENTION,
                            message = "Unchanged. Re-review for details."))
                    continue
                }
                if (!BitbucketReviewer.running.add(key)) {
                    update(row.copy(group = InboxGroup.ATTENTION, message = "Review already running"))
                    continue
                }
                try {
                    message = "Reviewing " + row.id
                    update(row.copy(group = InboxGroup.REVIEWING, message = "Reading diff", result = null))
                    val api = api(entry, number = row.pr.number)
                    val snapshot = api.snapshot(row.pr)
                    check(identity == snapshot.identity)
                    val previous = store.baseline(key)
                    val context = PrReviewContext(project, snapshot, options, access, binding.approvals.map { it.scope }.toSet())
                    if (row.pr.description != snapshot.description) context.notes.add("PR description truncated.")
                    val (spec, evidenceDigest) = specification(snapshot, context.notes)
                    checkActive()
                    val report = ReviewEngine(options).inspect(snapshot, previous, spec, context.notes, context.inspected,
                        { part -> context.collect(part) }) { instructions, data ->
                        checkActive()
                        withTimeoutOrNull(180_000) { reviewModel(binding.model, instructions, data) }
                            ?: throw ReviewProblem("Review section timed out.")
                    }
                    val discussed = api.discussed(row.pr)
                    snapshot.checkCurrent(api.snapshot(row.pr))
                    checkActive()
                    val baseline = report.saved(snapshot.head, previous.sent).apply { annotations = previous.annotations }
                    val already = report.findings.filter { (it.anchor.path to it.anchor.line) in discussed }
                    baseline.sent.addAll(already.map { it.postKey() }.filterNot { it in baseline.sent })
                    store.remember(key, baseline)
                    val partial = report.notes.isNotEmpty()
                    if (!partial || store.retried(key, stamp)) store.complete(key, stamp)
                    else store.retry(key, stamp)
                    val ready = row.copy(group = InboxGroup.ATTENTION, message = report.findings.size.toString() +
                        " findings" + if (!partial) "" else " | Partial: " + report.notes.first(),
                        result = InboxResult(snapshot, report, previous, discussed, evidenceDigest),
                        mayVote = row.pr.undecided && binding.connection.askComment && api.grant.decisions &&
                            access.allows(AgentOperation.REVIEW, api.url + "/" + row.pr.number))
                    update(ready)
                    if (force == row.id || store.pending(identity) || !binding.connection.askComment ||
                        report.findings.any { store.dismissed(fingerprint(project.locationHash + snapshot.discussionKey(it))) }) continue
                    val plan = autoPlan(snapshot, report, options, api.grant, baseline.sent, row.pr.undecided)
                    if (!plan.empty) publish(ready, api, plan, true)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    job.ensureActive()
                    val current = rows.first { it.id == row.id }
                    update(current.copy(group = InboxGroup.ATTENTION, message = if (current.result == null)
                        "Review unavailable. Check PR, model or permissions." else "Check delivery in Bitbucket before continuing."))
                } finally {
                    BitbucketReviewer.running.remove(key)
                }
            }
            checkActive()
            val retained = rows.filter { it.result != null }.takeLast(30).map { it.id }.toSet()
            rows = rows.map { if (it.result != null && it.id !in retained)
                it.copy(result = null, message = "Re-review for details.") else it }
            message = found.size.toString() + " assigned | " + options.mode +
                if (failed == 0) "" else " | $failed repositories unavailable"
        }

        suspend fun specification(snapshot: PrSnapshot, notes: MutableSet<String>, revalidate: Boolean = false): Pair<String, String> {
            val jira = jira(snapshot,notes)
            val wiki = wikiOptions(project)
            if (!wiki.enabled || !wiki.review) return jira to fingerprint(jira)
            val id = jira.substringBefore('\n').takeIf {
                options.jiraProject.isNotEmpty() && it.startsWith(options.jiraProject + "-")
            }.orEmpty()
            val report = project.service<WikiService>().evidence(snapshot.description + "\n" + jira,id,binding.model,revalidate)
            if (revalidate) check(!report.partial && report.pages.isNotEmpty())
            return reviewSpec(jira,report,notes) to fingerprint(jira + "\n" + report.signature())
        }

        suspend fun jira(snapshot: PrSnapshot, notes: MutableSet<String>): String {
            val app = binding.jira ?: return ""
            val keys = Regex("""\b""" + options.jiraProject + """-[1-9][0-9]{0,9}\b""")
                .findAll(snapshot.description).map { it.value }.distinct().toList()
            if (keys.size != 1) {
                notes.add("Expected one linked Jira issue.")
                return ""
            }
            val args = WorkflowTool.Args("get", app.name, "rest/api/2/issue/" + keys.single(),
                query = """{"fields":"summary,description"}""")
            val raw = IntegrationReader.namedRequest(app, args) {
                checkActive()
                access.background(AgentOperation.LINKS, app.target(args).toASCIIString())
            }
            val issue = IntegrationPolicy.mapper.readTree(raw.substringAfter('\n'))
            require(issue.path("key").asText() == keys.single())
            val fields = issue.path("fields")
            val text = fields.path("summary").asText("") + "\n" + fields.path("description").asText("")
            if (text.isBlank() || text.length > 3500) notes.add("Incomplete Jira requirements.")
            val result = keys.single() + "\n" + text
            if (result.length > 3500) notes.add("Incomplete Jira requirements.")
            return result.take(3500)
        }

        suspend fun preview(row: ReviewRow, vote: String?) {
            require(row in rows)
            val result = requireNotNull(row.result)
            val snapshot = result.snapshot
            val entry = binding.approvals.single { it.scope == row.scope }
            val api = api(entry, true, row.pr.number)
            val key = fingerprint(project.locationHash + snapshot.identity)
            val baseline = store.baseline(key)
            val allowed = binding.connection.askComment && access.allows(AgentOperation.REVIEW, api.url + "/" + row.pr.number)
            val plan = if (vote == null) withContext(Dispatchers.EDT) {
                val dialog = PrReviewDialog(project, snapshot, result.report, options, result.previous.copy(sent = baseline.sent),
                    allowed && ReviewAction.COMMENT in entry.reviewActions, discussed = result.discussed,
                    save = { file, read, text, changed ->
                        if (!job.isActive) null else baseline.annotate(file, read, text, changed).also { store.remember(key, baseline) }
                    })
                val ok = dialog.showAndGet()
                job.ensureActive()
                dialog.buildDraft?.let {
                    project.service<AgentToolWindowContentManager>().createNewAgentTab().setReviewDraft(it)
                    com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("ProxyAI")
                        ?.contentManager?.let { manager -> manager.getContent(0)?.let { tab -> manager.setSelectedContent(tab) } }
                }
                Publication(if (ok) dialog.drafts() else emptyList())
            } else {
                if (!allowed || !row.mayVote || !api.grant.decisions) {
                    update(row.copy(message = "Bitbucket decision permission required."))
                    return
                }
                Publication(decision = vote)
            }
            if (plan.empty) return
            val text = row.id + " @ " + row.pr.head + "\n" + (vote ?: plan.comments.joinToString("\n\n") {
                (it.line?.label ?: "Summary") + "\n" + it.text
            })
            if (withContext(Dispatchers.EDT) { ReviewConfirmation(project, "Publish to Bitbucket", text).showAndGet() }) {
                try { publish(row, api, plan, false) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { update(row.copy(message = "PR changed or delivery uncertain. Check Bitbucket.")) }
            }
        }

        suspend fun publish(row: ReviewRow, api: InboxApi, plan: Publication, automatic: Boolean) {
            checkActive()
            val snapshot = requireNotNull(row.result).snapshot
            val key = fingerprint(project.locationHash + snapshot.identity)
            check(publishing.add(snapshot.identity))
            try {
                val baseline = store.baseline(key)
                check(baseline.head == snapshot.head)
                check(plan.comments.none { store.delivery(snapshot.identity + it.key) == "pending" })
                check(!automatic || !store.pending(snapshot.identity))
                if (binding.jira != null || wikiOptions(project).let { it.enabled && it.review }) {
                    val notes = linkedSetOf<String>()
                    val current = specification(snapshot, notes, revalidate = true)
                    check(current.second == row.result.evidenceDigest && (!automatic || notes.isEmpty()))
                    checkActive()
                }
                val voted = api.publish(row.pr, snapshot, plan, automatic, { id ->
                    checkActive()
                    val mark = snapshot.identity + id
                    check(store.delivery(mark) != "pending")
                    if (!store.reserve(mark)) false else {
                        baseline.sent.add(id)
                        store.remember(key, baseline)
                        true
                    }
                }, { id -> store.delivered(snapshot.identity + id) })
                if (plan.decision != null && !voted) {
                    update(row.copy(message = "Vote already attempted. Check Bitbucket.", mayVote = false))
                    return
                }
                store.complete(key, row.pr.stamp(binding.digest), voted)
                update(row.copy(mayVote = row.mayVote && plan.decision == null, group = if (plan.decision == null) InboxGroup.ATTENTION else InboxGroup.REVIEWED,
                    message = plan.decision ?: "Comments reviewed"))
            } finally { publishing.remove(snapshot.identity) }
        }
    }

    companion object {
        private val publishing = ConcurrentHashMap.newKeySet<String>()
    }
}
