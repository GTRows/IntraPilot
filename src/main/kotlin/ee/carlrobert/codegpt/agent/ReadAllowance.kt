package ee.carlrobert.codegpt.agent

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class ReadAllowance(private val tokens: Int?) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ReadAllowance> {
        suspend fun current(): Int? = currentCoroutineContext()[Key]?.tokens

        fun perRead(context: Long?, output: Long?, used: Long, count: Int): Int? {
            if (context == null || count <= 0) return null
            val available = (context - (output ?: 0L)).coerceAtLeast(0L)
            return ((available - used).coerceAtLeast(0L) / count).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
}
