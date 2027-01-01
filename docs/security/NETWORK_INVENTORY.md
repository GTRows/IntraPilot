# Network and process inventory

## 0.10.0 development

The offline package built from the 7edeee50 delta has SHA-256 `b0f2f600a304c1ca733c0c5478158911491dc14eb78dd86648dc6441fde55828`. Of 165 JARs, all 164 dependencies matched the prior 0.9.0 validation set byte for byte. The static scan found network references in 32 JARs and process references in four, with no additional matching plugin class paths. There are 185 native binaries by extension. All 63 referenced attribution paths resolved. These checks cannot establish reachability, runtime confinement or license clearance.

The new interactive tree reader constructs requests under the approved base. It resolves explicit roots and issues bounded child listings and storage reads through the existing pinned Confluence client. Child authorization is tied to the current in-memory parent route. A persisted numeric ID or server-supplied next URL cannot select a new destination. Test the same routes against an approved synthetic tenant, including moved pages, ACL changes, rotated credentials, scoped denials and revocation during a request. The local fixture substituted response bytes and did not validate a real server.

Across two real Ultimate sessions with the synthetic project, 166 point-in-time TCP samples included established connections outside loopback and the configured model addresses. These are host IDE observations without plugin attribution. They are not evidence of independent denial. The acceptance requirements below remain outstanding.

## 0.9.0 development scope

This is an interim review of the offline validation overlay with SHA-256 `bc729464dfdf997bec5e90c96fc9323565688e35e445a25a3c003f5f2a4af040`. It covers source candidates, archive contents and observations in a synthetic IDE session. Keep both startup and publication blockers. A signed distribution would require its own review.

## Source paths to trace

A targeted scan of Kotlin and Java identified 38 HTTP, DNS and process references across 15 files. Counts include definitions and calls. Additional IDE, rendering and library paths need review even when the plugin has no direct socket call.

| Surface | Review targets | Outstanding checks |
| --- | --- | --- |
| Agent and chat | `CustomOpenAILLMClient`, `HttpClientProvider`, `ConnectionPolicy` | The client supplies a configured base URL. Trace every constructor, model change, catalog lookup, helper, retry and streaming failure through request validation and address pinning. Observe DNS, proxies and redirect handling independently. |
| Completion and context | `CodeCompletionSupport`, `ContextModelRequest`, `CompletionRequestService`, `ModelCapabilityProbe`, `ModelDiscovery` | Exercise saved settings, disabled or removed capabilities, requests in progress and fresh installs. Check for traffic after cancellation and restart. |
| Integrations | `IntegrationPolicy`, `IntegrationReader` | Review resolution, pinned transports, credential binding, OAuth, response links, paging and each enabled method. Observe token rotation, rejection, service changes, background work and scheduled actions on synthetic accounts. |
| Execution | `WorkflowTool`, `IdeTool`, `LocalJavaCheck`, `BashTool`, `ExecutableRunnerService` | Review workflow approval and unmanaged mode, IDE run configurations, Docker CLI with a named pipe, and inherited process calls. Determine which routes are registered and which classes must be removed. Include IDE Git and tool subprocesses in independent tracing. |
| Display | `MermaidResponsePanel`, HTML and Markdown views, IDE link actions | Check JCEF resource loads, navigation and external handlers in a real IDE. A content security policy alone cannot establish runtime behavior. |

## Archive review

- The ZIP contained 165 JARs. Checks covered hashes, archive integrity and the existence of all 63 referenced notice files. Review redistribution and license obligations separately.
- Network reference candidates appeared in 32 JARs, including Ktor client and server components, Apache HTTP, Koog clients, rendering, parsing and reflection dependencies. Process candidates appeared in the plugin, Koog agents-ext, Apache HttpClient and Jansi. Class references alone cannot establish invocation.
- Hosted service names appeared in the integration deny list and a bundled client library's default settings. Verify there is no path to library defaults and remove unneeded distribution surfaces.
- 35 JARs contained 185 native files by extension, including 170 Tree-sitter and 15 Jansi files. A limited string check found a process-related token in Markdown and YAML parsers. This does not prove process creation. Native imports, dynamic loads and transitive calls still need review.

## Acceptance still required

Compare a control IDE and a plugin-enabled IDE under independent outbound denial. Correlate DNS, sockets, child processes and gateway records with each scenario in [SECURITY.md](../../SECURITY.md). Host-wide connection and process samples cannot establish which activity came from the plugin. Keep deployment details, test credentials and raw traces outside the public repository.

Reconcile the actual feature set with the approved product boundary before sign-off. The candidate includes optional service operations, PR publication, terminal and IDE execution paths beyond the original read-only contract. Interactive consent does not establish process confinement or authorize a destination. Review the exact release archive after any changes.
