# Memory hygiene: a weekly routine for a shared vault

A shared vault stays trustworthy only if someone looks at it. This page is a weekly routine of about fifteen minutes: run lint, work the review queue, resolve what lint found, and verify the audit chain. Lint never writes; every fix below is a deliberate change you make.

## Note lifecycle

These front-matter fields decide whether a note is recalled and what lint reports:

- `status`: `active` (approved, recalled), `provisional` (written by a reviewed agent, waiting for approval) or `revoked` (withdrawn, never recalled).
- `needs-review`: marks a note that a human should look at again; it waits in the Memory review queue.
- `review_cause`: why the engine held the note for review, as fixed codes and rule names, never matched text. Approving or declining removes it. It is information, not a security boundary: an agent's `write` or `edit` can change frontmatter.
- `expires_at`: after this date the note is expired and recall hides it.
- `supersedes` / `superseded_by`: a newer note replaces an older one; the replaced note is hidden from recall. Write the new note with `supersedes` through `remember`, naming a note of the same type. A `provisional` note replaces nothing until a person approves it: approving a procedure version, or a memory that `remember` marked `supersede_on_approval: true`, revokes the note it supersedes; approving any other provisional note does not. `requireReview` does not hold `write`, `edit`, `move` or `delete`.
- `contradicts`: a link to a note that says something incompatible. While both notes are active, lint reports a contradiction.

These fields take a path (`memory/fact/a.md`), the same without `.md`, a file name only one note has, or a `[[link]]`. `move` updates them. Approving a procedure retires the version in `supersedes` only when it is named by its path.

See the "Typed memory + two retrieval paths" item in the [README](../README.md) for what recall hides.

## Lint findings

Lint has 14 checks. A `fail` finding makes the run exit 1; a `warn` finding does not. There is no archive command: to archive a note, set `status: revoked` or delete it.

| Check | Level | Meaning | Fix |
| --- | --- | --- | --- |
| `expired` | fail | `expires_at` is in the past and the note is not revoked or superseded | renew expires_at or delete the note |
| `expiring-soon` | warn | an active, non-private policy, preference or procedure note has an `expires_at` within the next 14 days | renew expires_at, or let the note lapse on purpose |
| `dangling-contradicts` | fail | a `contradicts` link points at a note that does not exist | fix or remove the contradicts link |
| `contradiction` | fail | two active notes contradict each other | resolve the contradiction and supersede one note |
| `stale` | fail | an approved note has had no commit for `--stale-days` days | review the note and re-approve it or archive it |
| `pending-review` | fail | a provisional or needs-review note has waited longer than `--review-days` days | approve or decline it in Memory review |
| `broken-link` | fail | a `[[wikilink]]` points at a note that does not exist | create the target note or fix the wikilink |
| `duplicate` | fail | two or more active notes have the same text | keep one note and supersede or delete the other copies |
| `missing-code-ref` | fail | a note names a file that is gone from the code root (needs `--code-root`) | update or retire the note: the file it names is gone from the code root |
| `changed-code-ref` | warn | a file the note names was committed more than one day after the note (needs `--code-root` with a full git history) | check the note against the current file, then update it (any commit to the note clears this) or retire it |
| `secret` | fail | a note holds something that looks like a credential | rotate the credential, then remove it from the note; it stays in git history |
| `orphan` | warn | an active note has no incoming wikilink (needs `--orphans`) | link the note from a related note or a folder index, or archive it |
| `unapproved` | fail | an active, non-private note under the folder whose current approval or text git history does not trace to a person (needs `--require-approved`) | approve it (again) in Memory review as a person, or revoke it |
| `unrecalled` | warn | an active, non-private typed memory has had no commit and no recorded `context_pack` delivery for DAYS days (needs `--unrecalled`) | check that agents can find it (type, title, subject), or retire it if nobody needs it |

The `unrecalled` check runs only with `--unrecalled`, for example `svod-engine lint ~/svod/config.json --unrecalled 90`. It looks at notes of type `policy`, `preference`, `fact`, `episode` and `procedure`, and it retires nothing. Its limits:

