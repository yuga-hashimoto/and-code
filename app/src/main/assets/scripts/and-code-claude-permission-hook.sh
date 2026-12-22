#!/bin/sh
# AndCode PermissionRequest hook for Claude Code.
# Reads hook JSON on stdin, asks the Android app via the file bridge, prints a decision.
# A PermissionRequest hook answers with hookSpecificOutput.decision {behavior, updatedInput, message};
# PreToolUse's permissionDecision fields are not read for this event, so Allow did nothing (#854).

set -eu

BRIDGE="${ANDCODE_CLAUDE_BRIDGE:-/root/.andcode/claude-bridge}"
PENDING="$BRIDGE/pending"
RESPONSES="$BRIDGE/responses"
ALWAYS="$BRIDGE/always-rules.json"
TIMEOUT_SEC="${ANDCODE_PERMISSION_TIMEOUT_SEC:-300}"
# A question can legitimately wait much longer than a permission: the user may be away from the
# device and the turn is blocked until they answer. Keep it under the hook timeout Claude Code
# itself applies (see ClaudePermissionHooks), so this script still gets to deny gracefully.
QUESTION_TIMEOUT_SEC="${ANDCODE_QUESTION_TIMEOUT_SEC:-3540}"
SLEEP_SEC=0.25

mkdir -p "$PENDING" "$RESPONSES"

INPUT=$(cat)
if [ -z "$INPUT" ]; then
  exit 0
fi

# Prefer jq; fall back to a tiny python helper when present.
if command -v jq >/dev/null 2>&1; then
  TOOL_NAME=$(printf '%s' "$INPUT" | jq -r '.tool_name // .toolName // empty')
  SESSION_ID=$(printf '%s' "$INPUT" | jq -r '.session_id // .sessionId // empty')
  TOOL_INPUT=$(printf '%s' "$INPUT" | jq -c '.tool_input // .toolInput // {}')
  HOOK_EVENT=$(printf '%s' "$INPUT" | jq -r '.hook_event_name // .hookEventName // "PermissionRequest"')
