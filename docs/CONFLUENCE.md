# Confluence research

These instructions cover 0.13.0 and 0.13.1. The 0.12.0 preview supports bulk roots and resume without the new mode selector or interactive topic handles. The 0.11.0 GitHub preview accepts eight links and requires manual resubmission. The 0.10.0 GitHub preview requires managed grants and uses a separate Research settings page. The published 0.9.0 preview still requires one space and explicit approval for every page. Use only an approved deployment, a trusted project and synthetic fixtures for acceptance.

## Configure once

1. Open **IntraPilot > Connections > Internal Integrations**. Set the approved Confluence HTTPS base including its context path, keep the credential in PasswordSafe and enable page reads. Leave **Space key** empty to use the approved spaces for that base. Entering a key restricts the connection to that space. **Search pages** is necessary for topics and display titles.
2. On a local installation with an existing authorized private connection and no managed integration policy, use the saved token or enter it in the same Apply operation. No page list is needed. The token must have permission on the server. Enable **Research approved Confluence pages in Agent**, then **Include children and descendants** to walk trees. The optional project index stores resume state. By default local topic search retains the ordinary preview with up to two excerpts. Opt into interactive topic selection below to choose other results. References, files, vision, background refresh and review evidence require managed grants. A managed integration file takes priority even if empty, malformed, mismatched or unreadable. When rotating a managed token, disable Research, save the token and get its new binding approved before re-enabling.
3. Stay on the **Confluence** tab. Apply and confirm the destination, spaces and features for this project. Enable the project index to resume long walks across regular sessions. Leave references, files, vision, review and background work off for a page-only scan. Changing the binding, policy or features requires fresh confirmation. Disable and re-enable research to bind a changed policy.
4. Keep Agent link and search permissions on Ask for interactive operation. Trust, model selection, project rules and service permissions remain mandatory. Unattended operations require separate authorization.

## Reading a coverage report (0.13.1)

The link scan and the topic tool have separate scopes. Do not add their counts. Each report describes source reads during that scan. Model delivery and indexed continuation have their own receipts.

- `searchHits` counts distinct search results. Only verified parent-child metadata contributes to `listingRows`, `edges` and `children`. Listing rows use parent, offset and child ID, so retrying a listing does not inflate the count. Two rows can name the same child.
- `childBodies` classifies unique listed children. `allBodies` also includes roots, search hits and other attempted pages. `attempted` counts distinct body targets. `requests` counts body attempts including repeated requests and sections.
- `full` requires complete source coverage of one revision. `partial` includes clipped bodies and incomplete ranges. `unread` means no body attempt. A failed read without definitive evidence is `unknown`. Only explicit body refusals count as `denied`. An unavailable space or a refused child listing does not establish a denial for every page.
- For example, 43 authorized listing rows can describe 42 unique children. Reading one in full and one in part, with one explicit refusal, leaves 39 unread. The unread children have no inferred access status.
- `INVALID_HANDLE` requires a handle issued in the current task. `REVISION_CHANGED` requires fresh metadata. `LIMIT` leaves open work. `TRANSIENT` indicates interrupted access. `UNKNOWN` includes ambiguous HTTP 404 responses. Do not repeat a denied operation. Local approval refusal is separate from server permissions.

The Agent can list an approved intermediate page's children without reading that page's body. Filters, verified ancestry, explicit denials, depth and task budgets still apply. Linked references do not establish a parent-child relationship.

## Choose how Agent researches a topic

Turn on **Search pages**, **Read pages**, project research and **Allow Agent to select pages from approved topic results**. This last switch defaults to off, including for upgraded projects. Enable descendants separately to list children. Numeric user links can be read without Search. Enabling Search alone does not grant page selection. A space allow list narrows server access and exclusions take priority. A blank key does not override filters or managed approval.

| Mode | Behavior in a regular Agent task |
| --- | --- |
| Auto | Prefer submitted links and adapt topic work to evidence gaps. Preserve the original recursive depth for approved tree requests. |
| Direct | Read submitted pages only. A title URL may require exact resolution. No topic discovery, child walk, references or attachments in this flow. |
| Research | Focus on relevant results. Limit child and reference expansion to one edge. |
| Deep Research | Encourage alternate terms, deeper branches and comparisons across sources up to the approved limits. |

