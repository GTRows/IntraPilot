# IntraPilot

<!-- Modified by the IntraPilot contributors. -->

IntraPilot is a free, open-source coding assistant for IntelliJ IDEA. It uses an OpenAI-compatible Chat Completions server hosted and approved by your organization.

## 0.13.4

[Download the signed ZIP](https://github.com/GTRows/IntraPilot/releases/download/v0.13.4-252.27397.103/IntraPilot-0.13.4-252.27397.103.zip) or see [checksums and the public certificate](https://github.com/GTRows/IntraPilot/releases/tag/v0.13.4-252.27397.103). Keep the ZIP on a persistent local drive until restart completes. [Distribution exception and outstanding acceptance checks](docs/STATUS.md#0134-distribution).

This maintenance release corrects binary compatibility issues on IDEA Ultimate 2025.2 and 2025.3. Database metadata is restricted to project data sources on both API generations. Native terminal block previews and selection need the public terminal block API in 2025.3 or newer. Command approval and managed background terminals remain separate.

## 0.13.3

Agent processes long Confluence responses in numbered parts and retries eligible gaps while the approved task is active. To continue a saved 0.13.2 queue after upgrading, keep the original project settings and send `resume confluence` once per project. See [recovery steps and limits](docs/CONFLUENCE.md#recover-a-scan-after-an-upgrade). [Download the signed ZIP](https://github.com/GTRows/IntraPilot/releases/download/v0.13.3-252.27397.103/IntraPilot-0.13.3-252.27397.103.zip) for IntelliJ IDEA 252.27397.103 through 263.*. Keep the ZIP on a persistent local drive until restart completes. [Release assets](https://github.com/GTRows/IntraPilot/releases/tag/v0.13.3-252.27397.103) include the author certificate and checksums. A distribution exception applies only to this version. [Deployment acceptance is pending](docs/STATUS.md#0133-distribution).

## 0.13.2

[Download the signed ZIP](https://github.com/GTRows/IntraPilot/releases/download/v0.13.2-252.27397.103/IntraPilot-0.13.2-252.27397.103.zip) for IntelliJ IDEA 252.27397.103 through 263.*. Choose **Settings > Plugins > Install Plugin from Disk** and leave the ZIP in a persistent local folder until restart completes. [Release assets](https://github.com/GTRows/IntraPilot/releases/tag/v0.13.2-252.27397.103) include the public certificate and SHA256SUMS.

[Confluence recovery](docs/CONFLUENCE.md#recover-a-scan-after-an-upgrade) keeps a failed note range open while independent roots proceed. Use `resume confluence` in each original indexed project. An invalid topic handle cannot cancel tree evidence. The Agent distinguishes rejected arguments from file receipts. A version-specific distribution exception applies. See [validation and deployment limits](docs/STATUS.md#0132-distribution).

## 0.13.1

[Download the signed ZIP](https://github.com/GTRows/IntraPilot/releases/download/v0.13.1-252.27397.103/IntraPilot-0.13.1-252.27397.103.zip) for IDEA 252.27397.103 through 263.*. Keep it in a persistent local folder through restart. In **Settings > Plugins > Install Plugin from Disk**, select the ZIP and restart the IDE. [Release assets](https://github.com/GTRows/IntraPilot/releases/tag/v0.13.1-252.27397.103) include the public certificate and checksums. See [verification and acceptance limits](docs/STATUS.md#0131-package-checks).

- [Confluence coverage](docs/CONFLUENCE.md#reading-a-coverage-report-0131) separates search hits, verified child listings, body reads, explicit refusals and unknown outcomes. An issue with one sampled page does not establish the status of the rest of the branch.
- Build rechecks saved content and reports unresolved targets. A preview, an unchanged file or a rejected change cannot count as a verified save. After a conflict, inspect the current file and review a fresh edit. A later verified correction replaces the earlier failure for that target.

## 0.13.0

Agent can now choose a Confluence result beyond the initial excerpts, page through children and read a specific section. Under **Connections > Internal Integrations > Confluence**, enable Read, Search, project research and **Allow Agent to select pages from approved topic results**. Enable descendants separately. Use **Auto** for normal work, **Direct** for submitted pages only, **Research** for a focused search or **Deep Research** to explore more branches. See [permissions, examples and budgets](docs/CONFLUENCE.md#choose-how-agent-researches-a-topic).

[Download the signed 0.13.0 ZIP](https://github.com/GTRows/IntraPilot/releases/download/v0.13.0-252.27397.103/IntraPilot-0.13.0-252.27397.103.zip) for IntelliJ IDEA 252.27397.103 through 263.*. Use **Settings > Plugins > Install Plugin from Disk**, choose the ZIP and restart. The [release assets](https://github.com/GTRows/IntraPilot/releases/tag/v0.13.0-252.27397.103) include the public signing certificate and checksums.

ZIP SHA-256 `5cd11f0df3ea77a8c207499eb1f77bb68754c257101f1287f15bf2a2e7967153`

Distribution is authorized specifically for 0.13.0. Use approved synthetic data until your deployment passes [runtime acceptance](docs/security/RUNTIME_ACCEPTANCE.md). The [verification report](docs/STATUS.md) lists the remaining checks.

## 0.12.0 GitHub preview

[Download the unsigned 0.12.0 test ZIP](https://github.com/GTRows/IntraPilot/releases/download/v0.12.0-252.27397.103/IntraPilot-0.12.0-252.27397.103.zip) for IntelliJ IDEA builds 252.27397.103 through 263.*. Go to **Settings > Plugins**, open the gear menu, choose **Install Plugin from Disk**, select the ZIP and restart the IDE.

Use only approved synthetic data. This [GitHub pre-release](https://github.com/GTRows/IntraPilot/releases/tag/v0.12.0-252.27397.103) has no production or Marketplace approval. See [validation results](docs/STATUS.md).

ZIP SHA-256 `09a88c532896b0a4b6125a2c6dba91fcf0058d48bc25ba9de469630cad7a7cc3`

In Agent, paste up to 64 approved Confluence root links in a single message with Research and **Include children and descendants** enabled. The IDE processes groups of eight, continues through paged child listings and reports each root separately. Keep the optional project index enabled to recover interrupted numeric roots by sending `resume confluence` in a regular session. See [tree limits and evidence handling](docs/CONFLUENCE.md). The 0.11.0 download below still uses eight links and manual continuation.

## Previous 0.11.0 GitHub preview

[Download the unsigned 0.11.0 test ZIP](https://github.com/GTRows/IntraPilot/releases/download/v0.11.0-252.27397.103/IntraPilot-0.11.0-252.27397.103.zip) for IntelliJ IDEA builds 252.27397.103 through 263.*. In **Settings > Plugins**, open the gear menu, choose **Install Plugin from Disk**, select the ZIP and restart IntelliJ IDEA.

Use only approved synthetic test data. This [GitHub pre-release](https://github.com/GTRows/IntraPilot/releases/tag/v0.11.0-252.27397.103) has no production or Marketplace approval. See [verification results and outstanding checks](docs/STATUS.md).

ZIP SHA-256 `7fa490b6ee54c3f2905a29b832c4ea513e5ecca3c37dadb84793c89c8d78a438`

- Open **Settings > Tools > IntraPilot > Connections > Internal Integrations > Confluence**. Enable Read, then Research for this project and optionally descendants and the index. Leave Space key empty to cover permitted spaces. [Token setup, managed restrictions and continuation](docs/CONFLUENCE.md).
- Each integration has optional comma-separated **Allow only** and **Exclude** fields. Use space keys, Bitbucket PROJECT/repository, GitHub owner/repository or GitLab group/subgroup/project. Existing single values remain additional restrictions. Exclusions win. GitHub and GitLab links require matching managed grants. Specify one repository for their review actions.
- Under **Other**, add a site, apply and review its access. In Chat or Agent choose **Read approved site**, paste the link, inspect the proposed GET and attach only the excerpt you need. [Site approval and Figma setup](docs/CONFLUENCE.md#other-https-sites).
- In Connections enable **This internal chat model supports image input** only for an approved Chat Completions model known to accept images. In Chat or Agent, paste a screenshot, drop one local image or use **Attach image**. Check the thumbnail, optionally remove it and send a plain text prompt with it. PNG and JPEG inputs are limited to 6 MiB, 4096 pixels per side and 6 megapixels. The re-encoded PNG must fit 4 MiB. No image queue, commands, simultaneous Agent integration links, delegation or automatic model switching. Image bytes stay out of saved messages and checkpoints. To ask about an image again, attach it again. Text, model answers and attached site excerpts can remain in history.

## Existing features

- In Agent, search a large script by filename and identifier. A file-scoped name lookup can return text candidates. Verify the declaration with the suggested Read line and column. Check the IDE file encoding if search reports a decoding error. Read-only helpers return partial findings and open questions when they hit a limit.
- In the 0.10.0 preview, leave Space key blank and paste up to eight approved Confluence roots in Agent. A managed subtree grant covers verified descendants. Enable the project index and submit the same roots again to resume. Enable [Confluence Research](docs/CONFLUENCE.md) to include approved children, references and attachments, refresh a local keyword index or check assigned PRs against specifications.
- In **PR Reviews**, choose **Settings** to review your assigned Bitbucket Data Center PRs every five minutes while the project is open. Start with **Auto-review, ask before publishing**. Use **Quick** for remote diffs without a local checkout. See [review permissions and limits](docs/PR_REVIEWS.md).
- Edit shows the reason for a mismatch. When only indentation or verified Read labels differ, review the matched lines before applying. These adjusted edits always require a fresh approval.
- Ask about your code in Chat and continue previous conversations.
- Type @ followed by a filename or use the plus button and choose Files. Selecting a result adds it above the prompt. Check the path in the results when several files share a name.
- In Build, try **Trace the order lookup from the screen to the backing query and explain which profile selects it.** For a single matching indexed JS or JSP screen, Agent can show a static trace with file and line references directly from the IDE. It follows named event handlers in the same script, literal request paths, Java mappings, resolved calls, XML mapper identifiers and matching application property keys. Simple SELECT statements can lead to matching CREATE TABLE declarations in project SQL files. A declaration is a candidate only. No database is contacted. It omits property values and marks partial coverage. Check runtime dispatch and profile precedence separately. If the screen is ambiguous, give its project-relative path.
- Optional search recovery in **Workflows** can follow one visible source match on a repeated search. This is off by default. The match must be in the same search scope and already eligible for an unattended Read. Changing permissions, project state or a known Git revision invalidates previous navigation hints.
- Use **Workspace > Task center** to follow plan items, child agents, commands, queued messages and pending approvals. Select a running child or command to stop it independently. Press Enter to open its chat or command monitor. Answer approvals in the original chat.
- Hover over progress to inspect partial search counts and index waits. Default read pages shrink after slow reads and grow again as storage recovers. Explicit line limits still apply.
- Use **Review and keep** to remove accepted files or text hunks from Agent undo without rewriting them. Use the undo preview to revert selected changes. **This repository only** limits the selection to one root. External edits block stale actions. Binary files and renames stay in the separate Shelf workflow.
- After a Git revision changes, the active local context expires. Previously granted learning access does not carry over to a different scope.
- For test verification, specify a project-relative module or its pom.xml and up to eight comma-separated Maven profile IDs. Review the generated command before it runs.
- Request a location-only logpoint when debugging. Review the proposed file and line. A logpoint records the location without evaluating an expression or suspending execution.
- In wide Agent and Chat windows, drag either side grip to resize the conversation and prompt together. Double-click a grip for full width and double-click again to restore the default. Narrow panels use the available space without replacing your saved preference.
- The prompt starts at one line, grows with wrapped text up to eight lines, then scrolls. Clearing the draft returns it to one line.
- Click the light bulb (**Suggest Next Prompt**) in Chat or Agent to request follow-ups from the selected internal model using up to three recent turns. A suggestion appends to the draft without sending it. Click the bulb again to cancel a pending request.
- Use **Pin goal** to keep an objective in the current Agent tab across tool turns and compaction. Save an empty goal to clear it.
- In Build, **Resume task** resumes an unfinished child with the original task, matching model and profile, and up to 12 recent complete tool batches (24,000 characters). The last five eligible checkpoints live in that tab only. Historical results can be stale. Recheck the files. Normal permissions still apply.
- **Check Java** is optional and local to Windows Docker Desktop with the Linux engine. Save your files, select up to 16 UTF-8 Java sources with unique names (512 KiB total), and enter the full local image ID of a trusted Temurin JDK 21 image with standard shell utilities. Use a fully qualified test main class with assertions enabled or leave it blank for compile only. Only use an image approved by your organization. The plugin does not install Docker, start the engine or pull images.
- Each confirmed check sends just those saved files to a disposable local container over stdin. No project mounts, external dependencies, project build scripts or annotation processors. The container uses a read-only root, a temporary work directory, no external network and a 35-second command limit. The host Docker engine is a separate trust boundary. **Fix with Agent** sends selected paths and filtered diagnostic locations to the configured model. Confirm a recheck after the proposed edits. No unattended repair loop.
- Rename an Agent tab to keep its name in Previous Chats, even after task updates or reopening. Temporary tab names stay in memory only.
- Chat and Agent history, categories and archives belong to the current project. Use the category picker to start a conversation in a folder or move a conversation back to Recent. Existing labels return with their conversations. Legacy chats without a recorded project stay stored and hidden.
- A new Agent tab appears in Previous Chats immediately. Select the row to return to the tab. Closing an empty tab removes its row. Temporary tabs stay out of history. The separate Open project titles action only searches the trusted projects you explicitly select.
- Edit a message in place with Send edit. The same tab continues from the preceding messages. Branch opens a separate tab. Editing does not reverse file changes. Use the prompt Undo or Redo preview for that.
- In an empty Agent or Chat prompt, press Up to recall the last submission. Keep pressing Up for older prompts or Down for newer ones and then a blank field. Editing exits history navigation. Recall never sends a message or reattaches files. Each open tab keeps up to 50 prompts in memory. Large pastes can reduce that count.
- In the queue, Take back restores text to the composer. Edit holds the prompt outside the queue until you save or cancel. Up and Down reorder pending work. Undo remove restores the last removed entry. Stop pauses pending messages until you start another turn.
- In Build, ask for one Write preview for a related set of two to five existing text files. The model can supply additional_files. Review all tabs before applying. Single writes and edits keep their individual permission checks. A changed target blocks application. If a write is interrupted, inspect the files before continuing as concurrent changes can prevent recovery.
- Select a file with @ and use the context preview to set a line or range such as 12-28. Ranges are limited to 500 lines and 24,000 characters. Search supports file name globs, bounded line regex and direct directory listing with a zero-based offset.
- PDF in Agent previews literal text from small project PDFs. Select a range before adding it to the draft. This is not a complete PDF renderer. Scans, encrypted files, embedded font maps and complex streams are unsupported.
- Side question uses the selected Agent model and only the question and optional excerpt. Monitor can continue incomplete analyses with a fresh read-only helper or open a new Agent in a separate trusted project, including a worktree already opened in the IDE. No history or approvals are copied across projects.
- Context shows the saved policy match without sending a request and the last Compact trigger. The recent turn target is local to the tab.
- In Agent, choose Ask beside a file under Changes. Select the sections you want, review the exact excerpt and add an optional note. Add to draft appends it without sending or modifying files. If the file changed, inspect the current version before trying again.
- In a prompt's Undo preview, select which files to restore. Each tab shows its own diff. Unchecked files stay available for a later undo.
- Switch to an already open project or worktree from Monitor. No repository is created and no files or chat state are transferred.
- Open Monitor in Agent for active tabs, questions and approvals, elapsed time, context tokens, tool timings, stop and navigation. A read-only reviewer can check changed files after a run or continue the last incomplete subtask with a bounded handoff. It uses the selected model and the existing permission checks.
- Open Context to inspect the current draft, project rules, pinned text, attachment preview and local estimates. Set how many recent turns manual Compact should retain. The transcript stays visible.
- Pick Coding, Analysis or Fast presets from the Agent model menu. Assign an approved model to each preset per project.
- Use Steer on a queued prompt to add it after the next tool result. If no tool boundary remains it stays in the queue. Prompts with submitted internal links run separately.
- Edit a Chat prompt in a new draft or branch through its response. If a request failed before it was saved, the draft keeps earlier messages.
- Enable desktop alerts when the IDE is inactive in the general settings. Notifications omit prompt and file contents.
- Enable Search pages or Search repositories under Internal integrations. In Agent, ask to search a topic in Confluence or a repository name in Bitbucket. Agent can also propose relevant lookups on its own. Searches ask first by default. Change the internal search permission in Agent settings to control automatic lookups. With read access and research disabled, Confluence includes up to two permitted page excerpts. For Bitbucket, specify PROJECT/slug to match titles within the first 25 PRs. Results are sent to the configured model.
- Search and read project files with Agent. Review and approve proposed edits in the IDE.
- Preview or disable each local notification sound under Settings > Tools > IntraPilot. The default Herdr profile plays Done for completed prompts and Request for questions, approvals and failures. Choose Classic for four distinct tones. Preview uses the selected profile before you apply it.
- Queue follow-up prompts while Agent works. Use Edit to take one back or Stop and run to prioritize it.
- The prompt token estimate refreshes after a short pause. Sending does not wait for the estimate.
- Use local Skills and delegate read-only investigation to Explorer.
- Configure editor autocomplete with an approved model.

See [Getting Started](GETTING_STARTED.md) for model setup and [Privacy and Security](docs/pages/privacy.mdx) for what the plugin sends and stores.

IntraPilot is currently in test. Unreviewed development builds must not be installed or launched. Use a published package approved by your organization. The project tracks publication acceptance in [the security checklist](SECURITY.md). Report issues with synthetic examples in the [IntraPilot issue tracker](https://github.com/GTRows/IntraPilot/issues).

## Previous 0.10.0 GitHub preview

[Download the unsigned 0.10.0 test ZIP](https://github.com/GTRows/IntraPilot/releases/download/v0.10.0-252.27397.103/IntraPilot-0.10.0-252.27397.103.zip) for IntelliJ IDEA builds 252.27397.103 through 263.*. In **Settings > Plugins**, open the gear menu, choose **Install Plugin from Disk**, select the ZIP and restart IntelliJ IDEA.

Use an organization-approved test environment and synthetic data only. Independent network and process verification, live service acceptance and production approval are pending. This preview is available on GitHub only. See [validation status](docs/STATUS.md).

To try [Confluence research](docs/CONFLUENCE.md), enable Read, Research and child traversal. Leave **Space key** blank for approved spaces. Submit up to eight approved root links together in Agent. Descendants require a managed subtree grant or explicit approval. Enable indexing in a regular session and resubmit the same roots to resume a partial scan.

The [0.9.0 preview](https://github.com/GTRows/IntraPilot/releases/tag/v0.9.0-252.27397.103) requires an explicit page grant for each child.

The [archived 0.8.0 preview](https://github.com/GTRows/IntraPilot/releases/tag/v0.8.0-252.27397.103) contains 38 classes compiled for Java 25. It cannot run reliably on Java 21, even where the IDE build number matches. Avoid installing it on those runtimes.

For a first Bitbucket Data Center test, follow [the managed inbox setup](docs/PR_REVIEWS.md). Start with a read-only credential, automatic publication and decisions disabled, and **Auto-review, ask before publishing**. Choose **Quick** if the PR branch is not checked out. Opening the plugin alone does not start polling.

## Optional IDE integrations

In Workflows, enable IDE integration and the individual features you need. These settings are per project and default to off. Use Build in a trusted project with the matching bundled plugin enabled. Inspect the preview before sharing any data with the approved model. Each preview or navigation requires a fresh decision. The assistant checks the selection again after approval.

- **Terminal**. Ask to list terminal blocks in the selected shell-integrated tab. The list shows IDs and exit codes for up to ten completed project commands. Ask to select a block or inspect its output by ID. A preview shows at most the last 4,096 characters and skips oversized output above 65,536 characters. Review it for secrets. The text filter cannot recognize all sensitive data. This integration never types commands into the tab.
- **Database**. Ask to list database tables matching a name, inspect columns by ID or select an object in the Database window. The current project metadata supplies table and view names. No connection setup, synchronization, row reads or SQL execution is requested. Partial lists are marked. Global data sources are excluded.
- **Maven**. Ask to show Maven profiles for a relative pom.xml. Available, active and explicitly enabled or disabled profiles are separate. For reviewed verification, request the IDE's explicit profiles using the workflow profile selector `ide:explicit`. It passes those flags to the offline command and rechecks them before launch. It does not copy Maven settings, credentials, build delegation or automatically activated profiles.

For local compilation, point the Gradle property `intrapilotNativeSdk` or environment variable `INTRAPILOT_NATIVE_SDK` to an extracted IDEA Ultimate 2026.3.2 SDK (the Contents directory on macOS). Only compile-time API jars are used. The normal startup and release gates still apply.

## 0.6.0 preview

Start an ordinary Build task directly in a trusted project. IntraPilot can find local context without a setup command. Use Workspace > Local context for optional root exclusions and reviewed learning. Drag the conversation grips to resize the thread. Double-click to toggle full width.

## 0.5.0 preview

Open **Agent > Workspace > Task center** to inspect active chats and related worktrees side by side. Use **New worktree tasks** for up to three lines such as `. | parser | Add parser tests`. Enable worktrees and independent tasks first. Each copy uses committed HEAD and opens as its own project. Review each prompt, trust decision and model selection. Closing the task center leaves submitted tasks running.

Under **IntraPilot Workflows**, enable only the actions you need.

- For verification, enable terminal and verification. Ask to test a module with Maven or Gradle, or use an installed JUnit console command with a qualified class. Builds use offline flags where supported. Wrappers, build logic and tests can still access the network. Review each command and any output shared with the model. A failed check can be proposed again after a confirmed edit, up to three attempts per turn.
- Select an exact repository root to create or switch a local branch, commit staged changes, merge, rebase or open the IDE conflict dialog. Use a clean tree for branch operations. Configure repository-local identity for commits. These local actions disable hooks and signing. Use the IDE instead if your repository requires either. A rebase creates a local backup branch.
- With IDE tools enabled, request run to line or mute breakpoints. Enable refactoring to open Rename, Change Signature or Extract Method at an explicit location. Review and complete the operation in IntelliJ.
- Named applications support reviewed chains of two to five requests. A whole field or path segment such as `{{/items/0/id}}` takes a scalar from the previous filtered JSON response. Check each expanded destination and body. Completed writes remain in place if a later step fails. Unattended schedules still require an exact fixed request.

## 0.4.0 preview

Optional project memory, parallel coding agents, fixed API schedules and OAuth app credentials are described below. All are opt-in. The unsigned test package is for approved synthetic data. Network and process confinement still require independent verification.

## 0.3.1 preview

This unsigned GitHub pre-release is for organization-approved synthetic testing only. Independent network and process isolation checks remain pending.

For a direct line request such as "Show lines 5-7 of docs/Guide.md" or "Find 'ready' in src/Main.kt and quote the matching line", Agent checks the answer against the approved tool result before displaying it. If the model changes the text, the original lines appear in a code block. Incomplete or clipped evidence cannot supply a verified quotation. For an explicit sentence quotation from a fully read document, Agent returns a unique source sentence or reports that it could not identify one. Summaries and open-ended explanations remain model-generated.

Ask a direct question such as "What is on line 12 of src/Main.kt?" or "Where does 'ready' appear in docs/Guide.md?" Agent uses the registered read or scoped search and sends the result to the selected model for an answer. The usual project rules and tool permissions apply. More complex requests continue through the model. Verify the scope of actions it proposes.

## 0.3.0 preview

Use this unsigned GitHub pre-release only for organization-approved tests with synthetic data. Independent network and process isolation checks are pending.

- Send a prompt directly in an idle tab. Use the queue while a run is active. Resize the tool window to switch between the compact panel and the wider workspace. Start a chat in a category or find unassigned chats in Recents.
- Continue a stalled search in the same tab. Repeating a timed-out query does not prove there were no matches. Try another directory, a different term or a known file. A new request or a change to project content or permissions invalidates remembered misses.
- Enable the IDE bridge in **Workflows** for usages, breakpoints, run configurations, debugger controls and evaluation. Review each proposed action and inspect the selected configuration before running it.
- Select a repository by project-relative path, manage worktrees and changelists, or shelve a complete changelist. Review binary files and renames before restoring. Preserve conflicting local changes or use the IDE merge workflow for text.
- Enable up to three parallel helpers in Workflows. To include coding agents, opt in and assign independent files in one task batch. The first agent to propose a change owns that path within the batch. Reviews and writes run one at a time. Local indexing and review tools can help select project context.
- Configure project schedules with five cron fields. The IDE and project must be open. Review missed jobs and start them manually. A scheduled request cannot edit files or run terminal commands.
- For unmanaged test projects, optional named HTTPS apps use a credential stored in PasswordSafe. Review each target and request. Never paste secrets into a prompt. Optional terminal commands require approval, run with your OS permissions and can access the network outside the app allowlist. Stop background jobs from the workspace. Review output before sharing it.

### Fixed API schedules

Apply an approved app first. In Workflows, enable scheduling and choose Fixed API. Review the exact app, method, path, query, body, time zone and cron expression. The request runs while the trusted project is open, without model substitutions or response sharing. Only this reviewed request can run unattended. Changing the app, credential binding or schedule requires review. Explicit Ask and Deny rules block dispatch. Missed jobs wait for manual action. If delivery is unknown, check the server before running again. Keep secrets out of the locally saved body and query.

### Application credentials

In Workflows, select Bearer, OAuth client credentials (HTTP Basic) or authorization code with PKCE for a public client. Enter private HTTPS endpoints and optional scopes. For PKCE, register a trusted HTTPS callback that preserves the response URL, open the generated link in your organization browser and paste the returned URL into the password field. Both issuer endpoints must share an origin. The plugin checks state, exchanges the code once and stores tokens in PasswordSafe. When an access token expires, a refresh token is required or you must sign in again. Managed policy files disable these optional named connections.

### Project memory

In a trusted project, start with a task in a normal Agent Build tab. No setup command or project map is required. For eligible requests, IntraPilot looks for the relevant saved editor file, Java declarations and resolved callers, applicable directory rules and matching decisions reviewed in the current session. It can include up to six file leads and a short rule or decision reference in the ordinary approved model request. It skips unavailable results during indexing. It does not make a separate model request or start persistent learning. Temporary, scheduled, read-only and delegated turns do not use this automatic selection.

**Workspace > Local context** provides optional controls. A verified workflow profile supplies the personal folder. The first root list checks all eligible Git and IntelliJ content roots, including imported nested modules. Toggle individual checkboxes, select a row and use the subtree actions, or use Select all, Clear and Add new. Applying a selection authorizes it for this project on this device. Changes in roots, profile, branch or permissions can require another review. New roots are not automatically added to a saved scope. Disable clears the saved selection and keeps automatic context off until explicitly resumed. Forget also removes learned relationships and facts.

A compatible Context 04 or 05 profile can offer local learning in the IDE. Declining keeps task context available and suppresses further offers for this project. The offer grants no model ranking, semantic analysis or automatic writes. In Local Context, Context 04 remembers related files across Builds after separate standing approval. Context 05 adds local Java declaration analysis and tracks conflicting observations. Review the selected roots, managed permissions and data budget. Disable learning to revoke it or use Forget to remove stored relationships and facts. Recheck current source before editing.

### Context 06 source evidence

A workflow v3 profile and all nine matching project commands can offer one local approval in an ordinary Build. Review the folder and roots before enabling it. An earlier learning grant alone cannot enable evidence recall. If you declined or changed the scope, review **Workspace > Local context > Choose roots and features**. Context 06 includes local relationship learning and Java declaration analysis. Optional managed file ranking keeps its separate authorization.

After a completed Build, up to six saved, complete Java reads can supply evidence. The IDE stores relative paths and fingerprints locally for up to 90 days, with up to 128 files per project and 1,024 overall. A file observation records that a source was read. A source-verified hint names a declaration found again in the current file. For example, a supported Spring exception handler and response status can establish a declared HTTP 417 mapping. Runtime behavior, client handling, configuration, database values and business decisions require independent evidence.

For a relevant Build, the plugin checks the current permissions, project, branch, root, source revision and symbol binding. Ambiguous or conflicting results are withheld. Up to three matching declarations may enter the normal Build prompt as untrusted context. Recall requires no additional model call. Inspect status, disable or forget the evidence under **Local context**. Decision catalog v1 and manual `/learn` write approvals stay separate.

## IntelliJ workflows in 0.2.3

- **Agent and Chat** show elapsed time for each prompt across stages and retries. The final time remains in the response header. Large pasted blocks stay editable when IntelliJ recreates the input editor.

- **Agent Monitor** shows current or last main request time, time to first output delta, cumulative model request time and observed output tokens per second. The rate uses the server's output count and the interval between the first and last output deltas. It is unavailable for a single burst or missing counts. Retries contribute to request duration.
- Interactive Agent runs have no preset step budget. Stop cancels the run. Repeated calls without progress, tool timeouts and permission checks still apply. After four rounds without progress, the interactive Agent can try a different read, search or task update once. This recovery cannot run commands or edit files. Scheduled and delegated runs retain their own limits.
- **IntelliJSearch** narrows literal searches using the IDE index where coverage is complete. Text, regex and file pattern searches can scan accessible files during indexing. These scans start with 30 seconds for a file, 45 for a directory and 60 for the project. Directory listings have 45 seconds. These search deadlines do not apply to Read, Write or Edit. Each completed page of new files can extend the deadline up to three times the initial allowance or 120 seconds, whichever is shorter. New instructions or confirmed file changes clear previous search results for repeat detection.
- **Repeated searches** are skipped when they stop adding evidence. A new match, a new file or range, or a completed empty search in a new scope lets Agent try another approach. Partial results are leads. A timeout leaves the match count unknown. If Agent keeps asking for a blocked search, its last recovery turn can use existing leads or open tasks. With neither available, it is asked to summarize what it verified and ask for the missing detail without calling tools. When a lookup repeats, the tool can suggest up to three earlier results from different files in the same turn. These are navigation hints. A filename alone starts at line one. Every subsequent Read still goes through the usual permission and hook checks.

- **Read** pages local text files up to 16 MiB. It shares the estimated remaining input budget across concurrent reads and returns at most 500 lines per page. Without context information it defaults to 250 lines. Writes remain limited to 1 MiB.
- **Edit** requires a unique match unless you explicitly replace all. In Build with Read and Edit enabled, **EditSymbol** targets the body of a Java method by qualified class and method name (use the declaration line for overloads). For JavaScript and TypeScript, use #function or Class#method for block bodies. A mismatch in Edit can trigger a small permission-checked Read near a unique anchor. It never applies a correction automatically.
- **MultiEdit** checks 2 to 20 non-overlapping replacements against original text. In the main Build agent each edit can override file_path for a total of up to five saved files (512,000 preview characters). The default file must be included. Select files in the grouped preview. A stale set is rejected before execution. A later failure stops the batch and keeps previous saves available for review.
- **Read** can continue a clipped line with offset set to the line, limit=1 and a one-based UTF-16 column. For a timeout on a simple identifier, search can return scoped indexed leads without claiming a complete count.
- **IntelliJSearch** accepts mode=impact and pattern=web:src/main/webapp/view.jsp or a local JS path. Script sources and Spring URL matches are static hints. Two levels of resolved Java calls can follow. Dynamic routing, runtime injection and generated URLs require manual verification. No HTTP requests are made by this search.
- The project map distinguishes PSI-resolved Java calls from name hints and checks up to 64 call sites per request. Java Rename, Extract Method and Change Signature collect native IDE options for a reviewed Build draft. Review each proposed file change separately.

- **Agent → Workspace** shows the local project map and Java impact, configures alternative terms and lets you save groups of attached files. The map samples a bounded part of indexed project content. Inferred calls are leads. For a resolved impact lookup, enter the qualified class and method, such as `example.OrderService#save`. A timeout is incomplete even if the IDE suggests a filename.
- **Restrict writes to attached files** limits the whole files a Build tab and its helpers can change. **Block file writes** makes the set empty. **Reset write scope** restores the normal permissions. These controls can only narrow file access. In a grouped replacement, preview and select each file to apply. If a later save fails, inspect Changes before continuing. Earlier confirmed saves can remain.
- **Profiles and delegation** selects the primary profile, allowed helpers, reference files and budgets. A one-turn read-only question leaves the default mode unchanged. Child plan approval does not approve subsequent file edits. Working tree creation uses the IDE action when available. Older IDEs may require manual setup.
- **Workspace** also offers a rule directory, source and token preview, permission checks without execution, and optional local memory per profile. Temporary sessions exclude memory. Commands accept named placeholders such as `{{module}}`. A skill with `manual-only: true` is available for explicit selection only.
- **Tasks** imports Markdown, tracks requirements, test steps, exclusions and dependencies, and prepares handoff drafts. **Feedback** offers Git changes for Plan, diagnostic comparisons, Java rename and signature previews, filtered test statuses and selected console locations. Review drafts before sending. The timeline can compare turns and offers restoration only for supported snapshots. Recheck files after a conflict.
- **Check model skills** sends synthetic requests only when clicked, using the configured internal model. Results describe the tested cases. They cannot authorize new tools, credentials or destinations.
- Bitbucket review adds reading order, acceptance evidence, confidence filters, human attention markers and revision-specific local notes. A finding can seed a fix draft. Manual review still asks before posting. Assigned PR reviews have separate project settings.

## License

IntraPilot is an independent fork of [ProxyAI 3.8.1](https://github.com/carlrobertoh/ProxyAI/releases/tag/3.8.1). ProxyAI copyright 2023 Carl-Robert Linnupuu. See [Apache-2.0](LICENSE) and [NOTICE](NOTICE).
