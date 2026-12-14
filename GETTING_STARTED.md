# Getting Started

<!-- Modified by the IntraPilot contributors. -->

IntraPilot requires IntelliJ IDEA 2025.2.4 (build 252.27397.103) or later in the 252 release line on Windows x64 and an approved, organization-hosted OpenAI-compatible Chat Completions endpoint. Ask your administrator for the endpoint, model ID, and any required API key.

1. In IntelliJ IDEA, open **Settings → Plugins**, then select **Install Plugin from Disk** from the gear menu. Select the verified ZIP supplied by your organization and restart IntelliJ IDEA.
2. Open **Settings → Tools → IntraPilot → Connections → Model Server**. Configure the approved endpoint and model ID in **Chat Completions**. Enter an API key when the endpoint requires one. The IDE stores the key in its local credential store.
3. Click **Apply**, then **Test Connection**. The test sends a short synthetic Chat Completions request. Only a valid assistant reply creates a new local registration for the exact endpoint, model and private IPv4 addresses. An existing managed policy takes precedence. If certificate validation fails, check the server chain and trusted certificates in IntelliJ IDEA with your organization.
4. Select the model roles in **Settings → Tools → IntraPilot → Models**. Open **IntraPilot → Chat** and send a short synthetic prompt before using project context. After changing the URL, model, or key, apply the changes and test the connection again.

Interactive model connections use IntelliJ IDEA server certificate settings. If you enable automatic acceptance of untrusted certificates in the IDE, a forged certificate for the same hostname could be accepted. Use a trusted organizational certificate authority and keep automatic acceptance disabled where possible.

## Inline help and Autocomplete

By default, select code in the editor and click **IntraPilot** in the selection toolbar to open inline help. Enter your instructions and submit when ready. This uses the approved model selected for **Inline Edit**.

To use automatic suggestions, choose **Standalone line comments (automatic)** under **Chat and Editor → Code Completion → Inline help trigger**. In the connection's **Code Completions** tab, configure the approved endpoint and `model` request field, and enable code completions. For a Chat Completions endpoint, select **Chat-based FIM**. Save the connection, then select the model under **Models → Autocomplete**.

## Model requests and file edits

A request can include prompts, code, file references, and tool results relevant to the task. Those inputs go to the approved model server. Review the IDE preview before approving an Agent file change. See [Privacy and Security](docs/pages/privacy.mdx).

## Project prompt commands

Add UTF-8 Markdown files to `.intrapilot/commands/` at the project root. Use a lowercase filename such as `test-plan.md` and write the prompt as the file body. Use `{{arguments}}` wherever the command should insert user-entered text.

In Chat or Agent, type `/` in an empty draft and choose a **Project command**. If the template includes arguments, enter them when prompted. The command opens as editable draft text. Review it before selecting Send. Agent Skills remain available in the same menu.

## Read-only Agent planning

Select **New Plan** in the Agent toolbar. This temporary session can inspect the
project and ask questions. To turn the completed plan into implementation
instructions, select **Use Plan in Agent**. Edit the draft in the new Agent tab
and select Send. Proposed edits remain subject to the normal diff approval.

## Find in a conversation

Select **Find in Conversation** in a Chat or Agent tab. Search prompts and
answers already visible in that conversation, then select a result and choose
**Go to Message**.

## Model choice for a tab

Select an approved model from a Chat or Agent tab's model menu. The selection
applies to that tab. **Use Default Model** resumes using the role selected
under IntraPilot settings.

## Project instructions

Agent and Plan automatically use a readable, nonempty `AGENTS.md` at the
project root. If it is absent, both modes work without project instructions.
Initialize Project creates the file only if it does not already exist. Review
the contents before starting a session. Instructions do not grant trust or
approve tools.

- Use `.intrapilot/settings.json` for project settings, ignore rules, tool
  permissions and subagents. Configure subagents in the IDE or edit the JSON.
- Manage project skills in `.intrapilot/skills/<name>/SKILL.md`. Discovery
  also includes `.agents/skills/` and built-in skills.
- Keep prompt commands in `.intrapilot/commands/`.

### Migrating an existing project

1. Back up your configuration locally. Review the old `PROXYAI.md` and merge
   only the instructions you want into `AGENTS.md`. Never replace existing
   instructions. Start a new session to use the updated rules.
2. If only `.proxyai/settings.json` exists, it remains a read-only fallback.
   Saving a configuration change creates the native file from the old settings.
   When both exist, only the native file is read. Compare and merge manually,
   checking ignore and permission rules before using the Agent. Keep secrets out
   of project files.
3. Copy reviewed skill folders from `.proxyai/skills/` into the native skills
   directory only when the destination is unused. Resolve name collisions and
   relative paths manually. The old skills directory is no longer scanned.
   No automatic file move, deletion or project trust change is required.

## Optional internal context

Open **Settings > Tools > IntraPilot > Connections > Internal Integrations**. Enable Bitbucket Data Center or Confluence Data Center, enter the HTTPS server base URL including its context path, and enter your HTTP access token or personal access token. Select the required read, search or diff permissions and click **Apply**. **Test Connection** is optional. The Bitbucket test checks server availability. Use **Preview** to check access to the resource.

Leave the repository or space key blank to use the resources available to your token, subject to any installed policy. To limit access, enter a repository in PROJECT/repository format or a space key. In Chat or Agent, open **Internal Context** to preview a PR link or Confluence page. A numeric PR ID requires a repository. Use a matching Git remote or enable repository search and select the repository. Review the result before attaching it to your draft.

## Reading internal links

Enable Read for the integration in Connections. Paste a supported HTTPS link into Agent and send your question. IntraPilot reads the resource and supplies the result to the selected approved model before it responds. For a long URL, paste the link by itself and type your question separately in the same message. Chat still lets you preview the content before attaching it.

Agent recognizes Confluence page links, Bitbucket and GitHub Enterprise pull requests, and GitLab merge requests within configured scopes. Submit up to eight distinct links per message. Links in a retrieved page are not followed automatically. To read another page, send its link in your own message.

## Opening a pull or merge request

In Connections > Internal Integrations, enable the relevant code host. Each checked review action requires confirmation every time. Uncheck creation or commenting to block it. An existing managed policy must explicitly permit each action. The token must have the required server permissions.

Use Agent in Build mode. Try "Open a pull request from feature/search to develop with a summary of the changes" or "Comment on PR 17 asking for a test for empty input." Review the server, repository, branches or request number, and the exact text before clicking Accept. Reject cancels the request. Branches must already exist on that server. Local edits and unpushed commits are not included. If the result is uncertain, check the repository before trying again.

For managed code hosts the optional field `"reviewActions": ["CREATE", "COMMENT"]` belongs in the individual entry in `approved-integrations.json`. Omit either action to deny it. Omit the field to keep the entry read-only. Confluence remains read-only.
