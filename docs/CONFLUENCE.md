# Confluence research in 0.9.0

Use a trusted project and an organization-approved internal model. Research is optional and starts off. Ordinary page reads remain available under the existing integration policy. The research client reads the internal Confluence REST API and has no write operation.

## Set up access

1. In **IntraPilot > Connections > Internal Integrations**, configure the approved Confluence HTTPS base including its context path and one space key. Enable reading. Enable **Search pages** for topics and title resolution. Keep the token in the IDE credential store.
2. Ask the administrator to extend the matching CONFLUENCE entry in the managed version 1 `approved-integrations.json`. Keep its approved base, space, addresses and credential binding. The following example shows only the additional fields for a synthetic space. Grant only the features and page IDs needed.

```json
{
  "pageIds": ["101", "102", "103"],
  "research": ["RESEARCH", "TREE", "LINKS", "FILES", "VISION", "INDEX", "BACKGROUND", "REVIEW"]
}
```

3. In **IntraPilot > Confluence Research**, enable research and the desired options. Apply and confirm the destination, count and features. A local URL or saved token cannot enable research by itself. A new grant, connection or credential binding needs fresh project confirmation. If necessary disable research, apply, then enable it again.
4. Leave Agent internal link and search permissions on Ask for interactive operation. Automatic lookups, unattended review, refreshing and reopening citations need the relevant permissions to allow access without prompting. Project rules and trust still apply.

Research requires RESEARCH and explicit page IDs, including each eligible child or referenced page. A space search can return other IDs. IntraPilot discards them before fetching their bodies. Space-wide read grants are unsupported. The policy accepts up to 2,048 page IDs within the existing policy file size limit.

## Ask Agent

- Paste a page link and ask it to trace the rules through child pages, identify exceptions and cite page versions. TREE follows child lists. LINKS follows recognized references within the approved space. The crawler deduplicates page IDs and rebuilds pagination requests locally. Each child list uses up to eight batches of 25 entries. A next link signals more results. The client advances the offset by the number of returned rows and never requests the supplied next URL. If another batch remains after the eighth, coverage is partial. Approval of a parent does not grant access to its children.
- Ask about an unfamiliar rule and request a comparison with its implementation. Agent may propose internal search when the task calls for it. Topic search uses short keywords and up to four variants. The model decides when to use the tool and which links to cite.
- Prefer a numeric link ending in `/pages/viewpage.action?pageId=101` or `/spaces/DOC/pages/101/Title`. Simple `/display/DOC/Page+Title` links require title search. Use a numeric link for titles with punctuation, short URLs or redirects.
- In a non-temporary session, click a returned page citation in chat to fetch its current text inside the IDE. The session keeps a bounded set of recognized links. Run the lookup again after a restart or scope change.

## Attachments and freshness

FILES reads extractable PDF text (up to 80 pages), DOCX text and XLSX cell values. Scanned PDFs, legacy Office formats, macros and formula evaluation are unsupported. VISION also requires FILES and a selected internal image-capable model. It sends decoded PNG and JPEG attachments to that model. Only enable it for data approved for model use. Missing, unsupported or truncated evidence can leave the result partial.

INDEX stores page IDs, revisions, digests and hashed keyword postings for up to 256 pages per project. Hashes can reveal common words by guessing. Treat this data as sensitive. The index holds no raw bodies and does not replace chat or review retention settings. Temporary sessions skip the index. A lookup uses at most 12 local candidates and reloads each page before use. BACKGROUND checks up to 24 indexed pages every 15 minutes while open, without calling a model or downloading attachments. The status appears in settings. Attachment bytes are checked during document research and before review publication. **Forget local index** clears postings and rejects pending saves.

Each exploration is bounded by 48 pages, 12 levels below a seed, 160 requests, 24 MiB of responses, 12 attachments up to 6 MiB each and a three-minute foreground deadline. A partial result cannot establish absence. Narrow the topic or start at a specific subtree when it occurs.

## Review a change

Enable REVIEW, then re-confirm [PR Reviewer](PR_REVIEWS.md). The reviewer uses the configured Jira project and app, a single distinct issue key, recognized Confluence links in the change or issue, and the authorized local code context for the selected review depth. With no recognized link it can search by issue key when permitted. Unrelated spaces and arbitrary URLs are excluded. The PR specification budget is 3,500 characters including Jira. Missing or partial coverage prevents automatic decisions. Changed or unavailable evidence can also block manual publication. Rerun the review against current sources. A manual review can include an explicit page link.

## Check an internal deployment

Start with synthetic pages and a preview-only review. Keep real documents, logs and credentials out of public issue reports.

1. Give a parent two children, a link back to the parent, one out-of-scope reference and one versioned attachment. Approve only the parent and one child. Check partial coverage and verify from server records that no other body was read.
2. Search by topic, repeat using a numeric link and compare the citations and attachment values. Change the child value and verify the new value on the next lookup. Deny access to the child and confirm that the cached value is never reused.
3. Confirm the index count after an IDE restart. Check background status after 15 minutes, then forget the index. Exercise the actual image model separately if authorized.
4. On a synthetic assigned PR with a Jira reference, check the evidence against the code. Edit a requirement between review and delivery. Verify the existing decision is held and there are no automatic writes.
