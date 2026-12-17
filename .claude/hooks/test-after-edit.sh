#!/usr/bin/env bash
# PostToolUse: run :core tests after an edit to Kotlin under core/.
f=$(python3 -c 'import json,sys; print(json.load(sys.stdin).get("tool_input",{}).get("file_path",""))' 2>/dev/null)
case "$f" in
  */core/*.kt|*/core/*.kts) ;;
  *) exit 0 ;;
esac
cd "$CLAUDE_PROJECT_DIR" || exit 0
if ! out=$(./gradlew :core:test -q --console=plain 2>&1); then
  echo "$out" | tail -40 >&2
  exit 2   # exit 2 shows the failure to Claude
fi
