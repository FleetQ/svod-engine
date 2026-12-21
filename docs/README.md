# Svod docs map

Pick your role to find the pages to read first, check a term in the glossary, or browse every user-facing page by topic.

## Start here by role

### Buyer

1. [Svod in 5 minutes](overview-for-buyers.md): the one-page overview.
2. [FAQ](faq.md): short answers to common buyer questions.
3. [Cost of ownership](cost-of-ownership.md): procurement and cost questions.
4. [Choosing a memory tool](choose-memory-tool.md): how Svod compares with other options.

### Evaluator

1. [Evaluate Svod in one day](evaluate-svod.md): a time-boxed proof of concept.
2. [Quickstart: reviewed memory](quickstart-reviewed-memory.md): try the review queue end to end.
3. [Choosing a memory tool](choose-memory-tool.md): pick the comparison page that fits.
4. [Use case: coding agent team](use-case-coding-agent-team.md): a worked team scenario.
5. [Use case: compliance audit](use-case-compliance-audit.md): a worked audit scenario.

### Operator

1. [Central instance runbook](runbook-central-instance.md): install and run a shared engine for a team (the verified guide).
2. [Solo local quickstart](solo-local-quickstart.md): one developer on one machine instead.
3. [Upgrade](upgrade.md): moving to a newer engine version.
4. [Restore from backup](restore-from-backup.md): recovering a vault.
5. [Troubleshooting](troubleshooting.md): symptoms and fixes.
6. [Memory hygiene](memory-hygiene.md): the weekly routine.
7. [Offboarding agents](offboarding-agents.md): when a person or agent leaves.

### Agent author

1. [Connect clients](connect-clients.md): point an agent at the engine.
2. [Agent prompt playbook](agent-prompt-playbook.md): copy-paste prompt snippets.
3. [Agent framework integrations](integrations-agent-frameworks.md): use Svod from agent frameworks.
4. [Layered memory](layered-memory.md): org, team and personal vaults.
5. [The agent interface](../README.md#the-agent-interface--24-mcp-tools): the MCP tools an agent can call.

### Security reviewer

1. [Security overview](security-overview.md): the threat model and data flows.
2. [Security questionnaire](security-questionnaire.md): answers to common reviewer questions.
3. [Compliance controls](compliance-controls.md): reviewer question to command map.
4. [Memory poisoning defense](memory-poisoning-defense.md): prompt-injection and poisoning threats.
5. [Erasure guide](erasure-guide.md): erasing a person's data.

## Glossary

- **vault**: a git repository of Markdown notes that holds memory. See [Layered memory](layered-memory.md).
- **grant**: per-vault access. A person gets it through `users[].grants` (`READER` or `EDITOR` per vault); an agent gets it through its `vaults` list, with a role of `reader`, `writer` or `maintainer` per vault. See [Central instance runbook](runbook-central-instance.md).
- **review queue**: memories waiting for a person's approval when `requireReview` is on. See [Quickstart: reviewed memory](quickstart-reviewed-memory.md).
- **supersede**: replace a memory with a newer one, recorded as `superseded_by` on the old note. See [Memory hygiene](memory-hygiene.md).
- **revoke**: mostly, withdraw a memory by setting `status: revoked`, which hides it from recall; declining a provisional memory in the review queue records it this way. See [Memory hygiene](memory-hygiene.md). Removing a person's or agent's access is a separate step, covered in [Offboarding agents](offboarding-agents.md).
- **agent token**: the secret an agent presents to the engine. See [Connect clients](connect-clients.md).
- **`writePaths`**: an optional per-agent list of paths the agent may write to. See [Layered memory](layered-memory.md).
- **`requireReview`**: the setting that makes an agent's fact, policy and procedure memories wait for approval. See [Quickstart: reviewed memory](quickstart-reviewed-memory.md).
- **layered memory**: separate org, team and personal vaults read together. See [Layered memory](layered-memory.md).
- **audit trail**: the per-change git history of a vault, checked by `audit-verify`. See [Compliance controls](compliance-controls.md).
- **context pack**: the bundle of relevant memories returned by the `context_pack` tool. See [Agent prompt playbook](agent-prompt-playbook.md).

## All docs by topic

Every user-facing page, by topic. Internal working notes (`architecture-*`, `design-*`, `requirements-*`, `test-plan-*` and audit notes) are not listed.

- **Get started**: [Svod in 5 minutes](overview-for-buyers.md), [FAQ](faq.md), [Cost of ownership](cost-of-ownership.md), [Evaluate Svod in one day](evaluate-svod.md), [Quickstart: reviewed memory](quickstart-reviewed-memory.md)
- **Agents**: [Connect clients](connect-clients.md), [Agent prompt playbook](agent-prompt-playbook.md), [Agent framework integrations](integrations-agent-frameworks.md), [Layered memory](layered-memory.md)
- **Compare**: [Choosing a memory tool](choose-memory-tool.md), [reviewed memory](compare-reviewed-memory.md), [agentmemory](compare-agentmemory.md), [Basic Memory](compare-basic-memory.md), [Engram](compare-engram.md), [git-first servers](compare-git-first-servers.md), [Hindsight](compare-hindsight.md), [Hypermnesic](compare-hypermnesic.md), [Letta](compare-letta.md), [Medha](compare-medha.md), [Mem0](compare-mem0.md), [Palinode](compare-palinode.md), [small git memory](compare-small-git-memory.md), [Statewave](compare-statewave.md), [Zep](compare-zep.md)
- **Migrate**: [Basic Memory](migrate-from-basic-memory.md), [ChatGPT and Claude memory](migrate-from-chatgpt-claude-memory.md), [Claude Code memory](migrate-from-claude-code-memory.md), [JSONL](migrate-from-jsonl.md), [Letta](migrate-from-letta.md), [Markdown memory](migrate-from-markdown-memory.md), [Mem0](migrate-from-mem0.md), [Supermemory](migrate-from-supermemory.md), [Zep](migrate-from-zep.md)
- **Operate**: [Solo local quickstart](solo-local-quickstart.md), [Runbook](runbook-central-instance.md), [Deploy on Debian](deploy-central-engine-debian.md) (older, in Bulgarian, superseded by the runbook), [Upgrade](upgrade.md), [Restore](restore-from-backup.md), [Troubleshooting](troubleshooting.md), [Memory hygiene](memory-hygiene.md), [Offboarding](offboarding-agents.md), [Vault CI](vault-ci.md), [Obsidian](obsidian.md)
- **Security**: [Overview](security-overview.md), [Questionnaire](security-questionnaire.md), [Compliance controls](compliance-controls.md), [Memory poisoning defense](memory-poisoning-defense.md), [Erasure guide](erasure-guide.md), [Shared vault security](security-shared-vault.md)
- **Use cases**: [Coding agent team](use-case-coding-agent-team.md), [Compliance audit](use-case-compliance-audit.md)
- **Architecture & design notes**: [Architecture](architecture.md), [Build order](build-order.md), [Retrieval quality](retrieval-quality.md), [Performance report](perf-report.md), [Team sharing plan](plan-team-sharing.md), [Architecture decision records](adr/)