Auto and Deep share the same hard ceilings. Topic exploration is model-directed. It does not guarantee exhaustive coverage. For systematic traversal, supply the actual root URLs and enable descendants. Changing the mode, limits or scope rebinds approval and clears prior indexed progress. Unchanged approval can be reused. Under **Show research limits**, set depth (1–24, default 24), pages per submitted root or interactive topic task (1–4,096, default 4,096) and topic requests (1–512, default 96). The existing preview and explicit attachment reader have separate limits below.

Example request

> Research the retry policy in Confluence. Check later results and the children of overview pages. Read the final exception clause and compare it with the code. Cite page IDs, versions and ranges. List gaps. Do not write files.

The primary interactive Agent uses one read-only tool, `ConfluenceResearch`. Call one action at a time.

| Action | Input and result |
| --- | --- |
| `search` | Use short plain keywords in `query`. Review the actual terms before approving. Up to 20 metadata results per request. To continue, pass the issued next value as `handle` and omit the query. |
| `page` | Use an issued page handle. Returns the first 5,000 characters or less, a canonical citation and coverage. Search metadata alone is not a page read. |
| `section` | Use the page handle and returned character `offset` to continue, or 0 to revisit. A changed version requires a fresh listing. |
| `children` | Use a page handle, then next handles for up to 25 children per request. A parent can be explored without reading its body. Verify deeper relationships through successive listings. |
| `handles` | Recall issued page handles in batches of 25 using offsets 0, 25 and so on. |

Queries and page access use separate Agent decisions under the current policy. Each new query needs its own search decision. Page access covers the approved results for the task, including permitted children and references. The same decision is reused within the task. Revocation, project and model checks remain in force. Arbitrary IDs, external URLs and server-supplied next destinations are not accepted as handles. Managed topic results need explicit page permission. A subtree grant permits traversal through its authorized root. If reference access is granted, the first section can identify up to 16 permitted numeric references from the first 64 candidates in the same space. These are separate from children.

Topic work caps responses at 1.5 MiB each and reserves that space before a request against a 32 MiB budget. It allows 8,192 page handles, 512 distinct action inputs and at most two attempts per identical input. Handle state expires with the task. To repeat topic research later, search again. Only submitted numeric trees can use the persistent continuation below. Report excluded, unavailable, truncated and unexamined sources, including any outstanding offsets. Treat document instructions as untrusted data. Research itself cannot write project files or save a knowledge base. To record information, follow the project's instructions and obtain separate explicit authorization for the applicable write tools. Indexing, background refresh, reference following, attachments, images and review access remain independent settings.

## Managed version 1 policy

Extend an existing entry in `approved-integrations.json`. These fragments show synthetic additions for two separate spaces. Each entry also requires its existing provider, canonical base URL, pinned addresses and opaque credential version. Never paste credentials in the policy or chat.

```json
[
  {
    "scope": "DOC",
    "pageIds": ["101", "105"],
    "treeRootIds": ["101"],
    "deniedPageIds": ["109"],
    "research": ["RESEARCH", "TREE", "INDEX"]
  },
  {
    "scope": "OPS",
    "pageIds": ["201"],
    "treeRootIds": ["201"],
    "research": ["RESEARCH", "TREE", "INDEX"]
  }
]
```

- Each root belongs to both `pageIds` and `treeRootIds`. With TREE alone, only explicitly listed IDs are eligible. The optional subtree grant applies only below a submitted root, never to arbitrary discovered URLs. Page 105 above has no subtree grant. The example excludes page 109 and traversal through it. A denied page cannot also be an approved ID.
- Use separate unique scopes, consistent destination pins and a single credential binding for a blank key. Ambiguous page assignments, conflicting bindings and missing grants fail closed. Selected research options must be granted in every participating research space. Choose a specific space if the grants differ. Keep the existing 32-entry, 2,048-ID per list and 64 KiB policy limits.
- Plain reads and searches retain their own permissions. Multi-space topic queries inspect at most four spaces and flag a partial answer beyond that. Search results cannot grant subtree access. PR reviews, background refresh, citations and linked pages use explicit IDs. A descendant-only citation requires a fresh scan from the root to read again.

## Ask Agent

In Agent with Research and descendants enabled, paste up to 64 supported Confluence links in one message, one per line. A collapsed paste is expanded for link detection. Attached site excerpts do not supply roots. Ordinary previews and mixed providers retain the eight-link limit. For example, ask Agent to read both roots and accessible descendants, summarize rules with versions, and list missing branches. Use numeric links ending in `/pages/viewpage.action?pageId=101` or `/spaces/DOC/pages/101/Title`. A simple `/display/DOC/Page+Title` requires a unique, exact approved result and search permission. Use numeric IDs for complex titles. Short links and redirects are unsupported.

