package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.agent.context.LessonPromotion
import com.intellij.openapi.project.Project
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.PROJECT)
internal class SessionWriteScope {
    private val selections = ConcurrentHashMap<String, Set<Path>>()

    companion object {
        const val DENIED = "Outside the selected files for this Build session. Keep this file read-only."

        // Only the tab's user selection changes scope. An empty selection permits no writes.
        fun set(project: Project, sessionId: String, files: Collection<String>?) {
            val selections = project.service<SessionWriteScope>().selections
            if (files == null) {
                selections.remove(sessionId)
                return
            }
            val root = Path.of(requireNotNull(project.basePath)).toAbsolutePath().normalize()
            selections[sessionId] = files.mapNotNullTo(linkedSetOf()) { value ->
                try {
                    val path = root.resolve(value)
                    path.takeIf { value.isNotBlank() && it == it.normalize() && it.startsWith(root) && it != root }
                } catch (_: InvalidPathException) {
                    null
                }
            }
        }

        fun get(project: Project, sessionId: String): Set<String>? {
            val files = project.service<SessionWriteScope>().selections[sessionId]?.mapTo(linkedSetOf()) { it.toString() }
            val guard = project.getServiceIfCreated(LessonPromotion::class.java)?.restriction(sessionId) ?: return files
            return files?.intersect(guard) ?: guard
        }

        fun check(project: Project, sessionId: String, path: Path) {
            require(project.getServiceIfCreated(LessonPromotion::class.java)?.permits(sessionId, path) != false) { DENIED }
            val files = project.service<SessionWriteScope>().selections[sessionId] ?: return
            require(path in files) { DENIED }
        }
    }
}
