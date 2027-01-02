# Network and process inventory

## 0.13.0

The [isolated test harness](RUNTIME_ACCEPTANCE.md) runs outside the product and uses a temporary private bridge for synthetic HTTPS or no network for the headless suite. Recorded process stacks identified the JNA library lookup in each run. The HTTPS fixture uses an ephemeral test certificate, synthetic model responses and synthetic Bitbucket-compatible routes. It never uses publisher credentials. This evidence covers only the exercised code paths.

The offline validation overlay has SHA-256 `643df24a1efe69607d8da041dc6bc5d55c78a51ce0a72fbb1e664d46ab5c5f11`. All 294 overlay classes matched the main JAR. Its 3,139 non-versioned classes target Java 21 or earlier. The 164 dependency JARs match 0.12.0.

The signed 0.13.0 ZIP has SHA-256 `5cd11f0df3ea77a8c207499eb1f77bb68754c257101f1287f15bf2a2e7967153`. All 167 entries matched the tested archive byte for byte after decompression. The signature verified against the author certificate with SHA-256 fingerprint `01cbf589213209e729461261f99f065b7b2b95ae6a6ce10573cf058d1f7573f6`. The distribution exception applies only to this version.

Interactive topic selection uses the existing Confluence GET transport for approved keyword search, child listings and storage bodies. Section reads fetch the current page again. Pagination uses locally constructed offsets and issued task handles. Page data and titles can reach the selected internal model. Confirm the query terms and page scope independently. No new host, credential store, process, upload or write endpoint is added. The credential binding, connection filters, project approval, selected model, trust, tool permissions and index revision are checked again during the task. See [research limits](../CONFLUENCE.md#choose-how-agent-researches-a-topic). Independent runtime confinement and gateway acceptance remain outstanding.

## 0.12.0 GitHub preview

The offline validation archive from 8b9e7da3 has SHA-256 `09a88c532896b0a4b6125a2c6dba91fcf0058d48bc25ba9de469630cad7a7cc3`. The 164 dependency JARs are byte-identical to the 0.11.0 preview. All 271 compiled overlay classes matched the packaged main JAR. Its 3,118 non-versioned classes target Java 21 or earlier.

Agent can issue more requests per approved tree scan. The existing Confluence route checks remain in force for each request. Large scans use the selected Agent model to analyze sections without tools. The ephemeral evidence reader accepts only an issued handle and a section number, with access checked again before model delivery. No general URL, upload or new model destination is introduced. See [tree limits](../CONFLUENCE.md). Static inspection and synthetic tests do not establish runtime network confinement. Existing release blockers remain in force.

## 0.11.0 GitHub preview

The unsigned overlay from 012fa997 has SHA-256 `7fa490b6ee54c3f2905a29b832c4ea513e5ecca3c37dadb84793c89c8d78a438`. The package contains 165 JARs. The 164 dependency digests match the prior 0.10.0 inventory. All 17,276 non-versioned class headers target Java 21 or earlier. A reference scan identified 32 JARs with network candidates and four with process candidates. Matched host references include built-in exclusions, the exact Figma mapping and the upstream OpenAI settings class. The scan does not determine reachability, licensing or runtime confinement.

The integrated project settings reuse the existing token-bound private Confluence destination and do not use a new transport. The image path encodes a bounded PNG in the selected internal chat request. No image host is required. Synthetic tests inspect the message parts and serialized request locally.

Other introduces a separate interactive GET surface with an empty project list by default. The user supplies an HTTPS resource and confirms it in the preview. Managed entries require fixed addresses and an exact base and credential binding. Unmanaged sites need a separate approval before DNS. Local resolution excludes special-purpose results, pins IPv4 records and verifies project access, configuration and bindings again during the request. Figma share URLs become a file-key GET on the approved API site. The preview never requests the share host. The administrative confirmation on an unmanaged machine is an attestation. Independent administrators must enforce the managed policy and host network boundaries outside the plugin.

The two sandbox profiles exercised the actual settings and preview components in Ultimate across restarts. Site resolution and page responses used synthetic fixtures. No live service or confidential data was used. Still required are attributed DNS, socket and process observations, credential rotation and redirect checks against an authorized test service, explicit independent outbound rules, gateway evidence, Bitbucket acceptance, licensing and the remaining checks in SECURITY.md. The exception covers only the unsigned 0.11.0 GitHub preview. Signing and normal publication remain blocked.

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
