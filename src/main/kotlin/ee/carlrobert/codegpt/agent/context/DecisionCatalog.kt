package ee.carlrobert.codegpt.agent.context

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.learning.LearningCoordinator
import ee.carlrobert.codegpt.agent.tools.searchVariants
import java.security.MessageDigest
import java.time.LocalDate
import java.util.HexFormat

internal data class DecisionKey(val root: String, val symbol: String, val mode: String, val contract: String) {
    fun valid(): Boolean {
        val token = Regex("[A-Za-z0-9_.-]+")
        return root.length <= 160 && (root == "." || directRelative(root) && root.split('/').all(token::matches)) &&
            symbol.matches(Regex("[A-Za-z0-9_.#-]{1,160}")) && mode.length <= 64 && contract.length <= 64 &&
            token.matches(mode) && token.matches(contract)
    }
}

internal data class DecisionRow(val trigger: String, val slug: String, val key: DecisionKey, val verified: LocalDate)
internal data class DecisionSnapshot(val epoch: Long, val revision: String, val rows: List<DecisionRow>, val generation: Long)
internal data class NoteBinding(val row: DecisionRow, val revision: String)

internal fun contextDigest(value: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

internal object ContextSelector {
    private val trigger = Regex("""[\p{L}\p{N}_.-]+(?: [\p{L}\p{N}_.-]+)*""")
    private val link = Regex("""\[([A-Za-z0-9_.#-]{1,160})]\(([a-z][a-z0-9-]{0,47})\.md\)""")
    private val applies = Regex("""root=([^;]{1,160}); mode=([^;]{1,64}); contract=([^;]{1,64})""")
    private val reserved = Regex("index|con|prn|aux|nul|(?:com|lpt)[0-9]")
    private const val HEADER = "| Trigger | Note | Applies to | Last verified |"

    fun validSlug(value: String) = value.matches(Regex("[a-z][a-z0-9-]{0,47}")) && !reserved.matches(value)
    fun validTrigger(value: String) = value.length in 1..120 && trigger.matches(value)

    fun parse(text: String): List<DecisionRow>? {
        if (text.toByteArray().size > 65536 || '\u0000' in text) return null
        val lines = text.trimEnd().lines()
        if (lines.filter { it.startsWith("Decision catalog ") } != listOf("Decision catalog v1")) return null
        val start = lines.indexOf(HEADER)
        if (start < 1 || lines.getOrNull(start + 1) != "|---|---|---|---|" || lines.size - start - 2 > 256 ||
            lines.take(start).any { it.trimStart().startsWith('|') }) return null
        val rows = mutableListOf<DecisionRow>()
        val slugs = mutableSetOf<String>()
        val topics = mutableSetOf<Pair<DecisionKey, String>>()
        for (line in lines.drop(start + 2)) {
            if (!line.startsWith('|') || !line.endsWith('|') || line.length > 768) return null
            val cells = line.drop(1).dropLast(1).split('|').map(String::trim)
            if (cells.size != 4 || !validTrigger(cells[0])) return null
            val (symbol, slug) = link.matchEntire(cells[1])?.destructured ?: return null
            val (root, mode, contract) = applies.matchEntire(cells[2])?.destructured ?: return null
            val key = DecisionKey(root, symbol, mode, contract)
            if (!key.valid() || reserved.matches(slug) || !slugs.add(slug) ||
                !topics.add(key to cells[0].lowercase())) return null
            if (!cells[3].matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))) return null
            val date = checkContext { LocalDate.parse(cells[3]) } ?: return null
            rows += DecisionRow(cells[0], slug, key, date)
        }
        return rows
    }

    // One shared word can flag a conflicting lesson, but cannot anchor a longer query by itself.
    fun discover(rows: List<DecisionRow>, key: DecisionKey, terms: String): List<DecisionRow> {
        val candidates = select(rows, key, terms)
        if (candidates.isEmpty() || ' ' !in terms) return candidates
        val words = terms.lowercase().split(' ').toSet()
        return if (candidates.any { it.trigger.lowercase().split(' ').containsAll(words) }) candidates else emptyList()
    }

    fun alternatives(rows: List<DecisionRow>, key: DecisionKey, terms: String, dictionary: String): List<String> {
        if (!key.valid() || !validTrigger(terms) || discover(rows, key, terms).isNotEmpty()) return emptyList()
        if (dictionary.take(8192).lineSequence().take(100).count {
                '=' in it && it.substringBefore('=').trim().equals(terms, true)
            } != 1) return emptyList()
        return searchVariants(dictionary, terms, false).filter { discover(rows, key, it).isNotEmpty() }
    }

    // A second topic in the same scope is a possible conflict, never a recency tie-break.
    fun select(rows: List<DecisionRow>, key: DecisionKey, terms: String): List<DecisionRow> {
        if (!key.valid() || !validTrigger(terms)) return emptyList()
        val words = terms.lowercase().split(' ').toSet()
        return rows.filter { it.key == key }
            .map { row -> row to row.trigger.lowercase().split(' ').toSet().count(words::contains) }
            .filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
    }
}

