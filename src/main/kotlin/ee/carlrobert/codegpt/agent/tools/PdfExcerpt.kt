// Modified by the IntraPilot contributors.
package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ToolPermissionPolicy
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.zip.InflaterInputStream

internal object PdfExcerpt {
    private const val MAX = 1_048_576
    private val length = Regex("""/Length\s+(\d{1,8})\s*(?=/|>>)""")
    private val token = Regex("""\((?:\\.|[^()\\])*+\)|\bBT\b|\bET\b|\bTj\b|\bTJ\b|\[|]""")

    fun load(project: Project, name: String): String {
        require(!project.isDisposed && name.endsWith(".pdf", true))
        require(AgentPreferences(project).choice(AgentOperation.READ) != AgentChoice.DENY)
        val access = ProjectFileAccess(project.basePath)
        val path = access.resolve(name)
        val settings = project.service<ProxyAISettingsService>()
        val normalized = path.toString().replace('\\', '/')
        require(!settings.isPathIgnored(normalized))
        val decision = settings.permissionFor("Read", normalized, name)
        require(decision != ToolPermissionPolicy.Decision.DENY &&
            (!settings.hasAllowRulesForTool("Read") || decision == ToolPermissionPolicy.Decision.ALLOW))
        val bytes = access.readChecked(path) { size ->
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX + 1) }
                .also { require(it.size.toLong() == size && it.size <= MAX) }
        }
        return extract(bytes)
    }

    fun extract(bytes: ByteArray): String {
        require(bytes.size <= MAX)
        val raw = String(bytes, Charsets.ISO_8859_1)
        require(raw.startsWith("%PDF-") && "%%EOF" in raw && "/Encrypt" !in raw)
        var cursor = 0
        var remaining = MAX
        var streams = 0
        val output = StringBuilder()
        while (cursor < raw.length && output.length < 24_000) {
            val start = raw.indexOf("stream", cursor)
            if (start < 0) break
            require(++streams <= 128)
            val head = raw.substring(maxOf(cursor, start - 1024), start).trimEnd().substringAfterLast("<<")
            val body = start + if (raw.startsWith("stream\r\n", start)) 8 else 7
            require(head.endsWith(">>") && raw[body - 1] == '\n')
            val size = requireNotNull(length.find(head)).groupValues[1].toInt()
            require(size in 1..(raw.length - body))
            val end = body + size
            cursor = raw.indexOf("endstream", end)
            require(cursor in end..end + 2)
            cursor += 9
            if ("/Subtype" in head || "/Type" in head || "/DecodeParms" in head) continue
            val content = when {
                "/Filter" !in head -> bytes.copyOfRange(body, end)
                Regex("""/Filter\s*/FlateDecode\b""").containsMatchIn(head) ->
                    InflaterInputStream(bytes.inputStream(body, size)).use { it.readNBytes(remaining + 1) }
                else -> continue
            }
            remaining -= content.size
            require(remaining >= 0)
            var inText = false
            val pending = StringBuilder()
            for (line in String(content, Charsets.ISO_8859_1).lineSequence()) {
                if (line.length > 4096 || line.trimStart().startsWith('%')) continue
                for (part in token.findAll(line)) {
                    when (val value = part.value) {
                        "BT" -> { inText = true; pending.clear() }
                        "ET" -> { inText = false; pending.clear() }
                        "[" -> pending.clear()
                        "]" -> Unit
                        "Tj", "TJ" -> if (inText && pending.isNotBlank()) {
                            output.appendLine(pending)
                            pending.clear()
                            if (output.length >= 24_000) return output.take(24_000).toString()
                        }
                        else -> if (inText && pending.length < 8192) {
                            pending.append(value.drop(1).dropLast(1).replace("\\(", "(").replace("\\)", ")")
                                .filter { !it.isISOControl() })
                        }
                    }
                }
            }
        }
        return output.toString().trim().also { require(it.isNotEmpty()) }
    }
}
