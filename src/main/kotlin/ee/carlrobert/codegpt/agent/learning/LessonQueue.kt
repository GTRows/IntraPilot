package ee.carlrobert.codegpt.agent.learning

import ee.carlrobert.codegpt.agent.context.ContextPurpose
import ee.carlrobert.codegpt.agent.context.ContextRequestBudget
import ee.carlrobert.codegpt.agent.context.LessonArrangement
import ee.carlrobert.codegpt.agent.context.checkContext
import kotlinx.coroutines.*
import java.util.UUID

internal class LessonQueue {
    private class Slot(val owner: String, val budget: ContextRequestBudget, val ticket: Long) {
        val ready = CompletableDeferred<UUID>()
        var submitted = false
        var receipt: UUID? = null
        var result: LessonArrangement? = null
        var job: Job? = null
    }

    private var current: Slot? = null

    @Synchronized fun status(owner: String): String {
        val slot = current?.takeIf { it.owner == owner } ?: return "No background lesson in this tab."
        return when {
            slot.result != null -> "Background suggestion ready. Open Review lesson."
            !slot.submitted -> "Armed for the next eligible Build in this tab."
            slot.receipt == null -> "Waiting for a complete Build receipt."
            else -> "Background lesson queued or running."
        }
    }

    @Synchronized fun cancel(owner: String? = null) {
        val slot = current ?: return
        if (owner != null && slot.owner != owner) return
        current = null
        slot.job?.cancel()
        slot.ready.cancel()
    }

    @Synchronized fun submitted(owner: String, budget: ContextRequestBudget, eligible: Boolean) {
        val slot = current ?: return
        if (!eligible || slot.submitted || slot.owner != owner || slot.budget !== budget ||
            slot.ticket != budget.ticket()) cancel()
        else slot.submitted = true
    }

    @Synchronized fun finished(owner: String) {
        val slot = current ?: return
        if (slot.owner == owner && slot.submitted && slot.receipt == null) cancel()
    }

    @Synchronized fun published(owner: String, receipt: UUID) {
        val slot = current ?: return
        if (slot.submitted && slot.owner == owner && slot.receipt == null) {
            slot.receipt = receipt
            slot.ready.complete(receipt)
        }
    }

    @Synchronized fun suggestion(owner: String, receipt: UUID): LessonArrangement? =
        current?.takeIf { it.owner == owner && it.receipt == receipt }?.result

    @Synchronized fun enqueue(
        scope: CoroutineScope, owner: String, budget: ContextRequestBudget, ticket: Long, receipt: UUID?,
        idle: () -> Boolean, fresh: (UUID) -> Boolean, execute: suspend (() -> Boolean) -> LessonArrangement?
    ): Boolean {
        if (current != null || budget.ticket() != ticket || !scope.isActive ||
            receipt != null && !budget.available(ticket, ContextPurpose.BACKGROUND)) return false
        val slot = Slot(owner, budget, if (receipt == null) ticket + 1 else ticket)
        current = slot
        if (receipt != null) {
            slot.submitted = true
            published(owner, receipt)
        }
        slot.job = scope.launch(Dispatchers.IO) {
            try {
                val result = checkContext {
                    withTimeoutOrNull(30 * 60_000L) {
                        val id = slot.ready.await()
                        val job = currentCoroutineContext().job
                        fun valid() = job.isActive && budget.ticket() == slot.ticket && idle()
                        withTimeoutOrNull(60_000L) attempt@{
                            do {
                                delay(1000)
                                if (valid()) {
                                    delay(1000)
                                    if (valid()) break
                                }
                            } while (true)
                            if (!fresh(id) || !valid()) return@attempt null
                            budget.run(slot.ticket, ContextPurpose.BACKGROUND) {
                                if (valid()) execute(::valid) else null
                            }?.takeIf { valid() && fresh(id) && valid() }
                        }
                    }
                }
                ensureActive()
                synchronized(this@LessonQueue) {
                    if (current === slot && budget.ticket() == slot.ticket && isActive) slot.result = result
                }
            } finally {
                synchronized(this@LessonQueue) {
                    if (current === slot && slot.result == null) current = null
                    slot.job = null
                }
            }
        }
        return true
    }
}
