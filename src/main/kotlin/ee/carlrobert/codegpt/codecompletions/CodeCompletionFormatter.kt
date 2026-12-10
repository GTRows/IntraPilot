// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.codecompletions

import com.intellij.lang.LanguageCommenters
import com.intellij.lang.LanguageParserDefinitions
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.util.TextRange
import org.apache.commons.text.similarity.LevenshteinDistance
import kotlin.math.min

class CodeCompletionFormatter(private val editor: Editor) {

    companion object {
        private val OPENING_BRACKETS = listOf('(', '[', '{')
        private val CLOSING_BRACKETS = listOf(')', ']', '}')
        private val QUOTES = listOf('\'', '"', '`')
        private val BRACKET_PAIRS = mapOf(
            '(' to ')',
            '[' to ']',
            '{' to '}'
        )
    }

    private val languageId = editor.virtualFile?.fileType?.name
    private val cursorPosition = runReadAction { editor.caretModel.offset }
    private val document = editor.document
    private val lineNumber = document.getLineNumber(cursorPosition)
    private val lineStartOffset = document.getLineStartOffset(lineNumber)
    private val lineEndOffset = document.getLineEndOffset(lineNumber)
    private val textAfterCursor = document.getText(TextRange(cursorPosition, lineEndOffset))
    private val charAfterCursor = if (textAfterCursor.isNotEmpty()) textAfterCursor[0] else ' '
    private val charBeforeCursor = if (cursorPosition > lineStartOffset)
        document.getText(TextRange(cursorPosition - 1, cursorPosition))[0] else ' '
    private var completion = ""
    private var originalCompletion = ""

    fun format(completion: String): String {
        this.completion = ""
        this.originalCompletion = completion

        val commentIndent = standaloneLineCommentIndent(editor, cursorPosition)
        val formatted = this
            .matchCompletionBrackets()
            .removeSuffix()
            .removeDuplicateQuotes()
            .removeMiddleQuotes()
            .ignoreBlankLines()
            .removeOverlapText()
            .trimStart(keepIndent = commentIndent != null)
            .preventDuplicates()
            .getCompletion()

        if (commentIndent == null || formatted.isEmpty()) return formatted

        return "\n" + formatted.trimIndent().trimStart('\n').lineSequence()
            .joinToString("\n") { line -> if (line.isBlank()) "" else commentIndent + line }
    }

    private fun isMatchingPair(open: Char?, close: Char?): Boolean {
        return BRACKET_PAIRS[open] == close
    }

    private fun removeSuffix(): CodeCompletionFormatter {
        completion = completion.removeSuffix(textAfterCursor)
        return this
    }

    private fun matchCompletionBrackets(): CodeCompletionFormatter {
        var accumulatedCompletion = ""
        val openBrackets = mutableListOf<Char>()
        var inString = false
        var stringChar = ' '

        for (char in originalCompletion) {
            if (char in QUOTES) {
                if (!inString) {
                    inString = true
                    stringChar = char
                } else if (char == stringChar) {
                    inString = false
                    stringChar = ' '
                }
            }

            if (!inString) {
                if (char in OPENING_BRACKETS) {
                    openBrackets.add(char)
                } else if (char in CLOSING_BRACKETS) {
                    val lastOpen = openBrackets.lastOrNull()
                    if (lastOpen != null && isMatchingPair(lastOpen, char)) {
                        openBrackets.removeAt(openBrackets.size - 1)
                    } else {
                        break
                    }
                }
            }

            accumulatedCompletion += char
        }

        completion = accumulatedCompletion.trimEnd().ifEmpty { originalCompletion.trimEnd() }

        return this
    }

    private fun ignoreBlankLines(): CodeCompletionFormatter {
        if (completion.trimStart().isEmpty() && originalCompletion != "\n") {
            completion = completion.trim()
        }

        return this
    }

    private fun removeOverlapText(): CodeCompletionFormatter {
        val after = textAfterCursor.trim()
        if (after.isEmpty() || completion.isEmpty()) return this

        val maxLength = min(completion.length, after.length)
        var overlapLength = 0

        for (length in maxLength downTo 1) {
            val endOfCompletion = completion.takeLast(length)
            val startOfAfter = after.take(length)
            if (endOfCompletion == startOfAfter) {
                overlapLength = length
                break
            }
        }

        if (overlapLength > 0) {
            completion = completion.dropLast(overlapLength)
        }

        return this
    }

    private fun isCursorAtMiddleOfWord(): Boolean {
        val isAfterWord = charAfterCursor.toString().matches(Regex("\\w"))
        val isBeforeWord = charBeforeCursor.toString().matches(Regex("\\w"))

        if (!isAfterWord || !isBeforeWord) return false

        if (languageId?.lowercase() in listOf("javascript", "typescript", "php")) {
            if (charBeforeCursor == '$' || charAfterCursor == '$') {
                return true
            }
        }

        if (charBeforeCursor == '_' || charAfterCursor == '_') {
            return true
        }

        return true
    }