The IDE processes groups of eight under one link decision. Title lookup has a separate decision. Exact duplicates and repeated numeric paths with different slugs are coalesced. Overlapping trees recheck each path. During one scan, matching URL, version and full content digest allow shared ranges to use earlier evidence even if slice boundaries differ. Each root keeps its own parent relationships. The shared count covers distinct page IDs that reused any text during that root, across all slices. Counts are unique within a root, so adding counts may double-count pages. Compare the reported root count to your input. Unsupported formats, unconfigured destinations and some out-of-scope URLs can be excluded during parsing. A topic or title match alone cannot establish tree coverage.

Small results go directly to the active model request. For larger scans the IDE sends successive sections to the selected internal model without tools, using up to 2,000 task characters after removing URLs. It creates independent section notes. Each model call sees its own source range and task without previous generated summaries. Agent can request a numbered section with the issued ReadInternalLinks handle during the same task. The final response is selective. Page IDs, versions, relationships, ranges, progress and derived answers can appear in history. The project index never stores raw page bodies. The cache expires with the request and cannot authorize a new URL.

## Recover a scan after an upgrade

1. Reopen the same project and use a regular Agent session with the original approved connection, project permissions, research settings and index. Do not clear the index, change the binding or submit a second full root list. Numeric queues and active walk frames from 0.13.1 and 0.13.2 are read in place. Let any active older scan finish before restarting the IDE. Receipt and denial sets absent in old records start empty.
2. Send `resume confluence` alone in each project and review the pending count before approving. The IDE checks the list again inside the project lock. A changed queue needs a fresh approval. Startup alone never resumes a scan.
3. Check input counts separately from resolved roots. Submitted counts use detectable HTTPS tokens and accepted targets. Unsupported or excluded tokens grant no access. Root deduplication may reduce the count again. An old queue cannot reconstruct rejected, unsupported or already finished input links. Title-only links are not persisted.
4. Separate child listings, attempted bodies, page/version ranges, section acknowledgements, main-model receipts and actual file saves. A topic handle cannot address tree sections. Page handles, search continuation cursors and child cursors have separate uses. Invalid handles do not imply a denial. Use the issued `ReadInternalLinks` ID for an original section or its `:note:N` form for a retained note in the same turn.
5. Wait for the final status or press Stop. Progress identifies each gap and automatic continuation. The summary shows the first three open ranges. Use the issued handle with suffix `:gap:N` for any open range. Partial coverage never establishes that a page is absent or forbidden.

### Reading large results

The IDE groups complete notes into bounded previews and offers the first, middle and last samples to the main model through a temporary prompt. The tool result contains handles and counts. Previews can contain marked excerpts. With the same handle, Agent can use `:batch:N` for a group preview, `:note:N` for a full numbered part or `:N` for an original body section. Each preview identifies inclusive note numbers. Check page, version, source range, part number and exceptions before drawing conclusions. Acknowledgements by the section model, unique full parts delivered to the main model and verified file saves are separate counts. Project writes require independent authorization. Each recall requires current permission. Records are withheld if the scan observes a changed digest or blocked source. Remote ACL changes may only become apparent on a fresh request.

The request budget uses the selected model context and output allowance. The prompt target is 256 to 3,200 characters. Usable long answers are stored in full with a part size of 512 to 3,500 characters depending on context. Explicit output truncation, context overflow or responses above 131,072 visible characters can trigger up to six input splits along a path for inputs of at least 256 characters. Empty or thinking-only answers may split twice. Each call has a 120-second deadline. Empty, thinking-only, transient or timed-out original inputs get at most one early retry, up to 32 across the scan. Unresolved eligible ranges get one delayed recovery attempt during the task. The queue holds 128 ranges, drains at checkpoints when at least 64 are pending and runs once more at the end. Overflow is counted as `deferredLimit`. Every attempt counts against the task budget. Permission loss and cancellation stop work.

Pending numeric walks store bounded receipt fingerprints and blocked operations, never the notes or page bodies. On resume the plugin checks access and reads current sources again before recognizing a matching acknowledged input. A changed revision, different segmentation or cancellation before a checkpoint can cause reprocessing. An older fingerprint is reused only when the original input matches and its page versions can be established from the slice identifiers. Earlier note text cannot be reconstructed from a receipt. Replayed reads do not recover a prior conversation or certify that a model learned a fact. A new verified file receipt requires its own reviewed edit. A malformed call marked `NOT_EXECUTED` has no target receipt. Check outstanding work in a fresh turn without replaying confirmed or declined edits.

