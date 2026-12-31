package ee.carlrobert.codegpt.agent.learning

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import ee.carlrobert.codegpt.agent.context.CompanionRanking
import ee.carlrobert.codegpt.agent.context.ContextScope
import ee.carlrobert.codegpt.agent.context.ReviewMemory
import ee.carlrobert.codegpt.agent.context.directRelative
import java.time.LocalDate
import java.time.ZoneOffset

internal data class LearningGrant(
    val project: String, val folder: String, val roots: Set<String>, val boundary: String, val model: String,
    val semantic: Boolean = false, val warm: Boolean = false, val serve: Boolean = false,
    val recall: Boolean = false, val evidence: Boolean = false
) {
    val storedFolder = if (evidence) "06:$folder" else if (semantic) "~$folder" else folder
    val id = ReviewMemory.key(listOf(project, storedFolder, boundary, model) + roots.sorted())
    fun selection() = ContextScope(folder, roots, warm = warm, catalog = true, serve = serve, learn = true, recall = recall,
        continuous = true, modelRank = model != "-", semantic = semantic, evidence = evidence)
}

internal data class ContextApproval(
    val project: String, val scope: ContextScope, val known: Set<String>, val boundary: String, val model: String
) {
    val learning = if (scope.continuous) LearningGrant(project, scope.folder, scope.roots, boundary, model,
        scope.semantic, scope.warm, scope.serve, scope.recall, scope.evidence) else null

    fun encode(): String {
        val flags = with(scope) {
            listOf(warm, catalog, serve, learn, recall, background, continuous, modelRank, semantic)
                .joinToString("") { if (it) "1" else "0" }
        }
        val fields = mutableListOf(if (scope.evidence) "v3" else "v2", scope.folder, boundary, model, flags)
        for (root in known.sorted()) fields += (if (root in scope.roots) "+" else "-") + root
        fields += ReviewMemory.key(listOf(project) + fields)
        return fields.joinToString("|")
    }
}

internal data class ObservedFile(val path: String, val stamp: String, val facts: List<JavaFact>? = null)
internal data class LearnedFile(val file: ObservedFile, val count: Int, val preferred: Boolean)

@Service
@State(name = "IntraPilotContinuousMemory", storages = [Storage("IntraPilotContinuousMemory.xml",
    roamingType = RoamingType.DISABLED)])
internal class ContinuousMemory : PersistentStateComponent<ContinuousMemory.Records> {
    class Records {
        var version = 1
        var grants = linkedMapOf<String, String>()
        var localScopes = linkedMapOf<String, String>()
        var invalidScopes = mutableListOf<String>()
        var pairs = linkedMapOf<String, String>()
        var facts = linkedMapOf<String, String>()
        var evidence = linkedMapOf<String, String>()
        var attempts = linkedMapOf<String, String>()
    }

    private val data = Records()
    private val evidence = EvidenceMemory(::day)
    private val semantic = SemanticLedger(data.facts, ::day)
    private val hash = Regex("[a-f0-9]{64}")
    private fun day() = LocalDate.now(ZoneOffset.UTC).toEpochDay()

    private val approvals = mutableMapOf<String, ContextApproval>()

