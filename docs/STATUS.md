# Project status

## 0.7.0 baseline on IntelliJ IDEA Ultimate 2026.3.2

The published dev7 ZIP at commit 29ab72cc passed offline Plugin Verifier 1.411 against IU-263.9005.84. The vendor archive checksum and published plugin digest were checked. The verifier found 28 usages scheduled for removal, 130 deprecated, 23 experimental and 10 internal API usages. All 10 internal references involve ShelvedBinaryFile. This verifies compatibility of dev7 only. It does not establish desktop or production acceptance.

Existing tools cover scoped search, usages, run configurations, breakpoints, evaluation, debugger controls, worktrees and Shelf. Dedicated logpoints, native terminal block navigation, delegated Maven profile coverage and SQL object navigation are gaps to investigate. No integration with Air or external agents was enabled. See the [0.7.0 development sequence](IMPLEMENTATION_PLAN.md#070-development-sequence) and the [IDE fixes for this build](https://youtrack.jetbrains.com/articles/IDEA-A-2100662798).

## 0.7.0 first search recovery change

Recovery now offers at most three distinct unread files from visible results in the current turn. Coordinates and ranking stay local to the turn. The tool suggests Read arguments and does not execute them automatically. The model still chooses an action and normal checks apply. A successful read retires fully displayed lines, including reads before the first search. A clipped final line remains eligible. Visible timeout locations can be used as leads without claiming complete coverage.

Incremental validation against the dev7 fixture on IntelliJ Platform 252.27397.103 passed 646 headless macOS tests and 11 targeted Windows tests with synthetic responses. The new tests include Java, JavaScript and SQL files in three folders, first-read coverage, clipped lines, timeout rows, display filtering, count-only searches, excluded paths and revision invalidation. The fixture does not prove end-to-end tracing across independent repositories. A new distribution build, live model, 2026.3.2 desktop and real VDI checks remain pending.

## Workflow v3 and Context 06 development

Context 06 validates the profile and nine command headers, adds separate approval for local source evidence and rechecks scoped declarations on later Builds. Older context versions keep their existing permissions. Evidence can describe supported Java and Spring declarations. It supplies no runtime or user attestation and cannot promote a catalog decision.

On macOS, 633 headless IntelliJ tests passed with changed classes and tests loaded ahead of the dev6 fixture. A synthetic Build used the Read tool and a capturing executor. After an XML round trip, another Build received the declared HTTP 417 mapping without the source body. Cases covered denial, exclusions, old grants, invalid headers, conflicting status declarations, changed permissions, stale and missing files, record limits and revocation. Two separate JVMs also serialized and reloaded a synthetic record. A separate comparison run initially lacked the screenshot output directory. Both affected UI tests passed after creating the directory.

These are incremental checks with synthetic data. No desktop IDE restart, live model test, distribution build or publication was performed for this change.

## 0.6.0 local context

Ordinary eligible Builds can select bounded local leads without a setup command. The picker supports bulk and subtree actions, saved exclusions and review of new roots. Explicitly approved feature selections restore after policy, profile, membership and model checks. Local task context grants no standing learning or model ranking permission.

On macOS, 50 focused headless IntelliJ tests passed with the development classes compiled against the 0.5.0 fixture. A capturing executor checked first-turn guidance with no remote model. Coverage includes 512 long roots in serialized XML, a 406-row picker, nested content roots, a new module, opt-out, permission changes and the restore-on-open hook. These tests simulate a changed branch fingerprint and a mismatched model approval. They did not restart a desktop IDE, exercise the notification interactively or validate a new distribution.

## 0.6.0 conversation layout

Agent and Chat share a resizable centered column with a saved width and a compact prompt. Fourteen focused headless IntelliJ tests passed on macOS with the changed sources compiled against the 0.5.0 test build. They cover dragging both edges, restoring width, expanding the column, docking, clearing a long draft and undo/redo. These checks used synthetic projects and did not validate a new distribution or live desktop interactions.

## 2026-12-16 Source history

The development branch incorporates the public release history through
v0.1.24-252.27397.103, including the clean restart from ProxyAI 3.8.1.
The plugin sources match that tag. Repository controls are maintained
separately from historical release exports. Earlier foundation notes and
plans below describe the original baseline. Publication of a release does
not constitute runtime or network acceptance.

## Original foundation record

Date: 2026-10-14
Branch: development

## Foundation

- GitHub fork: https://github.com/GTRows/IntraPilot
- Upstream baseline: 1c7a8569fe5e34bb64cbc10fa32e6918e8358d98
- New identity: IntraPilot / io.github.gtrows.intrapilot.
- Original SVG icons for light/dark IDE themes.
- Internal-only design, security contract, empty example deployment policy.
- Separate Gradle startup/publication blockers and disabled fork Actions.
- AI Base 0.2.2 development integration: Codex only, lightweight project-owned
  workflow, local lifecycle callbacks, and `intrapilot-handoff`. See
  `docs/DEVELOPMENT.md`; this is not plugin runtime functionality.

## Not yet delivered

- Added requirements: free distribution, complete destination/source/package
  inspection, independent inline-feature switches, and optional token-based
  read-only internal Bitbucket. Internal Data Center/Server hosting was confirmed
  by the user on 2026-10-14; exact deployment/version/auth remains unverified. These are
  accepted design requirements, not implemented runtime features.
- Requirements review added actual IntelliJ Bitbucket/token/service-switching
  observation and inline-toggle runtime scenarios to release acceptance.
- Added requirements: independent switches for all user features and local
  persisted input/output/total token usage with summary cards, daily graph,
  model/feature breakdown, and honest incomplete-data coverage. Mandatory
  security controls remain immutable. No usage ledger/dashboard is implemented.
- Requirements review expanded switch coverage to retained file/context/search/
  diagnostic/edit/write/task actions and requires a complete UI/tool-route map.

- Cloud providers, telemetry, external tools, local inference, and network
  fallbacks still exist in inherited source. They have not been removed.
- The internal-only client, approved model catalog, and confinement tests
  are not implemented.
- No built ZIP, real IntelliJ runtime verification, internal-server test,
  corporate installation approval, or Marketplace publication exists.

## Next work

Execute `docs/IMPLEMENTATION_PLAN.md` in dependency order. Keep `STARTUP_BLOCKED`
until source-boundary conversion/review permits validation; keep `RELEASE_BLOCKED`
until the complete runtime acceptance and release evidence are reviewed.
Do not use inherited runtime settings as trusted deployment policy.

## Foundation verification

- `python scripts/verify-bootstrap.py`: identity, metadata, ten SVG variants,
  empty policy, notices, branch, and bootstrap gate checks passed.
- `git diff --check`: passed.
- SVG preview rendered and visually inspected for light/dark themes.
- Cached Gradle 8.2 `help --offline --no-daemon --console=plain` refused at
  `settings.gradle.kts` line 3 with the expected startup-blocker message before
  project task execution. This proves initial refusal, not a build or the full
  Gradle 8.13/IntelliJ compatibility of the project.
- Fork Actions permissions were queried and `enabled` was `false`.
- Read-only design review identified and corrected the circular validation/
  publication gate. Foundation review also corrected intrinsic UI icon sizes,
  clarified the two-gate procedure, and added identity/state isolation plus
  coexistence checks to the implementation plan.
- AI Base doctor/diff/repeat-init/sync passed without conflicts or managed
  changes. Original contributor instructions and 816 source/blocker files were
  preserved. Four offline callback checks passed; native Codex trust/execution
  remains unverified and was not changed. Development tooling is outside the
  plugin runtime and does not establish product network confinement.
- Read-only review of the AI Base integration found no actionable defects and
  independently checked ownership, preservation, ignore rules, and doctor/diff.

## 0.4.0 integration candidate

Combined the scoped memory changes with workflow and delegation updates. Validation is pending for the combined build. No production acceptance.

## 0.5.0 integration candidate

The candidate requires artifact validation on the supported IDE lines and synthetic model checks. No production acceptance.
