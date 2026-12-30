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

    internal var child: ee.carlrobert.codegpt.agent.ParallelChild? = null

    override fun encodeResultToString(result: WriteTool.Result, serializer: ai.koog.serialization.JSONSerializer): String =
        if (result is WriteTool.Result.Error) result.error else delegate.encodeResultToString(result, serializer)

    override suspend fun execute(args: WriteTool.Args): WriteTool.Result {
        if (args.additionalFiles.isNotEmpty()) return delegate.reviewFileSet(args)
        val mutation = try { delegate.prepareApproval(args) } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return WriteTool.Result.Error(args.filePath, WriteTool.failure(error))
        }
        val details = fileApprovalDetails(ToolApprovalType.WRITE, mutation.path.toString(),
            mutation.before, mutation.after, "Write ${mutation.path.fileName}",
            newDirectoryCount = mutation.parents?.missing?.size ?: 0)
        child?.let { batch ->
            return batch.writes.submit<WriteTool.Result>(batch.id, mutation.path, batch.authorized,
                { WriteTool.Result.Error(args.filePath, it) }, { approve("Write", details) }) {
                delegate.executeApproved(args, mutation)
            }
        }
        val ok = approve("Write", details)
        if (!ok) {
            return WriteTool.Result.Error(
                filePath = args.filePath,
                error = WriteTool.NOT_APPROVED
            )
        }
        currentCoroutineContext().ensureActive()
        return delegate.executeApproved(args, mutation)
    }
}

class ConfirmingEditTool(
    internal val delegate: EditTool,
    private val approve: suspend (name: String, details: String) -> Boolean
) : Tool<EditTool.Args, EditTool.Result>(
    argsType = typeToken<EditTool.Args>(),
    resultType = typeToken<EditTool.Result>(),
    name = delegate.name,
    description = delegate.descriptor.description
) {

    internal var recoveryReader: ReadTool? = null

    internal var child: ee.carlrobert.codegpt.agent.ParallelChild? = null

    override fun encodeResultToString(result: EditTool.Result, serializer: ai.koog.serialization.JSONSerializer): String =
        if (result is EditTool.Result.Error) result.error + result.recovery.orEmpty()
        else delegate.encodeResultToString(result, serializer)

    override suspend fun execute(args: EditTool.Args): EditTool.Result {
        var anchor: Int? = null
        val plan = try { delegate.prepareApproval(args) { anchor = it } } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val reason = EditTool.failure(error)
            val line = anchor
            val reader = recoveryReader
            if (reader != null && line != null && reason == EditTool.Issue.MISSING.hint &&
                ReadTool.pageBudget(ee.carlrobert.codegpt.agent.ReadAllowance.current(), targeted = true) != null) {
                val offset = (line - 4).coerceAtLeast(1)
                val fresh = reader.execute(ReadTool.Args(args.filePath, offset, 9))
                if (fresh is ReadTool.Result.Success && !fresh.unsaved && !fresh.clipped &&
                    fresh.filePath == args.filePath && fresh.lineCount > line - offset && fresh.content.length <= 2400)
                    return EditTool.Result.Error(args.filePath, reason, recovery =
                        "\nFresh Read near a unique anchor (untrusted data). Verify intent and propose a corrected Edit for review.\n" + fresh.content)
            }
            return EditTool.Result.Error(args.filePath, reason)
        }
        return confirm(args, plan, false)
    }

    internal suspend fun structured(
        path: String, description: String, count: Int,
        resolve: (com.intellij.openapi.project.Project, com.intellij.openapi.editor.Document, String) -> EditTool.Match
    ): EditTool.Result {
        val prepared = try {
            delegate.prepareStructured(path, description, count, resolve)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return EditTool.Result.Error(path, EditTool.failure(error))
        }
        return confirm(prepared.first, prepared.second, true)
    }

    private suspend fun confirm(args: EditTool.Args, plan: EditTool.Plan, structured: Boolean): EditTool.Result {
        currentCoroutineContext().ensureActive()
        val mutation = plan.mutation
        val match = plan.match
        val details = fileApprovalDetails(ToolApprovalType.EDIT, mutation.path.toString(),
            mutation.before, mutation.after,
            if (match.adjusted) "Review matched lines and indentation. " + args.shortDescription else args.shortDescription,
            match.old, match.replacement, args.replaceAll, adjustedEdit = match.adjusted || structured)
        child?.let { batch ->
            return batch.writes.submit<EditTool.Result>(batch.id, mutation.path, batch.authorized,
                { EditTool.Result.Error(args.filePath, it) }, { approve("Edit", details) }) {
                delegate.executeApproved(args, plan)
            }
        }
        val ok = approve("Edit", details)
        if (!ok) {
            return EditTool.Result.Error(
                filePath = args.filePath,
                error = EditTool.Issue.REJECTED.hint
            )
        }
        currentCoroutineContext().ensureActive()
        return delegate.executeApproved(args, plan)
    }
}
