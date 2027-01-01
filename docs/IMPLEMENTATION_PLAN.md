# IntraPilot Implementation Plan

> **For agentic workers:** Use superpowers:executing-plans for implementation with one writer and read-only review. Steps use checkbox syntax for tracking.

**Goal:** Deliver a reviewed JetBrains plugin that uses only approved organization-hosted models, with no public-network runtime paths or workstation inference.

**Architecture:** Retain useful ProxyAI IDE tools and replace its provider/network/execution surfaces. One internal client enforces administrator-approved destinations and model IDs; independent deployment egress controls complete the boundary.

**Tech Stack:** Existing Java/Kotlin, JetBrains Platform, and Gradle; minimize retained runtime dependencies.

**Spec:** `docs/INTERNAL_ONLY_DESIGN.md`

## Global constraints

- Product: IntraPilot; plugin ID: `io.github.gtrows.intrapilot`.
- Work on `development`; no confidential deployment information in public source.
- No public providers, free-model catalogs, telemetry, cloud fallback, account sync, updater requests, external agents, remote MCP, arbitrary process execution, or workstation inference.
- Unconfigured or invalid policy denies requests. Never migrate upstream settings into trusted policy.
- Preserve original licenses and relevant notices. Mark changes to inherited files.
- The project foundation is not a secure product release. Keep publication blocked until complete acceptance.
- Distribution is free. Source/context must never leave the organization; only approved internal model requests and optional read-only internal Bitbucket requests are permitted.
- Bitbucket Cloud is excluded. The user confirmed internal Data Center/Server hosting; exact version/endpoint/auth are verified locally. Credentials stay in PasswordSafe, never prompts/config/logs.
- Inline edit, completion, and next edit have independent persistent controls, initially off. Disabled features may not collect context, request, schedule, or apply results.
- All user features have independent switches. Required network/credential/approval/confinement controls are immutable from user feature settings.
- Usage is local persisted recorded input/output/total token accounting with charts/summary and visible completeness. No prompt/code/secret capture, remote analytics, fabricated counts, or double-counted attempts.

## Review focus

1. Deleted/renamed/missing model selection must stop every feature and subagent.
2. DNS/proxy/redirect resolution must not widen exact approved destinations.
3. Old settings and feature-specific clients must not restore a cloud route.
4. Symlinks/junctions, source instructions, and shell/run tools must not bypass tool boundaries.
5. Delayed startup/update/background behavior and libraries must not send telemetry or project content.

## 0.9.0 search, delegation and release checks

- [x] Reproduce a large script mismatch and compare literal, candidate, clipped and direct reads under different encodings.
- [x] Reserve bounded final synthesis and retain partial evidence for read-only helpers.
- [x] Repeat the synthetic Mac suite, Ultimate probes, package inventory and five offline compatibility checks.
- [x] Check actual class versions against the Java baseline and repeat the headless suite on Windows with deep project paths.
- [ ] Complete reachability and native dependency review from the [interim inventory](security/NETWORK_INVENTORY.md).
- [ ] Complete independent runtime and deployment acceptance under SECURITY.md before normal distribution.
- [x] Verify the metadata-only repack for the owner-approved 0.9.0 GitHub pre-release. Keep both blockers and exclude Marketplace.

## 0.9.0 Confluence research

- [x] Test bounded tree and graph research with pagination, policy changes, incomplete reads and synthetic attachments.
- [x] Support authorized page discovery, ranked local recall and optional background revision checks without storing body text.
- [x] Add independent project controls, citations, document and vision processing and Agent and PR evidence integration.
- [x] Validate the candidate on Mac with synthetic Confluence and Jira data and the internal model. Keep deployed service acceptance separate.

## 0.8.0 assigned reviews

- [x] Bind opt-in discovery to project, approved Agent route, Bitbucket account and repository list.
- [x] Reuse the review engine for assignment polling, corroboration, changed-line evidence, acceptance checks and local comparisons.
- [x] Add preview, edited comment batches, separate confirmed votes and explicitly authorized automatic actions.
- [x] Check synthetic pagination, reassignment, stale revisions, ambiguous delivery, missing scope, settings migration and changed coverage.
- [ ] Validate the actual managed server versions, user mapping, revocation, Jira integration and deployment network controls before production use.

