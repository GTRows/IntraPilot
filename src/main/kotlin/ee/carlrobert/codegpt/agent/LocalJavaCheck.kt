package ee.carlrobert.codegpt.agent

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import ee.carlrobert.codegpt.agent.tools.ProjectFileAccess
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import kotlinx.coroutines.*
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class JavaCheckPlan(val paths: List<String>, val testClass: String, val image: String) {
    init {
        require(paths.size in 1..16 && paths.all {
            it.length <= 320 && it.matches(Regex("""(?:[A-Za-z0-9_. -]+/)*[A-Za-z_][A-Za-z0-9_]*\.java""")) &&
                it.split('/').none { part -> part.trim() in setOf(".", "..", "") }
        })
        require(paths.distinctBy { it.substringAfterLast('/').lowercase() }.size == paths.size)
        require(testClass.isEmpty() || testClass.length <= 180 &&
            testClass.matches(Regex("""[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*""")) &&
            paths.any { it.substringAfterLast('/') == testClass.substringAfterLast('.') + ".java" })
        require(image.matches(Regex("sha256:[a-f0-9]{64}")))
    }

    fun sources(project: Project): List<ByteArray> {
        require(!project.isDisposed && TrustedProjects.isProjectTrusted(project))
        require(AgentPreferences(project).choice(AgentOperation.READ) != AgentChoice.DENY)
        val access = ProjectFileAccess(project.basePath)
        val settings = project.service<ProxyAISettingsService>()
        var remaining = 524288
        return paths.map { file ->
            val path = access.resolve(file)
            val full = path.toString().replace('\\', '/')
            val decision = settings.permissionFor("Read", full, file)
            require(decision != ToolPermissionPolicy.Decision.DENY &&
                (!settings.hasAllowRulesForTool("Read") || decision == ToolPermissionPolicy.Decision.ALLOW))
            runReadAction {
                require(!settings.isPathIgnored(file) && !settings.isPathIgnored(full))
                val vFile = LocalFileSystem.getInstance().findFileByPath(full)
                val manager = FileDocumentManager.getInstance()
                require(vFile == null || manager.getCachedDocument(vFile)?.let(manager::isDocumentUnsaved) != true)
            }
            access.readChecked(path) { size ->
                require(size in 1..remaining.toLong())
                Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(size.toInt() + 1) }.also {
                    require(it.size.toLong() == size)
                    it.decodeToString(throwOnInvalidSequence = true)
                    remaining -= it.size
                }
            }
        }
    }

    fun payload(files: List<ByteArray>): ByteArray {
        require(files.size == paths.size && files.sumOf { it.size.toLong() } <= 524288)
        return buildString {
            paths.forEachIndexed { index, path ->
                appendLine(path.substringAfterLast('/'))
                appendLine(Base64.getEncoder().encodeToString(files[index]))
            }
            appendLine()
            appendLine(testClass)
        }.toByteArray()
    }
}

internal data class JavaCheckResult(val summary: String, val failure: Boolean = false)

internal object LocalJavaCheck {
    private const val CLI = "C:/Program Files/Docker/Docker/resources/bin/docker.exe"
    private const val PIPE = "npipe:////./pipe/dockerDesktopLinuxEngine"
    private const val SCRIPT = """set -eu
while IFS= read -r name && [ x${'$'}name != x ]; do
    IFS= read -r data
    printf '%s' ${'$'}data | base64 -d > ${'$'}name
done
IFS= read -r testClass
unset data
/opt/java/openjdk/bin/javac -proc:none -encoding UTF-8 -XDrawDiagnostics -Xmaxerrs 12 -d . ./*.java || exit 41
if [ x${'$'}testClass != x ]; then
    /opt/java/openjdk/bin/java -Xmx128m -ea -cp . ${'$'}testClass || exit 42
fi
"""
    internal fun runArgs(plan: JavaCheckPlan, name: String): List<String> = listOf(
        "run", "--name", name, "--rm", "-i", "--pull=never", "--network=none", "--read-only",
        "--cap-drop=ALL", "--security-opt=no-new-privileges", "--user=65534:65534",
        "--memory=512m", "--memory-swap=512m", "--pids-limit=80", "--cpus=1",
        "--log-driver=none", "--no-healthcheck", "--ulimit", "fsize=16777216:16777216",
        "--tmpfs", "/tmp:rw,noexec,nosuid,nodev,size=64m,mode=1777", "--workdir=/tmp",
        "--entrypoint=/usr/bin/timeout", plan.image, "-k", "2", "35", "/bin/sh", "-c", SCRIPT
    )

