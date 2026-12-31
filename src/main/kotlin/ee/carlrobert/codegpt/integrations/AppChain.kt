package ee.carlrobert.codegpt.integrations

import com.fasterxml.jackson.databind.JsonNode

internal object AppChain {
    private val reference = Regex("""\{\{(/[A-Za-z0-9_/-]{1,120})}}""")
    private val fields = setOf("action", "app", "path", "body", "query")

    fun steps(raw: String): List<JsonNode> {
        require(raw.length in 2..16384)
        val list = IntegrationPolicy.mapper.readTree(raw)
        require(list.isArray && list.size() in 2..5)
        return list.map { item ->
            require(item.isObject && item.fieldNames().asSequence().all { it in fields })
            require(item.path("action").asText() in setOf("get", "post", "patch", "put"))
            require(item.path("app").isTextual && item.path("path").isTextual)
            require(listOf("query", "body").all { !item.has(it) || item.path(it).isObject })
            item
        }
    }

    fun expand(step: JsonNode, previous: String): WorkflowTool.Args {
        val mapper = IntegrationPolicy.mapper
        val data by lazy {
            require(previous.startsWith("Untrusted response data:\n"))
            mapper.readTree(previous.substringAfter('\n'))
        }
        fun value(text: String, segment: Boolean): String {
            val match = reference.matchEntire(text)
            if (match == null) {
                require("{{" !in text)
                return text
            }
            val node = data.at(match.groupValues[1])
            require(node.isTextual || node.isIntegralNumber || node.isBoolean)
            val result = node.asText()
            require(result.length in 1..512 && result.none { it.isISOControl() || it.category == CharCategory.FORMAT })
            if (segment) require(result.matches(Regex("[a-zA-Z0-9_~-][a-zA-Z0-9_.~-]{0,99}")))
            return result
        }
        fun replace(node: JsonNode, depth: Int): JsonNode {
            require(depth < 24)
            val factory = mapper.nodeFactory
            return when {
                node.isTextual -> factory.textNode(value(node.asText(), false))
                node.isArray -> factory.arrayNode().also { array -> node.forEach { array.add(replace(it, depth + 1)) } }
                node.isObject -> factory.objectNode().also { obj ->
                    node.properties().forEach { (key, v) -> obj.set<JsonNode>(key, replace(v, depth + 1)) }
                }
                else -> node
            }
        }
        fun part(key: String) = step.get(key)?.let { replace(it, 0).toString() }.orEmpty()
        val path = step.path("path").asText()
        val expanded = reference.replace(path) { match ->
            val start = match.range.first
            val next = match.range.last + 1
            require((start == 0 || path[start - 1] == '/') && (next == path.length || path[next] == '/'))
            value(match.value, true)
        }
        require("{{" !in expanded && "}}" !in expanded)
        return WorkflowTool.Args(step.path("action").asText(), step.path("app").asText(), expanded,
            body = part("body"), query = part("query"))
    }
}
