# Assigned pull requests

The PR Reviews tab works with organization-hosted Bitbucket Data Center. It starts off in every project. No webhook or public account is required.

## Setup

1. Select a managed internal Agent model. In Internal Integrations enable Bitbucket Read and Diff. Bind the approved credential for the reviewer account in PasswordSafe. Enable comments only if publication is wanted.
2. Have the administrator add a separate reviewInbox object to each authorized BITBUCKET repository entry in approved-integrations.json. Use the real account slug, a common credential binding and the same approved base URL across entries. An explicit repository in the connection restricts discovery to that repository. A blank repository permits only matching managed reviewInbox entries. Local-only connections cannot enable polling.

   ```json
   {
     "reviewActions": ["COMMENT"],
     "reviewInbox": {
       "user": "sample-reviewer",
       "automatic": false,
       "decisions": false
     }
   }
   ```

   This fragment belongs inside an existing approved entry. COMMENT permits comment submission, automatic permits user-authorized unattended publication, and decisions permits the participant status operation. Enable decisions only on a server verified to reject a mismatched lastReviewedCommit on participant PUT. See the [Data Center API](https://developer.atlassian.com/server/bitbucket/rest/v1000/api-group-pull-requests/). Older servers may ignore that field. Never grant decisions on those servers. No merge or draft-review completion operation is used.

3. Open PR Reviews, choose Settings, select a mode and verify the listed account, repositories, model and optional Jira app. Save separately in each trusted project. If bindings or the policy change, turn reviews off and enable again after checking the new scope.
4. Choose Quick when the branch is not checked out. Standard, Deep and Custom need one matching local Git root at the reviewed commit for complete source coverage. Modified, excluded or unavailable files, unavailable indexing, unresolved previous findings and uncertain criteria can all prevent automatic publication. Other repositories supply optional clean Java caller hints only within the project and approved inbox scopes. They are not proof of a runtime dependency.
5. To add Jira requirements, select an enabled credential-bound, non-OAuth named app and one project key. Set the optional reviewInbox.jira in each authorized entry to the lowercase SHA-256 digest of the UTF-8 app base, app ID, opaque binding ID and project key joined by single LF characters without a final LF. Do not include a credential value. Only one distinct matching issue key in the title or description is accepted. The only request reads summary and description for that issue. The separate [Confluence Research](CONFLUENCE.md) review option can resolve recognized page references in the PR and issue. Only pages in the managed grant are eligible. Incomplete coverage holds automatic decisions. Changed evidence blocks publication until the review is rerun. Use checklists or English Requirements or Acceptance criteria headings with bullets to make individual requirements visible.

## Modes and operation

- Off stops scheduled work. Pause interrupts the current session. Refresh resumes. The project must remain open. Discovery checks open assignments every five minutes and skips overlapping scans. A new head, target or description invalidates the previous checkpoint. An unchanged partial report receives one more scheduled attempt. Re-review requests a local inspection without automatic publication.
- Auto-review, ask before publishing prepares the report and editable comments. Open review, select findings or a summary and confirm the batch after checking its text. Approve and Request changes have separate confirmations. A previous reviewer decision prevents another vote. Open Build draft prepares a suggestion without sending a prompt.
- Auto-review, publish and decide performs a verification pass even on clean sections. It can submit enabled comments and a summary. Complete clean reviews can approve. Corroborated High or Blocker findings can request changes. Lower levels leave the decision to the reviewer. Disagreement, hidden severity levels, existing decisions, incomplete coverage, pending delivery or uncorroborated findings prevent automatic publication. Both passes use the same selected model and can make the same mistake.
- A dismissal affects the current preview. False positive remembers the finding for that file revision. Local history retains issue titles, locations, delivery fingerprints, settings and optional personal annotations. The current report and diff are in memory. Re-review to restore details after reopening. Manual slash commands retain their own confirmation flow.
- Inline comments already present at the same file and line are skipped. The client checks the current assignment and diff before writes. Comment posting is not transactional. A changed PR or uncertain delivery can leave a partial batch. Check Bitbucket before taking any further action. The local ledger prevents an automatic retry of an uncertain write in the same IDE profile. It cannot coordinate independent IDE installations.

The test build does not establish production readiness. Keep both repository blockers and all endpoint, credential, network and model restrictions in force.
