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
private val lookupParser = com.fasterxml.jackson.databind.ObjectMapper()
    .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
private val readFields = setOf("file_path", "offset", "limit", "column", "end_line")
private val searchFields = setOf("pattern", "mode", "scope", "path", "caseSensitive", "fileType", "outputMode", "limit", "offset")

private fun JsonElement.whole(): Int? {
    val raw = (this as? JsonPrimitive)?.content?.trim() ?: return null
    if (raw.length > 64 || !wholeNumber.matches(raw)) return null
    return raw.substringBefore('.').toIntOrNull()
}

private fun normalizedLookup(raw: String, search: Boolean): String? {
    // Reject duplicate or unrecognized fields before a permissive decoder can drop the requested scope.
    val args = runCatching {
        val root = lookupParser.readTree(raw)
        val text = if (root.isTextual) root.textValue() else raw
        val node = if (root.isTextual) lookupParser.readTree(text) else root
        if (!node.isObject) return null
        agentJson.parseToJsonElement(text) as JsonObject
    }.getOrNull() ?: return null
    val fields = linkedMapOf<String, JsonElement>()
    val permitted = if (search) searchFields else readFields
    for ((name, value) in args) {
        val key = when (name) {
            "file_path", "filePath", "path" -> if (search) "path" else "file_path"
            "file" -> if (!search) "file_path" else return null
            "line", "line_number", "lineNumber" -> if (!search) "offset" else return null
            "start_line", "startLine" -> if (!search) "offset" else return null
            "end_line", "endLine" -> if (!search) "end_line" else return null
            "case_sensitive" -> "caseSensitive"
            "output_mode" -> "outputMode"
            "file_type" -> "fileType"
            "query" -> "pattern"
            else -> name
        }
        if (key !in permitted || key in fields) return null
        fields[key] = when {
            value == JsonNull && name == key && key !in setOf("file_path", "pattern") -> value
            key in setOf("offset", "limit", "column", "end_line") -> {
                val number = value.whole() ?: return null
                if (number < 1 && !(search && key == "offset")) return null
                if (!search && key == "limit" && number > ReadTool.MAX_READ_LINES) return null
                JsonPrimitive(number)
            }
            key == "caseSensitive" -> JsonPrimitive((value as? JsonPrimitive)?.content?.lowercase()
                ?.toBooleanStrictOrNull() ?: return null)
            value !is JsonPrimitive || !value.isString || value.content.isBlank() -> return null
            key in setOf("scope", "mode", "outputMode") -> JsonPrimitive(value.content.lowercase())
            else -> value
        }
    }
    if (!search) {
        if (args.keys.any { it in setOf("line", "line_number", "lineNumber") }) {
            if ("end_line" in fields || ("limit" in fields && fields["limit"] != JsonPrimitive(1))) return null
            fields["limit"] = JsonPrimitive(1)
        }
        if ("end_line" in fields) {
            val end = fields.remove("end_line")?.whole() ?: return null
            val start = fields["offset"]?.whole() ?: return null
            val count = end - start + 1
            if (count !in 1..ReadTool.MAX_READ_LINES || "limit" in fields) return null
            fields["limit"] = JsonPrimitive(count)
        }
        if ("column" in fields && fields["column"] != JsonNull) {
            if (fields["limit"] == null || fields["limit"] == JsonNull) fields["limit"] = JsonPrimitive(1)
            if (fields["limit"] != JsonPrimitive(1)) return null
        }
    } else {
        if (fields["mode"] == JsonPrimitive("list") && "pattern" !in fields) fields["pattern"] = JsonPrimitive("*")
        if ("file_path" in args || "filePath" in args) {
            if (fields["scope"] == null || fields["scope"] == JsonNull) fields["scope"] = JsonPrimitive("file")
            if (fields["scope"] != JsonPrimitive("file")) return null
        }
        if (fields["mode"] == JsonPrimitive("text") && fields["scope"] == JsonPrimitive("file") &&
            fields["path"] is JsonPrimitive && fields["path"] != JsonNull) {
            // Text matching is not paginated. The line number belongs to Read.
            fields.remove("offset")
        }
    }
    return JsonObject(fields).toString()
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

private fun actionArguments(tool: String, raw: String): String? = runCatching {
    val first = lookupParser.readTree(raw)
    val text = if (first.isTextual) first.textValue() else raw
    require(lookupParser.readTree(text).isObject)
    val workflow = tool == "Workflow"
    val args = agentJson.parseToJsonElement(text) as JsonObject
    val output = linkedMapOf<String, JsonElement>()
    for ((field, value) in args) {
        val key = when (field) {
            "operation" -> "action"
            "file_path", "filePath", "path" -> if (workflow) "path" else "file"
            "line_number", "lineNumber" -> "line"
            "configurationId", "configuration_id" -> "configuration"
            "method" -> if (workflow) "action" else field
            "cmd" -> "command"
            "application" -> "app"
            else -> field
        }
        require(key !in output && value != JsonNull)
        output[key] = when {
            key == "action" -> JsonPrimitive((value as JsonPrimitive).content.trim().lowercase())
            !workflow && key in setOf("line", "column", "endLine") -> JsonPrimitive(requireNotNull(value.whole()))
            workflow && key in setOf("query", "body") && value is JsonObject -> JsonPrimitive(value.toString())
            workflow && key == "steps" && value is kotlinx.serialization.json.JsonArray -> JsonPrimitive(value.toString())
            else -> (value as JsonPrimitive).also { require(it.isString) }
        }
    }
    val normalized = JsonObject(output).toString()
    val json = kotlinx.serialization.json.Json
    if (workflow) {
        val call = json.decodeFromString(ee.carlrobert.codegpt.integrations.WorkflowTool.Args.serializer(), normalized)
        require(call.action.isNotBlank())
        require(call.profiles.isEmpty() || call.action == "verify" && call.name == "maven")
    } else {
        val call = json.decodeFromString(ee.carlrobert.codegpt.agent.tools.IdeTool.Args.serializer(), normalized)
        call.operation()
    }
    normalized
}.getOrNull()

private fun validationHint(tool: String): String? = when (tool) {
    "Workflow" -> "Use action with the advertised fields only. For an app supply app and relative path. For a command use command. No duplicate fields. Nothing ran."
    "IntelliJ" -> "Use one action, file and 1-based line for navigation or breakpoints, configuration ID for launch. No duplicate fields. Nothing ran."
    EditTool.NAME -> INVALID_EDIT_HINT
    EditSymbolTool.NAME -> EditTool.Issue.SYMBOL.hint
    MultiEditTool.NAME -> EditTool.Issue.BATCH.hint
    DiagnosticsTool.NAME -> "Diagnostics requires file_path and an optional filter of errors_only or all."
    ReadTool.NAME -> "Read requires file_path and positive whole numbers for offset and limit (maximum 500 lines). Optional column requires limit=1."
    TodoWriteTool.NAME -> "Each todo needs content, activeForm and status (PENDING, IN_PROGRESS or COMPLETED). No tasks changed."
    IntelliJSearchTool.NAME -> "Use a pattern and scope project, module, directory or file. Directory and file require a path. " +
        "For literal text in one file use mode=text, scope=file, path and pattern. Omit offset except for list. " +
        "For line numbers use Read with file_path, offset and limit. Keep the requested scope."
    else -> null
}

internal fun prepareToolCall(response: Message.Response): Message.Response {
    if (response !is Message.Tool.Call || validationHint(response.tool) == null) return response
    if (response.tool == "Workflow" || response.tool == "IntelliJ") {
        val args = actionArguments(response.tool, response.content) ?: "{}"
        return Message.Tool.Call(response.id, response.tool, args, response.metaInfo)
    }
    val normalized = when (response.tool) {
        EditTool.NAME, MultiEditTool.NAME -> runCatching {
            val root = lookupParser.readTree(response.content)
            val text = if (root.isTextual) root.textValue() else response.content
            require(lookupParser.readTree(text).isObject)
            normalizeToolArgumentsJson(text)
        }.getOrNull()
        ReadTool.NAME -> normalizedLookup(response.content, search = false)
        IntelliJSearchTool.NAME -> normalizedLookup(response.content, search = true)
        else -> normalizeToolArgumentsJson(response.content)
    }
    val safe = normalized?.takeIf {
        val decoded = ToolSpecs.decodeArgsOrNull(response.tool, it)
        when (decoded) {
            null -> false
            is EditTool.Args -> validEdit(it, decoded) && runCatching {
                kotlinx.serialization.json.Json.decodeFromString(EditTool.Args.serializer(), it) == decoded
            }.getOrDefault(false)
            is EditSymbolTool.Args -> runCatching {
                kotlinx.serialization.json.Json.decodeFromString(EditSymbolTool.Args.serializer(), it) == decoded
            }.getOrDefault(false)
            is MultiEditTool.Args -> runCatching {
                val changes = decoded.edits
                val targets = changes.map { edit -> edit.filePath ?: decoded.filePath }.toSet()
                kotlinx.serialization.json.Json.decodeFromString(MultiEditTool.Args.serializer(), it) == decoded &&
                    decoded.shortDescription.isNotBlank() && decoded.filePath in targets &&
                    targets.size <= 5 && targets.none(String::isBlank) && changes.size in 2..20 &&
                    changes.all { edit -> edit.oldString.isNotEmpty() && edit.oldString != edit.newString } &&
                    changes.distinctBy { edit -> (edit.filePath ?: decoded.filePath) to edit.oldString }.size == changes.size
            }.getOrDefault(false)
            is IntelliJSearchTool.Args -> decoded.validationError() == null
            else -> true
        }
    } ?: "{}"
    return if (safe == response.content) response else Message.Tool.Call(response.id, response.tool, safe, response.metaInfo)
}

internal suspend fun AIAgentEnvironment.executeCheckedTools(calls: List<Message.Tool.Call>, readers: ReaderBatch? = null): List<ReceivedToolResult> =
    executeCheckedTools(calls, readers, null)

internal suspend fun AIAgentEnvironment.executeCheckedTools(
    calls: List<Message.Tool.Call>, readers: ReaderBatch?, saves: ee.carlrobert.codegpt.agent.tools.SaveAudit?
): List<ReceivedToolResult> {
    currentCoroutineContext().ensureActive()
    val prepared = calls.map { prepareToolCall(it) as Message.Tool.Call }
    val errors = prepared.map { call ->
        val hint = validationHint(call.tool) ?: return@map null
        if (call.tool in setOf("Workflow", "IntelliJ") && call.content != "{}") return@map null
        val args = ToolSpecs.decodeArgsOrNull(call.tool, call.content)
        val reason = when {
            args == null -> hint
            args is IntelliJSearchTool.Args -> args.validationError() ?: return@map null
            else -> return@map null
        }
        saves?.invalid(call.tool)
        val diagnostic = if (call.tool in setOf("Edit", "MultiEdit"))
            "$reason NOT_EXECUTED. Read the current target and submit fresh valid arguments only if still needed. Never replay a declined change."
        else reason
        val empty = JSONObject(emptyMap())
        ReceivedToolResult(call.id, call.tool, empty, call.tool, diagnostic,
            ToolResultKind.ValidationError(AIAgentError("Invalid tool arguments", diagnostic, "")), empty)
    }
    val valid = prepared.filterIndexed { index, _ -> errors[index] == null }
    val executed = (readers ?: ReaderBatch(1) { null }).dispatch(valid) { batch ->
        currentCoroutineContext().ensureActive()
        val call = batch.singleOrNull()
        if (saves == null || call == null || call.tool !in setOf("Edit", "EditSymbol", "MultiEdit", "Write")) {
            executeTools(batch)
        } else {
            val results = kotlinx.coroutines.withContext(saves) { executeTools(batch) }
            val decoded = results.singleOrNull()?.result?.let { ToolSpecs.decodeResultOrNull(call.tool, it) }
            saves.record(ToolSpecs.decodeArgsOrNull(call.tool, call.content), decoded)
            results
        }
    }
    val remaining = executed.iterator()
    return errors.map { it ?: remaining.next() }
}
