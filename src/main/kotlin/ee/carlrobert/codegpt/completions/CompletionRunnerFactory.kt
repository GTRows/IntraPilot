// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.completions

internal object CompletionRunnerFactory {
    fun create(request: CompletionRunnerRequest): CompletionRunner {
        return when (request) {
            is CompletionRunnerRequest.Chat ->
                if (shouldUseAgentRunner(request)) AgentCompletionRunner else ChatStreamingCompletionRunner

            is CompletionRunnerRequest.Streaming -> StreamingCompletionRunner
        }
    }

    private fun shouldUseAgentRunner(request:CompletionRunnerRequest.Chat):Boolean {
        return request.callParameters.requestType != RequestType.NORMAL_REQUEST
    }

}
