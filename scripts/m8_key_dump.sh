#!/bin/sh
# M8 step 2, rule K9: the key dump of spring-debug-agent (not shipped in the package).
#
# Runs every contracted tool Spring has once, with the sample_args of its contract, through the path the
# engine uses (M5 timeout, M3 redaction, M6 budget), and writes the top-level keys of each answer:
#   {"<tool name Spring registers>": ["key", ...]}   null for a contracted tool Spring does not have
# to the file named by DEBUG_AGENT_KEYS_OUT. The contract file is the one named by M8_CONTRACTS.
#
# scripts/m8/M8KeyDump.java is copied into the agent test tree of the given source tree (a throwaway
# export) as ZzM8KeyDump.java, only that test runs offline (the local Maven repository cache only), the
# copy is removed again, and nothing is written into the given tree except build output under target/.
#
# Usage (from anywhere):
#   M8_CONTRACTS=/path/to/docs/design/probes/m8/contracts.json \
#   DEBUG_AGENT_KEYS_OUT=/path/to/keys-dir/spring-debug-agent.json \
#   sh scripts/m8_key_dump.sh <spring-debug-agent export>
set -eu

HERE="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
if [ $# -lt 1 ] || [ -z "${1:-}" ]; then
  echo "Usage: M8_CONTRACTS=... DEBUG_AGENT_KEYS_OUT=... sh $0 <spring-debug-agent export>" >&2
  exit 2
fi
: "${M8_CONTRACTS:?set M8_CONTRACTS to docs/design/probes/m8/contracts.json}"
: "${DEBUG_AGENT_KEYS_OUT:?set DEBUG_AGENT_KEYS_OUT to the file the key dump goes to}"

SRC="$(CDPATH= cd -- "$1" && pwd)"
DST="$SRC/agent/src/test/java/com/debugagent/tool/ZzM8KeyDump.java"

if [ ! -f "$SRC/agent/pom.xml" ] || ! grep -q '<artifactId>spring-debug-agent</artifactId>' "$SRC/agent/pom.xml"; then
  echo "not a spring-debug-agent source tree: $SRC" >&2
  exit 2
fi
if [ ! -f "$M8_CONTRACTS" ]; then
  echo "contracts file not found: $M8_CONTRACTS" >&2
  exit 2
fi
if [ -e "$DST" ]; then
  echo "refusing to overwrite existing $DST" >&2
  exit 2
fi

LOG="$(mktemp "${TMPDIR:-/tmp}/m8-keys-spring-log.XXXXXX")"
cleanup() {
  rm -f "$DST" "$LOG"
}
trap cleanup EXIT INT TERM

cp "$HERE/m8/M8KeyDump.java" "$DST"

# Offline: the module's own dependencies come from the local Maven repository cache.
set +e
(
  cd "$SRC" || exit 2
  M8_CONTRACTS="$M8_CONTRACTS" DEBUG_AGENT_KEYS_OUT="$DEBUG_AGENT_KEYS_OUT" \
  mvn -q -B -o test -pl agent -Dtest=ZzM8KeyDump -Dsurefire.failIfNoSpecifiedTests=false
) >"$LOG" 2>&1
status=$?
set -e

# What the test wrote to stderr (one line per tool) is the useful part of the log.
grep -E '^m8 key dump:' "$LOG" >&2 || true

if [ "$status" -ne 0 ]; then
  echo "key dump failed (exit $status); last log lines:" >&2
  grep -vE '^[[:space:]]*$' "$LOG" | tail -30 >&2
  exit 1
fi
if [ ! -s "$DEBUG_AGENT_KEYS_OUT" ]; then
  echo "key dump produced no output at $DEBUG_AGENT_KEYS_OUT; last log lines:" >&2
  grep -vE '^[[:space:]]*$' "$LOG" | tail -20 >&2
  exit 1
fi
echo "key dump written to $DEBUG_AGENT_KEYS_OUT" >&2