## 0.7.0 development sequence

Target IntelliJ IDEA Ultimate 2026.3.2 (IU-263.9005.84) on Windows VDI. Retain the five supported platform lines. These work items refine the tool, context and validation tasks below. Each change keeps the existing trust, scope, hook, model and approval checks. No release exception is implied.

### Incremental acceptance

- [x] Provide optional terminal block inspection and selection, project database object and column browsing, and explicit IDE Maven profile propagation into reviewed verification. Do not execute SQL or reuse a terminal approval.
- [x] Replace deprecated calls and override-only registration. Exercise the minimum SDK and check the five supported IDE lines for binary compatibility.

The following list tracks behavior in the local test candidate. The checklists that follow also include licensed IDE and deployment acceptance. A checked implementation item does not close those checks.

- [x] P0. Retain concise historical goals and questions through repeated compaction. Keep a bounded open task list. Reduce default read page sizes on slow storage, recover on fast reads and surface incomplete searches.
- [x] P1. Invalidate active context on a Git repository change event. Check a real branch change in a second synthetic Git root.
- [x] P2. Show a live task tree and selected child or command controls. Review one repository at a time, keep selected hunks without editing the source, and check the remaining undo baseline.
- [x] P0. Invalidate suggestions when a known Git revision changes. Only follow one visible same-query source hit after a repeated lookup, with opt-in, live access checks and a registered Read tool. Keep mutation barriers.
- [x] P0. Record peak lookups and stage times. Shorten pages when scans are slow. Use a cancellable IDE read for file classification. Exercise delayed reads and approval waits with two processors.
- [x] P1. Resolve a unique indexed JS or JSP screen, literal HTTP route, Spring handler and Java calls. Check XML namespace and statement ID, simple predicate, matching property keys and profile override candidates. Show gaps and static coverage locally. Avoid unrelated configuration selectors.
- [x] P1. Connect same-script named event handlers and source DDL candidates. Recheck changed XML and isolate unrelated files. Exercise a missing and restored mapper on separate IDE launches.
- [x] P1. Check explicit Maven POM selection and profile arguments before command review. Expose safe run type and module hints, logpoints, mute status and selected frame availability.
- [x] P2. Group plan, child and command activity in Task center. Show review state and controls. Support partial text rollback with fresh snapshots, retained hunks and redo checks.
- [x] P2. Capture the Mac IDE tool window at narrow, medium, wide and docked sizes in both themes. Keep Windows foreground tests pending.

### Repeatable optional-module checks

1. Use a trusted synthetic project on licensed Ultimate. Confirm all three optional services resolve. Enable the IDE workflow and the three integration switches in that project only.
2. Register a synthetic Maven module in the IDE test project tree. Set distinct explicit enabled and disabled profiles. Inspect the preview, change the profile selection during review and check that no stale result is returned. Restore the selection. Verify the offline command text without executing it.
3. Register a project-scoped DDL source containing a single fictional table. Find its identifier, inspect its columns, decline a second request and select the object. Use no server credentials.
4. Open a shell-integrated terminal tab in the synthetic project. Print a fixed marker and wait for the completed block. List the ID, reject one output preview, allow the next, verify the marker and select the block. Close the fixture tab.
5. Submit a profile inspection in Build. Require one IntelliJ invocation, a fresh approval and the two correct explicit selections in the final answer. Record the model request separately from the IDE checks.

### Baseline and verification

- [x] Verify the vendor checksum and run the offline Plugin Verifier against dev7 on Ultimate 263.9005.84.
- [x] Replace binary Shelf internals and calls scheduled for removal. Verify the local candidate on all five lines and exercise the UI and changelist round trip on Ultimate.
- [ ] Record a repeatable synthetic multi-root task from a JavaScript call through a Java handler to SQL and configuration. Include decoy modules, excluded roots, partial scans, edits, cancellation and resume. Compare against dev7 on the same hardware and model. Track correct source locations, completion, elapsed time, redundant calls, human interventions and reported tokens. Mark missing usage as unknown.
- [ ] Compare the same public synthetic tasks with available coding agents under equivalent permissions. Record model differences and unsupported features. Keep external agents out of the plugin.

