// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.nextedit

import ee.carlrobert.codegpt.util.readNow
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import ee.carlrobert.codegpt.codecompletions.CompletionProgressNotifier
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.ServiceType

object NextEditCoordinator {

    fun requestNextEdit(editor:Editor,fileContent:String,caretOffset:Int=readNow {editor.caretModel.offset},addToQueue:Boolean=false) {
        require(service<ModelSettings>().getModelSelection(FeatureType.NEXT_EDIT)!=null) {"Choose a configured internal model"}
        throw UnsupportedOperationException("The internal Next Edit protocol requires a reviewed integration")
    }
}
