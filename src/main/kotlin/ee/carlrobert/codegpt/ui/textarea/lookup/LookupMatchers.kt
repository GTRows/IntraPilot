package ee.carlrobert.codegpt.ui.textarea.lookup

import com.intellij.openapi.util.TextRange
import com.intellij.psi.codeStyle.MinusculeMatcher
import com.intellij.psi.codeStyle.NameUtil

internal object LookupMatchers {
    fun createMatcher(searchText: String): LookupMatcher {
        val normalizedSearchText = searchText.trim()
        if (normalizedSearchText.isEmpty()) {
            return LookupMatcher(NameUtil.buildMatcher("*").build())
        }

        return LookupMatcher(
            NameUtil.buildMatcher(normalizedSearchText).build(),
            NameUtil.buildMatcher("*$normalizedSearchText*").build()
        )
    }
}

internal class LookupMatcher(
    private val primary: MinusculeMatcher,
    private val fallback: MinusculeMatcher? = null
) {
    fun matchingFragments(name: String): List<TextRange>? {
        val fragments = primary.matchingFragments(name)
        return if (fallback != null && fragments.isNullOrEmpty()) fallback.matchingFragments(name) else fragments
    }

    fun matchingDegree(name: String): Int {
        val fragments = primary.matchingFragments(name)
        return if (fallback != null && fragments.isNullOrEmpty()) {
            fallback.matchingDegree(name)
        } else {
            primary.matchingDegree(name, false, fragments)
        }
    }
}