else
  TOOL_NAME=$(printf '%s' "$INPUT" | sed -n 's/.*"tool_name"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n1)
  SESSION_ID=$(printf '%s' "$INPUT" | sed -n 's/.*"session_id"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n1)
  TOOL_INPUT='{}'
  HOOK_EVENT="PermissionRequest"
fi

if [ -z "$TOOL_NAME" ]; then
  TOOL_NAME="Tool"
fi

# Auto-allow remembered rules without waking the UI.
if [ -f "$ALWAYS" ] && command -v jq >/dev/null 2>&1; then
  # A command that is not text has no rule that covers it (the app never keeps one for it).
  CMD_TYPE=$(printf '%s' "$TOOL_INPUT" | jq -r 'if type == "object" then (.command | type) else "null" end' 2>/dev/null || echo invalid)
  CMD=$(printf '%s' "$TOOL_INPUT" \
    | jq -r 'if type == "object" and (.command | type) == "string" then .command else empty end' 2>/dev/null || true)
  # Same rules as ShellCommandRules on the app side. A call without a command matches a tool-wide
  # rule. A command matches only a rule naming its first words exactly, and never when it chains,
  # pipes, substitutes or redirects, or starts with a program that runs other code (bash -c ...):
  # a text prefix would let `git status; rm -rf ~` through on a `git status` rule.
  MATCH=$(jq -r --arg t "$TOOL_NAME" --arg c "$CMD" --arg ct "$CMD_TYPE" '
    def words: [splits("[ \\t\\n\\r\\x0b\\x0c]+")] | map(select(length > 0));
    def wrappers: ["bash", "sh", "zsh", "dash", "ash", "ksh", "fish", "busybox", "env", "xargs", "sudo",
      "su", "doas", "eval", "exec", "command", "time", "nohup", "timeout", "nice", "setsid", "stdbuf",
      "python", "node", "nodejs", "npx", "bun", "deno", "perl", "ruby", "php", "lua", "awk", "gawk",
      "builtin", "coproc", "source", "watch", "flock", "ionice", "chrt", "taskset", "chroot", "unshare", "nsenter",
      "runuser", "script", "strace", "proot", "pypy", "tclsh"];
    def runsother: test("[=\"\u0027]") or (split("/") | last // "" | sub("[-.0-9]+$"; "") | IN(wrappers[]));
    ($c | test("[;&|`$<>()!\\\\\n\r]")) as $unsafe |
    (($c | words)[0] // "") as $first |
    .rules[]? | select(.toolName == $t) |
    (.commandPrefix // "") as $p |
    if $ct == "null" then (if ($p | words | length) == 0 then "yes" else empty end)
    elif $ct != "string" or ($c | words | length) == 0 or $unsafe or ($first | runsother) or ($p | words | length) == 0 then empty
    else ($p | words) as $r | ($c | words) as $w |
      if ($w | length) >= ($r | length) and $w[0:($r | length)] == $r then "yes" else empty end
    end
  ' "$ALWAYS" 2>/dev/null | head -n1 || true)
  if [ "$MATCH" = "yes" ]; then
    printf '%s\n' '{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"allow"}}}'
    exit 0
  fi
fi

KIND="permission"
if [ "$TOOL_NAME" = "AskUserQuestion" ]; then
  KIND="question"
fi

REQUEST_ID=$(cat /proc/sys/kernel/random/uuid 2>/dev/null || date +%s%N)
ANDROID_SESSION="${ANDCODE_ANDROID_SESSION_ID:-$SESSION_ID}"
if [ -z "$ANDROID_SESSION" ]; then
  ANDROID_SESSION="unknown"
fi

# What the call acts on comes first: the command it runs, the file it changes (Edit, Write,
# NotebookEdit), the URL it fetches (WebFetch), or where and what it searches (a Grep or Glob asks
# when its path is outside the project, so the path goes before the pattern). A description is only
# the agent's own summary and can leave out the part that matters, so it shows only for a tool with
# none of those. Empty and non-text values are skipped rather than shown as a blank or as raw JSON.
LABEL="$TOOL_NAME"
if command -v jq >/dev/null 2>&1; then
  SHOWN=$(printf '%s' "$TOOL_INPUT" | jq -r 'first(.command, .file_path, .notebook_path, .url, .path, .pattern, .description | strings | select(length > 0)) // empty' 2>/dev/null || true)
  if [ -n "$SHOWN" ]; then
    LABEL="$TOOL_NAME: $SHOWN"
  fi
fi

REQUEST_FILE="$PENDING/$REQUEST_ID.json"
RESPONSE_FILE="$RESPONSES/$REQUEST_ID.json"

if command -v jq >/dev/null 2>&1; then
  jq -n \
    --arg kind "$KIND" \
    --arg requestId "$REQUEST_ID" \
    --arg androidSessionId "$ANDROID_SESSION" \
    --arg claudeSessionId "$SESSION_ID" \
    --arg toolName "$TOOL_NAME" \
    --arg permissionLabel "$LABEL" \
    --argjson toolInput "$TOOL_INPUT" \
    --argjson createdAtMs "$(date +%s000)" \
    '{v:1,kind:$kind,requestId:$requestId,androidSessionId:$androidSessionId,claudeSessionId:$claudeSessionId,toolName:$toolName,toolInput:$toolInput,permissionLabel:$permissionLabel,createdAtMs:$createdAtMs}' \
    >"$REQUEST_FILE"
else
  printf '%s\n' "{\"v\":1,\"kind\":\"$KIND\",\"requestId\":\"$REQUEST_ID\",\"androidSessionId\":\"$ANDROID_SESSION\",\"claudeSessionId\":\"$SESSION_ID\",\"toolName\":\"$TOOL_NAME\",\"toolInput\":{},\"permissionLabel\":\"$LABEL\",\"createdAtMs\":0}" >"$REQUEST_FILE"
fi

if [ "$KIND" = "question" ]; then
  WAIT_SEC="$QUESTION_TIMEOUT_SEC"
else
  WAIT_SEC="$TIMEOUT_SEC"
fi
# Measure real seconds: the loop used to count iterations of a quarter-second sleep, which made
# the effective timeout a quarter of the configured one and expired questions far too early.
deadline=$(( $(date +%s) + WAIT_SEC ))
while [ "$(date +%s)" -lt "$deadline" ]; do
  if [ -f "$RESPONSE_FILE" ]; then
    if command -v jq >/dev/null 2>&1; then
      DECISION=$(jq -r '.decision // "deny"' "$RESPONSE_FILE")
      MESSAGE=$(jq -r '.message // empty' "$RESPONSE_FILE")
      UPDATED=$(jq -c '.updatedInput // empty' "$RESPONSE_FILE")
    else
      DECISION=$(sed -n 's/.*"decision"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$RESPONSE_FILE" | head -n1)
      MESSAGE=""
      UPDATED=""
    fi
    rm -f "$REQUEST_FILE" "$RESPONSE_FILE" 2>/dev/null || true
    if [ "$DECISION" = "allow" ]; then
      if [ -n "$UPDATED" ] && [ "$UPDATED" != "null" ] && [ "$UPDATED" != "" ]; then
        if command -v jq >/dev/null 2>&1; then
          jq -n --argjson updated "$UPDATED" \
            '{hookSpecificOutput:{hookEventName:"PermissionRequest",decision:{behavior:"allow",updatedInput:$updated}}}'
        else
          printf '%s\n' '{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"allow"}}}'
        fi
      else
        printf '%s\n' '{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"allow"}}}'
      fi
      exit 0
    fi
    REASON=${MESSAGE:-User rejected this action}
    if command -v jq >/dev/null 2>&1; then
      jq -n --arg reason "$REASON" \
        '{hookSpecificOutput:{hookEventName:"PermissionRequest",decision:{behavior:"deny",message:$reason}}}'
    else
      printf '%s\n' "{\"hookSpecificOutput\":{\"hookEventName\":\"PermissionRequest\",\"decision\":{\"behavior\":\"deny\",\"message\":\"$REASON\"}}}"
    fi
    exit 0
  fi
  # shellcheck disable=SC2039
  sleep "$SLEEP_SEC" 2>/dev/null || sleep 1
done

rm -f "$REQUEST_FILE" 2>/dev/null || true
printf '%s\n' '{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"deny","message":"User did not respond in time"}}}'
exit 0
