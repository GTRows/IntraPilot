// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.chat

import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ex.ToolWindowManagerListener

class ChatToolWindowListener : ToolWindowManagerListener {

    override fun toolWindowShown(toolWindow: ToolWindow) {
        if ("ProxyAI" == toolWindow.id) {
            (toolWindow.contentManager.selectedContent?.component as? ChatToolWindowPanel)
                ?.requestFocusForInput()
        }
    }
}
