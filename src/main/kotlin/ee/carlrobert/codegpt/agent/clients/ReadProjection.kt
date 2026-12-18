package ee.carlrobert.codegpt.agent.clients

import ai.koog.prompt.message.Message
import ee.carlrobert.codegpt.agent.ToolSpecs
import ee.carlrobert.codegpt.agent.tools.ReadTool

private fun pageKey(raw: String): String {
    val args = ToolSpecs.decodeArgsOrNull(ReadTool.NAME, raw) as? ReadTool.Args ?: return raw
    return kotlinx.serialization.json.Json.encodeToString(ReadTool.Args.serializer(),
        args.copy(offset = args.offset ?: 1, column = args.column?.takeUnless { it == 1 }))
}

internal fun projectRepeatedReads(messages: List<Message>): List<Message> {
    val calls = mutableMapOf<String, Message.Tool.Call>()
    val pages = mutableMapOf<Pair<String, String>, Int>()
    var projection: MutableList<Message>? = null
    for ((index, message) in messages.withIndex()) {
        when (message) {
            is Message.Tool.Call -> {
                if (message.tool == "Read" || message.tool == "IntelliJSearch") {
                    val id = message.id?.takeIf { it.isNotBlank() } ?: continue
                    calls[id] = message
                } else if (message.tool != "Diagnostics") {
                    calls.clear()
                    pages.clear()
                }
            }
            is Message.Tool.Result -> {
                val call = calls.remove(message.id ?: continue) ?: continue
                if (message.tool != call.tool || message.content.length < 128) continue
                val key = if (message.tool == "Read") {
                    val first = message.content.lineSequence().dropWhile {
                        it.isBlank() || it.startsWith("Note: If more context is needed, continue with offset=") ||
                            it.startsWith("Unsaved editor text.") || it.startsWith("Long line clipped.")
                    }.firstOrNull() ?: continue
                    if ('\t' !in first || first.substringBefore('\t').toIntOrNull() == null) continue
                    "Read:" + pageKey(call.content)
                } else {
                    if (!message.content.startsWith("Pattern: ") || "\nTotal matches: " !in message.content) continue
                    val args = ee.carlrobert.codegpt.agent.strategy.searchKey(call) ?: continue
                    "Search:" + kotlinx.serialization.json.Json.encodeToString(
                        ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Args.serializer(), args)
                }
                val prior = pages.put(key to message.content, index) ?: continue
                val output = projection ?: messages.toMutableList().also { projection = it }
                val result = messages[prior] as Message.Tool.Result
                output[prior] = Message.Tool.Result(result.id, result.tool,
                    "Identical ${message.tool} repeated later in this request. Use the later result.", result.metaInfo)
            }
            is Message.User -> {
                calls.clear()
                pages.clear()
            }
            else -> Unit
        }
    }
    return projection ?: messages
}