@Service(Service.Level.PROJECT)
internal class DecisionCatalog(private val project: Project) {
    private var generation = 0L
    private var current: DecisionSnapshot? = null
    private val confirmations = mutableMapOf<String, NoteBinding>()
    private var reason = "No approved index loaded."
    private val pending = mutableSetOf<DecisionKey>()

    fun load(text: String, epoch: Long) {
        val rows = ContextSelector.parse(text)
        val digest = contextDigest(text)
        synchronized(this) {
            if (current?.epoch == epoch && current?.revision == digest) return
            generation++
            confirmations.clear()
            current = rows?.let { DecisionSnapshot(epoch, digest, it, generation) }
            reason = if (rows == null) "Index incomplete, ambiguous or unsupported. Verify manually."
                else "Validated index structure. Notes require a current review."
        }
    }

    @Synchronized fun snapshot(epoch: Long): DecisionSnapshot? = current?.takeIf { it.epoch == epoch }

    @Synchronized fun eligible(snapshot: DecisionSnapshot, key: DecisionKey) =
        current === snapshot && key !in pending

    @Synchronized fun confirm(snapshot: DecisionSnapshot, binding: NoteBinding): Boolean {
        if (current !== snapshot || binding.row !in snapshot.rows) return false
        pending.remove(binding.row.key)
        confirmations[binding.row.slug] = binding
        return true
    }

    @Synchronized fun reviewed(snapshot: DecisionSnapshot, binding: NoteBinding): Boolean =
        current === snapshot && binding.row.key !in pending && confirmations[binding.row.slug] == binding

    @Synchronized fun withhold(key: DecisionKey) {
        confirmations.entries.removeIf { it.value.row.key == key }
        if (pending.size >= 256) pending.clear()
        pending += key
        generation++
        current = current?.copy(generation = generation)
        reason = "Promotion or withdrawal pending. Recheck the exact pair before reuse."
    }

    @Synchronized fun status(): String =
        "$reason Rows: ${current?.rows?.size ?: 0}. Reviewed: ${confirmations.size}. Withheld: ${pending.size}."

    @Synchronized fun dropRows() {
        current = null
        confirmations.clear()
        reason = "Index stale or unavailable."
    }

    fun invalidate() {
        synchronized(this) {
            generation++
            current = current?.copy(generation = generation)
            confirmations.clear()
            reason = "Source changed. Revalidate affected evidence."
        }
        if (!project.isDisposed) project.getServiceIfCreated(LearningCoordinator::class.java)?.invalidateSources()
    }

    fun clear() {
        synchronized(this) {
            dropRows()
            pending.clear()
            reason = "Catalog cleared."
        }
        if (!project.isDisposed) {
            project.getServiceIfCreated(LearningCoordinator::class.java)?.clear()
            project.getServiceIfCreated(LessonPromotion::class.java)?.revoke()
        }
    }
}