    private fun localProcess(args: List<String>): Process {
        check(com.intellij.openapi.util.SystemInfo.isWindows)
        val dir = Path.of(CLI).parent
        check(Files.notExists(dir.resolve("config.json"), LinkOption.NOFOLLOW_LINKS))
        val builder = ProcessBuilder(listOf(CLI, "--host", PIPE, "--config", dir.toString()) + args)
        builder.directory(dir.toFile())
        builder.environment().keys.removeIf { !it.equals("SystemRoot", true) && !it.equals("WINDIR", true) }
        return builder.redirectErrorStream(true).start()
    }

    private suspend fun invoke(args: List<String>, data: ByteArray, timeout: Long): Pair<Int, String>? =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val process = localProcess(args)
            try {
                coroutineScope {
                    val output = async { process.inputStream.use { it.readNBytes(32769) } }
                    val input = async { runCatching { process.outputStream.use { it.write(data) } }.isSuccess }
                    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout)
                    try {
                        while (process.isAlive || !output.isCompleted || !input.isCompleted) {
                            if (System.nanoTime() > until || output.isCompleted && output.await().size > 32768)
                                return@coroutineScope null
                            delay(40)
                        }
                        val bytes = output.await()
                        if (!input.await() || bytes.size > 32768) null
                        else process.exitValue() to bytes.decodeToString()
                    } finally {
                        if (process.isAlive) process.destroyForcibly()
                    }
                }
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }

    suspend fun run(plan: JavaCheckPlan, files: List<ByteArray>): JavaCheckResult {
        val inspect = invoke(listOf("image", "inspect", "--format",
            "{{.Id}} {{.Os}} {{.Architecture}} {{json .Config}}",
            plan.image), byteArrayOf(), 6)
        if (inspect?.first != 0 || !inspect.second.startsWith(plan.image + " linux amd64 {") ||
            inspect.second.contains("\"Volumes\""))
            return JavaCheckResult("Local Linux JDK image unavailable or unsupported. No check ran.")
        val name = "intrapilot-check-" + UUID.randomUUID()
        var finished = false
        try {
            val (code, output) = invoke(runArgs(plan, name), plan.payload(files), 48)
                ?: return JavaCheckResult("Check interrupted, timed out or exceeded the output limit.")
            finished = true
            return describe(plan, code, output)
        } finally {
            if (!finished) withContext(NonCancellable) {
                runCatching { invoke(listOf("kill", name), byteArrayOf(), 5) }
            }
        }
    }

    internal fun describe(plan: JavaCheckPlan, code: Int, output: String): JavaCheckResult {
        val status = when (code) {
            0 -> return JavaCheckResult(if (plan.testClass.isEmpty()) "Compilation passed." else "Compilation and test passed.")
            41 -> "Compilation failed."
            42 -> "Compilation passed. Test failed."
            124, 137 -> return JavaCheckResult("Check timed out or exceeded container limits.")
            else -> return JavaCheckResult("Check unavailable. Verify the local Docker engine and JDK image.")
        }
        val files = plan.paths.map { it.substringAfterLast('/') }
        val compiler = Regex("""^(\w+\.java):(\d{1,7}):\d{1,7}: (compiler\.err\.[a-z0-9.]{1,80})""")
        val frame = Regex("""\((\w+\.java):(\d{1,7})\)""")
        val details = output.lineSequence().mapNotNull { line ->
            val match = (if (code == 41) compiler else frame).find(line) ?: return@mapNotNull null
            val file = match.groupValues[1]
            if (file !in files) return@mapNotNull null
            file + ":" + match.groupValues[2] + (match.groupValues.getOrNull(3)?.let { " " + it } ?: "")
        }.distinct().take(8).toList()
        return JavaCheckResult((listOf(status) + details).joinToString("\n"), true)
    }
}
