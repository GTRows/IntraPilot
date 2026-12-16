// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui.approval

import kotlinx.serialization.json.*
import ee.carlrobert.codegpt.settings.agents.AgentOperation

data class ToolApprovalRequest(
    val type: ToolApprovalType,
    val title: String,
    val details: String,
    val payload: ToolApprovalPayload? = null,
    val operation: AgentOperation? = when (payload) {
        is WritePayload -> AgentOperation.WRITE
        is EditPayload -> AgentOperation.EDIT
        else -> null
    },
    val target: String = when (payload) {
        is WritePayload -> payload.filePath
        is EditPayload -> payload.filePath
        else -> ""
    },
    val scope: String = "",
    val parentTaskId: String? = null
) {
    internal var policy = ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision.NONE
    internal var sessionOption = false
    internal val sessionLabel get() = if (sessionOption) when (operation) {
        AgentOperation.EDIT -> "Allow edits in this chat"
        AgentOperation.WRITE -> "Allow writes in this chat"
        AgentOperation.SKILL -> "Allow this skill in this chat"
        AgentOperation.TASK -> "Allow this agent in this chat"
        else -> "Allow in this chat"
    } else null

    companion object {
        fun fromDetails(type: ToolApprovalType, title: String, details: String): ToolApprovalRequest {
            if (type != ToolApprovalType.WRITE && type != ToolApprovalType.EDIT) {
                return ToolApprovalRequest(type, title, details)
            }
            require(details.length <= 16 * 1024 * 1024) { "File preview is too large" }
            val preview = Json.parseToJsonElement(details).jsonObject
            val hasFolders = type == ToolApprovalType.WRITE && "newDirectoryCount" in preview
            val adjusted = type == ToolApprovalType.EDIT && preview["adjusted"] == JsonPrimitive(true)
            val keys = when {
                hasFolders -> preview.keys - "newDirectoryCount"
                adjusted -> preview.keys - "adjusted"
                else -> preview.keys
            }
            require(keys == setOf("format", "type", "path", "before", "after", "description", "old", "new", "all")) { "Invalid file preview" }
            fun text(key: String): String {
                val value = preview.getValue(key).jsonPrimitive
                require(value.isString) { "Invalid file preview text" }
                return value.content
            }
            require(text("format") == "intrapilot-file-preview-1" && text("type") == type.name) { "Invalid file preview type" }
            val path = text("path")
            val before = text("before")
            val after = text("after")
            require(path.isNotBlank() && path.length <= 4096 && before.length <= 1024 * 1024 && after.length <= 1024 * 1024) { "Invalid file preview bounds" }
            require('\r' !in before && '\r' !in after) { "File preview must use normalized line endings" }
            val payload = if (type == ToolApprovalType.WRITE) {
                val count = if (hasFolders) preview.getValue("newDirectoryCount").jsonPrimitive.int else 0
                require(count in 0..32 && (count == 0 || before.isEmpty() && count < java.nio.file.Path.of(path).nameCount)) {
                    "Invalid folder preview"
                }
                WritePayload(path, after, before, count)
            } else {
                val all = preview.getValue("all").jsonPrimitive
                require(!all.isString) { "Invalid file preview replacement mode" }
                EditPayload(path, text("old"), text("new"), requireNotNull(all.booleanOrNull), after, before, adjusted)
            }
            return ToolApprovalRequest(type, title, text("description"), payload)
        }
    }
}

internal fun fileApprovalDetails(
    type: ToolApprovalType,
    path: String,
    before: String,
    after: String,
    description: String,
    oldString: String = "",
    newString: String = "",
    replaceAll: Boolean = false,
    newDirectoryCount: Int = 0,
    adjustedEdit: Boolean = false
): String = buildJsonObject {
    put("format", "intrapilot-file-preview-1")
    put("type", type.name)
    put("path", path)
    put("before", before)
    put("after", after)
    put("description", description.take(256))
    put("old", oldString)
    put("new", newString)
    put("all", replaceAll)
    if (adjustedEdit) put("adjusted", true)
    if (newDirectoryCount > 0) put("newDirectoryCount", newDirectoryCount)
}.toString()