    private fun grant(project: String, text: String): ContextApproval? {
        if (!hash.matches(project)) return null
        val fields = text.split('|')
        if (fields.first() !in setOf("v2", "v3")) {
            if (fields.size < 4 || !hash.matches(fields[1]) || fields[2] != "-" && !hash.matches(fields[2])) return null
            val roots = fields.drop(3).toSet()
            if (roots.size != fields.size - 3 || !roots.all(::safeRoot)) return null
            val legacy = LearningGrant(project, fields[0].removePrefix("~"), roots, fields[1], fields[2],
                fields[0].startsWith("~"))
            return ContextApproval(project, legacy.selection(), roots, legacy.boundary, legacy.model)
                .takeIf { it.scope.valid(roots) }
        }
        if (fields.size < 6 || !hash.matches(fields[2]) || fields[3] != "-" && !hash.matches(fields[3]) ||
            fields.last() != ReviewMemory.key(listOf(project) + fields.dropLast(1))) return null
        val flags = fields[4]
        if (flags.length != 9 || flags.any { it != '0' && it != '1' }) return null
        val roots = linkedSetOf<String>()
        val known = linkedSetOf<String>()
        for (item in fields.subList(5, fields.lastIndex)) {
            val path = item.drop(1)
            if (!safeRoot(path) || !known.add(path)) return null
            when (item.first()) {
                '+' -> roots.add(path)
                '-' -> Unit
                else -> return null
            }
        }
        val scope = ContextScope(fields[1], roots, warm = flags[0] == '1', catalog = flags[1] == '1',
            serve = flags[2] == '1', learn = flags[3] == '1', recall = flags[4] == '1',
            background = flags[5] == '1', continuous = flags[6] == '1', modelRank = flags[7] == '1',
            semantic = flags[8] == '1', evidence = fields.first() == "v3")
        if (!scope.valid(known) || scope.modelRank != (fields[3] != "-")) return null
        return ContextApproval(project, scope, known, fields[2], fields[3])
    }

    private fun safeRoot(value: String) = value == "." || safePath(value)

