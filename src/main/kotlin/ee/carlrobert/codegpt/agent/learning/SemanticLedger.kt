package ee.carlrobert.codegpt.agent.learning

import ee.carlrobert.codegpt.agent.context.ReviewMemory

internal enum class Confidence { TENTATIVE, SUPPORTED, STABLE, CONFLICT }

internal data class FactReport(val fact: JavaFact, val confidence: Confidence, val observations: Int, val prior: Finding?) {
    fun render(): String {
        val before = prior?.let { " (previously " + fact.copy(value = it).label + ")" }.orEmpty()
        return "$confidence | ${fact.subject} | ${fact.label}$before | observations: $observations"
    }
}

// Accessed under the ContinuousMemory monitor. Symbols are reconstructed only from a fresh source.
internal class SemanticLedger(private val rows: LinkedHashMap<String, String>, private val today: () -> Long) {
    private data class Record(
        val project: String, val file: String, val key: String, val stamp: String, val value: Finding,
        val prior: Finding?, val day: Long, val origins: List<String>, val observations: Int
    ) {
        val id get() = ReviewMemory.key(listOf(project, file, key))
        fun encode() = listOf(project, file, key, stamp, value.name, prior?.name ?: "-", day,
            origins.joinToString(","), observations).joinToString("|")

        fun report(fact: JavaFact): FactReport {
            val level = when {
                value == Finding.BOTH || prior != null && origins.size < 2 -> Confidence.CONFLICT
                origins.size >= 3 -> Confidence.STABLE
                origins.size == 2 -> Confidence.SUPPORTED
                else -> Confidence.TENTATIVE
            }
            return FactReport(fact, level, observations, prior)
        }
    }

    private val hash = Regex("[a-f0-9]{64}")
    private fun decode(id: String, raw: String): Record? {
        if (raw.length > 850) return null
        val fields = raw.split('|')
        if (fields.size !in 8..9 || !fields.take(4).all(hash::matches)) return null
        val value = Finding.entries.find { it.name == fields[4] } ?: return null
        val prior = if (fields[5] == "-") null else Finding.entries.find { it.name == fields[5] } ?: return null
        val day = fields[6].toLongOrNull() ?: return null
        val origins = fields[7].split(',')
        if (day !in (today() - 89)..today() || origins.size !in 1..8 ||
            origins.distinct().size != origins.size || !origins.all(hash::matches)) return null
        val count = if (fields.size == 8) origins.size else fields[8].toIntOrNull() ?: return null
        if (count !in 1..Int.MAX_VALUE || minOf(count, 8) != origins.size) return null
        return Record(fields[0], fields[1], fields[2], fields[3], value, prior, day, origins, count)
            .takeIf { it.id == id && it.prior != it.value }
    }

    fun prune() {
        rows.entries.removeIf { decode(it.key, it.value) == null }
    }

    private fun fileKey(grant: LearningGrant, file: ObservedFile) = ReviewMemory.key(listOf(grant.id, file.path))

    fun record(grant: LearningGrant, file: ObservedFile, origin: String) {
        val facts = file.facts ?: return
        val scope = fileKey(grant, file)
        val keys = facts.map { it.key }.toSet()
        rows.entries.removeIf { it.value.startsWith("${grant.project}|$scope|") &&
            it.value.split('|')[2] !in keys }
        for (fact in facts) {
            val id = ReviewMemory.key(listOf(grant.project, scope, fact.key))
            val old = rows[id]?.let { decode(id, it) }
            if (old != null && origin in old.origins) continue
            val same = old?.stamp == file.stamp && old.value == fact.value
            val previous = when {
                old == null -> null
                old.value != fact.value -> old.value
                same && old.origins.size >= 2 -> null
                else -> old.prior
            }
            val origins = if (same) (requireNotNull(old).origins + origin).takeLast(8) else listOf(origin)
            val count = if (same) requireNotNull(old).observations.coerceAtMost(Int.MAX_VALUE - 1) + 1 else 1
            rows.remove(id)
            rows[id] = Record(grant.project, scope, fact.key, file.stamp, fact.value, previous, today(), origins, count).encode()
        }
        val own = rows.filterValues { it.startsWith(grant.project + "|") }.keys
        own.take((own.size - 512).coerceAtLeast(0)).forEach(rows::remove)
        while (rows.size > 4096) rows.remove(rows.keys.first())
    }

    fun contains(grant: LearningGrant, file: ObservedFile, anyRevision: Boolean): Boolean {
        val prefix = grant.project + "|" + fileKey(grant, file) + "|"
        return rows.any { (id, raw) ->
            raw.startsWith(prefix) && decode(id, raw)?.let { anyRevision || it.stamp == file.stamp } == true
        }
    }

    fun reports(grant: LearningGrant, file: ObservedFile): List<FactReport> {
        val scope = fileKey(grant, file)
        return file.facts.orEmpty().mapNotNull { fact ->
            val id = ReviewMemory.key(listOf(grant.project, scope, fact.key))
            rows[id]?.let { decode(id, it) }
                ?.takeIf { it.stamp == file.stamp && it.value == fact.value }?.report(fact)
        }
    }
}