Run `python scripts/compare-synthetic-runs.py < runs.jsonl` on reviewed synthetic measurements. Each JSON line must contain the following fields. Supply only short experiment labels and counts. Never supply a prompt, an endpoint or a project path.

- Identify the experiment with fixture, case, hardware, permissions, model, state and agent. Include the version in the agent label. Distinguish local deterministic results from model work. Compare agents only when all other labels match.
- Set outcome to pass, fail, incomplete or unsupported after checking the expected evidence. Report elapsed_ms from submit to idle, calls, redundant, interventions, tokens and locations. Use null for unreported counts.
- The report separates failures and unsupported runs. Only passed measurements contribute to medians. Inspect the reported sample counts before comparing results.

#### First end-to-end acceptance case

Ask the agent to trace a fictional order lookup from a screen to the backing query and explain which profile selects it. Do not supply paths or tool arguments. Use these isolated repositories in a single IDE project.

| Root | Expected evidence | Failure to catch |
| --- | --- | --- |
| client | Event registration, request builder and route | A similarly named mock in a test fixture |
| server | Route mapping, service call and repository method | Another module with the same method name |
| data | Mapper identifier and SQL predicate | A migration containing the same column name |
| config | Active profile selection and override | Treating an inactive profile as runtime proof |
| excluded | No access, no path in new hints | Reusing a lead after permission revocation |

Run cold, warm, during indexing and after switching branches. Repeat each case with the same model and hardware on dev7 and the candidate. For the positive case, require the four source links with valid lines, no unsupported runtime conclusions, no replayed edits and no manual continuation. For the missing-link case remove one binding in the fixture, require a precise explanation of the gap, and reject guessed edges. For the revocation case withdraw access during the run and verify that no further preview or read exposes restricted data. Report elapsed time and tool calls separately per run, with medians for repeated runs. Exclude failed or incomplete cases from speed comparisons and report their counts separately.

### P0. Finish large investigations

- [x] Suggest up to three visible unread locations from different files in this turn. Prefer resolved references and likely declarations, and retire positions covered by successful reads.
- [ ] Exercise recovery across independent Git roots, closed tabs and live permission changes. A partial scan never proves absence.
- [x] Follow a permitted lead using the normal Read path when the task permits it. Recover from invalid arguments without guessing ambiguous paths. Change search strategy after an unproductive lookup. Preserve the original goal, confirmed edits and outstanding questions across compression and resume.
- [ ] Measure concurrent read batches and serialize approval or mutation barriers. Profile settings reads, path checks, IDE indexing and model wait separately. Measure blocking read actions before migrating hot paths to cancellable reads. The dev7 verifier found 68 deprecated runReadAction usages. Tune page size and timeout against measured VDI progress. Keep cancellation prompt and permission revocation effective.

### P1. Project understanding and native IDE workflows

- [x] Extend existing web impact and Java reference searches across roots to configuration and SQL. Track evidence per edge, distinguish static hints from runtime proof and invalidate affected entries on edits, branch switches or changes to scope.
- [ ] Reuse verified findings within the authorized scope after restart. Compact duplicate observations while keeping unresolved dependencies and references. Test revocation, exclusions and stale source evidence.
- [x] Audit Ultimate run and test configurations, delegated Maven profiles and multi-POM module selection. Add reviewed logpoints and bounded runtime diagnostics. Verify step, evaluation and cleanup on a synthetic debugger session.
- [x] Evaluate native worktree settings, terminal blocks and SQL navigation. Record the optional-module boundary in STATUS.md. Avoid automatic copying of credentials or trust and keep query execution separate from source navigation.

### P2. Supervision and review

- [x] Unify parent and child tasks, background jobs, progress, approvals and cancellation in a live task tree. Show scan coverage and elapsed time, including indexing and model waits, in compact and expanded chat.
- [x] Review changes by repository, file and hunk. Require fresh diff checks before accept or revert. Test conflicting external edits, renames and binary changes.
- [ ] Verify narrow, wide and detached layouts in dark and light themes, keyboard navigation, first prompt latency and history load. Capture screenshots in a synthetic IDE. Keep Windows foreground testing subject to user availability.

### Candidate acceptance

- [x] Run the complete Windows and Mac synthetic suites, approved real-model checks, debugger scenario and offline compatibility checks on the local validation candidate. Record API warnings and test boundaries.
- [ ] Run a licensed Ultimate VDI smoke test, verify the distribution archive on all five lines and complete the separate release review.

