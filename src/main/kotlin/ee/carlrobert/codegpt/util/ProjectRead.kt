package ee.carlrobert.codegpt.util

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Computable

internal fun <T> readNow(action: () -> T): T =
    ApplicationManager.getApplication().runReadAction(Computable { action() })
