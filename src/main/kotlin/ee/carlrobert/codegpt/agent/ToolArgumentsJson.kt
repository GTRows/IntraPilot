// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent

import ai.koog.agents.core.environment.AIAgentEnvironment
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.agents.core.feature.model.AIAgentError
import ai.koog.prompt.message.Message
import ai.koog.serialization.JSONObject
import ee.carlrobert.codegpt.agent.tools.EditTool
import ee.carlrobert.codegpt.agent.tools.EditSymbolTool
import ee.carlrobert.codegpt.agent.tools.MultiEditTool
import ee.carlrobert.codegpt.agent.tools.DiagnosticsTool
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool
import ee.carlrobert.codegpt.agent.tools.ReadTool
import ee.carlrobert.codegpt.agent.tools.TodoWriteTool
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal fun normalizeToolArgumentsJson(rawArgs: String?): String? {
    val payload = rawArgs?.trim().orEmpty()
    if (payload.isBlank()) {
        return null
    }

    val element = runCatching {
        agentJson.parseToJsonElement(payload)
    }.getOrNull() ?: return null

    return normalizeToolArgumentsElement(element)?.toString()
}

private fun normalizeToolArgumentsElement(element: JsonElement): JsonObject? {
    return when (element) {
        is JsonObject -> element
        is JsonPrimitive -> {
            if (!element.isString) {
                null
            } else {
                val nestedPayload = element.contentOrNull?.trim().orEmpty()
                if (nestedPayload.isBlank()) {
                    null
                } else {
                    val nested = runCatching {
                        agentJson.parseToJsonElement(nestedPayload)
                    }.getOrNull() ?: return null
                    normalizeToolArgumentsElement(nested)
                }
            }
        }

        else -> null
    }
}

private val wholeNumber = Regex("[0-9]+(?:[.]0+)?")

private fun normalizedRead(args: JsonObject): JsonObject? {
    val fields = args.toMutableMap()
    for (name in listOf("offset", "limit", "column")) {
        val field = args[name] ?: continue
        if (field == JsonNull) continue
        val raw = (field as? JsonPrimitive)?.content?.trim() ?: return null
        if (raw.length > 64 || !wholeNumber.matches(raw)) return null
        val value = raw.substringBefore('.').toIntOrNull() ?: return null
        if (value < 1 || name == "limit" && value > ReadTool.MAX_READ_LINES) return null
        fields[name] = JsonPrimitive(value)
    }
    return JsonObject(fields)
}

internal const val INVALID_EDIT_HINT =
    "Edit requires file_path, a nonempty old_string, a different new_string and a nonblank short_description. " +
        "Use strings for all four fields and a boolean for optional replace_all. No file changed."

private fun validEdit(json: String, edit: EditTool.Args): Boolean {
    val fields = agentJson.parseToJsonElement(json) as JsonObject
    if (listOf("file_path", "old_string", "new_string", "short_description").any {
            (fields[it] as? JsonPrimitive)?.isString != true
        }) return false
    if ("replace_all" in fields && fields["replace_all"] != JsonPrimitive(edit.replaceAll)) return false
    return edit.filePath.isNotBlank() && edit.oldString.isNotEmpty() &&
            edit.oldString != edit.newString && edit.shortDescription.isNotBlank()
}

private fun validationHint(tool: String): String? = when (tool) {
    EditTool.NAME -> INVALID_EDIT_HINT
    EditSymbolTool.NAME -> EditTool.Issue.SYMBOL.hint
    MultiEditTool.NAME -> EditTool.Issue.BATCH.hint
    DiagnosticsTool.NAME -> "Diagnostics requires file_path and an optional filter of errors_only or all."
    ReadTool.NAME -> "Read requires file_path and positive whole numbers for offset and limit (maximum 500 lines). Optional column requires limit=1."
    TodoWriteTool.NAME -> "Each todo needs content, activeForm and status (PENDING, IN_PROGRESS or COMPLETED). No tasks changed."
    IntelliJSearchTool.NAME -> "Use a pattern and scope project, module, directory or file. Directory and file require a path."
    else -> null
}

internal fun prepareToolCall(response: Message.Response): Message.Response {
    if (response !is Message.Tool.Call || validationHint(response.tool) == null) return response
    val json = normalizeToolArgumentsJson(response.content)
    val normalized = if (response.tool == ReadTool.NAME && json != null) {
        normalizedRead(agentJson.parseToJsonElement(json) as JsonObject)?.toString()
    } else json
    val safe = normalized?.takeIf {
        val decoded = ToolSpecs.decodeArgsOrNull(response.tool, it)
        when (decoded) {
            null -> false
            is EditTool.Args -> validEdit(it, decoded)
            is EditSymbolTool.Args -> runCatching {
                kotlinx.serialization.json.Json.decodeFromString(EditSymbolTool.Args.serializer(), it) == decoded
            }.getOrDefault(false)
            is MultiEditTool.Args -> runCatching {
                kotlinx.serialization.json.Json.decodeFromString(MultiEditTool.Args.serializer(), it) == decoded
            }.getOrDefault(false)
            is IntelliJSearchTool.Args -> decoded.validationError() == null
            else -> true
        }
    } ?: "{}"
    return if (safe == response.content) response else Message.Tool.Call(response.id, response.tool, safe, response.metaInfo)
}

internal suspend fun AIAgentEnvironment.executeCheckedTools(calls: List<Message.Tool.Call>, readers: ReaderBatch? = null): List<ReceivedToolResult> {
    currentCoroutineContext().ensureActive()
    val prepared = calls.map { prepareToolCall(it) as Message.Tool.Call }
    val errors = prepared.map { call ->
        val hint = validationHint(call.tool) ?: return@map null
        val args = ToolSpecs.decodeArgsOrNull(call.tool, call.content)
        val reason = when {
            args == null -> hint
            args is IntelliJSearchTool.Args -> args.validationError() ?: return@map null
            else -> return@map null
        }
        val empty = JSONObject(emptyMap())
        ReceivedToolResult(call.id, call.tool, empty, call.tool, reason,
            ToolResultKind.ValidationError(AIAgentError("Invalid tool arguments", reason, "")), empty)
    }
    val valid = prepared.filterIndexed { index, _ -> errors[index] == null }
    val executed = (readers ?: ReaderBatch(1) { null }).dispatch(valid) { batch ->
        currentCoroutineContext().ensureActive()
        executeTools(batch)
    }
    val remaining = executed.iterator()
    return errors.map { it ?: remaining.next() }
}