## Task 1: Source and artifact boundary

**Files:** `build.gradle.kts`, `settings.gradle.kts`, `gradle/libs.versions.toml`, `.gitmodules`, `src/main/resources/META-INF/plugin.xml`, `src/main/kotlin/ee/carlrobert/codegpt/CodeGPTProjectActivity.kt`, `CodeGPTUpdateActivity.kt`, and discovered dependency/registration callers.

**Produces:** a reviewed source/dependency inventory in `docs/security/NETWORK_INVENTORY.md`; removal of public-network and local-inference registrations/dependencies; validation-only build access while publication remains blocked.

- [ ] Inventory all HTTP, socket, DNS, browser, subprocess, telemetry, updater, download, and remote-resource call sites, including transitives and native code.
- [ ] Trace each retained IDE tool's dependencies before removing any runtime source.
- [ ] Remove telemetry and analytics completely; remove llama.cpp/native serving/provisioning and public account/provider/client flows from the distribution.
- [ ] Remove web/Context7/remote MCP/external-agent tools and unrestricted process/run/debug execution from tool registration.
- [ ] Replace inherited startup/cloud synchronization and update scheduling with internal-only startup.
- [ ] Add source/artifact checks that reject forbidden modules, SDKs, provider catalogs, endpoints, and external-process registrations.
- [ ] Request read-only source-boundary review. After it passes, remove only `STARTUP_BLOCKED` to permit synthetic tests and sandbox validation. Keep `RELEASE_BLOCKED` until Task 5 acceptance.

## Task 2: Approved internal connection and model routing

**Files:** create `src/main/kotlin/ee/carlrobert/codegpt/security/InternalNetworkPolicy.kt`; modify `agent/clients/HttpClientProvider.kt`, `agent/clients/CustomOpenAILLMClient.kt`, `settings/models/LLMClientFactory.kt`, `ModelCatalog.kt`, `ModelProvider.kt`, `ModelSettings.kt`, `settings/service/ServiceType.java`, and affected settings/UI callers.

**Consumes:** reviewed dependency inventory. **Produces:** one approved internal-provider path and feature/subagent routing with no fallback.

- [ ] Resolve the deployment policy location/ownership mechanism with the deployment administrator; no ordinary user/project config may widen it. Verify gateway protocol using synthetic requests.
- [ ] Define `InternalNetworkPolicy.validateRequest(uri: java.net.URI, modelId: String)` and controlled DNS/proxy handling; deny empty policy, unsupported scheme/path, public/unapproved address, redirects, and proxy escape.
- [ ] Test exact origins/paths/model IDs, IPv4/IPv6 representations, DNS changes, userinfo, redirects, proxy configuration, missing policy, and policy-file replacement.
- [ ] Replace provider selection/catalog with administrator-approved internal models only; reuse no upstream defaults.
- [ ] Test `ModelSettings` across fresh install, missing/deleted/renamed models, old settings, feature routing, subagent routing, and network failure. Every invalid case must stop rather than choose another provider/model.
- [ ] Verify mock chat-completions streaming, tool calls, authentication, cancellation, retries, and server error handling. Log no request bodies, prompt text, source content, or credentials.
- [ ] Inventory every literal/dynamic destination in source, generated code, libraries/native payloads, and final distribution. Test policy against redirects, proxy/DNS changes, response-supplied paging links, and background requests.

## Task 3: Retained tools and approval boundary

**Files:** `agent/BuiltInToolRegistry.kt`, `agent/ToolSpecs.kt`, `agent/AgentFactory.kt`, `agent/tools/ReadTool.kt`, `IntelliJSearchTool.kt`, `EditTool.kt`, `WriteTool.kt`, `DiagnosticsTool.kt`, `ConfirmingTools.kt`, `settings/hooks/HookManager.kt`, and discovered callers/tests.

**Consumes:** internal model client/policy. **Produces:** project-scoped read/search/diagnostic/edit tools and task tracking.

