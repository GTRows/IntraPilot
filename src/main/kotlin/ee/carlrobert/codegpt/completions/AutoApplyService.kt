// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.completions

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import java.util.regex.Pattern

@Service
class AutoApplyService {

    companion object {
        private val UPDATED_CODE_PATTERN =
            Pattern.compile("<\\|updated_code\\|>(.*?)<\\|/updated_code\\|>", Pattern.DOTALL)
    }

    fun applyCode(params:AutoApplyParameters,originalCode:String):String {
        return applyCodeWithDefault(params)
    }


    private fun applyCodeWithDefault(params: AutoApplyParameters): String {
        return extractUpdatedCode(service<CompletionService>().autoApply(params))
    }


    private fun extractUpdatedCode(content: String): String {
        val matcher = UPDATED_CODE_PATTERN.matcher(content)
        return if (matcher.find()) {
            matcher.group(1).trim()
        } else {
            content
        }
    }
}
