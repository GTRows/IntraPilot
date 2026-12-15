# IntraPilot contributor instructions

- Read `docs/INTERNAL_ONLY_DESIGN.md`, `docs/IMPLEMENTATION_PLAN.md`, and `docs/STATUS.md` before edits.
- This is a public fork. Never add employer names, internal hostnames, IP addresses, tokens, source code, logs, prompts, or conversations from a real deployment.
- Use English for code, comments, and repository documents. Use no emojis.
- Work and commit on `development`. Keep the upstream remote for provenance; never push to upstream.
- Preserve the Apache-2.0 license and applicable third-party notices. Record changes to inherited files.
- The product is free. It connects only to approved organization-hosted model servers and an optional approved internal Bitbucket installation. It never runs inference on the workstation.
- Source/prompt content must never leave the organization. Internal model requests are permitted; Bitbucket credentials never enter model context, logs, or project files. Bitbucket Cloud is excluded.
- No public model providers, free-model catalogs, telemetry, analytics, remote crash reporting, account sync, plugin-owned update requests, external agents, remote MCP, model downloads, or internet tools.
- Missing or invalid policy/model configuration must stop the request. Never fall back to another provider or endpoint.
- User-facing features have independent persistent switches; switches never weaken destination, credential, approval, or no-egress controls. Usage records and graphs stay local, contain no source/prompts/secrets, and use reported server counts with explicit missing-usage coverage.
- Do not launch the inherited plugin. `config/security/STARTUP_BLOCKED` blocks Gradle execution until source-boundary review permits synthetic validation. `RELEASE_BLOCKED` separately blocks signing/publication until runtime acceptance.
- Never remove or bypass either blocker merely to make a build pass. `STARTUP_BLOCKED` requires source-boundary review; `RELEASE_BLOCKED` requires the complete runtime evidence listed in `SECURITY.md`.
- Preserve one writer. Read-only reviewers may inspect the design and changes.
- Run `python scripts/verify-bootstrap.py` to verify the project foundation. This is not runtime or network-safety verification.
- Claim no-egress only with built-artifact review and observed runtime evidence. The host IDE, model gateway, and network policy have separate boundaries.

<!-- AI-BASE:BEGIN ai-base -->
# AI Base project integration

Read .ai/rules/workspace.md and the existing project instructions first.
The project owns task state, memory, handoff, and read-only review.
AI Base supplies lifecycle callbacks and a compact routing checkpoint only.
Use intrapilot-handoff before manual compaction with the hook's exact binding.
Automatic compaction must not be blocked for a missing checkpoint.
Preserve one writer and verify current files before resuming.
<!-- AI-BASE:END ai-base -->

## Source history

- Commit each coherent feature or fix separately on development with its tests and relevant documentation. Keep README and CHANGELOG current.
- Build and tag the reviewed development commit. Never publish a detached release chain. Check the remote head, tag ancestry and artifact identity before reporting success.
- Preserve repository safeguards, licenses and notices. Exclude machine-local evidence and private configuration. Never force-push or retag published versions.