- [ ] Preserve native IDE navigation/search and reviewed diff approval flows; reconcile prompts/tool schemas with the reduced tool catalog.
- [ ] Enforce project-root confinement after path and symlink/junction resolution, including non-existing write targets.
- [ ] Test outside-project reads/writes, traversal, junctions, model-generated unsafe paths, denied edits, cancellation, hook failure, and approval exceptions.
- [ ] Verify no arbitrary command, external agent, run/debug process, remote MCP, URL fetch, or model download tool is registered or reachable.
- [ ] Verify agent/subagent iterations with the internal client's synthetic tool-capable server.

## Task 3a: Independent user-feature controls

**Files:** `settings/configuration/ConfigurationSettings.kt`, `settings/configuration/ConfigurationComponent.java`, `settings/configuration/CodeCompletionConfigurationForm.kt`, `inlineedit/`, `codecompletions/`, `nextedit/`, and their actual registered provider/listener callers (resolve callers before editing).

**Consumes:** approved internal feature/model routing. **Produces:** independent persistent switches for all user features, including inline edit/completion/next edit and usage recording, without weakening mandatory security controls.

- [ ] Trace each feature's invocation, context collection, scheduling, request, cancellation, and result application before edits.
- [ ] Add independent switches and capability validation; no unsupported model fallback.
- [ ] Test fresh install, restart, toggling one feature independently, disabling during in-flight work, and configuration/capability changes. Assert no network/context collection or delayed application while disabled.
- [ ] Extend the same switch contract to chat, agent, auto apply, commit/name generation, skills/subagents, Bitbucket, project rules, task memory, review, connection checks, and usage recording. Test dependent work when a parent mode is off; required security/approval policies remain enforced regardless of switches.
- [ ] Inventory every retained UI action, context collector, registered tool, and chat/agent invocation route with its governing switch. Include file/folder context and Read, project search, Diagnostics, direct Edit/Write, and task tracking. Map overlapping inline/auto-apply/mutation routes and test that neither another tool nor chat bypasses a disabled action; mandatory approval/confinement remain enforced.

## Task 3b: Optional internal Bitbucket connection

**Files:** create a scoped Bitbucket service/settings module and synthetic integration tests under `src/main/kotlin/ee/carlrobert/codegpt/` and `src/test/kotlin/ee/carlrobert/codegpt/`; extend the internal destination policy and context selection UI.

**Consumes:** approved destination/path/method enforcement. **Produces:** token-authenticated read-only internal Bitbucket repositories/branches/commits/PRs/diffs.

- [ ] Verify the user-confirmed internal Data Center/Server deployment's exact endpoint and API/auth version locally; Bitbucket Cloud cannot satisfy this contract.
- [ ] Store/remove the service-scoped token using PasswordSafe. Reject unapproved/public service URLs before attaching credentials or sending requests.
- [ ] Implement read-only API operations and explicit context selection. Include no git push, merge, PR/comment write, webhook, external browser login, public API, or MCP dependency.
- [ ] Test expired/revoked/missing tokens, redaction, service switching, malicious paging URLs, redirects, outside-policy origins/paths/methods, and public-host denial using synthetic fixtures.
- [ ] Assert auth secrets never appear in model messages, plain config, logs, exports, or redirected requests.

## Task 3c: Local token usage ledger and Usage dashboard

**Files:** create `usage/UsageRecord.kt`, `usage/UsageLedger.kt`, `usage/UsageAggregator.kt`, and `usage/UsagePanel.kt` beneath the existing Kotlin package; modify approved internal client request/stream callbacks and feature-switch settings; add synthetic usage/aggregation/ledger tests under the corresponding test package.

**Consumes:** approved internal model requests with stable logical-request/transport-attempt identity and the usage-recording switch. **Produces:** local persisted token metrics, summary cards, daily graph, and model/feature breakdown without new network traffic.