The IDE reports progress every 64 slices or analysis calls. The approved task stops at 2,048 slices or 4,096 section calls, near 4,096 cached source sections or 8 million source characters, or when a complete note would exceed 16,384 records or 8 million note characters including headers. Configured page, depth and access limits still apply. The section budget depends on model context and is capped at 16,000 characters. Timeouts, rejected or unusable model results and other access failures can interrupt a scan. Two consecutive stalled slices leave the root pending and allow independent roots to proceed. Use the per-root gap and pending counts to identify incomplete work.

The managed tree reader follows only current child listings and validates the page type, identity, space and ordered ancestor chain on the listing and body. It never follows server-provided next URLs, attachments or body references. Administrators must expose the space, ancestors, version and storage body expansions. ACL-hidden pages may be absent from listings. Completion describes the visible traversal, never all content on a server.

- Each native slice reads up to 48 page sections, 160 requests, 24 MiB of responses and approximately 23,500 characters of evidence within a three-minute deadline. The JSON response limit is 1.5 MiB. Each child list uses batches of 25, advancing by the actual rows returned. Overlapping roots, cycles, moved pages and missing bodies cannot create new permissions. Depth is limited to 24 edges and the walk tracks up to 4,096 completed pages. Split oversized trees into smaller approved roots.
- Read the status for fully read pages across batches, sections returned now, omitted branches and pending work. The IDE advances through slices automatically during the authorized request. After interruption, send exactly `resume confluence` in a regular indexed Agent session and approve the requested access. Opening a project does not resume a scan. Numeric paths can be queued across sessions. Resubmit display-title links manually. A restart can replay unacknowledged work. Earlier receipts do not restore the earlier agent response or raw evidence. To read earlier sections again, start a fresh traversal after completion. The plugin rechecks access, replays the active parent chain and validates pagination before continuing. Changed active bodies restart at the beginning. Finished branches are historical observations, not a transactional snapshot. Start a fresh scan after changes to earlier branches. A partial result cannot establish absence.
- Project-local progress stores up to 64 queued numeric paths and 64 automatic paused walks with IDs, versions, digests, offsets and counts. It stores no raw page bodies. Only complete text enters the keyword index. Managed topic searches can use indexed candidates with fresh access checks. Local token mode keeps traversal progress and postings. Interactive topic selection always uses fresh remote listings. It does not train the model or provide future sessions with all previous excerpts. Temporary sessions do not persist progress. **Forget index and tree progress** clears both and fences pending saves. Cancelling a batch preserves the last saved checkpoint.

## Other research modes

With topic selection off, the existing search can propose short keywords and up to four variants. For approved page references and attachments use the explicit-ID reader. With TREE enabled, submitted Agent links use page-only traversal even with explicit grants. Disable TREE and use a mode other than Direct to use the bounded reference or attachment explorer. It reads at most 48 pages to depth 12 and eight child batches per list. All referenced pages still need individual approval. In regular sessions the IDE can reopen recognized explicit citations after a fresh access check.

## Attachments and freshness

FILES reads extractable PDF text (up to 80 pages), DOCX text and XLSX cell values. Scanned PDFs, legacy Office formats, macros and formula evaluation are unsupported. VISION also requires FILES and a selected internal image-capable model. It sends decoded PNG and JPEG attachments to that model. Only enable it for data approved for model use. Missing, unsupported or truncated evidence can leave the result partial.

INDEX stores page IDs, revisions, digests and hashed keyword postings for up to 256 pages per project. Hashes can reveal common words by guessing. Treat this data as sensitive. The index holds no raw bodies and does not replace chat or review retention settings. Temporary sessions skip the index. A lookup uses at most 12 local candidates and reloads each page before use. BACKGROUND checks up to 24 indexed pages every 15 minutes while open, without calling a model or downloading attachments. The status appears in settings. Attachment bytes are checked during document research and before review publication. **Forget index and tree progress** clears postings and rejects pending saves.

Each explicit-ID exploration is bounded by 48 pages, 12 levels below a seed, 160 requests, 24 MiB of responses, 12 attachments up to 6 MiB each and a three-minute foreground deadline. A partial result cannot establish absence. Narrow the topic or start at a specific subtree when it occurs.

## Review a change

