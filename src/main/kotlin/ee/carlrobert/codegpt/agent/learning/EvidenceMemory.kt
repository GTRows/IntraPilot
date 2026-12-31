package ee.carlrobert.codegpt.agent.learning

import ee.carlrobert.codegpt.agent.context.ReviewMemory
import ee.carlrobert.codegpt.agent.context.contextDigest
import ee.carlrobert.codegpt.agent.context.directRelative

internal data class SourceBinding(
    val subject: String, val relation: String, val value: String, val symbol: String,
    val terms: Set<String>
) {
    val key = ReviewMemory.key(listOf(subject, relation))
    val fingerprint = ReviewMemory.key(listOf(key, value, symbol))
    fun render() = "$symbol | $subject $relation $value"
}

internal data class EvidenceRow(
    val project: String, val grant: String, val root: String, val path: String, val stamp: String,
    val day: Long, val terms: Set<String>, val subjects: Set<String>, val bindings: Set<String>, val conflicts: Set<String>
) {
    val id = ReviewMemory.key(listOf(grant, path))
    fun encode(): String {
        val fields = listOf(project, grant, root, path, stamp, day.toString(), terms.joinToString(","),
            subjects.joinToString(","), bindings.joinToString(","), conflicts.joinToString(","))
        return (fields + ReviewMemory.key(fields)).joinToString("|")
    }
}

// All access is serialized by ContinuousMemory. Only fresh PSI can supply a display value.
internal class EvidenceMemory(private val today: () -> Long) {
    private val rows = linkedMapOf<String, EvidenceRow>()
    private val hash = Regex("[a-f0-9]{64}")

    fun prune() {
        val now = today()
        rows.values.removeIf { it.day !in (now - 89)..now }
    }

    fun forget(project: String) { rows.values.removeIf { it.project == project } }
    fun remove(row: EvidenceRow) { rows.remove(row.id, row) }

    fun snapshot(): Map<String, String> {
        prune()
        return rows.entries.mapIndexed { index, (id, row) ->
            index.toString().padStart(4, '0') + "-" + id to row.encode()
        }.toMap()
    }

    fun restore(saved: Map<String, String>) {
        rows.clear()
        if (saved.size > 1024) return
        for ((index, entry) in saved.toSortedMap().entries.withIndex()) {
            val (key, text) = entry
            if (!key.startsWith(index.toString().padStart(4, '0') + "-")) continue
            val id = key.drop(5)
            if (text.length > 32768) continue
            val fields = text.split('|')
            if (fields.size != 11 || fields.last() != ReviewMemory.key(fields.dropLast(1)) ||
                !listOf(0, 1, 4).all { hash.matches(fields[it]) } ||
                fields[2] != "." && !directRelative(fields[2]) || !directRelative(fields[3])) continue
            fun hashes(n: Int) = fields[n].split(',').filter { it.isNotEmpty() }.toSet()
            val row = EvidenceRow(fields[0], fields[1], fields[2], fields[3], fields[4],
                fields[5].toLongOrNull() ?: continue, hashes(6), hashes(7), hashes(8), hashes(9))
            if (row.id == id && row.terms.size <= 128 && row.subjects.size <= 32 && row.bindings.size <= 32 && row.conflicts.size <= 32 &&
                (row.terms + row.subjects + row.bindings + row.conflicts).all(hash::matches) && row.encode() == text) rows[id] = row
        }
        prune()
    }

    fun record(grant: LearningGrant, root: String, file: ObservedFile, facts: List<SourceBinding>) {
        prune()
        val conflicts = facts.groupBy { it.key }.filterValues { group -> group.map { it.value }.distinct().size > 1 }.keys
        val row = EvidenceRow(grant.project, grant.id, root, file.path, file.stamp, today(),
            facts.flatMap { it.terms }.distinct().take(128).mapTo(linkedSetOf(), ::contextDigest),
            facts.mapTo(linkedSetOf()) { it.key }, facts.mapTo(linkedSetOf()) { it.fingerprint }, conflicts)
        rows.remove(row.id)
        rows[row.id] = row
        rows.values.filter { it.project == grant.project }.dropLast(128).forEach(::remove)
        while (rows.size > 1024) rows.remove(rows.keys.first())
    }

    fun entries(grant: LearningGrant): List<EvidenceRow> {
        prune()
        return rows.values.filter { it.project == grant.project && it.grant == grant.id }
    }

    fun status(project: String): String {
        prune()
        val own = rows.values.filter { it.project == project }
        return "OBSERVED files: " + own.size + ". SOURCE_VERIFIED bindings at capture: " +
            own.sumOf { it.bindings.size } + ". Conflicting subjects: " + own.sumOf { it.conflicts.size } +
            ". Runtime and user confirmation are not inferred."
    }
}
