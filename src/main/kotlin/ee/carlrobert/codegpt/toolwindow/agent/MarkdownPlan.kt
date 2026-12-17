package ee.carlrobert.codegpt.toolwindow.agent

import ee.carlrobert.codegpt.agent.tools.TodoWriteTool.TodoItem
import ee.carlrobert.codegpt.agent.tools.TodoWriteTool.TodoStatus

internal data class PlanStep(
    val line: Int,
    val depth: Int,
    val text: String,
    val done: Boolean,
    val optional: Boolean,
    val excluded: String? = null
) {
    val open get() = !done && excluded == null
    val label get() = when {
        excluded != null -> "Excluded ($excluded) - $text"
        optional -> "Optional - $text"
        else -> text
    }

    fun todo() = TodoItem("  ".repeat(depth.coerceAtMost(10)) + label,
        if (done && excluded == null) TodoStatus.COMPLETED else TodoStatus.PENDING, label)
}

internal class MarkdownPlan private constructor(private val lines: List<String>, val steps: List<PlanStep>) {
    fun revise(changes: Map<Int, PlanStep>): MarkdownPlan {
        val updated = steps.map { original ->
            val replacement = changes[original.line] ?: original
            require(replacement.line == original.line && replacement.text == original.text &&
                replacement.depth == original.depth)
            replacement.copy(done = replacement.done && replacement.excluded == null)
        }.toMutableList()
        for (i in updated.indices.reversed()) {
            val step = updated[i]
            if (!step.done) continue
            var depth = Int.MAX_VALUE
            for (j in i + 1 until updated.size) {
                val child = updated[j]
                if (child.depth <= step.depth) break
                if (child.depth > depth) continue
                depth = child.depth
                if (child.open && !child.optional) {
                    updated[i] = step.copy(done = false)
                    break
                }
            }
        }
        return MarkdownPlan(lines, updated)
    }

    fun render(selected: Set<Int> = steps.map { it.line }.toSet()): String {
        val output = lines.toMutableList()
        for (step in steps.filter { it.line in selected }) {
            val original = lines[step.line]
            val mark = original.indexOf('[') + 1
            val status = if (step.done) (if (original[mark] == 'X') "X" else "x") else " "
            val text = original.replaceRange(mark, mark + 1, status)
            val withoutReason = exclusion.replace(text, "")
            val start = requireNotNull(task.matchEntire(withoutReason)?.groups?.get(3)).range.first
            val body = withoutReason.substring(start)
            val clean = withoutReason.take(start) + (if (step.optional) "[optional] " else "") +
                body.removePrefix("[optional] ")
            output[step.line] = if (step.excluded == null) clean else "$clean [excluded: " + step.excluded + "]"
        }
        return output.joinToString("\n")
    }

    fun selectedItems(selected: Set<Int>): String {
        val output = render().lines()
        return steps.filter { it.line in selected }.joinToString("\n") { output[it.line] }
    }

    fun openItems(selected: Set<Int>): String = steps.filter { it.open && it.line in selected }
        .joinToString("\n") { "- [ ] " + (if (it.optional) "[optional] " else "") + it.text }

    companion object {
        const val LIMIT = 64_000
        private val task = Regex("""^([ \t]*)(?:[-*+]|\d+[.)])\s+\[([ xX])]\s+(.+)$""")
        private val exclusion = Regex(""" \[excluded: ([^\]\r\n]{1,160})]\s*$""")

        fun parse(text: String): MarkdownPlan {
            require(text.length <= LIMIT && '\u0000' !in text)
            val lines = text.lines()
            var fence: String? = null
            val rows = mutableListOf<PlanStep>()
            for ((line, value) in lines.withIndex()) {
                val trimmed = value.trimStart()
                val marker = trimmed.takeWhile { it == trimmed.firstOrNull() }
                if (marker.length >= 3 && marker[0] in listOf('~', 96.toChar())) {
                    if (fence == null) fence = marker
                    else if (marker.startsWith(fence) && trimmed.drop(marker.length).isBlank()) fence = null
                    continue
                }
                if (fence != null) continue
                val match = task.matchEntire(value) ?: continue
                val body = match.groupValues[3].trim()
                val reason = exclusion.find(body)?.groupValues?.get(1)
                val title = exclusion.replace(body, "").removePrefix("[optional] ").trim()
                require(title.length in 1..512 && rows.size < 100)
                val indent = match.groupValues[1].replace("\t", "    ").length
                rows.add(PlanStep(line, indent, title, match.groupValues[2] != " ",
                    body.startsWith("[optional] "), reason))
            }
            return MarkdownPlan(lines, rows).revise(emptyMap())
        }

        fun enforceRequired(items: List<TodoItem>): List<TodoItem> {
            if (items.size > 100 || items.none { it.content.firstOrNull()?.isWhitespace() == true }) return items
            val steps = items.mapIndexed { index, item ->
                PlanStep(index, item.content.takeWhile(Char::isWhitespace).replace("\t", "    ").length,
                    item.content, item.status == TodoStatus.COMPLETED, item.content.trimStart().startsWith("[optional] "))
            }
            val corrected = MarkdownPlan(emptyList(), steps).revise(emptyMap())
            return items.mapIndexed { index, item ->
                if (item.status == TodoStatus.COMPLETED && !corrected.steps[index].done) item.copy(status = TodoStatus.PENDING)
                else item
            }
        }

        fun fromTodos(items: List<TodoItem>): String = items.take(100).joinToString("\n") {
            val content = it.content.replace('\n', ' ').replace('\r', ' ')
            val mark = if (it.status == TodoStatus.COMPLETED) "x" else " "
            content.takeWhile(Char::isWhitespace) + "- [$mark] " + content.trimStart().take(512)
        }

        fun requirements(text: String): String {
            val entries = text.lineSequence().map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith('#') }.take(40).toList()
            return buildString {
                appendLine("# Requirements and verification")
                appendLine("| ID | Requirement | Design | Task | Acceptance test | Evidence |")
                appendLine("| --- | --- | --- | --- | --- | --- |")
                entries.forEachIndexed { i, value ->
                    val requirement = value.take(360).replace("|", "\\|")
                    appendLine("| R" + (i + 1) + " | $requirement | TBD | T" + (i + 1) + " | A" + (i + 1) + " | Pending |")
                }
                entries.indices.forEach {
                    val id = it + 1
                    appendLine("- [ ] T$id implement R$id")
                    appendLine("  - [ ] A$id verify R$id and record evidence")
                }
            }
        }

        fun regression(issue: String) = """# Regression plan
${issue.take(4000)}
- [ ] Reproduce the reported defect
  - [ ] Record the synthetic input and observed behavior
  - [ ] Add a failing test for the observed behavior
- [ ] Verify the expected behavior
  - [ ] Define the expected output and pass the regression test
- [ ] Preserve existing behavior
  - [ ] Test adjacent scenarios that must remain unchanged
  - [ ] Record the checks and any unverified cases"""
    }
}
