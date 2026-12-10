# Getting Started

<!-- Modified by the IntraPilot contributors. -->

IntraPilot requires IntelliJ IDEA 2026.1 and an approved, organization-hosted OpenAI-compatible Chat Completions endpoint. Ask your administrator for the endpoint, model ID, and any required API key.

1. In IntelliJ IDEA, open **Settings → Plugins**, then select **Install Plugin from Disk** from the gear menu. Select the verified ZIP supplied by your organization and restart IntelliJ IDEA.
2. Open **Settings → Tools → IntraPilot → Connections → Model Server**. Configure the approved endpoint and model ID in **Chat Completions**. Enter an API key when the endpoint requires one. The IDE stores the key in its local credential store.
3. Have your administrator provision the connection policy matching the IDE's connection ID, HTTPS route, selected model, and pinned private IPv4 address. The policy is stored as `intrapilot/approved-connections.json` under the IDE configuration directory. The optional credential binding is a reference to the current IDE credential entry.
4. Click **Test Connection**. Select the approved model roles in **Settings → Tools → IntraPilot → Models**. Open **IntraPilot → Chat** and send a short synthetic prompt before using project context.

## Inline help and Autocomplete

By default, select code in the editor and click **IntraPilot** in the selection toolbar to open inline help. Enter your instructions and submit when ready. This uses the approved model selected for **Inline Edit**.

To use automatic suggestions, choose **Standalone line comments (automatic)** under **Chat and Editor → Code Completion → Inline help trigger**. In the connection's **Code Completions** tab, configure the approved endpoint and `model` request field, and enable code completions. For a Chat Completions endpoint, select **Chat-based FIM**. Save the connection, then select the model under **Models → Autocomplete**.

## Model requests and file edits

A request can include prompts, code, file references, and tool results relevant to the task. Those inputs go to the approved model server. Review the IDE preview before approving an Agent file change. See [Privacy and Security](docs/pages/privacy.mdx).
