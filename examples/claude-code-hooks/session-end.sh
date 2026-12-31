#!/bin/sh
# Claude Code SessionEnd hook: hands the hook input to `svod-engine hook session-end` in the background,
# so a slow extraction model does not run into Claude Code's time limit for ending a session.
# The log of the last run is SVOD_HOOK_LOG (default ~/.svod/claude-code-hook.log).

input=$(cat)

log="${SVOD_HOOK_LOG:-$HOME/.svod/claude-code-hook.log}"
mkdir -p "$(dirname "$log")" 2>/dev/null
(: >"$log") 2>/dev/null || log=/dev/null

trap '' HUP
{ printf '%s' "$input" | nohup svod-engine hook session-end; } >"$log" 2>&1 &

exit 0
