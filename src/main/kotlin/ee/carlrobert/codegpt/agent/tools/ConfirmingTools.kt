// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.tools.Tool
import ai.koog.serialization.typeToken
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalType
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.fileApprovalDetails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class ConfirmingWriteTool(
    private val delegate: WriteTool,
    private val approve: suspend (name: String, details: String) -> Boolean
) : Tool<WriteTool.Args, WriteTool.Result>(
    argsType = typeToken<WriteTool.Args>(),
    resultType = typeToken<WriteTool.Result>(),
    name = delegate.name,
    description = delegate.descriptor.description
) {

    override suspend fun execute(args: WriteTool.Args): WriteTool.Result {
        val mutation = try { delegate.prepareApproval(args) } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return WriteTool.Result.Error(args.filePath, error.message ?: "File approval preparation failed")
        }
        val details = fileApprovalDetails(ToolApprovalType.WRITE, mutation.path.toString(),
            mutation.before, mutation.after, "Write ${mutation.path.fileName}")
        val ok = approve("Write", details)
        if (!ok) {
            return WriteTool.Result.Error(
                filePath = args.filePath,
                error = "User rejected write operation"
            )
        }
        currentCoroutineContext().ensureActive()
        return delegate.executeApproved(args, mutation)
    }
}

class ConfirmingEditTool(
    private val delegate: EditTool,
    private val approve: suspend (name: String, details: String) -> Boolean
) : Tool<EditTool.Args, EditTool.Result>(
    argsType = typeToken<EditTool.Args>(),
    resultType = typeToken<EditTool.Result>(),
    name = delegate.name,
    description = delegate.descriptor.description
) {

    override suspend fun execute(args: EditTool.Args): EditTool.Result {
        val mutation = try { delegate.prepareApproval(args) } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return EditTool.Result.Error(args.filePath, error.message ?: "File approval preparation failed")
        }
        val details = fileApprovalDetails(ToolApprovalType.EDIT, mutation.path.toString(),
            mutation.before, mutation.after, args.shortDescription,
            ProjectFileAccess.normalizeText(args.oldString), ProjectFileAccess.normalizeText(args.newString), args.replaceAll)
        val ok = approve("Edit", details)
        if (!ok) {
            return EditTool.Result.Error(
                filePath = args.filePath,
                error = "User rejected edit operation"
            )
        }
        currentCoroutineContext().ensureActive()
        return delegate.executeApproved(args, mutation)
    }
}
