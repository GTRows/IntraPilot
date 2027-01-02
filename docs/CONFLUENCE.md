# Confluence research

These instructions cover the 0.12.0 GitHub preview. The 0.11.0 GitHub preview accepts eight links and requires manual resubmission. The 0.10.0 GitHub preview requires managed grants and uses a separate Research settings page. The published 0.9.0 preview still requires one space and explicit approval for every page. Use only an approved deployment, a trusted project and synthetic fixtures for acceptance.

## Configure once

1. Open **IntraPilot > Connections > Internal Integrations**. Set the approved Confluence HTTPS base including its context path, keep the credential in PasswordSafe and enable page reads. Leave **Space key** empty to use the approved spaces for that base. Entering a key restricts the connection to that space. **Search pages** is necessary for topics and display titles.
2. On a local installation with an existing authorized private connection and no managed integration policy, use the saved token or enter it in the same Apply operation. No page list is needed. The token must have permission on the server. Enable **Research approved Confluence pages in Agent**, then **Include children and descendants** to walk trees. The optional project index stores resume state. Topic search uses the ordinary bounded search with up to two excerpts. References, files, vision, background refresh and review evidence require managed grants. A managed integration file takes priority even if empty, malformed, mismatched or unreadable. When rotating a managed token, disable Research, save the token and get its new binding approved before re-enabling.
3. Stay on the **Confluence** tab. Apply and confirm the destination, spaces and features for this project. Enable the project index to resume long walks across regular sessions. Leave references, files, vision, review and background work off for a page-only scan. Changing the binding, policy or features requires fresh confirmation. Disable and re-enable research to bind a changed policy.
4. Keep Agent link and search permissions on Ask for interactive operation. Trust, model selection, project rules and service permissions remain mandatory. Unattended operations require separate authorization.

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

The IDE processes groups of eight under one link decision. Title lookup has a separate decision. Exact duplicates and repeated numeric paths with different slugs are coalesced. Overlapping trees can read the same page under distinct roots. Counts are unique within a root, so adding counts may double-count pages. Compare the reported root count to your input. Unsupported formats, unconfigured destinations and some out-of-scope URLs can be excluded during parsing. A topic or title match alone cannot establish tree coverage.

Small results go directly to the active model request. For larger scans the IDE sends successive sections to the selected internal model without tools, using up to 2,000 task characters after removing URLs. It keeps rolling notes and an in-memory evidence cache. Agent can request a numbered section with the issued ReadInternalLinks handle during the same task. The final response is selective. Page IDs, versions, relationships, ranges, progress and derived answers can appear in history. The project index never stores raw page bodies. The cache expires with the request and cannot authorize a new URL.

The active scan stops at 512 slices, 1,024 section analysis calls or near 4,096 cached sections or 8 million characters. The section budget depends on model context and is capped at 16,000 characters. Timeouts, rejected or unusable model results and other access failures can interrupt a scan. Two consecutive stalled slices leave the root pending and allow independent roots to proceed. Use the per-root gap and pending counts to identify incomplete work.

The managed tree reader follows only current child listings and validates the page type, identity, space and ordered ancestor chain on the listing and body. It never follows server-provided next URLs, attachments or body references. Administrators must expose the space, ancestors, version and storage body expansions. ACL-hidden pages may be absent from listings. Completion describes the visible traversal, never all content on a server.

- Each native slice reads up to 48 page sections, 160 requests, 24 MiB of responses and approximately 23,500 characters of evidence within a three-minute deadline. The JSON response limit is 1.5 MiB. Each child list uses batches of 25, advancing by the actual rows returned. Overlapping roots, cycles, moved pages and missing bodies cannot create new permissions. Depth is limited to 24 edges and the walk tracks up to 4,096 completed pages. Split oversized trees into smaller approved roots.
- Read the status for fully read pages across batches, sections returned now, omitted branches and pending work. The IDE advances through slices automatically during the authorized request. After interruption, send exactly `resume confluence` in a regular indexed Agent session and approve the requested access. Opening a project does not resume a scan. Numeric paths can be queued across sessions. Resubmit display-title links manually. A restart can replay unacknowledged work. Earlier receipts do not restore the earlier agent response or raw evidence. To read earlier sections again, start a fresh traversal after completion. The plugin rechecks access, replays the active parent chain and validates pagination before continuing. Changed active bodies restart at the beginning. Finished branches are historical observations, not a transactional snapshot. Start a fresh scan after changes to earlier branches. A partial result cannot establish absence.
- Project-local progress stores up to 64 queued numeric paths and 64 automatic paused walks with IDs, versions, digests, offsets and counts. It stores no raw page bodies. Only complete text enters the keyword index. Managed topic searches can use indexed candidates with fresh access checks. Local token mode keeps traversal progress and postings but uses the ordinary search route for topics. It does not train the model or provide future sessions with all previous excerpts. Temporary sessions do not persist progress. **Forget index and tree progress** clears both and fences pending saves. Cancelling a batch preserves the last saved checkpoint.

## Other research modes

For a topic, Agent can propose searches using short keywords and up to four variants. For approved page references and attachments use the explicit-ID reader. With TREE enabled, submitted Agent links use page-only traversal even with explicit grants. Disable TREE to use the bounded reference or attachment explorer. It reads at most 48 pages to depth 12 and eight child batches per list. All referenced pages still need individual approval. In regular sessions the IDE can reopen recognized explicit citations after a fresh access check.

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
