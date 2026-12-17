package ee.carlrobert.codegpt.agent.clients

import ai.koog.prompt.message.Message

internal fun projectRepeatedReads(messages: List<Message>): List<Message> {
    val calls = mutableMapOf<String, String>()
    val pages = mutableMapOf<Pair<String, String>, Int>()
    var projection: MutableList<Message>? = null
    for ((index, message) in messages.withIndex()) {
        when (message) {
            is Message.Tool.Call -> {
                if (message.tool == "Read") {
                    val id = message.id?.takeIf { it.isNotBlank() } ?: continue
                    calls[id] = message.content
                } else if (message.tool != "IntelliJSearch" && message.tool != "Diagnostics") {
                    calls.clear()
                    pages.clear()
                }
            }
            is Message.Tool.Result -> {
                val args = calls.remove(message.id ?: continue) ?: continue
                if (message.tool != "Read" || message.content.length < 128) continue
                val first = message.content.lineSequence().dropWhile {
                    it.isBlank() || it.startsWith("Note: If more context is needed, continue with offset=") ||
                        it.startsWith("Unsaved editor text.") || it.startsWith("Long line clipped.")
                }.firstOrNull() ?: continue
                if ('\t' !in first || first.substringBefore('\t').toIntOrNull() == null) continue
                val prior = pages.put(args to message.content, index) ?: continue
                val output = projection ?: messages.toMutableList().also { projection = it }
                val result = messages[prior] as Message.Tool.Result
                output[prior] = Message.Tool.Result(result.id, result.tool,
                    "Identical Read repeated later in this request. Use the later result.", result.metaInfo)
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
