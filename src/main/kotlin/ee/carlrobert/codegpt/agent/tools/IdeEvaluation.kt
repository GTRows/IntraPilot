package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import javax.swing.Icon

internal object IdeEvaluation {
    suspend fun read(evaluator: XDebuggerEvaluator, expression: String, source: XSourcePosition?): String {
        val result = CompletableDeferred<String>()
        val node = object : XValueNode {
            override fun isObsolete() = result.isCompleted
            override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) = Unit
            override fun setPresentation(icon: Icon?, type: String?, value: String, hasChildren: Boolean) {
                result.complete(value.take(2048))
            }
            override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) {
                val renderer = Preview()
                presentation.renderValue(renderer)
                result.complete(renderer.text.toString())
            }
        }
        try {
            evaluator.evaluate(expression, object : XDebuggerEvaluator.XEvaluationCallback {
                override fun evaluated(value: XValue) {
                    if (!result.isCompleted) value.computePresentation(node, XValuePlace.TREE)
                }
                override fun errorOccurred(errorMessage: String) {
                    result.complete("Evaluation failed. Inspect the selected frame in the IDE.")
                }
            }, source)
            val text = withTimeoutOrNull(15_000) { result.await() }
                ?: return "Evaluation timed out. Side effects unknown. Do not retry."
            return text.filter { (!it.isISOControl() || it == '\n') && it.category != CharCategory.FORMAT }
                .ifEmpty { "[empty value]" }
        } finally {
            result.cancel()
        }
    }

    private class Preview : XValuePresentation.XValueTextRenderer {
        val text = StringBuilder()
        override fun renderValue(value: String) { text.append(value.take(2048 - text.length)) }
        override fun renderValue(value: String, key: TextAttributesKey) = renderValue(value)
        override fun renderStringValue(value: String) = renderValue(value)
        override fun renderStringValue(value: String, additionalSpecialCharsToHighlight: String?, maxLength: Int) = renderValue(value)
        override fun renderKeywordValue(value: String) = renderValue(value)
        override fun renderNumericValue(value: String) = renderValue(value)
        override fun renderComment(comment: String) = renderValue(comment)
        override fun renderSpecialSymbol(symbol: String) = renderValue(symbol)
        override fun renderError(error: String) = renderValue("[error]")
    }
}