- It covers `context_pack` deliveries only. Use through `read`, `search`, `grep`, MCP resources or rules delivered by `export-rules` is not counted, so an undelivered memory is not necessarily useless. `svod-engine hook session-start` loads rules through `context_pack`, so each session start counts as a delivery of the rules it loads, even of one the hook then cuts or leaves out for length.
- It is skipped, with the reason in the report, when `memory.recallTrail` is off, there is no audit log, the audit chain is broken (a missing archived segment included), the log cannot be read, no delivery is recorded, or the trail covers less than DAYS. A skip does not change the exit code.
- A clone has no audit log, so run it on the engine host.
- A memory with any commit inside DAYS is not reported.
- A period with `memory.recallTrail` off, or a delivery that failed to be appended, is not visible in the log and can cause a false warning.

## Weekly routine

1. Run lint. On a running engine, an admin calls `GET /api/v1/lint`, optionally with `staleDays` and `reviewDays`; that report never has `secret`, `missing-code-ref`, `changed-code-ref`, `orphan`, `unapproved` or `unrecalled` findings. For those, run it from the CLI with the engine stopped (or on a clone, as in [Vault CI](vault-ci.md); `unrecalled` needs the engine host):

   ```
   svod-engine lint ~/svod/config.json --orphans --json | jq -r '.findings[] | "\(.check) \(.path): \(.fix)"'
   ```

2. Work the Memory review queue: `GET /api/v1/memory/review` lists pending items, `POST /api/v1/memory/review` approves or declines one, and the viewer's Memory review pane does the same. See [reviewed memory in 10 minutes](quickstart-reviewed-memory.md).
3. For each `contradiction` or `duplicate`, keep one note: supersede the other through `remember` with `supersedes`, approve a provisional procedure version, or revoke it (decline it with `POST /api/v1/memory/review`).
   Lint finds only equal texts. For memories that say nearly the same thing in other words, a person calls
   `GET /api/v1/memory/clusters` on the running engine: each cluster is a group to merge by hand, or to leave.
4. Renew or delete each `expired` note. For each `expiring-soon` note, renew `expires_at` or let it lapse on purpose. Re-approve (approve it with `POST /api/v1/memory/review`) or revoke each `stale` note.
5. Link each `orphan` from an index note, or revoke it.
6. On the engine host, verify the audit chain:

   ```
   svod-engine audit-verify ~/svod/config.json --json
   ```

## Automate it

Run lint on every push and `audit-verify` from cron; [Vault CI](vault-ci.md) has the workflow, the pre-push hook, the `FAIL_CHECKS` list that decides which checks fail the build, and a cron line. Keep the weekly human pass for the review queue and for the fixes above.

## Review digest

To get the review queue pushed to you instead of opening the viewer, run `svod-engine review-digest ‹config› --since ‹date› --json`. It lists every note waiting in the Memory review queue with the agent (or person) who made its latest commit, when, how long it has waited, and the oldest wait. It prints only the path, the note type and the needs-review flag, never note text. It never writes and takes no vault lock, so it works with the engine running or stopped. It reads the last committed state: an edit that is not committed yet appears after the engine commits it. Run it as a user that can read the config and the vault, for example the engine's service user. Without a since date it lists the whole queue; the pending count and the oldest wait always cover the whole queue.

It covers only the config's default vault. For each other vault of the same engine, add a run with the minimal config from [Vault CI](vault-ci.md) whose `vaultPath` is that vault's folder.

Three options turn the digest into a short reminder:

- `svod-engine review-digest ‹config› --links` adds a viewer link under each waiting memory (in JSON, a `reviewUrl` field per item). The address comes from the config; `svod-engine review-digest ‹config› --links --url ‹base›` sets it instead.
- `svod-engine review-digest ‹config› --format chat` prints one JSON object with a single `text` field, for a Slack-style incoming webhook. It cannot be combined with the JSON output.
- `svod-engine review-digest ‹config› --quiet-if-empty` prints nothing and exits 0 when nothing waits.

The engine itself sends nothing: your cron line does. Cron lines for a chat webhook and for mail, using the engine's own config (here `/srv/svod/config.json`); cron often runs without a UTF-8 locale, and note names that are not ASCII need one:

```
0 8 * * 1-5  msg=$(LC_ALL=C.UTF-8 svod-engine review-digest /srv/svod/config.json --links --format chat --quiet-if-empty); [ -n "$msg" ] && curl -sS -H 'Content-Type: application/json' --data-raw "$msg" https://chat.example.com/hooks/XXXX
0 8 * * 1-5  msg=$(LC_ALL=C.UTF-8 svod-engine review-digest /srv/svod/config.json --quiet-if-empty); [ -n "$msg" ] && /bin/echo "$msg" | mail -s 'svod review queue' team@example.com
```

Both lines capture the output first, because a plain pipe still runs `curl` or `mail` when there is no output and can send an empty message. The mail line uses `/bin/echo` because the `echo` built into some `sh` shells changes backslashes: an author name such as `CORP\carol` would cut the mail short.

Limits of the reminder:

- A link from a loopback address opens only on the engine's own machine. For a team, pass the address reviewers use: `svod-engine review-digest ‹config› --links --url ‹base›`. A run on a clone or with a minimal config needs it too.
- Links work only for the default vault, because a viewer link names no vault. Do not use links for another vault through a minimal config: the link would open the default vault.
- The reviewer still needs access to the viewer.
- Memories set aside with Later still count as waiting.
- A waiting note with no text outside `<private>` still counts, but the viewer's queue does not list it, so its link does not open it.
- The chat message lists the 20 oldest items and counts the rest.
- The viewer shows at most 100 waiting memories, flagged ones and then the newest first, so in a longer queue links to the oldest ones may not open. List those with `svod-engine review ‹config› list` (up to 500), or decide newer ones first.

To run it on a different host, use a `git clone` of the vault remote with the minimal config from [Vault CI](vault-ci.md), and pull that clone before each run or the digest keeps reporting the queue as it was when you cloned. To query a running engine over HTTP instead, use `GET /api/v1/memory/review`.

## Review stats

To see how each agent's proposals fare in review, run `svod-engine review-stats ‹config› --since ‹date› --vault ‹id› --json`; everything after the config is optional. For each proposing agent it counts the memories that are approved, declined and waiting, and lists the paths of the declined ones. It prints only counts and paths, never note text or review reasons. It never writes and takes no vault lock, so it works with the engine running or stopped, and it reads the last committed state. The since date applies to decisions (approved and declined, by their `reviewed_at`); waiting is always the whole queue. Without a vault id it reads the config's default vault. Without the JSON flag it prints text.

What the numbers do not tell:

- Only the latest decision on each note is known: a declined note that was reopened and approved counts as approved.
- A reviewed note later revoked by hand counts as declined.
- A note that another memory replaced counts as what it was before that. If it was moved after it was replaced, that is not known and it counts as approved.
- Deleted notes and notes whose frontmatter cannot be parsed are not counted.
- The proposing agent is the one with the last commit to the note before the decision (for a waiting note, the last one at all). An agent that edited or moved the note, or moved a note it links to, takes it over from the agent that wrote it.
- An agent not bound to a person is recognised by its email in the config the command reads. Once it is removed from that config, its notes count under `(no agent)`.
- The counts need the full git history: on a shallow clone the command exits 2.
- The proposing agent is found by comparing commit times with `reviewed_at`, so host clocks that disagree can move a note to `(no agent)`.

## What lint does not do

- It does not judge whether a note is true. It finds notes that are old, expired, duplicated or in conflict.
- It never writes to the vault.
- The `secret`, `missing-code-ref`, `changed-code-ref`, `orphan`, `unapproved` and `unrecalled` checks are CLI-only: they are not in `GET /api/v1/lint`.
- `missing-code-ref` and `changed-code-ref` run only with `--code-root`, `orphan` only with `--orphans`, `unapproved` only with `--require-approved`, and `unrecalled` only with `--unrecalled`.
- `changed-code-ref` compares commit dates; it does not judge how large the code change was.

For how to judge a vault as a whole, see [evaluate Svod](evaluate-svod.md); for how notes are layered across vaults, see [layered memory](layered-memory.md).
