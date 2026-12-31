package ee.carlrobert.codegpt.ui.textarea.lookup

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
    fun matches(name: String) = primary.matches(name) || fallback?.matches(name) == true

    fun matchingDegree(name: String): Int =
        if (fallback != null && !primary.matches(name)) fallback.matchingDegree(name)
        else primary.matchingDegree(name)
}
