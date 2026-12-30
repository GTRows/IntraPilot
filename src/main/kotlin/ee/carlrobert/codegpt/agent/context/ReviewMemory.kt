package ee.carlrobert.codegpt.agent.context

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import java.time.LocalDate
import java.time.ZoneOffset

@Service(Service.Level.PROJECT)
@State(name = "IntraPilotReviewedRecall", storages = [Storage(StoragePathMacros.CACHE_FILE)])
internal class ReviewMemory : PersistentStateComponent<ReviewMemory.Records> {
    class Records {
        var version = 1
        var entries = linkedMapOf<String, String>()
    }

    companion object {
        private const val LIMIT = 128
        private val digest = Regex("[a-f0-9]{64}")
        fun key(fields: List<String>) = contextDigest(fields.joinToString("") { it.length.toString() + ":" + it })
        private fun fingerprint(row: DecisionRow) = with(row) {
            ReviewMemory.key(listOf(key.root, key.symbol, key.mode, key.contract, trigger, slug, verified.toString()))
        }
        private fun today() = LocalDate.now(ZoneOffset.UTC).toEpochDay()
    }

    private val entries = linkedMapOf<String, String>()

    private fun prune(day: Long) {
        entries.entries.removeIf { (id, data) ->
            if (!digest.matches(id) || data.length > 220) return@removeIf true
            val fields = data.split(':')
            fields.size != 4 || fields[0].toLongOrNull()?.let { it in (day - 29)..day } != true ||
                fields.drop(1).any { !digest.matches(it) }
        }
    }

    @Synchronized override fun getState(): Records {
        prune(today())
        return Records().also { it.entries.putAll(entries) }
    }

    @Synchronized override fun loadState(state: Records) {
        entries.clear()
        if (state.version == 1 && state.entries.size <= LIMIT) entries.putAll(state.entries)
        prune(today())
    }

    @Synchronized fun remember(id: String, snapshot: DecisionSnapshot, binding: NoteBinding): Boolean {
        prune(today())
        if (!digest.matches(id) || !digest.matches(snapshot.revision) || !digest.matches(binding.revision) ||
            binding.row !in snapshot.rows || id !in entries && entries.size >= LIMIT) return false
        entries[id] = listOf(today(), fingerprint(binding.row), snapshot.revision, binding.revision).joinToString(":")
        return true
    }

    @Synchronized fun hint(id: String, snapshot: DecisionSnapshot, scope: DecisionKey): DecisionRow? {
        prune(today())
        val fields = entries[id]?.split(':') ?: return null
        if (fields[2] != snapshot.revision) return null
        return snapshot.rows.singleOrNull { it.key == scope && fingerprint(it) == fields[1] }
    }

    @Synchronized fun matches(id: String, snapshot: DecisionSnapshot, binding: NoteBinding): Boolean =
        hint(id, snapshot, binding.row.key) == binding.row && entries[id]?.substringAfterLast(':') == binding.revision

    @Synchronized fun forget(row: DecisionRow) {
        val match = fingerprint(row)
        entries.entries.removeIf { it.value.split(':')[1] == match }
    }

    @Synchronized fun clear() = entries.clear()
}
