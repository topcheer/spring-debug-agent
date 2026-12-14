#!/bin/sh
# M8 old defect 5 (javaagent relocation of ByteBuddy and Jackson): the evidence run.
#
# Builds the javaagent fat JAR, prints what it holds under the original and the relocated package
# names and the module's own pom.properties, then runs the two tests that pin the relocation:
#   AgentClassLoaderRelocationM8Test      - loader rule, system properties, jar contents, relocated classes
#   JavaAgentRelocationConflictM8Test     - a host with another Jackson version, the agent attached with
#                                           -javaagent, three Jackson-heavy tools through the real path, in
#                                           both deployment styles (plain class path and Boot fat JAR), with
#                                           the attach-to-first-request timings in EVIDENCE lines
#
# The conflict test needs the shaded JAR and is skipped in a plain `mvn test`; this script is the way
# to run it. The fixture host under src/test/conflict-host is built by the test itself.
#
# Usage (from anywhere):  sh javaagent/scripts/relocation-evidence.sh
set -eu

HERE="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
REPO="$(CDPATH= cd -- "$HERE/../.." && pwd)"
cd "$REPO"

mvn -q -B -pl javaagent -am package -DskipTests
JAR="javaagent/target/spring-debug-agent-javaagent.jar"

if command -v stat >/dev/null 2>&1 && stat -f %s "$JAR" >/dev/null 2>&1; then
    SIZE="$(stat -f %s "$JAR")"
else
    SIZE="$(stat -c %s "$JAR")"
fi
echo "fat JAR size bytes=$SIZE"
echo "classes under com/fasterxml/jackson:      $(unzip -Z1 "$JAR" | grep -c '^com/fasterxml/jackson/.*\.class$' || true)"
echo "classes under net/bytebuddy:              $(unzip -Z1 "$JAR" | grep -c '^net/bytebuddy/.*\.class$' || true)"
echo "classes under com/debugagent/internal/jackson:   $(unzip -Z1 "$JAR" | grep -c '^com/debugagent/internal/jackson/.*\.class$' || true)"
echo "classes under com/debugagent/internal/bytebuddy: $(unzip -Z1 "$JAR" | grep -c '^com/debugagent/internal/bytebuddy/.*\.class$' || true)"
echo "module-info descriptors: $(unzip -Z1 "$JAR" | grep -c 'module-info.class' || true)"
echo "--- META-INF/maven/dev.ggcode/spring-debug-agent-javaagent/pom.properties ---"
unzip -p "$JAR" META-INF/maven/dev.ggcode/spring-debug-agent-javaagent/pom.properties

mvn -B test -pl javaagent -am \
    -Dtest='AgentClassLoaderRelocationM8Test,JavaAgentRelocationConflictM8Test' \
    -Dsurefire.failIfNoSpecifiedTests=false 2>&1 | grep -E 'Tests run:|EVIDENCE|BUILD|AssertionFailed'