    private fun safePath(value: String) = directRelative(value) &&
        value.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }

    @Synchronized fun invalid(project: String) = project in data.invalidScopes
    @Synchronized fun saved(project: String) = approvals[project]
    @Synchronized fun current(project: String) = approvals[project]?.learning

    fun authorize(value: LearningGrant) =
        save(ContextApproval(value.project, value.selection(), value.roots, value.boundary, value.model))

    @Synchronized fun save(value: ContextApproval): Boolean {
        val encoded = value.encode()
        val verified = grant(value.project, encoded) ?: return false
        if (verified != value) return false
        if (value.scope.continuous && value.project !in data.grants && data.grants.size >= 32) return false
        disable(value.project)
        val target = if (value.scope.continuous) data.grants else data.localScopes
        target[value.project] = encoded
        approvals[value.project] = verified
        return true
    }

    @Synchronized fun disable(project: String) {
        data.invalidScopes.remove(project)
        approvals.remove(project)
        data.grants.remove(project)
        data.localScopes.remove(project)
    }

    @Synchronized fun forget(project: String) {
        disable(project)
        evidence.forget(project)
        data.facts.entries.removeIf { it.value.startsWith("$project|") }
        data.pairs.entries.removeIf { it.value.startsWith("$project|") }
    }

    @Synchronized fun remember(grant: LearningGrant, root: String, file: ObservedFile, bindings: List<SourceBinding>): Boolean {
        val saved = saved(grant.project) ?: return false
        if (!grant.evidence || saved.learning != grant || !safePath(file.path) || !file.path.endsWith(".java") ||
            !hash.matches(file.stamp) || saved.scope.owner(file.path, saved.known) != root || bindings.size > 32) return false
        evidence.record(grant, root, file, bindings)
        return true
    }

    @Synchronized fun sources(grant: LearningGrant): List<EvidenceRow> =
        if (grant.evidence && current(grant.project) == grant) evidence.entries(grant) else emptyList()

    @Synchronized fun discard(row: EvidenceRow) = evidence.remove(row)
    @Synchronized fun evidenceStatus(project: String) = evidence.status(project)

    @Synchronized fun count(project: String): Int {
        prune()
        return data.pairs.values.count { it.startsWith("$project|") }
    }

    @Synchronized fun hasFacts(grant: LearningGrant, file: ObservedFile, anyRevision: Boolean = false): Boolean =
        grant.semantic && current(grant.project) == grant && semantic.contains(grant, file, anyRevision)

    @Synchronized fun reports(grant: LearningGrant, file: ObservedFile): List<FactReport> =
        if (grant.semantic && current(grant.project) == grant) semantic.reports(grant, file) else emptyList()

    @Synchronized fun factCount(project: String): Int {
        semantic.prune()
        return data.facts.values.count { it.startsWith("$project|") }
    }

    @Synchronized fun reserve(value: LearningGrant): Boolean {
        if (value.model == "-" || current(value.project) != value) return false
        val today = day()
        data.attempts.entries.removeIf { it.value.substringBefore('|').toLongOrNull()?.let { date -> date < today } == true }
        if (value.project !in data.attempts && data.attempts.size >= 512) return false
        val old = data.attempts[value.project]
        val last = old?.substringBefore('|')?.toLongOrNull()
        if (old != null && (last == null || last > today)) return false
        val used = if (last == today) old.substringAfter('|').toIntOrNull() ?: return false else 0
        if (used !in 0..11) return false
        data.attempts[value.project] = "$today|" + (used + 1)
        return true
    }

    private fun validPair(id: String, text: String): Boolean {
        if (!hash.matches(id)) return false
        val f = text.split('|')
        if (f.size != 10 || !listOf(0, 1, 3, 5).all { hash.matches(f[it]) } ||
            !safePath(f[2]) || !safePath(f[4]) || f[2] >= f[4]) return false
        val origins = f[9].split(',')
        if (origins.size !in 1..8 || origins.distinct().size != origins.size || !origins.all(hash::matches)) return false
        val last = f[6].toLongOrNull() ?: return false
        val hits = f[7].toIntOrNull() ?: return false
        return last in (day() - 89)..day() && hits in 1..999 && f[8] in setOf("0", "1") &&
            id == ReviewMemory.key(listOf(f[1], f[2], f[4]))
    }

    private fun prune() {
        data.pairs.entries.removeIf { !validPair(it.key, it.value) }
    }

    @Synchronized fun record(
        value: LearningGrant, files: List<ObservedFile>, origin: String, preferred: Int?
    ): Boolean {
        if (current(value.project) != value || files.size !in 1..6 || !hash.matches(origin) ||
            files.size == 1 && files.single().facts == null ||
            files.any { file -> file.facts?.let { facts ->
                !value.semantic || !file.path.endsWith(".java") || facts.size > 32 ||
                    facts.distinctBy { it.key }.size != facts.size
            } == true } ||
            files.distinctBy { it.path }.size != files.size ||
            files.any { !safePath(it.path) || !hash.matches(it.stamp) } ||
            preferred != null && preferred !in 1 until files.size) return false
        val selection = value.selection()
        val root = selection.owner(files.first().path, value.roots) ?: return false
        if (files.any { selection.owner(it.path, value.roots) != root }) return false
        prune()
        if (value.semantic) {
            semantic.prune()
            files.forEach { semantic.record(value, it, origin) }
        }
        for (i in 1 until files.size) {
            val (left, right) = listOf(files.first(), files[i]).sortedBy { it.path }
            val id = ReviewMemory.key(listOf(value.id, left.path, right.path))
            val previous = data.pairs[id]?.split('|')?.takeIf { it[3] == left.stamp && it[5] == right.stamp }
            val recent = previous?.get(9)?.split(',').orEmpty()
            if (origin in recent) continue
            val hits = ((previous?.get(7)?.toInt() ?: 0) + 1).coerceAtMost(999)
            val vote = if (preferred == i) 1 else 0
            data.pairs.remove(id)
            data.pairs[id] = listOf(value.project, value.id, left.path, left.stamp, right.path, right.stamp,
                day(), hits, vote, (recent + origin).takeLast(8).joinToString(",")).joinToString("|")
        }
        val own = data.pairs.filterValues { it.startsWith(value.project + "|") }.keys
        own.take((own.size - 256).coerceAtLeast(0)).forEach(data.pairs::remove)
        while (data.pairs.size > 2048) data.pairs.remove(data.pairs.keys.first())
        return true
    }

    @Synchronized fun related(
        value: LearningGrant, anchor: ObservedFile, candidates: Set<String>? = null
    ): List<LearnedFile> {
        if (current(value.project) != value) return emptyList()
        prune()
        return data.pairs.values.asSequence().filter { it.startsWith(value.project + "|" + value.id + "|") }
            .mapNotNull { text ->
                val f = text.split('|')
                val other = when (anchor) {
                    ObservedFile(f[2], f[3]) -> ObservedFile(f[4], f[5])
                    ObservedFile(f[4], f[5]) -> ObservedFile(f[2], f[3])
                    else -> return@mapNotNull null
                }
                if (candidates != null && other.path !in candidates) return@mapNotNull null
                LearnedFile(other, f[7].toInt(), f[8] == "1")
            }.sortedWith(compareByDescending<LearnedFile> { it.count }.thenByDescending { it.preferred }
                .thenBy { it.file.path }).take(6).toList()
    }

    @Synchronized fun pattern(
        value: LearningGrant, anchor: String, candidates: List<String>
    ): List<Pair<ObservedFile, ObservedFile>> {
        if (current(value.project) != value || candidates.size !in 2..5) return emptyList()
        val role = CompanionRanking.role(anchor)
        if (role == "other") return emptyList()
        val scope = value.selection()
        val root = scope.owner(anchor, value.roots) ?: return emptyList()
        val eligible = candidates.filter { scope.owner(it, value.roots) == root }.map { CompanionRanking.role(it) }
        prune()
        val examples = mutableMapOf<String, MutableList<Pair<ObservedFile, ObservedFile>>>()
        for (text in data.pairs.values) {
            if (!text.startsWith(value.project + "|" + value.id + "|")) continue
            val f = text.split('|')
            if (f[7].toInt() < 2 || f[2] == anchor || f[4] == anchor ||
                listOf(f[2], f[4]).any { it in candidates || scope.owner(it, value.roots) != root }) continue
            val left = ObservedFile(f[2], f[3])
            val right = ObservedFile(f[4], f[5])
            val pair = if (CompanionRanking.role(left.path) == role) left to right else right to left
            val target = CompanionRanking.role(pair.second.path)
            if (CompanionRanking.role(pair.first.path) != role || target == role ||
                target == "other" || target !in eligible) continue
            val group = examples.getOrPut(target) { mutableListOf() }
            if (group.none { it.first == pair.first || it.second == pair.second }) group += pair
        }
        return examples.values.singleOrNull { it.size >= 2 }?.takeLast(2).orEmpty()
    }

    @Synchronized override fun getState(): Records {
        prune()
        semantic.prune()
        return Records().also {
            it.evidence.putAll(evidence.snapshot())
            it.facts.putAll(data.facts)
            it.grants.putAll(data.grants)
            it.localScopes.putAll(data.localScopes)
            it.invalidScopes.addAll(data.invalidScopes)
            it.pairs.putAll(data.pairs)
            it.attempts.putAll(data.attempts)
        }
    }

    @Synchronized override fun loadState(state: Records) {
        data.facts.clear()
        evidence.restore(emptyMap())
        approvals.clear()
        data.invalidScopes = (state.invalidScopes + state.grants.keys + state.localScopes.keys)
            .filter(hash::matches).distinct().toMutableList()
        data.grants.clear()
        data.localScopes.clear()
        data.pairs.clear()
        data.attempts.clear()
        if (state.version != 1 || state.grants.size > 32 || state.pairs.size > 2048 || state.attempts.size > 512) return
        evidence.restore(state.evidence)
        if (state.facts.size <= 4096) {
            data.facts.putAll(state.facts)
            semantic.prune()
        }
        fun load(records: Map<String, String>, continuous: Boolean) {
            for ((project, text) in records) {
                if (project in state.invalidScopes || project in state.grants && project in state.localScopes) continue
                val approval = grant(project, text) ?: continue
                if (approval.scope.continuous == continuous) save(approval)
            }
        }
        load(state.grants, true)
        load(state.localScopes, false)
        state.pairs.forEach { (id, text) -> if (validPair(id, text)) data.pairs[id] = text }
        state.attempts.forEach { (project, text) -> if (hash.matches(project)) data.attempts[project] = text.take(64) }
    }
}
