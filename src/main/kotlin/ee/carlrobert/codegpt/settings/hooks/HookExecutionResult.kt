package ee.carlrobert.codegpt.settings.hooks

sealed class HookExecutionResult {
    data class Success(val output: Map<String, Any>) : HookExecutionResult()
    data class Denied(val reason: String) : HookExecutionResult()
    data class Failure(val error: String) : HookExecutionResult()
    object Timeout : HookExecutionResult()
}
