package ee.carlrobert.codegpt.agent.context

// A warm insert may evict only another warm entry. A foreground hit makes the entry hot.
internal class ProjectFactStore<T : Any>(
    private val capacity: Int = 256,
    private val byteLimit: Long = 8L * 1024 * 1024
) {
    private data class Item<T>(val value: T, val weight: Long, var warm: Boolean)

    private val entries = LinkedHashMap<String, Item<T>>(capacity, 0.75f, true)
    private var retained = 0L

    @Synchronized
    fun find(path: String): T? {
        val entry = entries[path] ?: return null
        entry.warm = false
        return entry.value
    }

    @Synchronized
    fun put(path: String, value: T, weight: Long, warm: Boolean): Boolean {
        if (weight !in 1..byteLimit || warm && entries[path]?.warm == false) return false
        discard(path)
        while (entries.size >= capacity || retained + weight > byteLimit) {
            val victim = entries.entries.firstOrNull { it.value.warm }
                ?: if (warm) return false else entries.entries.first()
            discard(victim.key)
        }
        retained += weight
        entries[path] = Item(value, weight, warm)
        return true
    }

    @Synchronized
    fun discard(path: String) {
        retained -= entries.remove(path)?.weight ?: 0L
    }

    @Synchronized
    fun clear() {
        entries.clear()
        retained = 0
    }

    @Synchronized
    fun usage(): Pair<Int, Long> = entries.size to retained
}
