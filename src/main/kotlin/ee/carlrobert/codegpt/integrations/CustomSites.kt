package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.components.*
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.*
import com.intellij.util.ui.FormBuilder
import ee.carlrobert.codegpt.agent.clients.ConnectionPolicy
import ee.carlrobert.codegpt.credentials.CredentialsStore
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import kotlinx.coroutines.*
import java.net.URI
import java.util.UUID
import javax.swing.*

internal enum class SiteAuth { NONE, BEARER, FIGMA }

internal data class CustomSite(
    var id: String = "", var base: String = "", var auth: SiteAuth = SiteAuth.NONE,
    var allow: String = "", var deny: String = "", var instruction: String = ""
) {
    private fun paths(value: String) = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.also {
        require(value.length <= 2048 && (value.isBlank() || it.isNotEmpty()))
        it.forEach(::safePath)
    }

    private fun safePath(path: String) {
        require(path.length in 2..1024 && path.startsWith('/') &&
            path.drop(1).split('/').all { it.matches(Regex("[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,159}")) })
    }

    fun validate() {
        require(UUID.fromString(id).toString() == id)
        val uri = URI(base)
        require(base == "https://" + uri.host + uri.rawPath && uri.host.contains('.') &&
            uri.host.matches(Regex("[a-z0-9.-]+")) && uri.host.any(Char::isLetter) &&
            uri.host.split('.').all { it.isNotEmpty() && !it.startsWith('-') && !it.endsWith('-') })
        require(listOf("github.com","githubusercontent.com","gitlab.com","bitbucket.org","atlassian.com","atlassian.net")
            .none { uri.host == it || uri.host.endsWith(".$it") })
        if (uri.rawPath.isNotEmpty()) safePath(uri.rawPath)
        if (auth == SiteAuth.FIGMA) require(base == "https://api.figma.com/v1/files")
        paths(allow)
        paths(deny)
        require(instruction.length <= 1000)
    }

    fun key(project: String) = CredentialsStore.CredentialKey.InternalIntegration("SITE-$project-$id")

    fun target(link: String): URI {
        validate()
        require(link.length in 1..2048)
        val input = URI(link)
        val mapped = if (auth == SiteAuth.FIGMA && input.scheme == "https" && input.rawAuthority == "www.figma.com") {
            val key = requireNotNull(Regex("/(?:file|design)/([a-zA-Z0-9]{1,128})(?:/[^/]*)?")
                .matchEntire(input.rawPath)).groupValues[1]
            "$base/$key"
        } else link
        require(mapped.startsWith("$base/"))
        val path = mapped.removePrefix(base)
        safePath(path)
        fun matches(prefix: String) = path == prefix || path.startsWith("$prefix/")
        require(paths(allow).let { it.isEmpty() || it.any(::matches) } && paths(deny).none(::matches))
        return URI(mapped)
    }
}

internal data class SiteGrant(val site: CustomSite, val addresses: List<String>, val binding: String, val local: Boolean = false) {
    fun resolve(host: String): Array<java.net.InetAddress> {
        require(host == URI(site.base).host)
        return addresses.map { address ->
            val numbers = address.split('.').map { it.toInt().also { octet -> require(octet in 0..255) } }
            require(numbers.size == 4 && numbers.joinToString(".") == address)
            val ip = java.net.InetAddress.getByAddress(host, numbers.map(Int::toByte).toByteArray())
            require(!ip.isLoopbackAddress && !ip.isLinkLocalAddress && !ip.isMulticastAddress && numbers[0] in 1..223)
            ip
        }.toTypedArray()
    }

    companion object {
        fun parse(site: CustomSite, bytes: ByteArray): SiteGrant {
            site.validate()
            require(bytes.size in 1..65536)
            val root = IntegrationPolicy.mapper.readTree(bytes)
            require(root.fieldNames().asSequence().toSet() == setOf("version", "sites") &&
                root["version"].isInt && root["version"].intValue() == 1 && root["sites"].isArray)
            val grants = root["sites"].map { row ->
                require(row.fieldNames().asSequence().toSet() == setOf("baseUrl","auth","addresses","binding"))
                val base = requireNotNull(row["baseUrl"].textValue())
                val auth = SiteAuth.valueOf(requireNotNull(row["auth"].textValue()))
                val entry = site.copy(base = base, auth = auth)
                entry.validate()
                val binding = requireNotNull(row["binding"].textValue())
                require(if (auth == SiteAuth.NONE) binding.isEmpty() else UUID.fromString(binding).toString() == binding)
                require(row["addresses"].isArray && row["addresses"].size() in 1..16)
                SiteGrant(entry, row["addresses"].map { requireNotNull(it.textValue()) }, binding).also {
                    it.resolve(URI(base).host)
                }
            }
            require(grants.map { it.site.base }.distinct().size == grants.size)
            return grants.single { it.site == site }
        }
    }
}

