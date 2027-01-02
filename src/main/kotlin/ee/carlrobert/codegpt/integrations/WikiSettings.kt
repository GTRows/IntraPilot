package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.components.*
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBCheckBox
import com.intellij.util.ui.FormBuilder
import javax.swing.*

internal class WikiScopeProblem(
    val reason: String = "Check the selected spaces, page access and project approval."
) : IllegalStateException(reason) {
    var gap = WikiGap.SCOPE
        private set

    constructor(reason: String, gap: WikiGap) : this(reason) { this.gap = gap }
}

internal data class WikiBinding(val connection: IntegrationConnection, val grants: List<ApprovedIntegration>, val digest: String) {
    val summary get() = grants.first().base.toASCIIString() + " / " + if (grants.first().local)
        "Token access restricted by space filters, project permissions and selected research features."
        else grants.joinToString { it.scope } +
        " (" + grants.sumOf { it.pageIds.size } + " pages, " + grants.sumOf { it.treeRootIds.size } + " subtree roots)"
}

internal fun wikiBinding(project: Project, options: WikiOptions): WikiBinding {
    val settings = service<IntegrationSettings>()
    val provider = IntegrationProvider.CONFLUENCE
    val connection = settings.connection(provider)
    return researchBinding(project.locationHash, options, connection, settings.localBinding(provider, connection))
}

internal fun researchBinding(key: String, options: WikiOptions, connection: IntegrationConnection, token: String?): WikiBinding {
    if (!connection.enabled) throw WikiScopeProblem("Enable Confluence before enabling Research.")
    if (!connection.readResource) throw WikiScopeProblem("Enable Read pages for Confluence Research.")
    if (options.vision && !options.files) throw WikiScopeProblem("Enable attachment reading to use image evidence.")
    if (options.background && !options.index) throw WikiScopeProblem("Enable the project index before background refresh.")
    if (connection.scope.isNotEmpty() && !connection.filters.accepts(connection.scope))
        throw WikiScopeProblem("The space key is excluded by the space filters.")
    val grants = try {
        IntegrationPolicy.research(connection, token)
    } catch (cancelled: java.util.concurrent.CancellationException) {
        throw cancelled
    } catch (_: IntegrationIssue) {
        throw WikiScopeProblem("Save a Confluence token for this server, or enter one now.")
    } catch (_: Exception) {
        throw WikiScopeProblem("Cannot verify the integration policy. Check the server, space filters, managed RESEARCH grant, page IDs and matching credentials.")
    }
    val grant = grants.first()
    for (entry in grants) {
        val missing = options.features() - entry.research
        if (missing.isNotEmpty()) throw WikiScopeProblem("Disable " + missing.joinToString() +
            " or ask the administrator to grant these features for the selected spaces.")
        options.verify(entry)
    }
    val snapshot = connection.bindingSnapshot()
    return WikiBinding(connection, grants, fingerprint(listOf(key, snapshot, grant.digest,
        grant.credentialVersion, options.features().sortedBy { it.name }).joinToString("\n") + options.scopeSuffix()))
}

@Service
@State(name = "IntraPilotWiki", storages = [Storage("IntraPilotWiki.xml", roamingType = RoamingType.DISABLED)])
internal class WikiLibrary : SimplePersistentStateComponent<WikiLibrary.Data>(Data()) {
    class Data : BaseState() {
        var options by map<String,String>()
        var indexes by map<String,String>()
    }

    private val mapper get() = IntegrationPolicy.mapper
    private val revisions = mutableMapOf<String,Long>()

    @Synchronized fun get(key: String) = state.options[key]?.let {
        mapper.readValue(it, WikiOptions::class.java)
    } ?: WikiOptions()

    @Synchronized fun revision(key: String) = revisions[key] ?: 0L

    @Synchronized fun clear(key: String) {
        revisions[key] = revision(key) + 1
        state.indexes = state.indexes.toMutableMap().apply { remove(key) }
    }

    @Synchronized fun save(key: String, options: WikiOptions) {
        if (get(key) != options) clear(key)
        state.options = state.options.toMutableMap().apply { put(key,mapper.writeValueAsString(options)) }
    }

    @Synchronized fun index(key: String, options: WikiOptions): WikiIndex {
        if (!options.enabled || !options.index || options != get(key)) return WikiIndex()
        return state.indexes[key]?.let { mapper.readValue(it,WikiIndex::class.java) } ?: WikiIndex()
    }

    @Synchronized fun confirm(key: String, options: WikiOptions, revision: Long, previous: List<String>, confirmed: WikiIndex) {
        if (get(key) != options || revision != revision(key)) return
        val latest = index(key, options)
        if (latest.pendingRoots != previous) return
        latest.pendingRoots = confirmed.pendingRoots
        latest.walks = confirmed.walks
        latest.entries.putAll(confirmed.entries)
        while (latest.entries.size > 256) latest.entries.remove(latest.entries.keys.first())
        remember(key, options, revision, latest)
    }

    @Synchronized fun remember(key: String, options: WikiOptions, revision: Long, data: WikiIndex) {
        check(options.enabled && options.index && get(key) == options && revision == revision(key))
        state.indexes = state.indexes.toMutableMap().apply { put(key,mapper.writeValueAsString(data)) }
    }
}

