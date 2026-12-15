# Getting Started

<!-- Modified by the IntraPilot contributors. -->

IntraPilot requires IntelliJ IDEA 2025.2.4 (build 252.27397.103) or later in the 252 release line on Windows x64 and an approved, organization-hosted OpenAI-compatible Chat Completions endpoint. Ask your administrator for the endpoint, model ID, and any required API key.

1. In IntelliJ IDEA, open **Settings → Plugins**, then select **Install Plugin from Disk** from the gear menu. Select the verified ZIP supplied by your organization and restart IntelliJ IDEA.
2. Open **Settings → Tools → IntraPilot → Connections → Model Server**. Configure the approved endpoint and model ID in **Chat Completions**. Enter an API key when the endpoint requires one. The IDE stores the key in its local credential store.
3. Click **Apply**, then **Test Connection**. The test sends a short synthetic Chat Completions request. Only a valid assistant reply creates a new local registration for the exact endpoint, model and private IPv4 addresses. An existing managed policy takes precedence. If certificate validation fails, check the server chain and trusted certificates in IntelliJ IDEA with your organization.
4. Select the model roles in **Settings → Tools → IntraPilot → Models**. Open **IntraPilot → Chat** and send a short synthetic prompt before using project context. After changing the URL, model, or key, apply the changes and test the connection again.

Interactive model connections use IntelliJ IDEA server certificate settings. If you enable automatic acceptance of untrusted certificates in the IDE, a forged certificate for the same hostname could be accepted. Use a trusted organizational certificate authority and keep automatic acceptance disabled where possible.

### Context length

After **Apply** and **Test Connection**, click **Detect limit** next to the editable context length.
IntraPilot checks the approved catalog when one is available. If needed, it sends one
short synthetic streaming request to the saved chat endpoint with a high output ceiling
(262,145 tokens) to request context validation. The client stops an accepted stream
immediately. A gateway may still reserve quota or count this request. No project text is sent.
Only an explicit server limit fills the field. If unavailable, the previous value stays
in place. Edit the number at any time and click **Apply** to save it for Agent and Chat.
**Load Models** only lists models.

## Local usage

Local recording and streaming usage requests start enabled in new profiles.
Usage counts completed model requests across this IDE profile. A single Agent
turn can include several requests, each with its own input context. The server
total comes from each response or its input and output counts. Cached input
and reasoning output are details of those counts and are never added again.
A dash indicates missing data or an undefined percentage.

IntraPilot also estimates message text locally using CL100K_BASE and a
four-token allowance per prompt message. Delta-only output uses about one
token per four characters. Tool schemas, hidden reasoning and different
tokenizers can cause discrepancies. The estimate is not a billing measure.

Difference is (local minus server) divided by server, using only responses
with both counts. A zero server sum has no percentage. The graph uses the
server value when available and estimates only to fill gaps. Older records
retain their original coverage. Account-wide usage across other clients is
unavailable through the configured completion requests.

In **Settings > Tools > IntraPilot > Usage**, clear **Record local token usage**
and click **Apply** to stop collecting new records. For servers that reject
streaming counts, clear **Request token counts in streaming responses** under
**Collection settings**. An explicit value for `stream_options.include_usage` in
the connection body takes precedence.

## Adding multiple selections

Select code and click its live chip above the Chat or Agent input to pin that
snippet to the current prompt. Repeat in the same file or another file. Each
pin keeps the selected text and line range. Remove an individual pin with its
close button. An unpinned chip still follows the latest editor selection.

Type `@` to open the categories. Files starts with open and recent files
and their folders. Type a name or path to search the IDE index. Use at least
two characters for a dedicated folder search.

## Inline help and Autocomplete

Inline help starts **Off** on first use and on upgrade from earlier versions. This leaves Chat, Agent, saved connections and model choices intact. To opt in, open **Chat and Editor > Code Completion > Inline help trigger**.

For manual help, choose **Selection toolbar (manual)**. Select code in the editor and click **IntraPilot** in the selection toolbar. Enter your instructions and submit when ready. This uses the approved model selected for **Inline Edit**.

To use automatic suggestions, choose **Standalone line comments (automatic)** under **Chat and Editor → Code Completion → Inline help trigger**. In the connection's **Code Completions** tab, configure the approved endpoint and `model` request field, and enable code completions. For a Chat Completions endpoint, select **Chat-based FIM**. Save the connection, then select the model under **Models → Autocomplete**.

## Model requests and file edits

A request can include prompts, code, file references, and tool results relevant to the task. Those inputs go to the approved model server. Review the IDE preview before approving an Agent file change. See [Privacy and Security](docs/pages/privacy.mdx).

## Project prompt commands

Add UTF-8 Markdown files to `.intrapilot/commands/` at the project root. Use a lowercase filename such as `test-plan.md` and write the prompt as the file body. Use `{{arguments}}` wherever the command should insert user-entered text.

In an empty Chat or Agent draft, type `/` to see project commands above the input.
Agent also lists built-in and project skills. Type a prefix to filter the list,
then click a row or use Up/Down and Tab or Enter. Esc closes the list.
Choosing a skill inserts its name with a space for your instructions.
Choosing a project command expands its template into an editable draft and
asks for arguments if needed. Neither action sends a message.