@Service
@State(name = "IntraPilotReadSites", storages = [Storage("IntraPilotReadSites.xml", roamingType = RoamingType.DISABLED)])
internal class SiteLibrary : SimplePersistentStateComponent<SiteLibrary.Data>(Data()) {
    class Data : BaseState() {
        var entries by map<String,String>()
        var approvals by map<String,String>()
    }
    @Synchronized fun sites(key: String): List<CustomSite> = state.entries[key]?.let { json ->
        val sites = IntegrationPolicy.mapper.readValue(json, Array<CustomSite>::class.java).toList()
        sites.forEach { it.validate() }
        require(sites.distinctBy { it.base }.size == sites.size && sites.distinctBy { it.id }.size == sites.size)
        sites
    }.orEmpty()

    @Synchronized fun approved(key: String, site: CustomSite, binding: String): Boolean =
        state.approvals["$key/" + site.id] == fingerprint(IntegrationPolicy.mapper.writeValueAsString(site) + "|" + binding)

    @Synchronized fun approve(key: String, site: CustomSite, binding: String) {
        check(site in sites(key))
        state.approvals = state.approvals.toMutableMap().apply {
            put("$key/" + site.id, fingerprint(IntegrationPolicy.mapper.writeValueAsString(site) + "|" + binding))
        }
    }

    @Synchronized fun save(key: String, sites: List<CustomSite>) {
        val removed = sites(key) - sites.toSet()
        state.approvals = state.approvals.toMutableMap().apply {
            removed.forEach { remove("$key/" + it.id) }
        }
        state.entries = state.entries.toMutableMap().apply { put(key,IntegrationPolicy.mapper.writeValueAsString(sites)) }
    }
}

@Service(Service.Level.PROJECT)
internal class ReadSites(project: Project) {
    val key = project.locationHash
    fun sites() = service<SiteLibrary>().sites(key)
    fun save(sites: List<CustomSite>) = service<SiteLibrary>().save(key,sites)

    fun binding(site: CustomSite): String = if (site.auth == SiteAuth.NONE) ""
        else requireNotNull(CredentialsStore.bindingId(site.key(key)))

    fun approve(site: CustomSite, binding: String) {
        check(SitePolicy.managed() == null && binding(site) == binding)
        service<SiteLibrary>().approve(key,site,binding)
    }

    fun grant(site: CustomSite, prior: SiteGrant? = null, guard: () -> Unit,
              resolve: (String) -> List<java.net.InetAddress> = { java.net.InetAddress.getAllByName("$it.").toList() }): SiteGrant {
        guard()
        check(sites().single { it.id == site.id } == site)
        val binding = binding(site)
        val policy = SitePolicy.managed()
        if (policy != null) return SiteGrant.parse(site,policy).also { check(it.binding == binding) }
        check(service<SiteLibrary>().approved(key,site,binding))
        if (prior != null) return prior.also { check(it.local && it.site == site && it.binding == binding) }
        val host = URI(site.base).host
        guard()
        return SitePolicy.local(site,binding) { resolve(host) }
    }
}

internal object SitePolicy {
    fun managed(read: (String) -> ByteArray = ConnectionPolicy::readApprovalFile): ByteArray? {
        fun optional(file: String) = try { read(file) }
            catch (_: ee.carlrobert.codegpt.agent.clients.MissingConnectionApprovalFile) { null }
        val policy = optional("approved-read-sites.json")
        if (policy != null) return policy
        check(listOf("approved-connections.json","approved-integrations.json","approved-context-models.json",
            "require-managed-sites").all { optional(it) == null })
        return null
    }

    private fun publicAddress(ip: java.net.InetAddress): Boolean {
        if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress ||
            ip.isSiteLocalAddress || ip.isMulticastAddress) return false
        val bytes = ip.address.map { it.toInt() and 255 }
        if (bytes.size == 16) {
            val prefix = bytes[0] * 256 + bytes[1]
            val next = bytes[2] * 256 + bytes[3]
            return prefix in 0x2000..0x3fff && prefix != 0x2002 &&
                !(prefix == 0x2001 && (next < 0x0200 || next == 0x0db8)) &&
                !(prefix == 0x3fff && next <= 0x0fff)
        }
        val (first, second, third) = bytes
        return first in 1..223 && !(first == 100 && second in 64..127) &&
            !(first == 198 && second in 18..19) &&
            "$first.$second.$third" !in setOf("192.0.0","192.0.2","192.31.196","192.52.193",
                "192.88.99","192.175.48","198.51.100","203.0.113")
    }

    fun local(site: CustomSite, binding: String, resolve: () -> List<java.net.InetAddress>): SiteGrant {
        site.validate()
        val host = URI(site.base).host
        require(!host.endsWith(".local") && !host.endsWith(".localhost") &&
            host.split('.').last().matches(Regex("[a-z]{2,63}")))
        val all = resolve()
        require(all.size in 1..32 && all.all(::publicAddress))
        val pins = all.filterIsInstance<java.net.Inet4Address>().map { it.hostAddress }.distinct()
        require(pins.isNotEmpty())
        return SiteGrant(site,pins,binding,true).also { it.resolve(host) }
    }
}

