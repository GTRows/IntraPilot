package ee.carlrobert.codegpt.agent.learning

import ee.carlrobert.codegpt.agent.context.ContextPurpose
import ee.carlrobert.codegpt.agent.context.ContextRequestBudget
import ee.carlrobert.codegpt.agent.context.checkContext
import ee.carlrobert.codegpt.agent.context.contextDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull

internal object ContinuousWorker {
    suspend fun collect(
        item: LessonCandidate, budget: ContextRequestBudget, ticket: Long,
        semantic: Boolean = false,
        idle: () -> Boolean, fresh: () -> Boolean, observe: (List<String>) -> List<ObservedFile>?,
        rank: (suspend (List<String>, () -> Boolean) -> Int?)?,
        publish: (List<ObservedFile>, String, Int?) -> Boolean
    ): Boolean {
        val paths = (listOfNotNull(item.changed) + item.reads).distinct()
        if (paths.size !in 1..6 || paths.size == 1 && (!semantic || paths.single() !in item.completeReads) ||
            paths.toSet() != item.sources.toSet()) return false
        return withTimeoutOrNull(60_000L) {
            val job = currentCoroutineContext().job
            fun ready() = job.isActive && budget.ticket() == ticket && idle()
            do {
                delay(1000)
                if (ready()) {
                    delay(1000)
                    if (ready()) break
                }
            } while (true)
            if (!fresh() || !ready()) return@withTimeoutOrNull false
            val files = observe(paths) ?: return@withTimeoutOrNull false
            if (files.map { it.path } != paths || !ready()) return@withTimeoutOrNull false
            val preferred = if (rank == null || paths.size < 2) null else budget.run(ticket, ContextPurpose.CONTINUOUS) {
                if (ready()) checkContext { rank(paths, ::ready) } else null
            }
            if (!ready() || !fresh() || files != observe(paths) || !ready()) return@withTimeoutOrNull false
            publish(files, contextDigest(item.messageId.toString()), preferred)
        } == true
    }
}