internal class WikiConfigurable(private val project: Project) {
    private val library get() = service<WikiLibrary>()
    private val key get() = project.locationHash
    private val enabled = JBCheckBox("Research approved Confluence pages in Agent")
    private val tree = JBCheckBox("Include children and descendants under approved roots")
    private val links = JBCheckBox("Follow approved references within each space")
    private val files = JBCheckBox("Read PDF, Word (.docx) and Excel (.xlsx) attachments")
    private val vision = JBCheckBox("Send PNG and JPEG attachments to the selected internal vision model")
    private val index = JBCheckBox("Keep a project index and resume tree scans across sessions")
    private val background = JBCheckBox("Refresh indexed pages every 15 minutes while open, without a model")
    private val review = JBCheckBox("Include Confluence evidence in assigned Bitbucket reviews")
    private val mode = JComboBox(WikiMode.entries.toTypedArray())
    private val topics = JBCheckBox("Allow Agent to select pages from approved topic results")
    private val depth = JSpinner(SpinnerNumberModel(24, 1, 24, 1))
    private val pages = JSpinner(SpinnerNumberModel(4096, 1, 4096, 1))
    private val calls = JSpinner(SpinnerNumberModel(96, 1, 512, 1))
    private val limits = FormBuilder.createFormBuilder()
        .addLabeledComponent("Maximum descendant depth", depth)
        .addLabeledComponent("Pages per root or topic session", pages)
        .addLabeledComponent("Topic requests per Agent run", calls).panel.apply { isVisible = false }
    private val status = JLabel()

    fun createComponent(): JComponent {
        reset()
        val panel = FormBuilder.createFormBuilder()
            .addComponent(JLabel("Research for this project. Leave Space key blank for all permitted spaces."))
            .addComponent(enabled).addLabeledComponent("Research mode", mode)
            .addComponent(topics).addComponent(tree).addComponent(links).addComponent(files).addComponent(vision)
            .addComponent(com.intellij.ui.components.JBCheckBox("Show research limits").apply {
                addActionListener { limits.isVisible = isSelected }
            })
            .addComponent(limits)
            .addComponent(JLabel("Agent accepts 64 tree roots. Enable Search pages for title links."))
            .addComponent(JLabel("Token access supports pages, descendants and index. Other features need a managed grant."))
            .addSeparator().addComponent(index).addComponent(background).addComponent(status)
            .addComponent(JLabel("In a regular Agent session, send 'resume confluence' to continue indexed roots."))
            .addComponent(JButton("Forget index and tree progress").apply { addActionListener {
                library.clear(key)
                project.service<WikiService>().restart()
                updateStatus()
            } })
            .addSeparator().addComponent(review)
            .addComponent(JLabel("After changing review access, confirm the PR Reviewer settings again."))
            .addComponentFillVertically(JPanel(), 0).panel
        panel.border = com.intellij.util.ui.JBUI.Borders.empty(10)
        return panel
    }

    private fun updateStatus() {
        val data = library.index(key, library.get(key))
        val progress = project.service<WikiService>().status
        status.text = "Indexed pages: ${data.entries.size}    Pending roots: ${data.pendingRoots.size}    Paused scans: ${data.walks.size}"
        status.toolTipText = progress.takeIf { it.isNotBlank() }
    }

    fun reset() {
        val o = library.get(key)
        mode.selectedItem = o.mode
        topics.isSelected = o.topics
        depth.value = o.maxDepth
        pages.value = o.maxPages
        calls.value = o.maxCalls
        enabled.isSelected = o.enabled
        tree.isSelected = o.tree
        links.isSelected = o.links
        files.isSelected = o.files
        vision.isSelected = o.vision
        index.isSelected = o.index
        background.isSelected = o.background
        review.isSelected = o.review
        updateStatus()
    }

    private fun value() = WikiOptions(enabled.isSelected,tree.isSelected,links.isSelected,files.isSelected,
        vision.isSelected,index.isSelected,background.isSelected,review.isSelected,
        mode = mode.selectedItem as WikiMode, topics = topics.isSelected, maxDepth = depth.value as Int,
        maxPages = pages.value as Int, maxCalls = calls.value as Int)

    fun isModified() = library.get(key).copy(binding = "") != value()

    fun prepare(connection: IntegrationConnection, token: String?): (String?) -> Unit {
        val o = value()
        fun resolveBinding(id: String?) = try { researchBinding(key, o, connection, id) }
            catch (error: WikiScopeProblem) { throw ConfigurationException(error.reason) }
        if (o.enabled) {
            val binding = resolveBinding(token)
            if (!binding.grants.first().local && binding.grants.first().credentialVersion != token)
                throw ConfigurationException("Disable Research while changing the managed token. Save, have its new binding approved, then enable Research.")
            if (library.get(key) == o.copy(binding = binding.digest) && token == binding.grants.first().credentialVersion)
                return { id ->
                    if (resolveBinding(id).digest != binding.digest) throw ConfigurationException("Research binding changed. Apply again.")
                }
            val details = binding.summary + "\nMode: ${o.mode}. Topic page selection: ${o.interactive()}. " +
                "Depth: ${o.depth()}, pages: ${o.maxPages}, topic requests: ${o.maxCalls}." + "\n" + o.features().joinToString() +
                "\nResearch may send excerpts to the selected internal model. The local index keeps IDs, versions, hashed keywords and traversal progress, without bodies." +
                if (o.vision) "\nImage evidence will be sent to the selected vision model." else ""
            if (Messages.showOkCancelDialog(project, details, "Enable Confluence Research", "Enable", "Cancel",
                    Messages.getWarningIcon()) != Messages.OK) throw ConfigurationException("Settings unchanged.")
            return { id ->
                val final = resolveBinding(id)
                if (binding.grants.first().digest != final.grants.first().digest ||
                    final.grants.first().credentialVersion != id)
                    throw ConfigurationException("Confluence token or policy changed. Confirm the matching credential binding.")
                o.binding = final.digest
                save(o)
            }
        }
        return { save(o) }
    }

    private fun save(options: WikiOptions) {
        library.save(key,options)
        project.service<WikiService>().restart()
        updateStatus()
    }
}
