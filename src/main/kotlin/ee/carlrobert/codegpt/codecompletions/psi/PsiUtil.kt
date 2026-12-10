// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.codecompletions.psi

import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import com.intellij.openapi.application.ApplicationManager
import com.intellij.psi.PsiElement


fun PsiElement.filePath(): String {
    return ApplicationManager.getApplication()
        .runReadAction<String> { this.containingFile.virtualFile.path }
}

fun PsiElement.readText(): String {
    return ApplicationManager.getApplication().runReadAction<String> {
        val file = this.containingFile?.virtualFile ?: return@runReadAction ""
        if (!ModelFileAccess.isAllowed(file)) return@runReadAction ""
        this.text
    }
}