- [ ] Trace existing `conversations/message/TokenUsage.kt`, `agent/AgentUsageEvent.kt`, response metadata, stream parsing, and `agent/clients/RetryingPromptExecutor.kt` so every approved request/attempt is captured once.
- [ ] Define nullable reported input/output/total counts, timestamp/model/feature/local IDs, and outcome/coverage. Derive total only from two reported parts when server total is absent; do not count cache/reasoning details twice or invent estimates.
- [ ] Persist a versioned JSONL ledger outside project roots using serialized off-UI-thread writes. Deduplicate attempt updates and recover partial final records after crash/restart without rewriting history as zero usage.
- [ ] Test concurrent requests, retry attempts, replayed/cumulative stream updates, missing/partial/malformed usage, cancellation, rejected edits, process restart, and recording switches mid-request. Assert no lost/duplicate known counts and visible unknown/off-interval coverage.
- [ ] Implement recorded-total/input/output cards, request/unknown counts, daily chart, and model/feature tables for today, 7/30/90 days and all recorded time. Render locally with IDE UI components; UTC storage and displayed bucket timezone are explicit.
- [ ] Test chart/table/summary consistency across filters/timezone boundaries and verify no new network calls or source/prompt/secret fields in storage. Recording off preserves existing viewable totals and stops new persistence/backfill.

## Task 4: Branding, settings, and package checks

**Files:** `src/main/resources/META-INF/plugin*.xml`, `src/main/resources/messages/codegpt*.properties`, `src/main/java/ee/carlrobert/codegpt/CodeGPTPlugin.java`, provider/model settings panels, `DESCRIPTION.md`, `README.md`, `NOTICE`, and remaining branding references.

**Produces:** IntraPilot UI with only internal connection/model choices and an unsigned validation ZIP.

- [ ] Complete visible UI identity; retain upstream provenance and notices without implying upstream endorsement.
- [ ] Isolate global action/configurable/notification IDs and persistent state names/files from upstream. Test coexistence with ProxyAI and prove old cloud settings cannot be imported as internal policy.
- [ ] Remove forbidden settings/actions and account/credits/free-model screens; no first-run connection until approved policy is present.
- [ ] Build an unsigned validation ZIP. Inspect its registration, classpath, libraries, native payloads, and endpoints against the inventory.
- [ ] Run relevant unit/integration tests and JetBrains Plugin Verifier against the chosen supported IDE range. Compatibility changes require actual verifier evidence.

## Task 5: Runtime acceptance and publication

**Files:** create `docs/security/RUNTIME_ACCEPTANCE.md`, `docs/PRIVACY.md`, `docs/RELEASE.md`; update `docs/STATUS.md`, `.github/workflows/build.yml`, and deployment packaging as needed.

**Produces:** evidence-backed release candidate and Marketplace submission assets.

- [ ] Obtain administrator-managed policy/egress deployment details locally, without placing them in the public repository.
- [ ] Verify the internal gateway serves only approved internal models and native tools, with no external forwarding.
- [ ] Observe actual IntelliJ DNS/network/process activity across startup, idle, chat, edit, tools, cancellation, errors, migration, and delayed background behavior using synthetic data. Test blocked public destinations independently.
- [ ] Exercise real IntelliJ Bitbucket reads/paging, token rotation/removal, and service switching against an approved internal test service with synthetic content/test credentials. Observe request origins and confirm auth headers never reach the model or another origin. Exercise inline toggles during active requests in the same runtime observation.
- [ ] Exercise every feature switch and Usage recording/viewing/restart/filtering in the IntelliJ sandbox. Observe no dashboard traffic and verify totals/completeness against synthetic server reports, including retries and unavailable usage.
- [ ] Review the built artifact, transitive licenses, test evidence, compatible IDE range, privacy text, and release listing.
- [ ] Choose free Marketplace distribution; include no paid licensing callbacks. Complete inline-control and internal Bitbucket acceptance before claiming those features work.
- [ ] Remove `RELEASE_BLOCKED` only after completed runtime acceptance and review; enable only the reviewed CI workflow.
- [ ] Configure signing and publishing credentials outside the repository; prepare the final reviewed ZIP and Marketplace submission. First upload is manual and Marketplace approval is external.

## Current verification

Only bootstrap verification is available. No task above is marked complete.
This plan does not authorize uploading company context or inventing actual
deployment endpoint values. Marketplace publishing follows a concrete reviewed
release artifact; the inherited fork must never be presented as that artifact.

## 0.4.0 validation

Test overlapping search hits, file conflicts and revoked coding permission. Check PKCE state, token response handling, schedule binding and missed runs using synthetic data. Compare the packaged plugin with the reviewed source.

## 0.5.0 integration candidate

Verify per-operation review, task isolation, command rechecks and application response substitution with synthetic fixtures.
