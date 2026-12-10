// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.codecompletions

import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.util.messages.Topic
import ee.carlrobert.codegpt.CodeGPTKeys
import ee.carlrobert.codegpt.ui.formatRequestStage
import java.util.concurrent.TimeUnit

interface CompletionProgressNotifier {

    fun update()

    companion object {
        private data class PendingRequest(val label: String, val startedAt: Long = System.nanoTime())

        private val REQUESTS = Key.create<LinkedHashMap<Any, PendingRequest>>("IntraPilot.modelProgressRequests")

        @JvmStatic
        val COMPLETION_PROGRESS_TOPIC =
            Topic.create("completionProgressTopic", CompletionProgressNotifier::class.java)

        @JvmStatic
        fun update(project: Project, loading: Boolean) {
            if (project.isDisposed) return

            CodeGPTKeys.COMPLETION_IN_PROGRESS.set(project, loading)

            notifyChanged(project)
        }

        @JvmStatic
        fun begin(project: Project, status: String): AutoCloseable {
            val request = Any()
            synchronized(REQUESTS) {
                if (project.isDisposed) return AutoCloseable {}
                val pending = project.getUserData(REQUESTS)
                    ?: linkedMapOf<Any, PendingRequest>().also { project.putUserData(REQUESTS, it) }
                pending[request] = PendingRequest(status)
            }
            notifyChanged(project)

            return AutoCloseable {
                val changed = synchronized(REQUESTS) {
                    project.getUserData(REQUESTS)?.remove(request) != null
                }
                if (changed) notifyChanged(project)
            }
        }

        @JvmStatic
        fun activeStatus(project: Project): String? {
            val request = synchronized(REQUESTS) {
                project.getUserData(REQUESTS)?.values?.lastOrNull()
            } ?: return null
            return formatRequestStage(
                request.label,
                TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - request.startedAt)
            )
        }

        private fun notifyChanged(project: Project) {
            if (!project.isDisposed) project.messageBus.syncPublisher(COMPLETION_PROGRESS_TOPIC).update()
        }
    }
}