internal class SiteEditor(private val project: Project) {
    private val store = project.service<ReadSites>()
    private val tabs = JBTabbedPane()
    private val rows = mutableListOf<Row>()
    private var original = emptyList<CustomSite>()
    private val accessMode = JBLabel()
    val panel = FormBuilder.createFormBuilder()
        .addComponent(accessMode)
        .addComponent(JPanel().apply {
            add(JButton("Add site").apply { addActionListener { addRow(CustomSite(id = UUID.randomUUID().toString())) } })
            add(JButton("Review site access").apply { addActionListener { review() } })
            add(JButton("Remove site").apply { addActionListener {
                val index = tabs.selectedIndex
                if (index >= 0) {
                    rows.removeAt(index).password.text = ""
                    tabs.removeTabAt(index)
                }
            } })
        }).addComponent(tabs).addComponentFillVertically(JPanel(),0).panel

    private fun review() {
        val row = rows.getOrNull(tabs.selectedIndex) ?: return
        fun inform(text: String) = com.intellij.openapi.ui.Messages.showInfoMessage(project,text,"Site Access")
        if (modified()) return inform("Apply the site settings first.")
        val site = row.site
        val binding = runCatching { store.binding(site) }.getOrNull()
            ?: return inform("Save a token for the selected authentication type.")
        val policy = try { SitePolicy.managed() } catch (_: Exception) {
            return inform("Managed access required. Ask the administrator to install a readable approved-read-sites.json file.")
        }
        if (policy != null) {
            val entry = runCatching { SiteGrant.parse(site,policy) }.getOrNull()
                ?: return inform("No matching managed site. Check the exact HTTPS base, authentication type, address pins and policy format.")
            return inform(if (entry.binding == binding) "Managed site approved." else "Ask the administrator to approve the current binding ID.")
        }
        if (com.intellij.openapi.ui.Messages.showOkCancelDialog(project,
                "Approve HTTPS GET and DNS for " + site.base + " in this project?\nAuthentication: " + site.auth +
                "\nAllowed prefixes: " + site.allow.ifEmpty { "all under this base" } +
                "\nExcluded: " + site.deny.ifEmpty { "none" } +
                "\nOnly approve if you administer this installation. Each request still requires confirmation.",
                "Approve Read-Only Site", "Approve", "Cancel", com.intellij.openapi.ui.Messages.getWarningIcon()) == 0) {
            try { store.approve(site,binding) } catch (_: Exception) { return inform("Settings or policy changed. Review access again.") }
            inform("Approved for this project. Use Read approved site in Chat or Agent.")
        }
    }

    private class Row(val site: CustomSite) {
        val base = JBTextField(site.base, 32)
        val auth = JComboBox(SiteAuth.entries.toTypedArray()).apply { selectedItem = site.auth }
        val allow = JBTextField(site.allow)
        val deny = JBTextField(site.deny)
        val instruction = JBTextArea(site.instruction, 3, 30)
        val password = JBPasswordField()
        val binding = JBTextField().apply { isEditable = false }
        val panel = FormBuilder.createFormBuilder()
            .addLabeledComponent("HTTPS base including path prefix",base)
            .addLabeledComponent("Authentication",auth)
            .addLabeledComponent("New token (leave blank to keep)",password)
            .addLabeledComponent("Saved binding ID",binding)
            .addLabeledComponent("Allow relative paths",allow)
            .addLabeledComponent("Exclude relative paths",deny)
            .addComponent(JLabel("Use comma-separated prefixes such as /docs,/help. Exclusions win."))
            .addLabeledComponent("Instructions for the internal model",JBScrollPane(instruction)).panel
        fun value() = CustomSite(site.id,base.text.trim().trimEnd('/'),auth.selectedItem as SiteAuth,
            allow.text.trim(),deny.text.trim(),instruction.text.trim())
    }

    private fun addRow(site: CustomSite) {
        val row = Row(site)
        rows.add(row)
        tabs.addTab(site.base.ifEmpty { "New site" },row.panel)
        tabs.selectedIndex = rows.lastIndex
        if (site.auth != SiteAuth.NONE) row.binding.text = CredentialsStore.bindingId(site.key(store.key)).orEmpty()
    }

