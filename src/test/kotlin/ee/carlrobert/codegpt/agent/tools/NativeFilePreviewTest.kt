package ee.carlrobert.codegpt.agent.tools

import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.*
import org.junit.Assert.*
import org.junit.Test

class NativeFilePreviewTest {
    @Test fun capturedWritePreservesWhitespaceAndEmptyPreviousFile() {
        val details = fileApprovalDetails(ToolApprovalType.WRITE, "/synthetic/a.txt", "", "  \n", "Write file")
        val request = ToolApprovalRequest.fromDetails(ToolApprovalType.WRITE, "Write", details)
        val payload = request.payload as WritePayload
        assertEquals("", payload.beforeContent)
        assertEquals("  \n", payload.content)
    }

    @Test fun capturedEditIncludesExactWholeReplacementAndAllowsEmptyResult() {
        val details = fileApprovalDetails(ToolApprovalType.EDIT, "/synthetic/a.txt", "before\n", "", "Delete text", "before\n", "")
        val payload = ToolApprovalRequest.fromDetails(ToolApprovalType.EDIT, "Edit", details).payload as EditPayload
        assertEquals("before\n", payload.beforeContent)
        assertEquals("", payload.proposedContent)
        assertFalse(payload.replaceAll)
        assertThrows(Exception::class.java) { ToolApprovalRequest.fromDetails(ToolApprovalType.WRITE, "Write", details) }
    }

    @Test fun malformedPreviewCannotFallBackToPreviousToolArguments() {
        assertThrows(Exception::class.java) { ToolApprovalRequest.fromDetails(ToolApprovalType.EDIT, "Edit", "Description only") }
        val details = fileApprovalDetails(ToolApprovalType.WRITE, "/synthetic/a.txt", "before\r\n", "after", "Write")
        assertThrows(Exception::class.java) { ToolApprovalRequest.fromDetails(ToolApprovalType.WRITE, "Write", details) }
    }
}
