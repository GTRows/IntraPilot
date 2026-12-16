# IntraPilot

<!-- Modified by the IntraPilot contributors. -->

IntraPilot is a free, open-source coding assistant for IntelliJ IDEA. It uses an OpenAI-compatible Chat Completions server hosted and approved by your organization.

- Ask about your code in Chat and continue previous conversations.
- Use Set folder in Chat or Agent history to assign a local searchable label. Clear the name to remove the label.
- In a prompt's Undo preview, select which files to restore. Each tab shows its own diff. Unchecked files stay available for a later undo.
- Switch to an already open project or worktree from Monitor. No repository is created and no files or chat state are transferred.
- Open Monitor in Agent for active tabs, questions and approvals, elapsed time, context tokens, tool timings, stop and navigation. A read-only reviewer can check changed files after a run or continue the last incomplete subtask with a bounded handoff. It uses the selected model and the existing permission checks.
- Open Context to inspect the current draft, project rules, pinned text, attachment preview and local estimates. Set how many recent turns manual Compact should retain. The transcript stays visible.
- Pick Coding, Analysis or Fast presets from the Agent model menu. Assign an approved model to each preset per project.
- Use Steer on a queued prompt to add it after the next tool result. If no tool boundary remains it stays in the queue. Prompts with submitted internal links run separately.
- Edit a Chat prompt in a new draft or branch through its response. If a request failed before it was saved, the draft keeps earlier messages.
- Enable desktop alerts when the IDE is inactive in the general settings. Notifications omit prompt and file contents.
- Enable Search pages or Search repositories under Internal integrations. In Agent, ask to search a topic in Confluence or a repository name in Bitbucket. Agent can also propose relevant lookups on its own. Searches ask first by default. Change the internal search permission in Agent settings to control automatic lookups. With read access, Confluence includes up to two permitted page excerpts. For Bitbucket, specify PROJECT/slug to match titles within the first 25 PRs. Results are sent to the configured model.
- Search and read project files with Agent. Review and approve proposed edits in the IDE.
- Preview or disable each local notification sound under Settings > Tools > IntraPilot. Completed prompts, questions, approvals and failures have distinct tones.
- Queue follow-up prompts while Agent works. Use Edit to take one back or Stop and run to prioritize it.
- The prompt token estimate refreshes after a short pause. Sending does not wait for the estimate.
- Use local Skills and delegate read-only investigation to Explorer.
- Configure editor autocomplete with an approved model.

See [Getting Started](GETTING_STARTED.md) for model setup and [Privacy and Security](docs/pages/privacy.mdx) for what the plugin sends and stores.

IntraPilot is currently in test. The project tracks publication acceptance in [Marketplace preparation](docs/marketplace/MARKETPLACE.md). Report issues with synthetic examples in the [IntraPilot issue tracker](https://github.com/GTRows/IntraPilot/issues).

## License

IntraPilot is an independent fork of [ProxyAI 3.8.1](https://github.com/carlrobertoh/ProxyAI/releases/tag/3.8.1). ProxyAI copyright 2023 Carl-Robert Linnupuu. See [Apache-2.0](LICENSE) and [NOTICE](NOTICE).