Commands must be regular local files of at most 32 KiB (32,768 bytes).
UTF-8 with or without a leading byte order mark is supported. Tabs and
line breaks are allowed. A failed read leaves the draft intact. If a file
changed during loading, finish saving and select it again from the slash menu.

## Read-only Agent planning

Select **New Plan** in the Agent toolbar. This temporary session can inspect the
project and ask questions. To turn the completed plan into implementation
instructions, select **Use Plan in Agent**. Edit the draft in the new Agent tab
and select Send. The new Agent tab uses your project preferences, without
inheriting temporary approvals from the previous tab.

## Agent permissions and subagents

Open **Settings > Tools > IntraPilot > Agent**. Choose **Ask**, **Always allow**
or **Always deny** for each tool category, then apply the changes. The IDE
stores these preferences locally for the current project. **Defaults** restores
the usual prompts for skill loading and file changes. **Allow all eligible**
can let the Agent and its subagents edit or replace project files without
showing another confirmation. Review individual choices before applying.

With **Ask**, use **Accept** or **Reject** for one request. In a trusted
project, use the chat option to allow the indicated operation for this tab.
Edit and Write are separate grants covering eligible files in the project.
Skill permissions are scoped to the same source and content. Closing or
resetting the tab ends these grants. Denied operations remain blocked, and
sensitive files such as `AGENTS.md` still require review. Creating pull
requests and posting comments always require individual confirmation when
enabled. These settings cannot enable a disabled integration or a new host.

Active subagents show their current activity, elapsed time, tool calls and
estimated tokens marked with `~`. Use **Stop** on a child to cancel only that
task. Completed branches collapse. Expand them to inspect individual calls
or use **View Content** to open the result.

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

## Reviewing a Bitbucket pull request

1. In a trusted project, enable **Bitbucket**, **Read** and **Diff** in **Connections > Internal Integrations**. Comment permission is optional. Use an approved internal model in Agent Build.
2. Open **Settings > Tools > IntraPilot > PR Reviewer**. Choose a depth, response language, severity levels and comment templates. Keep the mandatory template fields. Custom mode requires review criteria.
3. To include local guidance, enter a project-relative folder such as `docs/knowledge`. In its `INDEX.md`, link relevant pages using Markdown, for example `[Controller conventions](web/controller.md)`. The reviewer uses a bounded index excerpt and up to three matching pages. Only authorized local files qualify. No directory is built in.
4. In an idle Agent Build tab, type `/review-pr` followed by an approved Bitbucket PR URL. Optionally add one approved Confluence page URL after it. The reviewer does not follow links in retrieved content. Only the supplied URLs and reviewer context are used. Attachments and previous chat messages are not included.
5. Inspect the highlighted added or removed lines, the local coverage report and the proposed comments. Edit drafts or deselect individual comments. Check the final summary separately. Each post requires its own confirmation and a fresh PR check. Inline comments go first and the summary goes last. No branch checkout, code edit, merge, approval or change request is made. "Changes requested" is advisory text.
6. Run `/re-review` with the same PR URL after a push. Include the optional specification URL again if needed. Review prior findings, possible fixes with evidence and unverified items. Missing findings are not automatically counted as fixed. Both commands use a prior local baseline when available. The reviewer suppresses previously submitted findings it recognizes and the same summary revision. It does not read other reviewers' threads. Check Bitbucket manually after uncertain delivery.

Quick reviews use the PR data without local files. Standard adds changed source excerpts and optional related files. Deep and Custom can also use the IntelliJ Java reference index. Use the PR source commit in a single matching local Git checkout. Unavailable, modified or excluded files can reduce coverage. A separate, tool-free model pass can check proposed findings. Both passes use the selected Agent model. The plugin accepts at most 256 KiB per integration response, reviews up to 16 text sections and marks unsupported or skipped sections. A review is not a guarantee of correctness.

Regular reviews keep a local, non-roaming baseline of up to 80 issues per PR, including titles, relative paths, line numbers, revision and submission fingerprints. Temporary Agent reviews are preview-only and do not save a baseline. Review settings are local to the IDE and project. No project files are created.

## Opening a pull or merge request

In Connections > Internal Integrations, enable the relevant code host. Each checked review action requires confirmation every time. Uncheck creation or commenting to block it. An existing managed policy must explicitly permit each action. The token must have the required server permissions.

Use Agent in Build mode. Try "Open a pull request from feature/search to develop with a summary of the changes" or "Comment on PR 17 asking for a test for empty input." Review the server, repository, branches or request number, and the exact text before clicking Accept. Reject cancels the request. Branches must already exist on that server. Local edits and unpushed commits are not included. If the result is uncertain, check the repository before trying again.

For managed code hosts the optional field `"reviewActions": ["CREATE", "COMMENT"]` belongs in the individual entry in `approved-integrations.json`. Omit either action to deny it. Omit the field to keep the entry read-only. Confluence remains read-only.
