#!/bin/sh
# Claude Code SessionEnd hook: hands the hook input to `svod-engine hook session-end` in the background and
# returns at once, so a slow extraction model does not run into the time limit of the session end.
log="${SVOD_HOOK_LOG:-${HOME:-}/.svod/claude-code-hook.log}"
mkdir -p "$(dirname "$log")" 2>/dev/null
# Each run replaces the log.
( : >"$log" ) 2>/dev/null || log=/dev/null
input=$(cat)
# The redirect covers the whole group, so nothing in the background keeps the caller's output open.
{ printf '%s' "$input" | nohup svod-engine hook session-end; } >"$log" 2>&1 &
exit 0
