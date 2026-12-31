package ee.carlrobert.codegpt.integrations

import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import java.nio.file.Path
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.json.Json

internal class VerificationCycle : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<VerificationCycle> {
        val profileId = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}")

        fun mavenPom(raw: String): String {
            val name = raw.replace('\\', '/')
            require(!name.startsWith('/') && ':' !in name)
            val pom = when {
                name.isEmpty() || name == "." -> "pom.xml"
                name == "pom.xml" || name.endsWith("/pom.xml") -> name
                else -> "$name/pom.xml"
            }
            require(pom.split('/').none { it.isBlank() || it == "." || it == ".." })
            return pom
        }

        fun mavenModule(root: String, raw: String): Path {
            val path = ee.carlrobert.codegpt.agent.tools.ProjectFileAccess(root).resolve(mavenPom(raw))
            check(java.nio.file.Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            return path.parent
        }

        fun command(folder: Path, runner: String, test: String, windows: Boolean, profiles: String = "",
                    selection: MavenSelection? = null): String {
            if (selection != null) require(runner == "maven" && profiles == "ide:explicit")
            val switches = if (selection != null) selection.switches().let { if (it.isEmpty()) "" else " -P$it" }
            else if (profiles.isEmpty()) "" else {
                require(runner == "maven" && profiles.length <= 256)
                val ids = profiles.split(',')
                require(ids.size in 1..8 && ids.distinct().size == ids.size &&
                    ids.all(profileId::matches))
                " -P$profiles"
            }
            require(test.isEmpty() || test.matches(Regex("[A-Za-z_][A-Za-z0-9_]*(?:[.][A-Za-z_][A-Za-z0-9_]*){0,32}")))
            fun wrapper(base: String, suffix: String, fallback: String): String {
                val name = base + if (windows) suffix else ""
                val path = folder.resolve(name)
                if (!java.nio.file.Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return fallback
                return if (windows) ".\\$name" else "./$name"
            }
            return when (runner) {
                "maven" -> wrapper("mvnw", ".cmd", "mvn") + " -o -B$switches test" + if (test.isEmpty()) "" else " -Dtest=$test"
                "gradle" -> wrapper("gradlew", ".bat", "gradle") + " --offline --no-daemon test" +
                    if (test.isEmpty()) "" else " --tests $test"
                "junit" -> {
                    require(test.isNotEmpty())
                    "junit execute --select-class $test --disable-ansi-colors"
                }
                else -> error("Choose maven, gradle or junit")
            }
        }
    }

    private var pending: WorkflowTool.Args? = null
    private var attempts = 0
    private var revision = 0
    private var lastAttempt = -1
    private var offered = -1
    private var blocked = false
    var status = ""
        private set

    fun start(args: WorkflowTool.Args): Boolean {
        if (blocked || attempts >= 3 || lastAttempt == revision || pending?.let { it != args } == true) return false
        attempts++
        lastAttempt = revision
        pending = args
        status = "Verification pending"
        return true
    }

    fun record(exit: Int?) {
        blocked = exit == null
        status = when (exit) {
            null -> "Verification stopped or withheld. Do not retry."
            0 -> "Verification passed (exit 0)."
            else -> if (attempts < 3) "Verification failed (exit $exit). Inspect the failure, fix its cause and review the recheck."
                else "Verification failed after three attempts. Report remaining failures."
        }
        if (blocked || exit == 0) pending = null
    }

    fun changed() {
        revision++
        if (status.startsWith("Verification passed")) status = "Changed after verification. Recheck before claiming success."
    }

    fun retry(): Message.Tool.Call? {
        val args = pending ?: return null
        if (offered == revision || blocked || revision == lastAttempt || attempts >= 3 || !status.startsWith("Verification failed")) return null
        offered = revision
        return Message.Tool.Call("verify_" + UUID.randomUUID().toString().take(12), "Workflow",
            Json.encodeToString(WorkflowTool.Args.serializer(), args), ResponseMetaInfo.Empty)
    }
}
