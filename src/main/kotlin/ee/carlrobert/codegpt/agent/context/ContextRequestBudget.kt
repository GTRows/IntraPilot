package ee.carlrobert.codegpt.agent.context

import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

internal class ContextRequestBudget {
    private var generation = 0L
    private val spent = mutableSetOf<ContextPurpose>()
    private var active: Job? = null

    private fun bucket(purpose: ContextPurpose) =
        if (purpose == ContextPurpose.EMBEDDINGS) purpose else ContextPurpose.LESSON

    @Synchronized fun ticket() = generation
    @Synchronized fun available(ticket: Long, purpose: ContextPurpose) =
        generation == ticket && active == null && bucket(purpose) !in spent

    fun cancel() {
        synchronized(this) { active }?.cancel()
    }

    fun nextTurn() {
        synchronized(this) {
            generation++
            spent.clear()
            active
        }?.cancel()
    }

    suspend fun <T> run(ticket: Long, purpose: ContextPurpose, operation: suspend () -> T?): T? = coroutineScope {
        val job = coroutineContext.job
        synchronized(this@ContextRequestBudget) {
            if (!available(ticket, purpose)) return@coroutineScope null
            spent += bucket(purpose)
            active = job
        }
        try {
            ensureActive()
            operation().also {
                ensureActive()
                check(ticket == this@ContextRequestBudget.ticket())
            }
        } finally {
            synchronized(this@ContextRequestBudget) { active = null }
        }
    }
}