    fun dispose() {
        rows.forEach { it.password.text = "" }
        rows.clear()
        tabs.removeAll()
    }

    fun reset() {
        dispose()
        accessMode.text = try {
            if (SitePolicy.managed() == null) "HTTPS GET only. Apply first, then review and approve each saved site."
            else "Managed installation. Review site access to check the administrator grant and binding ID."
        } catch (_: Exception) {
            "Access blocked. Ask the administrator to check approved-read-sites.json."
        }
        original = store.sites()
        original.forEach(::addRow)
    }

    fun modified() = rows.map { it.value() } != original || rows.any { it.password.document.length > 0 }

    fun validate() {
        val sites = rows.map { it.value() }
        if (sites.distinctBy { it.base }.size != sites.size) throw ConfigurationException("Duplicate HTTPS base.")
        rows.forEach { row ->
            val value = row.value()
            try {
                value.validate()
                CredentialsStore.getCredential(row.site.key(store.key))?.let { old ->
                    require(old !in value.toString())
                }
                val chars = row.password.password
                try {
                    if (chars.isNotEmpty()) require(value.auth != SiteAuth.NONE && chars.size in 8..4096 &&
                        chars.all { it in '!'..'~' } && !value.toString().contains(String(chars)))
                    else if (value.auth != SiteAuth.NONE) require(value.base == row.site.base && value.auth == row.site.auth)
                } finally { chars.fill('\u0000') }
            } catch (_: Exception) {
                throw ConfigurationException("Check HTTPS base, path filters and authentication. Enter a new token for a changed authenticated site.")
            }
        }
    }

    fun save() {
        if (!modified()) return
        val sites = rows.map { it.value() }
        rows.forEach { row ->
            val chars = row.password.password
            try {
                if (chars.isNotEmpty()) CredentialsStore.setCredential(row.site.key(store.key),String(chars))
            } finally { chars.fill('\u0000') }
        }
        original.filter { old -> sites.none { it.id == old.id && it.auth != SiteAuth.NONE } }.forEach {
            CredentialsStore.setCredential(it.key(store.key),null)
        }
        store.save(sites)
    }
}

internal class SitePreview(private val project: Project) : DialogWrapper(project) {
    private val store = project.service<ReadSites>()
    private val snapshot = store.sites()
    private val site = JComboBox(snapshot.map { it.base }.toTypedArray())
    private val link = JBTextField(42)
    private val preview = JBTextArea(12,52).apply { isEditable = false; lineWrap = true }
    private val tasks = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    var reference = ""
        private set

    init {
        title = "Read an Approved Site"
        init()
        setOKButtonText("Attach excerpt")
        isOKActionEnabled = false
        site.addActionListener { clearPreview() }
        link.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(event: javax.swing.event.DocumentEvent) = clearPreview()
        })
    }

    private fun clearPreview() {
        job?.cancel()
        reference = ""
        preview.text = ""
        isOKActionEnabled = false
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent("Approved site",site)
        .addLabeledComponent("Link",link)
        .addComponent(JButton("Preview GET").apply { addActionListener { fetch() } })
        .addComponent(JBScrollPane(preview)).panel

    private fun fetch() {
        clearPreview()
        val selected = snapshot.getOrNull(site.selectedIndex) ?: return
        val input = link.text.trim()
        val target = runCatching { selected.target(input) }.getOrNull()
        if (target == null) {
            preview.text = "Link outside this site's scope. Use a permitted path without query parameters."
            return
        }
        if (com.intellij.openapi.ui.Messages.showOkCancelDialog(project,
            "GET $target\nAuthentication: " + selected.auth + "\nOnly this request will be sent to the site.",
            "Read HTTPS Site", "Read", "Cancel", com.intellij.openapi.ui.Messages.getQuestionIcon()) != 0) return
        preview.text = "Reading..."
        job = tasks.launch {
            val result = try {
                val access = ReviewAccess(project) { _, _ -> false }
                val current = currentCoroutineContext()
                fun guard() {
                    current.ensureActive()
                    access.recheck(AgentOperation.LINKS,target.toASCIIString())
                }
                val grant = store.grant(selected,guard = ::guard)
                IntegrationReader.siteRequest(grant,input,store.key) {
                    check(grant == store.grant(selected,grant,::guard))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            withContext(ee.carlrobert.codegpt.util.coroutines.EdtDispatchers.Current) {
                preview.text = result ?: "Read blocked or unavailable. Check project access, site approval, address pins and credential binding."
                reference = result.orEmpty()
                isOKActionEnabled = result != null
            }
        }
    }

    override fun dispose() {
        tasks.cancel()
        super.dispose()
    }
}