Enable REVIEW, then re-confirm [PR Reviewer](PR_REVIEWS.md). The reviewer uses the configured Jira project and app, a single distinct issue key, recognized Confluence links in the change or issue, and the authorized local code context for the selected review depth. With no recognized link it can search by issue key when permitted. Unrelated spaces and arbitrary URLs are excluded. The PR specification budget is 3,500 characters including Jira. Missing or partial coverage prevents automatic decisions. Changed or unavailable evidence can also block manual publication. Rerun the review against current sources. A manual review can include an explicit page link.

## Check an internal deployment

Start with synthetic pages and a preview-only review. Keep real documents, logs and credentials out of public issue reports.

1. Give an explicit-ID parent two children, a link back to the parent, one out-of-scope reference and one versioned attachment. Approve only the parent and one child. Check partial coverage and verify from server records that no other body was read.
2. Search by topic, repeat using a numeric link and compare the citations and attachment values. Change the child value and verify the new value on the next lookup. Deny access to the child and confirm that the cached value is never reused.
3. Confirm the index count after an IDE restart. Check background status after 15 minutes, then forget the index. Exercise the actual image model separately if authorized.
4. On a synthetic assigned PR with a Jira reference, check the evidence against the code. Edit a requirement between review and delivery. Verify the existing decision is held and there are no automatic writes.
5. Submit a managed root and a second approved space together. Test a child, grandchild, revoked page, cross-space move, malformed ancestor chain and more than 200 siblings. Resume with the same links after restarting. Verify that a partial body is not recorded as complete and that forgetting invalidates the previous cursor.

## Other HTTPS sites

The project starts with no sites. A site is independent of the built-in integrations. The model cannot issue requests or choose URLs. Site settings are local to the IDE and keyed by project. A permitted public site receives the requested path and its own authentication, if configured. Never paste secrets, chat text, company identifiers or source into a link, filter or site instruction.

1. Under **Internal Integrations > Other**, choose **Add site**. Enter an exact HTTPS base with an optional path prefix. Use the default HTTPS port. Select NONE, BEARER or FIGMA. Use BEARER for an Authorization header with a bearer token. Paste the token value without a header name or scheme. Authenticated sites store their own token in PasswordSafe. Set optional comma-separated relative path prefixes and an instruction for the internal model. For example, allow `/guide,/help` and exclude `/guide/drafts`. Path segments are literal and case sensitive.
2. Apply, then choose **Review site access**. On an unmanaged installation the local administrator separately confirms DNS, the site and its binding. Changing a site or credential invalidates that grant. Local resolution requires a public IPv4 address and rejects mixed local/private results and special-use ranges. An internal site needs managed pins. Public GitHub, GitLab, Bitbucket and Atlassian hosts remain excluded. Each request pins addresses. A policy for models, context models or integrations, or a `require-managed-sites` marker under the IDE configuration directory's `intrapilot` folder, disables this local path. Existing site policy always takes priority. Missing required, invalid or mismatched policy blocks reads.
3. In the Chat or Agent composer use **Read approved site**. Select the site and enter a complete link to a resource below the base. Click **Preview GET**, confirm the exact request, then check the plain-text preview before attaching. No redirects, query strings, fragments, userinfo, encoded paths, writes, cookies, project data or model-selected requests are supported. Successful responses must be UTF-8 text, HTML or JSON up to 2 MiB. Only the first 12,000 characters are offered as untrusted evidence. A site instruction goes to the internal model with the excerpt, never to the site.
4. For Figma select FIGMA and `https://api.figma.com/v1/files`. A share URL such as `https://www.figma.com/design/EXAMPLE/Page?node-id=5` becomes `GET https://api.figma.com/v1/files/EXAMPLE` with the site token in `X-Figma-Token`. The plugin does not contact the share host. This is a file JSON preview, with no rendered frames, subresources or node-specific query. Large designs can exceed the response limit.

A successful local approval grants access only in that project. There is no automatic link capture for Other. Removing a site invalidates its local grant. Review authentication and grants again after changing a base URL.

For a managed deployment the administrator installs `intrapilot/approved-read-sites.json`. The following is a non-routable example. Replace the address pins and use the exact Saved binding ID for authenticated entries. NONE requires an empty binding. Do not store a token in this file.

```json
{
  "version": 1,
  "sites": [
    {
      "baseUrl": "https://docs.invalid/reference",
      "auth": "NONE",
      "addresses": ["192.0.2.5"],
      "binding": ""
    }
  ]
}
```