    private fun removeMiddleQuotes(): CodeCompletionFormatter {
        if (isCursorAtMiddleOfWord()) {
            if (completion.isNotEmpty() && completion[0] in QUOTES) {
                completion = completion.substring(1)
            }

            if (completion.isNotEmpty() && completion.last() in QUOTES) {
                completion = completion.dropLast(1)
            }
        }

        return this
    }

    private fun isSimilarCode(s1: String, s2: String): Double {
        val distance = LevenshteinDistance.getDefaultInstance().apply(s1, s2)
        val maxLength = maxOf(s1.length, s2.length)
        return 1.0 - (distance.toDouble() / maxLength)
    }

    private fun removeDuplicateQuotes(): CodeCompletionFormatter {
        val trimmedCharAfterCursor = charAfterCursor.toString().trim()
        val normalizedCompletion = completion.trim()
        val lastCharOfCompletion =
            if (normalizedCompletion.isNotEmpty()) normalizedCompletion.last() else ' '

        if (trimmedCharAfterCursor.isNotEmpty() &&
            (normalizedCompletion.endsWith("',") ||
                    normalizedCompletion.endsWith("\",") ||
                    normalizedCompletion.endsWith("`,") ||
                    (normalizedCompletion.endsWith(",") && trimmedCharAfterCursor[0] in QUOTES))
        ) {
            completion = completion.dropLast(2)
        } else if ((normalizedCompletion.endsWith("'") ||
                    normalizedCompletion.endsWith("\"") ||
                    normalizedCompletion.endsWith("`")) &&
            trimmedCharAfterCursor.isNotEmpty() && trimmedCharAfterCursor[0] in QUOTES
        ) {
            completion = completion.dropLast(1)
        } else if (lastCharOfCompletion in QUOTES &&
            trimmedCharAfterCursor.isNotEmpty() &&
            trimmedCharAfterCursor[0] == lastCharOfCompletion
        ) {
            completion = completion.dropLast(1)
        }

        return this
    }

    private fun preventDuplicates(): CodeCompletionFormatter {
        val lineCount = document.lineCount
        val originalNormalized = originalCompletion.trim()

        if (originalCompletion.lines().size >= 3 && document.text.contains(originalCompletion)) {
            completion = ""
            return this
        }

        for (i in 1..3) {
            val nextLineIndex = lineNumber + i
            if (nextLineIndex >= lineCount) break

            val nextLineStartOffset = document.getLineStartOffset(nextLineIndex)
            val nextLineEndOffset = document.getLineEndOffset(nextLineIndex)
            val nextLine = document.getText(TextRange(nextLineStartOffset, nextLineEndOffset))
            val nextLineNormalized = nextLine.trim()

            if (nextLineNormalized == originalNormalized) {
                completion = ""
                break
            }

            if (isSimilarCode(nextLineNormalized, originalNormalized) > 0.8) {
                completion = ""
                break
            }
        }

        return this
    }

    private fun getCompletion(): String {
        if (completion.trim().isEmpty()) {
            completion = ""
        }
        return completion
    }

    private fun trimStart(keepIndent: Boolean): CodeCompletionFormatter {
        val firstNonSpaceIndex = completion.indexOfFirst { !it.isWhitespace() }
        if (!keepIndent && firstNonSpaceIndex > 0 && (cursorPosition - lineStartOffset) <= firstNonSpaceIndex) {
            completion = completion.trimStart()
        }

        return this
    }
}

internal fun standaloneLineCommentIndent(editor: Editor, offset: Int, requireContent: Boolean = false): String? {
    val document = editor.document
    if (offset !in 0..document.textLength) return null
    val line = document.getLineNumber(offset)
    if (document.getText(TextRange(offset, document.getLineEndOffset(line))).isNotBlank()) return null

    val start = document.getLineStartOffset(line)
    val before = document.getText(TextRange(start, offset))
    val indent = before.takeWhile { it == ' ' || it == '\t' }
    val commentStart = start + indent.length
    if (commentStart == offset) return null

    val iterator = (editor as? EditorEx)?.highlighter?.createIterator(commentStart) ?: return null
    if (iterator.atEnd() || iterator.start != commentStart) return null

    val token = iterator.tokenType
    val definition = LanguageParserDefinitions.INSTANCE.forLanguage(token.language) ?: return null
    val prefix = LanguageCommenters.INSTANCE.forLanguage(token.language)?.lineCommentPrefix ?: return null
    if (!definition.commentTokens.contains(token) || !before.startsWith(prefix, indent.length)) return null
    if (requireContent && before.substring(indent.length + prefix.length).isBlank()) return null
    return indent
}
