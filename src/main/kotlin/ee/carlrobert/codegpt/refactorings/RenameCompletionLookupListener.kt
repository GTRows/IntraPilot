// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.refactorings

import com.intellij.codeInsight.completion.PrefixMatcher
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.lookup.Lookup
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInsight.lookup.LookupManagerListener
import com.intellij.codeInsight.lookup.impl.LookupImpl
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.runInEdt
import ee.carlrobert.codegpt.util.readNow
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.psi.PsiFile
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.CodeGPTKeys.IS_PROMPT_TEXT_FIELD_DOCUMENT
import ee.carlrobert.codegpt.Icons
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.codecompletions.CompletionProgressNotifier
import ee.carlrobert.codegpt.completions.CompletionService
import ee.carlrobert.codegpt.completions.LookupCompletionParameters
import ee.carlrobert.codegpt.settings.configuration.ConfigurationSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.ui.OverlayUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class RenameCompletionLookupListener : LookupManagerListener {

    companion object {
        private val logger = thisLogger()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun activeLookupChanged(oldLookup: Lookup?, newLookup: Lookup?) {
        if (newLookup !is LookupImpl) {
            return
        }

        val isPromptTextFieldDocument =
            IS_PROMPT_TEXT_FIELD_DOCUMENT[newLookup.editor.document] ?: false
        if (isPromptTextFieldDocument || !isNameLookupEnabled()) return

        val project = newLookup.editor.project ?: return
        val file = newLookup.editor.virtualFile?.takeIf { it.isInLocalFileSystem } ?: return
        val context = newLookup.psiElement?.context ?: return
        if (context is PsiFile || context.getUserData(DefaultNameSuggestionProvider.KEY) != true) return
        context.putUserData(DefaultNameSuggestionProvider.KEY, null)

        scope.launch {
            if (ModelFileAccess.projectPath(project, file.path) == null) return@launch
            val code = readNow {
                context.takeIf { !project.isDisposed && it.isValid && it.containingFile?.virtualFile == file }?.text
            }?.takeIf { it.isNotBlank() } ?: return@launch
            if (!isNameLookupEnabled()) return@launch

            val progress = CompletionProgressNotifier.begin(project, CodeGPTBundle.get("requestProgress.rename"))
            try {
                val lookupCompletion = service<CompletionService>()
                    .getLookupCompletion(LookupCompletionParameters(code))
                if (lookupCompletion.isNotEmpty()) {
                    addCompletionLookupValues(newLookup, lookupCompletion)
                }
            } catch (ex: Exception) {
                logger.error("Something went wrong while requesting completion lookup values.", ex)
            } finally {
                progress.close()
            }
        }
    }

    private fun isNameLookupEnabled(): Boolean = ConfigurationSettings.getState().methodNameGenerationEnabled &&
        CompletionService.isRequestAllowed(FeatureType.CHAT) && CompletionService.isRequestAllowed(FeatureType.LOOKUP)

    private fun addCompletionLookupValues(lookup: LookupImpl, response: String) {
        val values = response.split(",".toRegex())
            .map { it.trim() }
            .dropLastWhile { it.isEmpty() }
            .toTypedArray()

        runInEdt {
            for (value in values) {
                val prioritizedLookupElement = PrioritizedLookupElement.withPriority(
                    LookupElementBuilder
                        .create(value)
                        .withIcon(Icons.DefaultSmall)
                        .withLookupString(value),
                    1.0
                )
                if (!lookup.isLookupDisposed) {
                    lookup.addItem(prioritizedLookupElement, com.intellij.codeInsight.completion.impl.CamelHumpMatcher(""))
                }
            }
            if (!lookup.isLookupDisposed) {
                lookup.refreshUi(true, true)
            }
        }
    }
}
