package ee.carlrobert.codegpt.treesitter

import org.treesitter.*

object ScriptBody {
    private fun TSNode.field(key: String) = getChildByFieldName(key)?.takeUnless { it.isNull }
    private fun TSNode.children() = (0 until namedChildCount).asSequence().map { getNamedChild(it) }

    fun resolve(ext: String, text: String, symbol: String, line: Int?, body: String, check: () -> Unit): IntRange? {
        val owner = symbol.substringBefore('#')
        val wanted = symbol.substringAfter('#', "")
        if (wanted.isBlank() || '#' in wanted) return null
        val language = when (ext) {
            "js", "mjs", "cjs", "jsx" -> TreeSitterJavascript()
            "ts", "mts", "cts" -> TreeSitterTypescript()
            else -> return null
        }
        val parser = TSParser()
        if (!parser.setLanguage(language)) return null
        parser.setTimeoutMicros(500_000L)
        fun locate(source: String): IntRange? {
            check()
            val bytes = source.toByteArray(Charsets.UTF_16LE)
            val reader = TSReader { buffer, offset, _ ->
                val count = minOf(buffer.size, bytes.size - offset).coerceAtLeast(0)
                if (count > 0) bytes.copyInto(buffer, 0, offset, offset + count)
                count
            }
            val tree = parser.parse(ByteArray(8192), null, reader, TSInputEncoding.TSInputEncodingUTF16) ?: return null
            val root = tree.rootNode
            if (root.hasError() || root.endByte != bytes.size) return null
            fun TSNode.slice() = source.substring(startByte / 2, endByte / 2)
            var found: IntRange? = null
            fun accept(binding: TSNode, function: TSNode): Boolean {
                check()
                val name = binding.field("name") ?: return true
                if (name.type !in setOf("identifier", "property_identifier") || name.slice() != wanted ||
                    (line != null && name.startPoint.row + 1 != line)) return true
                val block = function.field("body") ?: return false
                if (found != null || block.type != "statement_block") return false
                found = block.startByte / 2 until block.endByte / 2
                return true
            }
            for (item in root.children()) {
                check()
                val node = if (item.type == "export_statement") item.field("declaration") ?: continue else item
                when (node.type) {
                    "function_declaration", "generator_function_declaration" ->
                        if (owner.isEmpty() && !accept(node, node)) return null
                    "lexical_declaration", "variable_declaration" -> if (owner.isEmpty()) {
                        for (binding in node.children().filter { it.type == "variable_declarator" }) {
                            val value = binding.field("value") ?: continue
                            if (value.type in setOf("arrow_function", "function_expression", "generator_function") &&
                                !accept(binding, value)) return null
                        }
                    }
                    "class_declaration", "abstract_class_declaration" -> if (owner.isNotEmpty() &&
                        node.field("name")?.slice() == owner) {
                        val members = node.field("body") ?: return null
                        for (method in members.children().filter { it.type == "method_definition" }) {
                            if (!accept(method, method)) return null
                        }
                    }
                }
            }
            return found
        }
        val old = locate(text) ?: return null
        val updated = locate(text.replaceRange(old, body)) ?: return null
        return old.takeIf { updated.first == old.first && updated.last + 1 == old.first + body.length }
    }
}
