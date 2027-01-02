# Changelog

<!-- Modified by the IntraPilot contributors. -->

All notable changes to this project will be documented in this file.
The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.13.4] - 2027-01-02

- Distribute the signed offline build under the [0.13.4 exception](docs/STATUS.md#0134-distribution).
- Use the database scope API available in the IDE and reject application-wide data sources. Check the legacy global flag only on builds without the newer scope method.
- Require a complete public block API before inspecting the selected terminal. Older IDEs can still run approved commands.
- Require Plugin Verifier verdicts for the exact five Marketplace Ultimate builds and both minimum editions. Probe the packaged adapters on the matching IDE runtimes.

## [0.13.3] - 2027-01-02

- Distribute the signed offline build under the 0.13.3 exception. See [compatibility and outstanding checks](docs/STATUS.md#0133-distribution).

- Process Confluence notes independently. Keep long answers as numbered, source-linked parts and expose bounded previews and outstanding ranges to Agent.
- Automatically advance through batches and retry eligible gaps during an approved task. Reuse compatible numeric checkpoints from 0.13.2 and reject obsolete evidence. Keep file permissions and confirmed saves separate.

- Recall submitted text with Up and Down in the empty Agent and Chat composer. History stays in the open tab and leaves drafts and suggestion menus alone.

## [0.13.2] - 2027-01-02

- Sign the offline build under the distribution exception for 0.13.2. See [compatibility and outstanding acceptance checks](docs/STATUS.md#0132-distribution).

- Recover from empty, thinking-only, oversized and transient section responses. Retain bounded note and section recall, per-root progress, safe numeric continuation and separate topic diagnostics.
- Show partial tool results and keep incomplete research from reporting success. Check the approved queue inside the project lock.
- Reject malformed and duplicate Edit and MultiEdit arguments before execution, separate skipped calls from file receipts and keep stale or declined changes out of automatic replay.
- Recognize the SSL event mask race during HTTP reactor shutdown. Keep other reactor errors visible.

## [0.13.1] - 2027-01-02

- Sign the offline package under a 0.13.1-only exception. Plugin Verifier found all five target IDE builds compatible. See [validation scope and outstanding checks](docs/STATUS.md#0131-package-checks).
- Separate Confluence listing rows, unique children, attempts, complete sections, partial reads, refusals and unknown results. Classify failures without forwarding raw errors and stop retries on denied routes.
- Recheck Edit, MultiEdit and Write saves against the target revision. Keep unresolved files visible across tool calls, prevent false success in tool cards and stop incomplete work from triggering completion callbacks for successful runs.

## [0.13.0] - 2027-01-02

- Distribute a signed ZIP for IDEA 252.27397.103 through 263.* under a version-specific exception. See [verification results and open acceptance checks](docs/STATUS.md).

- Add project research modes, advanced depth, page and request limits, and separate opt-in for selecting results from approved Confluence queries.
- Let Agent page through results and verified children, revisit a page and read later sections with per-task handles. Keep internal references separate from hierarchy and evidence separate from writing project files.
- Preserve the 64-root workflow and indexed resume. Deliver shared content once per source revision and character range within a scan, retaining the relationships to each root.

## [0.12.0] - 2027-01-02 (GitHub pre-release)

- Publish the [unsigned GitHub preview](https://github.com/GTRows/IntraPilot/releases/tag/v0.12.0-252.27397.103) under a version-specific exception. Production and Marketplace publication remain blocked.
- Extract targets from the expanded composer text when a multi-line paste is displayed as a placeholder. Keep attached site excerpts outside target selection.
- Preserve up to 64 submitted Agent tree links and process them in groups of eight under the original request approval. Retain separate permission for title resolution.
- Continue native paginated traversal across slices, reporting root counts, page versions, relationships, text ranges and gaps.
- Send small scans inline. Analyze larger sections with the selected internal model and expose numbered source sections for same-turn inspection without persisting the raw evidence cache.
- Support explicit `resume confluence` for pending numeric roots in an indexed project. Keep temporary sessions in memory and recheck access on resume.

## [0.11.0] - 2027-01-01 (GitHub pre-release)

- Configure project Research beside the shared Confluence connection. Confirm token-based local roots without maintaining individual page lists. Preserve explicit managed restrictions and existing single-scope records.
- Narrow all four integrations with allow and exclusion lists. Verify local space membership before fetching a filtered page body.
- Preview explicit read-only HTTPS requests from Chat and Agent with site-specific credential bindings and Figma file mapping. Sites start empty and require separate approval.
- Add one in-memory image to a Chat or Agent request. Require explicit vision support, protect local paths and prevent image replay from conversation history.
- Publish the [unsigned GitHub test ZIP](https://github.com/GTRows/IntraPilot/releases/tag/v0.11.0-252.27397.103) under a version-specific exception. Signing, production and Marketplace publication remain blocked.

## [0.10.0] - 2027-01-01 (GitHub pre-release)

- Leave the Confluence space key blank for matching managed spaces. Paste multiple approved roots together in Agent. Existing page grants retain their boundaries. Administrators can grant verified subtree traversal separately.
- Resume paged child scans by resubmitting the same roots with project indexing enabled. Report skipped branches and unfinished text, recheck access and keep temporary sessions out of persistent progress.
- Validate Java usages, implementations and callers before scheduling IntelliJ reads. Accept empty method parentheses as shorthand for all overloads and return a correction hint for unsupported signatures.
- Name new Agent tabs immediately from the first visible task. Keep the title stable in history and preserve manual names, even if the agent later updates its task list.
- Remove the unsupported global Next Edit action that intercepted Ctrl+Enter. Accepting an inline completion without an import preview no longer starts the same unsupported request.
- Restore Enter to send in Agent and Chat after typing or pasting. With no send modifiers selected, Shift+Enter inserts one newline. Keep pasted text intact when IntelliJ recreates the input editor.

## [0.9.0] - 2027-01-01 (GitHub pre-release)

### 0.9.0 Windows paths and Java compatibility

- Preserve Windows file and directory identity checks on long local drive paths. A failed native metadata query previously blocked ordinary files in deeply nested modules.
- Compile the Java portion of offline validation packages for Java 21. Check the class versions in the actual ZIP alongside Plugin Verifier. The archived 0.8.0 preview contains 38 Java 25 classes.

### 0.9.0 search and helper reliability

- Match the 16 MiB Read ceiling for text and regex scans. Keep edits at 1 MiB. Respect configured encodings and UTF-8 BOMs without converting files. Distinguish encoding, size, clipping and indexing gaps from an empty search.
- Return scoped script identifier occurrences as candidates with one-based continuation coordinates. Recheck large files and scripts skipped by substring indexing.
- Reserve a bounded, tool-free final response for read-only helpers. Return file and line evidence with coverage gaps if synthesis fails or the model supplies no answer. Keep the existing tool and round limits.

### 0.9.0 Confluence research

- Explore approved child pages, local references and multiple search terms. Open versioned citations inside the IDE.
- Read PDF text, DOCX and XLSX. Describe PNG and JPEG attachments with an approved vision model when enabled.
- Keep an optional per-project keyword index. Recheck page access and content for every lookup, with optional background refresh.
- Combine assigned PRs, local context, Jira and Confluence. Hold automatic decisions on incomplete coverage and recheck evidence before publishing.
- Require independent managed grants and project confirmation. Reject missing approvals for link reads.

## [0.8.0] - 2027-01-01 (GitHub pre-release)

### Assigned PR reviews

- Add a project PR Reviews tab, managed multi-repository reviewer discovery, local review history, revision-specific suppression and changed-hunk diff previews.
- Add opt-in read-only review with confirmed publication and a separate full-auto mode for eligible Bitbucket comments and decisions. Keep manual review prompts independent.
- Add optional linked Jira criteria, path exclusions, verified finding filters and scoped cross-repository Java caller hints.

- Attach a file chosen from direct @ search just like a file chosen through the Files group. Preserve text on either side of the mention and keep files with identical names selectable by path.

- Keep short goals, questions and pending items across Agent compaction. Retire active context when a Git branch or revision changes.
- Reduce default page sizes on slow reads. Show incomplete scans, hit counts and index waits in progress details.
- Group child tasks, commands, queue and approval status in Task center. Keep or undo selected changes by repository, file or text hunk after rechecking the preview.

- Scope Chat history, archives, navigation, history attachments and category lists to the current project. Keep existing labels with their conversations.
- Keep a matching project conversation visible when file results fill the search popup.
- Show new Agent tabs in Previous Chats before the first message. Keep open empty Chat tabs visible in Chat History and omit closed empty tabs.

- Add independent reviewed IDE adapters for terminal command blocks, project database metadata and Maven profile selection. Recheck permissions, scope and current selection on approval.
- Migrate deprecated IntelliJ and dependency calls, including the file picker, editor listeners, diagnostics and model menus. Resolve both public Git merge dialog signatures. Keep history restoration separate from tool execution and restrict the prompt executor to one approved client.

- Remove direct use of internal binary Shelf types and platform APIs scheduled for removal across the five tested IDE lines. Validate reviewed paths, stored entries and binary selections again before restoring a changelist.
- Route explicit file matching requests to a single scoped search. Link named JavaScript listeners and local SQL declarations to static traces. Recheck XML evidence against disk, including external edits with unchanged size and timestamp.

- Add optional scoped Read recovery, adaptive scan pages, cancellable file checks, per-run timings and Git revision invalidation.
- Trace single named screens through Java, XML mapper predicates and property candidates. Keep static evidence distinct from runtime observations and report unresolved bindings.
- Support reviewed location logpoints, run configuration type and module hints, breakpoint and frame status, explicit Maven module POMs and named profiles.
- Group tasks, agents and commands in Task center. Add per-hunk undo for tracked text changes with background diff preparation and freshness checks.

- Suggest up to three unread locations after repeated searches. Rank source declarations ahead of ordinary text matches, use only visible paths and drop suggestions when the scope changes.

- Keep Agent discovery moving after new matches, newly ruled-out scopes and reads of different files or ranges. If the interactive agent repeats a blocked search, give it one turn without search to follow existing leads, move to independent work or ask a focused question.

- Support workflow v3 Context 06 with separate consent for persistent local Java evidence, scoped Build hints, change detection and cleanup.

- Leave slash command parameters blank to skip them in Agent and Chat. Cancel still preserves the original draft.

- Reduce repeated project settings reads on slow disks, check saved files off the UI thread and allow more time for directory listings and file scans.

- Give stalled interactive runs one restricted chance to correct invalid arguments or try fresh evidence. Distinguish validation failures from repeated calls and reject conflicting line ranges.

- Keep scoped text, regex and file pattern searches available during indexing. Extend scan time only for new pages, with a two-minute ceiling per scan.
- Remove the 250-step budget and 1,000-step ceiling for interactive Agent runs. Keep scheduled and delegated limits and repeated-call guards.

- List the project root with a dot path and match directory globs against relative paths. Listings and file globs work during IDE indexing. Protected metadata stays excluded.
- Recheck a read once when IntelliJ opens an unchanged file mid-read. Reject actual editor or disk changes.
- Distinguish missing, ignored and protected files in Read cards. Mark unsuccessful searches and reads as failed.

## [0.6.0] - 2026-12-30

- Honor explicit tool-free requests in ordinary Build questions. Keep supplied context available and reject attempts to run tools on these turns.

- Find scoped local task leads in ordinary Agent Builds without requiring a setup command. Keep persistent learning optional and preserve project opt-outs.
- Replace the 32-root limit with a bulk and subtree picker. Remember local preferences, prior exclusions and approved learning scopes per project, including earlier grants.

- Resize the centered Agent and Chat column from either edge and remember its width between sessions.
- Keep empty prompts compact and recalculate their height as text wraps, changes or clears.

## [0.5.0] - 2026-12-30

- Stop the turn after a declined file change. Check explicit operator-only proposals against the source and confirm successful single replacements from tool evidence.
- Limit the first proposal for narrow repairs of small files to one reviewed Edit of the successfully read target.
- Route explicit line navigation to the IntelliJ editor and start clear single-source repair requests with an exact read.

- Add a task center with independent worktree launches and cross-window progress.
- Review local Git operations by root, IDE refactoring requests and debug controls.
- Recheck failing builds after changes and support module-specific terminal jobs and log search.
- Support per-step app previews, strict action argument normalization and longer indexing waits for semantic searches.
- Update scoped context memory, Java evidence and context inference budgets.

## [0.4.0] - 2026-12-30

- Remember scoped file relationships and analyze Java declarations across sessions with separate standing consent.
- Run up to three independent coding tasks concurrently with serialized review and exclusive file ownership within a batch.
- Keep distinct searches available to exploration helpers when several queries match the same file.
- Add private HTTPS OAuth client credentials and authorization code with PKCE, including refresh rotation.
- Approve one exact repeating API operation in Workflows. Bind it to the project, schedule, request and connection. Keep responses outside model context.
- Retain both security gates. This preview has no production approval.

## [0.3.1] - 2026-12-30

GitHub pre-release for synthetic testing only.

- Check explicit document quotations against full source sentences and flag ambiguous evidence.
- Verify direct line quotations against the matching tool result before publishing a streamed or non-streamed answer. Preserve original text and whitespace, and report unverifiable excerpts without inventing a quotation.

- Infer the file, line range and search scope for simple read-only requests. Normalize common argument aliases, preserve filters and reject ambiguous paths. Keep list pagination separate from file line numbers.
- Answer a single-document question after a complete read while keeping partial reads open. Allow project maps to wait for indexing within their normal time budget.

## [0.3.0] - 2026-12-30

GitHub pre-release for synthetic testing only.

- Redesigned the narrow and wide Agent workspace, history categories, queue, prompt controls and tool activity.
- Added IntelliJ debugging and evaluation, multi-root Git selection, worktrees, changelist operations and Shelf support for binary files, renames and conflict handling.
- Added opt-in app requests, schedules with manual catch-up, background commands and parallel read-only tasks.
- Improved local context indexing, model request handling and review of proposed actions.
- Kept partial search results, distinguished timeouts from empty results and isolated duplicate detection by query and scope. A same-tab continuation can skip a closed lookup and move to a fresh search or file page.

## [0.2.3] - 2026-12-23

### Prompt timing and pasted text

- Agent and Chat show total elapsed time in each response header. The timer continues across stages and retries and stays visible after completion or cancellation. Time in the queue is excluded.
- Fixed an IntelliJ error when clearing a prompt after the editor was recreated. Large pasted blocks now keep their contents and positions as you edit the prompt.

## [0.2.2] - 2026-12-18

### Agent timing and search performance

- Agent now times each stage independently. Monitor shows the main model request duration, first output latency and observed output rate when streaming token counts are available.
- Literal searches use the IntelliJ substring index to skip nonmatching files. Unsaved documents and files outside index coverage still use the checked search path.
- Avoid rescanning completed empty searches and shorten identical search results in model requests while keeping conversation history and tool pairs intact.

## [0.2.1] - 2026-12-17

### Agent reliability

- Resume long lines by column. Search for a scoped identifier after a timeout and prioritize direct Java callees in large project maps.
- Trace literal JSP and JavaScript links to candidate Spring routes and resolved Java calls. Dynamic routing still requires review.
- Edit JavaScript and TypeScript block bodies with EditSymbol. Preview up to 20 edits across five existing files and choose which files to apply in Build.
- Request a bounded fresh read after a text mismatch. Reduce duplicate context and limit memory use when preparing long conversations for compaction.

## [0.2.0] - 2026-12-17

### IntelliJ workflows

- Add Java EditSymbol and single-file MultiEdit with fresh preview and undo. Refuse ambiguous single replacements.
- Page reads up to 16 MiB based on available context. Resolve bounded Java call edges and use IDE refactoring dialogs for reviewed drafts.
- Read unsaved editor text, explain exclusions and avoid sending duplicate read results within a turn. Add an incremental project map, scoped alternative searches and resolved Java impact analysis.
- Restrict writes to selected files, review grouped replacements per file and preserve successful saves when a later file fails. Carry tab restrictions into branches and handoffs.
- Configure specialist roles, delegation, review plans, context retention and local project guidance. Add manual skills, named command parameters and an explicit model capability check.
- Connect Markdown tasks, Git diffs, test feedback and timeline comparisons. Add local title search across selected open projects and collapse repeated successful tool cards.
- Group Bitbucket review findings, track acceptance evidence and attach review notes to a specific revision.

## [0.1.29] - 2026-12-17

### Added

- Let Agent continue independent lookups after a useful read or a new search hit, without retrying blocked searches.
- Show Agent tab names in Previous Chats and preserve manual names across task updates and restarts.
- Suggest editable next prompts from recent Chat or Agent answers on demand, without sending or replacing the current draft.
- Pin a per-tab Agent goal across tool calls and Compact without duplicating it in chat history.
- Resume an incomplete Build subagent from bounded tool history with profile checks, fresh tool budgets and duplicate change protection.
- Compile and test selected self-contained Java sources on the local Windows Docker Desktop Linux engine. Offer a single Agent repair and a separately confirmed recheck.

## [0.1.28] - 2026-12-17

### Changed

- Default to the two local Herdr notification sounds. Choose Classic to restore four distinct tones. Individual event preferences are preserved.

### Fixed

- Show actionable Edit failures and suppress retries of unchanged mismatches. Offer a fresh preview for uniquely matched whole lines with differing indentation or copied Read labels. Global replacements remain exact.

## [0.1.27] - 2026-12-16

### Added

- Edit a Chat or Agent prompt inline and continue from its earlier turns. Branch stays separate.
- Pause, reorder, restore and edit queued prompts. Review and reapply selected prompt changes.
- Review related replacements in two to five existing files in a single Build dialog. Preview text excerpts from small local PDFs.
- Narrow file attachments by line, search by glob or regex, and page through a directory.
- Ask a separate question without tools, choose an incomplete analysis to continue read-only, and start a new Agent in another trusted open project.
- Show the effective connection policy and the last compaction trigger. Apply recent-turn settings to automatic compression.
- Select individual changes in the Agent Changes panel and add them to the draft with an optional note. Review the selected lines before sending.

### Fixed

- Compute change counts together in the background and discard obsolete refreshes without keeping a second file cache.
- Explain recognized model request rejections using fixed guidance without showing server response bodies.

## [0.1.26] - 2026-12-16

### Added

- Search history by local folder, choose individual files during prompt undo and switch between open project windows.
- Open the Agent monitor, inspect context, retain recent turns during Compact, steer a running turn, configure model presets and opt into desktop alerts.
- Continue an incomplete analysis with a read-only handoff or request an independent check of changed files.
- Agent can search enabled Confluence pages, Bitbucket repositories and recent PR titles. Searches ask by default.

### Fixed

- Restore Chat editing and branching after an unsaved request. Carry model and pinned context to Agent branches.
- Release tab subscriptions, pending questions and session rollback data on disposal. Reuse the latest unchanged editor page after access checks.
- Questions with no multiSelect flag default to single choice.

## [0.1.25] - 2026-12-16

### Added

- Preview or mute separate local sounds for completed prompts, questions, approval requests and failures in Tools > IntraPilot.

### Improved

- Show initial Agent history rows early, reuse unchanged summaries and keep adjacent Chat and Agent rows visible when deleting or archiving.

- Keep Chat Apply toolbar path checks and code comparisons off the UI thread and reuse unchanged results.
- Prepare Agent follow-ups without blocking the IDE on startup and checkpoint reads.
- Share selection counts across tabs, coalesce prompt measurements and token counts, and group streaming updates while preserving tool boundaries.

## [0.1.24] - 2026-12-16

### Fixed

- Agent follow-ups wait for their own turn. Edit returns a queued prompt to the composer, Remove withdraws it, and Stop and run interrupts the active turn to run the selected prompt next.
- Queued prompts keep their own file selections. The queue removes only the exact prompt being started, even when two prompts have identical text.

## [0.1.23] - 2026-12-16

### Improved

- Detect limit checks the approved model catalog and recognizes more server responses.
- If the server reports a context error without a number, IntraPilot tests common window sizes and checks the boundary with a longer prompt.
- When only a tested input count is available, IntraPilot shows it separately and preserves the existing setting. Probes use synthetic text and can consume gateway quota.

## [0.1.22] - 2026-12-16

### Fixed

- Write previews missing project folders and creates them only after explicit approval. It rechecks the path before writing.
- Write errors explain how to proceed. The agent skips repeated reads after a failed write and keeps confirmed changes.
- An already cancelled HTTP session during shutdown no longer triggers an IDE error report. Other reactor errors remain visible.

## [0.1.21] - 2026-12-15

### Fixed

- Day shows a daily total when older responses have no recorded hour. Mixed days distinguish hourly activity from earlier totals.
- Year displays monthly totals and a daily heatmap. Switching from Month no longer leaves overlapping charts.
- Tool activity explains when the selected period has no recorded calls.

## [0.1.20] - 2026-12-15

### Changed

- Open Settings > Tools > IntraPilot > Usage to see tokens by hour, weekday or calendar day. The annual heatmap is still available.
- Show totals above the bars and group usage by feature, model or input and output. Check model response trends and sort the model table.
- Filter tool activity by main agent or subagents. Collection settings let you hide optional charts and the model table.
- Hourly data and tool counts start with this update. Older daily totals stay intact. The dashboard distinguishes server counts from local estimates and respects the existing recording preference.

## [0.1.19] - 2026-12-15

### Added

- Connect Chat, Agent, and editor autocomplete to approved organization-hosted models.
- Read and search project files, review edit previews, and approve changes in the IDE.
- Use local Skills and delegate read-only investigation to Explorer.
- Display model request progress and elapsed time in supported editor and tool-window workflows.
- Inline help starts disabled. Enable the selection toolbar or suggestions in standalone comments in Chat and Editor settings.

### Fixed

- Insert autocomplete suggestions below standalone line comments with the correct indentation.
- Keep generated autocomplete text out of formatter diagnostic logs.
- Remove the unused proxy form and its credential fields while retaining connection timeouts.
- Require opt-in and an eligible project file for AI method name suggestions.

## [3.8.1-261] - 2026-04-30

### Changed

- Upgraded Koog and the IntelliJ Platform baseline to 2026.1 / build 261

### Fixed

- Files and Folders `@` lookup now searches project files and folders together, prioritizes open and recent files, and keeps results stable while search results are still loading.
- Agent continuation now skips unsafe checkpoints and removes dangling tool-call history before starting a new user turn.
- Agent loading state is restored correctly after retries succeed.
- Agent write and edit approval diffs now respect the configured tool approval mode.
- Agent todo-list reminders are now shown only once per run.
- TodoWrite progress updates in Agent run cards
- External ACP agent switching no longer freezes the IDE when changing runtimes such as OpenCode and Codex [#1213](https://github.com/carlrobertoh/ProxyAI/issues/1213)
- Bash tool execution now uses `sh` on BSD systems [#1208](https://github.com/carlrobertoh/ProxyAI/issues/1208)

## [3.8.0-241.1] - 2026-04-02

### Added

- Agent Client Protocol (ACP) support for external coding agents
- Configurable subagent runtimes with per-subagent model selection and ACP-specific runtime options
- Diagnostics tool call rendering in the agent UI
- Custom OpenAI Responses API support with configurable context window and output size
- New Mercury Edit 2 Model

### Fixed

- WebFetch tool call argument handling for external ACP agents

## [3.7.5-241.1] - 2026-03-12

### Added

- Mercury 2 model via the Inception provider
- Markdown table rendering in chat responses [#1186](https://github.com/carlrobertoh/ProxyAI/issues/1186)
- `workingDirectory` override support for the Bash tool
- Support for closing the first tool window tab [#865](https://github.com/carlrobertoh/ProxyAI/issues/865)

### Changed

- Refreshed the built-in model catalog and provider integrations

### Fixed

- Bash tool execution on Linux [#1189](https://github.com/carlrobertoh/ProxyAI/issues/1189)
- The credits label is now shown only for the ProxyAI provider

## [3.7.4-241.1] - 2026-02-18

### Added

- Agent timeline and checkpoint-level rollback logic
- WebFetch tool
- Nested request params support for Custom OpenAI services
- Mermaid diagrams support [#788](https://github.com/carlrobertoh/ProxyAI/issues/788)

### Removed

- ProxyAI Documentation tags

### Fixed

- Ignore list is now respected across search/read operations [#1126](https://github.com/carlrobertoh/ProxyAI/issues/1126)
- Compatibility issues with Remote Development feature [#962](https://github.com/carlrobertoh/ProxyAI/issues/962)

## [3.7.3-241.1] - 2026-02-05

### Added

- [Agent Hooks](https://docs.tryproxy.io/agent/hooks)
- [Agent Skills](https://docs.tryproxy.io/agent/skills)
- MCP support for Agent mode

### Fixed

- WriteTool path resolution and error handling
- Ignore rules and permissions list handling

## [3.7.2-241.1] - 2026-01-30

### Added

- Advanced settings (HTTP/SOCKS proxy) for Agent mode

### Fixed

- Agen rollback changes and context window tracking
- Incorrect line separators on Windows

## [3.7.1-241.1] - 2026-01-26

### Added

- Inception provider with Mercury model (Agent)
- GPT-5.2 Codex (ProxyAI, OpenAI), Gemini 3 Flash Preview (Google), and Devstral 2 (Mistral) models

### Changed

- Improved error handling and retry logic for streaming requests
- Improved tool call validation and agent model selection UI

### Fixed

- Ollama and Custom OpenAI base URL configuration
- Agent total tokens tooltip display
- RollbackPanel layout and text truncation

## [3.7.0-241.1] - 2026-01-19

### Added

- ProxyAI Agent for end-to-end tasks
- Model Context Protocol (MCP) for Chat

### Improved

- Autocomplete and Next Edit suggestions reliability and trigger behavior
- Code completion request handling and gRPC connection stability

## [3.6.8-241.1] - 2025-11-17

### Added

- Inline Edit quick question in the editor
- Debug logs support with toggle in Advanced settings

### Fixed

- Re-enabled improved diff editor fragment for Next Edits

## [3.6.7-241.1] - 2025-11-13

### Improved

- Autocomplete and Next-Edit suggestions experience

### Added

- Colorful file tags based on its state in VCS (modified/added/removed)

## [3.6.6-241.1] - 2025-10-29

### Fixed

- gRPC request timeouts during autocompletion and next-edits
- Order of search tags in the prompt lookup
- Custom OpenAI serialization issues [#1142](https://github.com/carlrobertoh/ProxyAI/issues/1142), [#1151](https://github.com/carlrobertoh/ProxyAI/issues/1151)

## [3.6.5-241.1] - 2025-10-22

### Added

- Configurable send shortcut [#1149](https://github.com/carlrobertoh/ProxyAI/issues/1149)
- Middle-click to remove files from context [#1148](https://github.com/carlrobertoh/ProxyAI/issues/1148)
- Code completion request handling for the `stop` parameter [#1125](https://github.com/carlrobertoh/ProxyAI/issues/1125)

### Fixed

- Performance issues caused by token calculation
- PSI preview link theme issues
- Updated code not restored when closing the 'Apply' view
- Maintain a rolling list (up to 2) of unselected tags when switching between editors
- Message deletion [#1147](https://github.com/carlrobertoh/ProxyAI/issues/1147)
- Code blocks containing nested backticks [#1144](https://github.com/carlrobertoh/ProxyAI/issues/1144)
- Backtick-formatted code overflowing and going out of view [#1145](https://github.com/carlrobertoh/ProxyAI/issues/1145)

## [3.6.4-241.1] - 2025-10-15

### Added

- GPT-5 Codex and Claude Sonnet 4.5 models (ProxyAI)

## [3.6.3-241.1] - 2025-10-08

### Added

- New Inception Labs provider (BYOK) supporting all the in-built features
- Different set of specialized apply models for ProxyAI Cloud users (`mercury-coder`, `relace` and `morph`)

### Replaced

- ProxyAI Next Edit `zeta` model with `mercury-coder`

### Fixed

- Commit Message action from disappearing [#1134](https://github.com/carlrobertoh/ProxyAI/issues/1134)
- Read access exception on GoLand [#1139](https://github.com/carlrobertoh/ProxyAI/issues/1139)

## [3.6.2-241.1] - 2025-10-03

### Fixed

- Unresponsive prompt textfield tags that couldn't be removed or clicked

## [3.6.1-241.1] - 2025-10-03

### Added

- Copy-paste placeholder for prompt text field
- Quick link navigation
- Tooltips for input editor tags [#1109](https://github.com/carlrobertoh/ProxyAI/issues/1109)

### Fixed

- EDIT_CODE model backward compatibility [#1129](https://github.com/carlrobertoh/ProxyAI/issues/1129)
- Google model selection [#1111](https://github.com/carlrobertoh/ProxyAI/issues/1111)
- Mistral autocompletion toggle [#1114](https://github.com/carlrobertoh/ProxyAI/issues/1114)

## [3.6.0-241.1] - 2025-09-23

### Added

- Inline edit (replaces the old Edit Code feature)
- Configurable screenshot detection
- Diagnostics tag
- Drag-and-drop files and folders from the Project tool window [#1124](https://github.com/carlrobertoh/ProxyAI/issues/1124)

### Fixed

- Migrated Custom OpenAI services to use UUIDs and addressed related issues

## [3.5.1-241.1] - 2025-09-03

### Added

- GPT-5 model support
- Chat-based FIM code completion for Custom OpenAI providers
- Chinese language support

### Fixed

- Edit Code prompt regression issue [#1070](https://github.com/carlrobertoh/ProxyAI/issues/1070)
- Custom OpenAI services not adhering to model selections

## [3.5.0-241.1] - 2025-07-24

### Added

- Qwen3 Code model for Free and Pro tiers
- Native Mistral client support
- New Chat History UI/UX
- Server and build logs for llama.cpp
- Support for model per feature
- Support for PSI analysis (Code Analyze) of added files
- Support for cancelling auto apply requests

### Updated

- OpenAI and Google model selection

### Fixed

- llama.cpp server build

### Reverted

- Direct auto apply when similarity threshold is met

## [3.4.4-241.1] - 2025-07-04

### Added

- Chat modes Ask/Edit/Agent
- Support for conversation renaming

### Fixed

- NPE when loading state with null conversations
- Internal error when virtual file is invalid
- Auto Apply logic for larger files

## [3.4.3-241.1] - 2025-06-26

### Added

- Conversations tag support
- Support for changing models/providers in mid-conversation

### Fixed

- Issues where plugin silently connected to a wrong provider (related to a model/provider dep)
- NPE issues with old Azure settings state

## [3.4.2-241.1] - 2025-06-06

### Fixed

- Compatibility issues with the latest IDEs

### Added

- Global context search (users can now perform a speed search without selecting a group first)

## [3.4.1-241.1] - 2025-06-04

### Fixed

- Invalid line separators exception on Windows

## [3.4.0-241.1] - 2025-06-02

### Added

- Ability to edit files while streaming
- Auto Apply functionality now available for every provider and model
- Claude Sonnet 4, Sonnet 4 Thinking and Gemini Flash 2.5 models

## [3.3.0-241.1] - 2025-05-13

### Added

- Support for both Autocomplete and Next Edits
- o4-mini model for ProxyAI provider
- Auto-scroll down when submitting a message
- Loading animation during output generation and several other UI improvements

### Fixed

- NPEs on different types of error messages in chat UI
- Other IDE warnings/errors

## [3.2.5-241.1] - 2025-04-30

### Added

- Apply changes even if the target file isn't open
- Support for creating new files using the 'Apply Changes' action
- Apply and Reject buttons to the diff toolbar

## [3.2.4-241.1] - 2025-04-23

### Added

- GPT-4.1 models for OpenAI provider

### Fixed

- Internal errors and warnings caused by recent IDE upgrade

## [3.2.3-241.1] - 2025-04-16

### Added

- GPT-4.1 models for ProxyAI users 
- Import/Export functionality for Personas

### Fixed

- Duplicate chat referenced files
- Several IDE warnings/errors

## [3.2.2-241.1] - 2025-04-06

### Added

- Gemini 2.5 Pro model for ProxyAI users

### Fixed

- SSL/TLS issues when connecting to Proxy API
- UI issues when using images
- Next Edits manual triggering

## [3.2.1-241.1] - 2025-04-03

### Added

- Gemini 2.5 Pro (exp) model

### Fixed

- Toolwindow ID inconsistencies
- EDT issues when reading files on submit

### Removed

- Clear tags action from editor's context menu

## [3.2.0-241.1] - 2025-03-28

### Added

- UX/UI improvements for chat context selection (migration from old logic to editor's lookup API)
- Shortcut key for deleting all chat tags [#946](https://github.com/carlrobertoh/ProxyAI/pull/946)
- Custom base host support for Anthropic provider [#948](https://github.com/carlrobertoh/ProxyAI/pull/948)
- Img support for Claude 3.7 Sonnet (CodeGPT)

## [3.1.1-241.1] - 2025-03-24

### Added

- Re-add logic to include the active editor selection when creating a new chat

### Fixed

- Custom OpenAI settings UI [#938](https://github.com/carlrobertoh/ProxyAI/pull/938)
- Suggestions popup positioning and tag panel styling [#934](https://github.com/carlrobertoh/ProxyAI/pull/934)
- Typo in Rubber Duck persona [#892](https://github.com/carlrobertoh/ProxyAI/pull/892)
- Prompts configuration [#933](https://github.com/carlrobertoh/ProxyAI/pull/933)

## [3.1.0-241.1] - 2025-03-20

### Added

- Support for multi-line edits (replaces the old Code Assistant logic)
- Popup menu with close actions and other UX improvements for chat tags
- Support for importing and exporting Custom OpenAI settings [#921](https://github.com/carlrobertoh/ProxyAI/pull/921)
- Dependency structure analyser for chat (Kotlin) [#897](https://github.com/carlrobertoh/ProxyAI/pull/897)

## [3.0.0-241.1] - 2025-03-04

### Rebranding

- CodeGPT -> ProxyAI

## [2.16.4-241.1] - 2025-02-25

### Added

- Claude 3.7 Sonnet model (CodeGPT)

## [2.16.3-241.1] - 2025-02-11

### Added

- Support for latest gemini models [#860](https://github.com/carlrobertoh/CodeGPT/issues/860)
- Option to configure multiple Custom OpenAI providers [#859](https://github.com/carlrobertoh/CodeGPT/issues/859)

### Fixed

- Statusbar spinner when request fails
- Do not include duplicate context files
- Send editor's content when files are unsaved [#871](https://github.com/carlrobertoh/CodeGPT/issues/871)

## [2.16.2-241.1] - 2025-02-06

### Fixed

- Tool window initialization race condition [#856](https://github.com/carlrobertoh/CodeGPT/issues/856)
- Invalid OpenAI model state [#842](https://github.com/carlrobertoh/CodeGPT/issues/842)
- Tag panel vertical alignment using GridBagLayout [#857](https://github.com/carlrobertoh/CodeGPT/issues/857)

## [2.16.1-241.1] - 2025-02-04

### Added

- `o3-mini` model (CodeGPT, OpenAI)
- Support for code editing and commit message generation with Deepseek R1 model [#835](https://github.com/carlrobertoh/CodeGPT/issues/835)
- Kotlin dependency analyzer for code completions [#829](https://github.com/carlrobertoh/CodeGPT/pull/829)
- Status toolbar completion progress for all core actions
- Support for disabling system prompts
- Avatar images for registered CodeGPT users

### Fixed

- Tool window content initialization anomalies
- Deepseek R1 thought process parsing
- Missing selection in final prompt [#844](https://github.com/carlrobertoh/CodeGPT/issues/844)

## [2.16.0-241.1] - 2025-01-28

### Added

- DeepSeek V3 and R1 models (CodeGPT, Ollama and llama.cpp)
- New 'Include Current Changes' chat action

### Improved

- Chat text input actions UI/UX

## [2.15.2-241.1] - 2025-01-13

### Added

- Example code assistant guideline in the prompt.
- Support for opening all code assistant changes in full mode.
- Additional commit dialog actions:
  - Generate Message (no functional changes).
  - Generate Message with Additional Input: Adds support for additional input in the prompt.
  - Review Changes: Creates a new chat session and asks CodeGPT to review your changes and suggest improvements.

### Fixed

- Inconsistencies in the model combobox title when changing between tabs [#814](https://github.com/carlrobertoh/CodeGPT/issues/814).

## [2.15.1-241.1] - 2025-01-07

### Added

- Code Assistant predictions for Paste action
- Prioritization and ordering of predictions closest to cursor position

### Fixed

- Code Assistant custom accept shortcut and missing keymap labels

## [2.15.0-241.1] - 2024-12-30

### Added

- Code Assistant: A new feature that suggests edits throughout the file [[Read More](https://www.codegpt.ee/blog/introducing-code-assistant)]
- 'Include Open Files' chat action item [#796](https://github.com/carlrobertoh/CodeGPT/issues/796)

## [2.14.3-241.1] - 2024-12-17

### Added

- Support for copying user and response messages in their original format [#791](https://github.com/carlrobertoh/CodeGPT/issues/791)
- Right-click popup menu for response messages

### Fixed

- Escaped code response characters [#169](https://github.com/carlrobertoh/CodeGPT/issues/169), [#437](https://github.com/carlrobertoh/CodeGPT/issues/437)
- Model value change for empty conversations
- Order of Custom OpenAI applied settings [#797](https://github.com/carlrobertoh/CodeGPT/issues/797)

## [2.14.2-241.1] - 2024-12-12

### Added

- Partial code completion acceptance

## [2.14.1-241.1] - 2024-12-06

### Fixed

- Response streaming for o1 models
- IDE error caused by credential validation in EDT
- Submission handling when current response is ongoing

## [2.14.0-241.1] - 2024-12-04

### Added

- Support for multi-line code completions
- Recent Qwen 2.5 Coder models (llama.cpp)
- Codestral as default code model (CodeGPT)

### Fixed

- NPE caused by lookup element sorter

### Removed

- StarCoder 7B model (CodeGPT)

## [2.13.1-241.1] - 2024-11-27

### Fixed

- NPE when using IDE internal completions [#777](https://github.com/carlrobertoh/CodeGPT/issues/777)
- Inline completion triggering when editor has active lookup

## [2.13.0-241.1] - 2024-11-25

### Added

- Single standalone view for prompt configuration
- Codestral model for code completion (CodeGPT)

### Fixed

- Git diff logic for commit message generation

## [2.12.5-241.1] - 2024-11-18

### Added

- Option to explain commits from VCS log tree [#688](https://github.com/carlrobertoh/CodeGPT/issues/688)

### Fixed

- Chat response streaming for messages received faster than polling rate [#757](https://github.com/carlrobertoh/CodeGPT/issues/757)

### Improved

- Default CodeGPT prompt instructions

## [2.12.4-241.1] - 2024-11-14

### Added

- Qwen 2.5 Coder model for chat and code completion (CodeGPT)

### Fixed

- Image popup notification condition fix [#711](https://github.com/carlrobertoh/CodeGPT/issues/711) 

### Improved

- Code completion user experience
  - Display and apply completions line by line
  - Make suggestion available as soon as new line is available
  - Add logic for whitespace adjustments
  - Post-insertion logic, i.e., move cursor to the beginning of next completion

## [2.12.3-241.1] - 2024-11-07

### Fixed

- Files not persisting between messages in same session

## [2.12.2-241.1] - 2024-11-04

### Fixed

- Ollama chat completion streaming [#744](https://github.com/carlrobertoh/CodeGPT/issues/744)
- Non-stream chat completions error handling (CodeGPT, OpenAI) [#746](https://github.com/carlrobertoh/CodeGPT/issues/746)
- Prompt text component height issues [#747](https://github.com/carlrobertoh/CodeGPT/issues/747)
- Endless loading when persona name or instructions are null [#748](https://github.com/carlrobertoh/CodeGPT/issues/748)

## [2.12.1-241.1] - 2024-11-01

### Added

- Gemini 1.5 Pro model (CodeGPT)

### Fixed

- Code completion state when session contains active completion

### Removed

- StarCoder 16B model (CodeGPT)

## [2.12.0-241.1] - 2024-10-29

### Added

- 'Auto Apply' feature for instant AI-suggested code updates [#743](https://github.com/carlrobertoh/CodeGPT/issues/743) (CodeGPT)

### Fixed

- Code completion enabled/disabled state
- Total token calculation for highlighted texts

## [2.11.7-241.1] - 2024-10-18

### Fixed

- Edit Code request building [#737](https://github.com/carlrobertoh/CodeGPT/issues/737) (OpenAI)
- Chat UI performance issues
- Minor issues related to git repository lookup

## [2.11.6-241.1] - 2024-10-15

### Fixed

- High CPU usage [#716](https://github.com/carlrobertoh/CodeGPT/issues/716)
- NPE on suggestion actions when no files are opened in editor [#725](https://github.com/carlrobertoh/CodeGPT/issues/725)
- Inconsistent text rendering in the chat tool window

## [2.11.5-241.1] - 2024-10-10

### Added

- Support high context limits (up to 200k tokens) via RAG when chatting with files (CodeGPT)
- Gemini 1.5 Pro model (Google)
- Legacy response support for text completions in code completions (Custom OpenAI)

### Fixed

- Chat UI threading issues [#730](https://github.com/carlrobertoh/CodeGPT/issues/730)

## [2.11.4-241.1] - 2024-10-01

### Added

- Qwen 2.5 (72B) and o1 models (CodeGPT, OpenAI)
- Free limited access to SOTA models (CodeGPT)

## [2.11.3-241.1] - 2024-09-25

### Fixed

- Anthropic (Claude) chat requests [#707](https://github.com/carlrobertoh/CodeGPT/issues/707)

## [2.11.2-223] - 2024-09-24

### Added

- Edit Code and Name Suggestions feature support for all providers
- Qwen 2.5 Coder models and prompt templates

### Fixed

- Model popup submenu auto-hover [#681](https://github.com/carlrobertoh/CodeGPT/issues/681)
- Prompt text field newline creation [#694](https://github.com/carlrobertoh/CodeGPT/issues/694)
- Prompt text field theme issues [#701](https://github.com/carlrobertoh/CodeGPT/issues/701)

## [2.11.1-223] - 2024-09-12

### Added

- Git history referencing in prompts
- Quick code snippet referencing in prompts [#690](https://github.com/carlrobertoh/CodeGPT/issues/690)
- Name suggestions for languages other than Java [#615](https://github.com/carlrobertoh/CodeGPT/issues/615)

### Fixed

- Prompt text field persona suggestions [#685](https://github.com/carlrobertoh/CodeGPT/issues/685)
- Text field autofocus when opening the chat toolwindow [#691](https://github.com/carlrobertoh/CodeGPT/issues/691)
- Git commit dialog selected changes not being included in diff
- Ollama server host configuration overriding [#684](https://github.com/carlrobertoh/CodeGPT/issues/684)

### Improved

- Model combobox menu UI/UX by extracting the providers into standalone subgroups [#681](https://github.com/carlrobertoh/CodeGPT/pull/681)
- Prompt text field inlay rendering

## [2.11.0-223] - 2024-09-05

### Added

- Multiple tool window editor actions for generated code:
  - Direct apply: Directly replaces the highlighted code in the main editor with the generated code
  - Compare with Original: Opens a diff view to compare the generated code with the highlighted code
  - Insert at Caret: Inserts the generated code at the exact location of the caret in the main editor
- Vision support for Azure models
- General improvements to code completions, including:
    - Proper streaming support
    - Git context integration

### Fixed

- Prompt text field background transparency issues
- OpenRouter default template for custom OpenAI provider
- Ollama streaming requests

## [2.10.2-223] - 2024-08-23

### Added

- Progress display for web docs

### Fixed

- Code completion prompt creation from placeholders
- Prompt text field inlay offset and up/down key events

## [2.10.1-223] - 2024-08-20

### Fixed

- Codestral Infill templates for code completion in llama.cpp [#667](https://github.com/carlrobertoh/CodeGPT/pull/667)

## [2.10.0-223] - 2024-08-19

### Added

- Web documentation support [#650](https://github.com/carlrobertoh/CodeGPT/pull/650)
- Improved user prompt text field component [#665](https://github.com/carlrobertoh/CodeGPT/pull/665)
    - Spellchecking
    - Auto-enclosing brackets, quotes, etc.
    - Removable suggestion action inlays
    - Context menu for copy-pasting, and more
- DeepSeek Coder V2 model for CodeGPT users
- Image support for Custom OpenAI-compatible providers

### Fixed

- IDE freezes caused by long running file search queries [#652](https://github.com/carlrobertoh/CodeGPT/pull/652)

## [2.9.0-223] - 2024-08-03

### Added

- **Web search support** - available only through the CodeGPT provider [#641](https://github.com/carlrobertoh/CodeGPT/pull/641)
- **Customizable Personas** - a quick way to define and switch between different system prompts. Initial release comes with over 600 pre-defined prompts. [#638](https://github.com/carlrobertoh/CodeGPT/pull/638)

### Other Improvements

- The textbox suggestions popover now offers better usability, making it easier and quicker to add additional context to your session for more accurate responses.
- Support for attaching folders, allowing all files within the folder to be added to your current chat session.
- Optimized the chat user interface for better performance. We noticed that for faster models, the inference speed didn't match what was being rendered on the screen.

## [2.8.5-223] - 2024-07-24

### Added

- **Llama 3.1 405B** model for CodeGPT Individual plan users

### Fixed

- Wrong line separators exception during code completion [(#637)](https://github.com/carlrobertoh/CodeGPT/issues/637)

## [2.8.4-223] - 2024-07-19

### Added

- GPT-4o mini model (**free** with [our hosted service](https://www.codegpt.ee/#pricing))
- New UI/UX design for the toolwindow's user input component
- Support for searching for and attaching files in the textarea popover when the '@' key is used

### Fixed

- Numeric values in Custom providers' headers section ([#619](https://github.com/carlrobertoh/CodeGPT/issues/619))
- Ollama settings sync ([#616](https://github.com/carlrobertoh/CodeGPT/issues/616))

## [2.8.3-223] - 2024-07-15

### Added

- Enter key shortcut for Fast Edit submission (#602)

### Fixed

- Ollama form combobox state (#606)
- Replace code behaviour (#614)
- Wrong line separators on Windows (#605)

## [2.8.2-233] - 2024-07-01

### Added

- Fast Code Edits [#601](https://github.com/carlrobertoh/CodeGPT/pull/601)

### Fixed

- Chat toolwindow autoscroller issues
- Wrong line separators on Windows machine

### Removed

- You.com provider support

## [2.8.1-223] - 2024-06-21

### Added

- Claude 3.5 Sonnet model (CodeGPT)
- Additional `maxTokens`, `temperature` and `apiKey` fields (Ollama)

### Fixed

- Model re-selection after refresh (Ollama)
- Commit message placeholders

## [2.8.0-223] - 2024-06-06

### Added

- OpenAI and Anthropic models for CodeGPT subscribed users
- Support Stable Code Instruct 3B (#552)
- Support Phi-3 Medium 128K (#577)
- Support Codestral 22B 32K (#587)
- Add field for environment variables for Llama server (#550)
- Add OpenRouter service template (#581)

### Fixed

- Remove trailing slashes from URL text fields (#579)
- Disable code completions by default

## [2.7.1-223] - 2024-05-15

### Fixed

- Backward compatibility issues on plugin updates (#551)

### Added

- Display a model name when starting the llama.cpp server (#546)

## [2.7.0-223] - 2024-05-14

### Added

- Three new providers - **Ollama**, **Google** and **CodeGPT** 🚀🚀🚀
- OpenAI GPT-4o model (#547)
- New provider configuration user interface (#538)
- Support Phi-3 Mini, CodeGemma and CodeQwen1.5 models (#516, #524, #525, #527)
- Llama 3 download sizes (#498)
- Mistral AI service template (#532)
- Support for starting/stopping llama.cpp server from statusbar (#544)

### Fixed

- Commit message generation for Custom OpenAI services (#496)
- NPE when using unsupported model for code completions (#499)
- Editor Actions configuration UI issues (#518)
- IDE error caused by Git4Idea dependency (#526)
- Custom Service test connection (#531)
- UI issues around llama.cpp provider configuration (#543, #529)

### Removed

- `max_tokens` configuration for code completions (will be handled internally)

## [2.6.3-223] - 2024-04-22

### Added

- Support for Llama 3 model via llama.cpp port (#479)
- Code completion for "Custom OpenAI Service" (#476)
- Support for configuring llama.cpp server build parameters (#481)
- "Include file in context" to editor context menu (#475)
- Support for placeholders in the commit message system prompt (#458)

### Fixed

- High CPU usage during new files check (#474)
- Persistence of credentials back into the PasswordSafe (#465)

## [2.6.2-222] - 2024-04-15

### Fixed

- Text rendering anomalies upon streaming

## [2.6.1-222] - 2024-04-12

### Fixed

- EncodingManager error handling for invalid inputs (#444)
- Initial default values for `checkForPluginUpdatesCheckBox` and `checkForNewScreenshotsCheckBox` (#446)
- Random IDE crashes caused by tree-sitter (#452, #446)
- Azure base url creation (#449)

## [2.6.0-222] - 2024-04-10

### Added

- Vision support (image understanding) for OpenAI GPT-4 and Anthropic Claude models
- Total token panel for all providers
- Autofocus for UserTextArea when the tool window is visible

### Fixed

- Git commit message generation
- Error when adding a single file to the context
- Several IntelliJ platform warnings

### Removed

- Azure custom configuration (use OpenAI-compatible service to override the default configuration)

## [2.5.1] - 2024-03-14

### Added

- Support for You Pro modes
- Basic post-processing for code completions
- Code completion feature toggle keyboard-shortcut
- Support for git commit message generation with Custom OpenAI and Anthropic services

### Fixed

- Several IntelliJ platform warnings

### Changed

- Supported minimum IDE build from 213 to 222

## [2.5.0] - 2024-03-06

### Added

- Support for Anthropic Claude service

### Fixed

- `IndexOutOfBoundsException` for Azure completions

## [2.4.0] - 2024-02-26

### Added

- Support for custom OpenAI-compatible service (#383)
- Llama cpp for generation of git commit message (#380)
- Remote server settings for Windows + Mixtral Instruct template (#378)

### Fixed

- Proxy settings for azure client (#382)

## [2.3.1] - 2024-02-19

### Added

- Support for custom OpenAI model configuration (#250)

### Fixed

- General Settings isModified state
- Azure service credential condition (#375)
- Caret offset location upon document changes (#367)

## [2.3.0] - 2024-02-14

### Added

- Support for autocompletion (disabled by default)
- Support for auto resolving compilation errors

### Replaced

- OpenAI chat models with the most recent ones
- CodeGPT header key

## [2.2.12] - 2023-12-21

### Added

- Support for extended request parameters for llama.cpp

## [2.2.11] - 2023-12-14

### Added

- Support for chatting with multiple files
- Support for generating commit messages and method names with Azure service

## [2.2.10] - 2023-12-12

### Added

- Configurable commit-message system prompt

### Fixed

- Redundant chat tab creation on provider/model change
- Azure bas host and path overriding

## [2.2.9] - 2023-12-04

### Added

- IDE notification on new plugin versions

### Fixed

- LLaMA settings state on server failure

### Improved

- LLaMA server logging

## [2.2.8] - 2023-12-01

### Fixed

- UI concurrency issues (run completion events on EDT)

## [2.2.7] - 2023-11-30

### Fixed

- LLaMA server boot up when additional params are not set

## [2.2.6] - 2023-11-27

### Added

- Support for automatic code formatting (#262)
- Support for additional command-line params for the llama server startup process
- Support for changing between different provides/models in the chat window (#227)
- Deepseek coder instruct models

### Fixed

- Git commit message generation based on the actual user selected/checked files (#291)

### Improved

- Toolwindow Chat UI

## [2.2.5] - 2023-11-23

### Added

- Option to set the number of threads for local LLM models

### Fixed

- Tool window chat editor enabled/disabled logic
- Tool window text pane caret visibility
- Editor actions for `createNewChatOnEachAction` state
- Plugin from crashing when the LLaMA server process is stuck

## [2.2.4] - 2023-11-20

### Added

- Support for git commit message generation
- Support for method/function name lookup generation

### Fixed

- Llama client read/connect timeout configuration

## [2.2.3] - 2023-11-15

### Added

- Expand/Collapse logic for tool window editors
- Interactive total token count label

### Removed

- Azure model selection (redundant field)

## [2.2.2] - 2023-11-07

### Added

- OpenAI GPT-4 Turbo and the latest GPT-3.5 models

### Fixed

- Credential validation when using llama service

## [2.2.1] - 2023-11-06

### Fixed

- Right click context menu (#251)
- Azure path (#232)
- Llama telemetry service value
- Include all feature builds by removing the value (#242)

## [2.2.0] - 2023-11-03

### Added

- Support for running local LLMs via LLaMA C/C++ port (#249)
- Support for fetching You.com subscription

### Fixed

- Project build for Windows ARM64

### Improved

- You.com coupon design
- Overall UI design

## [2.1.7] - 2023-10-26

### Replaced

- You.com GPT-4 toggle component with checkbox
- Telemetry segment service with rudderstack

### Fixed

- You.com web search not being displayed regardless of the flag

## [2.1.6] - 2023-10-12

### Added

- Default destination value for toolwindow editor save file action
- Suggestion to switch to different LLM provider on quota exceeded error
- Support for You.com GPT-4 model

### Fixed

- The style of wrapping used if the text area is wrapping lines
- Memory leaks (correct disposals for Configurable classes)

## [2.1.5] - 2023-10-02

### Added

- Support for diffing generated code

## [2.1.4] - 2023-10-01

### Added

- Support for modifying generated code within the chat toolwindow
- Support for creating new files directly from the chat toolwindow 

### Fixed

- Privacy policy url in the settings

## [2.1.3] - 2023-09-28

### Added

- More telemetry actions

### Fixed

- Error logging

## [2.1.2] - 2023-09-28

### Fixed

- Incorrect window selection during chat or toolwindow actions

## [2.1.1] - 2023-09-27

### Added

- Telemetry based on redhat impl

## [2.1.0] - 2023-09-21

### Added

- You API integration
- Ability to override completion path

### Updated

- Chat History UI

## [2.0.6] - 2023-08-29

### Removed

- Functionality to fetch/use OpenAI account name

### Fixed

- Rendering user input's newlines

### Added

- Support for closing other tabs (#172)
- Support for configuring custom hosts for OpenAI and Azure services

## [2.0.5] - 2023-06-12

### Fixed

- Tool window not opening on editor actions (#157)

### Added

- Support for changing the editor action behaviour (#157)
- Support for overriding completions request parameters (#152)
- User text area autofocus on creating a new chat (#155)
- Keymap tool window actions (#148)

## [2.0.4] - 2023-05-27

### Fixed

- TypeScript and C# code highlighting

- ToolWindow usability when virtual space option turned ON (#125) 

### Added

- ToolWindow code editor copy/replace header actions
- Custom prompt main editor action (#144)
- Support for 2023.2 EAP builds (#149)

## [2.0.3] - 2023-05-18

### Fixed

- Empty editor context menu item text (#137)
- Temp file path resolving (#130)

### Improved

- Response streaming

### Added

- Reset chat window toolbar action (#138)

## [2.0.2] - 2023-05-16

### Fixed

- Settings deserialization error

### Improved

- Memory consumption by disposing unused editors which are no longer needed

### Removed

- Main editor focus stealing on response streaming

## [2.0.1] - 2023-05-14

### Added

- New GPT-3.5-16k model 

### Fixed

- NPE when `displayName` couldn't be fetched

### Improved

- Proxy support by disabling the default trustmanager

### Removed

- Off-screen rendering setting option
- Automatic textarea focus on stream completion (#126)

## [2.0.0] - 2023-05-03

### Added

- Automatic retry logic on stream timeouts

### Improved

- Input prompt text field UI/UX (height grows with the content)

### Removed

- Custom prompt editor action (users can now provide custom actions within the chat window itself)

### Replaced

- ToolWindow HTML content with native Swing components

### Secured

- `OPENAI_API_KEY` persistence, key is saved in the OS password safe from now on

[Unreleased]: https://github.com/carlrobertoh/ProxyAI/compare/v3.8.1-261...HEAD
[3.8.1-261]: https://github.com/carlrobertoh/ProxyAI/compare/v3.8.0-241.1...v3.8.1-261
[3.8.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.7.5-241.1...v3.8.0-241.1
[3.7.5-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.7.4-241.1...v3.7.5-241.1
[3.7.4-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.7.3-241.1...v3.7.4-241.1
[3.7.3-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.7.2-241.1...v3.7.3-241.1
[3.7.2-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.7.1-241.1...v3.7.2-241.1
[3.7.1-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.7.0-241.1...v3.7.1-241.1
[3.7.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.6.8-241.1...v3.7.0-241.1
[3.6.8-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.6.7-241.1...v3.6.8-241.1
[3.6.7-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.6.6-241.1...v3.6.7-241.1
[3.6.6-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.6.5-241.1...v3.6.6-241.1
[3.6.5-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.6.4-241.1...v3.6.5-241.1
[3.6.4-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.6.3-241.1...v3.6.4-241.1
[3.6.3-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.6.2-241.1...v3.6.3-241.1
[3.6.2-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.6.1-241.1...v3.6.2-241.1
[3.6.1-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.6.0-241.1...v3.6.1-241.1
[3.6.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.5.1-241.1...v3.6.0-241.1
[3.5.1-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.5.0-241.1...v3.5.1-241.1
[3.5.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.4.4-241.1...v3.5.0-241.1
[3.4.4-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.4.3-241.1...v3.4.4-241.1
[3.4.3-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.4.2-241.1...v3.4.3-241.1
[3.4.2-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.4.1-241.1...v3.4.2-241.1
[3.4.1-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.4.0-241.1...v3.4.1-241.1
[3.4.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.3.0-241.1...v3.4.0-241.1
[3.3.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.2.5-241.1...v3.3.0-241.1
[3.2.5-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.2.4-241.1...v3.2.5-241.1
[3.2.4-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.2.3-241.1...v3.2.4-241.1
[3.2.3-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.2.2-241.1...v3.2.3-241.1
[3.2.2-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.2.1-241.1...v3.2.2-241.1
[3.2.1-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.2.0-241.1...v3.2.1-241.1
[3.2.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.1.1-241.1...v3.2.0-241.1
[3.1.1-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.1.0-241.1...v3.1.1-241.1
[3.1.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v3.0.0-241.1...v3.1.0-241.1
[3.0.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.16.4-241.1...v3.0.0-241.1
[2.16.4-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.16.3-241.1...v2.16.4-241.1
[2.16.3-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.16.2-241.1...v2.16.3-241.1
[2.16.2-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.16.1-241.1...v2.16.2-241.1
[2.16.1-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.16.0-241.1...v2.16.1-241.1
[2.16.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.15.2-241.1...v2.16.0-241.1
[2.15.2-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.15.1-241.1...v2.15.2-241.1
[2.15.1-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.15.0-241.1...v2.15.1-241.1
[2.15.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.14.3-241.1...v2.15.0-241.1
[2.14.3-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.14.2-241.1...v2.14.3-241.1
[2.14.2-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.14.1-241.1...v2.14.2-241.1
[2.14.1-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.14.0-241.1...v2.14.1-241.1
[2.14.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.13.1-241.1...v2.14.0-241.1
[2.13.1-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.13.0-241.1...v2.13.1-241.1
[2.13.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.12.5-241.1...v2.13.0-241.1
[2.12.5-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.12.4-241.1...v2.12.5-241.1
[2.12.4-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.12.3-241.1...v2.12.4-241.1
[2.12.3-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.12.2-241.1...v2.12.3-241.1
[2.12.2-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.12.1-241.1...v2.12.2-241.1
[2.12.1-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.12.0-241.1...v2.12.1-241.1
[2.12.0-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.11.7-241.1...v2.12.0-241.1
[2.11.7-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.11.6-241.1...v2.11.7-241.1
[2.11.6-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.11.5-241.1...v2.11.6-241.1
[2.11.5-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.11.4-241.1...v2.11.5-241.1
[2.11.4-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.11.3-241.1...v2.11.4-241.1
[2.11.3-241.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.11.2-223...v2.11.3-241.1
[2.11.2-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.11.1-223...v2.11.2-223
[2.11.1-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.11.0-223...v2.11.1-223
[2.11.0-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.10.2-223...v2.11.0-223
[2.10.2-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.10.1-223...v2.10.2-223
[2.10.1-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.10.0-223...v2.10.1-223
[2.10.0-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.9.0-223...v2.10.0-223
[2.9.0-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.8.5-223...v2.9.0-223
[2.8.5-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.8.4-223...v2.8.5-223
[2.8.4-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.8.3-223...v2.8.4-223
[2.8.3-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.8.2-233...v2.8.3-223
[2.8.2-233]: https://github.com/carlrobertoh/ProxyAI/compare/v2.8.1-223...v2.8.2-233
[2.8.2-223]: https://github.com/carlrobertoh/CodeGPT/compare/v2.8.1-223...v2.8.2-223
[2.8.1-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.8.0-223...v2.8.1-223
[2.8.0-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.7.1-223...v2.8.0-223
[2.7.1-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.7.0-223...v2.7.1-223
[2.7.0-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.6.3-223...v2.7.0-223
[2.6.3-223]: https://github.com/carlrobertoh/ProxyAI/compare/v2.6.2-222...v2.6.3-223
[2.6.2-222]: https://github.com/carlrobertoh/ProxyAI/compare/v2.6.1-222...v2.6.2-222
[2.6.1-222]: https://github.com/carlrobertoh/ProxyAI/compare/v2.6.0-222...v2.6.1-222
[2.6.0-222]: https://github.com/carlrobertoh/ProxyAI/compare/v2.5.1...v2.6.0-222
[2.5.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.5.0...v2.5.1
[2.5.0]: https://github.com/carlrobertoh/ProxyAI/compare/v2.4.0...v2.5.0
[2.4.0]: https://github.com/carlrobertoh/ProxyAI/compare/v2.3.1...v2.4.0
[2.3.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.3.0...v2.3.1
[2.3.0]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.12...v2.3.0
[2.2.12]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.11...v2.2.12
[2.2.11]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.10...v2.2.11
[2.2.10]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.9...v2.2.10
[2.2.9]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.8...v2.2.9
[2.2.8]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.7...v2.2.8
[2.2.7]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.6...v2.2.7
[2.2.6]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.5...v2.2.6
[2.2.5]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.4...v2.2.5
[2.2.4]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.3...v2.2.4
[2.2.3]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.2...v2.2.3
[2.2.2]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.1...v2.2.2
[2.2.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.2.0...v2.2.1
[2.2.0]: https://github.com/carlrobertoh/ProxyAI/compare/v2.1.7...v2.2.0
[2.1.7]: https://github.com/carlrobertoh/ProxyAI/compare/v2.1.6...v2.1.7
[2.1.6]: https://github.com/carlrobertoh/ProxyAI/compare/v2.1.5...v2.1.6
[2.1.5]: https://github.com/carlrobertoh/ProxyAI/compare/v2.1.4...v2.1.5
[2.1.4]: https://github.com/carlrobertoh/ProxyAI/compare/v2.1.3...v2.1.4
[2.1.3]: https://github.com/carlrobertoh/ProxyAI/compare/v2.1.2...v2.1.3
[2.1.2]: https://github.com/carlrobertoh/ProxyAI/compare/v2.1.1...v2.1.2
[2.1.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.1.0...v2.1.1
[2.1.0]: https://github.com/carlrobertoh/ProxyAI/compare/v2.0.6...v2.1.0
[2.0.6]: https://github.com/carlrobertoh/ProxyAI/compare/v2.0.5...v2.0.6
[2.0.5]: https://github.com/carlrobertoh/ProxyAI/compare/v2.0.4...v2.0.5
[2.0.4]: https://github.com/carlrobertoh/ProxyAI/compare/v2.0.3...v2.0.4
[2.0.3]: https://github.com/carlrobertoh/ProxyAI/compare/v2.0.2...v2.0.3
[2.0.2]: https://github.com/carlrobertoh/ProxyAI/compare/v2.0.1...v2.0.2
[2.0.1]: https://github.com/carlrobertoh/ProxyAI/compare/v2.0.0...v2.0.1
[2.0.0]: https://github.com/carlrobertoh/ProxyAI/commits/v2.0.0
