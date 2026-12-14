#!/bin/sh
# Renders the embedded chat page to page-tests/page.html (git-ignored) and runs
# the shared Node behavior test suite (Node 20+, no third-party packages).
set -eu

REPO="$(cd "$(dirname "$0")/.." && pwd)"
cd "$REPO"

mvn -q -B test -pl agent \
  -Dtest=ChatPageHtmlTest#dumpRenderedPageWhenRequested \
  -Ddebug.agent.dumpPageTo="$REPO/page-tests/page.html"

exec node --test "$REPO/page-tests/"
