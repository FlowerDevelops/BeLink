#!/usr/bin/env bash
# Headless BeLink networking integration suite.
# Usage: testing/run.sh (from the repo root)
# Re-runnable: truncates logs, recompiles BeLink (compileJava/compileClientJava),
# recompiles FakeServer+TestClient, runs raknet/embedded then nethernet/skeleton
# against a single FakeServer instance, kills it, prints summary.
set -u
cd "$(dirname "$0")"
SUITE_DIR="$PWD"
BELINK="$(cd "$SUITE_DIR/.." && pwd)"
CACHE=$HOME/.gradle/caches/modules-2/files-2.1

echo "=== [run.sh] suite=$SUITE_DIR belink=$BELINK ==="

# Kill any stale FakeServer from a previous aborted run
pkill -f 'FakeServer' 2>/dev/null || true
sleep 1

echo "=== [run.sh] compiling BeLink ==="
(cd "$BELINK" && ./gradlew compileJava -q) || { echo "compileJava FAILED"; exit 1; }
(cd "$BELINK" && ./gradlew compileClientJava -q) || echo "[run.sh] WARN compileClientJava failed/no task; using existing client classes (ChatCommandBridge)"

find_jar() {
  # $1 = group/artifact relative dir, $2 = filename glob
  local dir="$CACHE/$1"
  local f
  f=$(find "$dir" -name "$2" 2>/dev/null | sort | head -n 1)
  if [ -z "$f" ]; then echo "MISSING JAR $1/$2" >&2; fi
  printf '%s' "$f"
}

add() { local j; j=$(find_jar "$1" "$2"); if [ -n "$j" ]; then CP_JARS="$CP_JARS:$j"; else echo "[run.sh] WARN missing $1/$2"; fi; }

CP_JARS=""
add org.cloudburstmc.protocol/bedrock-codec 'bedrock-codec-3.0.0.Beta15-SNAPSHOT.jar'
add org.cloudburstmc.protocol/bedrock-connection 'bedrock-connection-3.0.0.Beta15-SNAPSHOT.jar'
add org.cloudburstmc.protocol/common 'common-3.0.0.Beta15-SNAPSHOT.jar'
add org.cloudburstmc.netty/netty-transport-raknet 'netty-transport-raknet-2.0.0.CR6-SNAPSHOT.jar'
add org.cloudburstmc.netty/netty-transport-nethernet 'netty-transport-nethernet-2.0.0.CR6-SNAPSHOT.jar'
add org.cloudburstmc.netty/netty-transport-common 'netty-transport-common-2.0.0.CR6-SNAPSHOT.jar'
add dev.opencollab/libdatachannel-java 'libdatachannel-java-0.24*.jar'
add dev.opencollab/libdatachannel-java-arch-detect 'libdatachannel-java-arch-detect-0.24*.jar'
for a in netty-common netty-buffer netty-transport netty-codec netty-codec-http netty-handler netty-resolver netty-transport-native-unix-common netty-codec-haproxy; do
  add io.netty/$a "$a-4.1.130.Final.jar"
done
add org.bouncycastle/bcpkix-jdk18on 'bcpkix-jdk18on-1.85.jar'
add org.bouncycastle/bcprov-jdk18on 'bcprov-jdk18on-1.85.jar'
add org.bouncycastle/bcutil-jdk18on 'bcutil-jdk18on-1.85.jar'
add org.bitbucket.b_c/jose4j 'jose4j-0.9.6.jar'
add com.google.code.gson/gson 'gson-2.13.2.jar'
add org.slf4j/slf4j-api 'slf4j-api-2.0.17.jar'
add it.unimi.dsi/fastutil 'fastutil-8.5.19.jar'
add io.airlift/aircompressor 'aircompressor-2.0.3.jar'
add net.jodah/expiringmap 'expiringmap-0.5.10.jar'
add org.cloudburstmc/nbt 'nbt-3.1.0.Final.jar'
add org.cloudburstmc.math/immutable 'immutable-2.0-SNAPSHOT.jar'
add com.nukkitx/natives 'natives-1.0.3.jar'
add com.fasterxml.jackson.core/jackson-annotations 'jackson-annotations-2.18.0.jar'
add org.apache.logging.log4j/log4j-api 'log4j-api-*.jar'
add org.apache.logging.log4j/log4j-core 'log4j-core-*.jar'
add org.apache.logging.log4j/log4j-slf4j2-impl 'log4j-slf4j2-impl-*.jar'

BELINK_CP="$BELINK/build/classes/java/main:$BELINK/build/classes/java/client"
if [ -d "$BELINK/build/resources/main" ]; then BELINK_CP="$BELINK_CP:$BELINK/build/resources/main"; fi
CP="$BELINK_CP$CP_JARS"
printf '%s' "$CP" > cp.txt
echo "=== [run.sh] classpath entries: $(echo "$CP" | tr ':' '\n' | wc -l) (saved to cp.txt) ==="

mkdir -p classes
: > server.log
: > client-raknet.log
: > client-nethernet.log

echo "=== [run.sh] compiling FakeServer + TestClient ==="
if ! javac -cp "$CP" -d classes src/FakeServer.java src/TestClient.java; then
  echo "[run.sh] javac FAILED"; exit 1
fi
cp -f log4j2.xml classes/log4j2.xml 2>/dev/null || true

JAVA_OPTS="--enable-native-access=ALL-UNNAMED"

echo "=== [run.sh] starting FakeServer (raknet 19199 embedded, nethernet 19200 skeleton) ==="
timeout 240 java $JAVA_OPTS -Dfake.nnTrust="${FAKE_NN_TRUST:-lenient-any}" -cp "classes:$CP" FakeServer > server.log 2>&1 &
SERVER_PID=$!
trap 'kill $SERVER_PID 2>/dev/null || true' EXIT

READY=0
for i in $(seq 1 60); do
  if grep -q "SERVER READY" server.log 2>/dev/null; then READY=1; break; fi
  if ! kill -0 $SERVER_PID 2>/dev/null; then break; fi
  sleep 0.5
done
if [ "$READY" != "1" ]; then
  echo "[run.sh] SERVER DID NOT BECOME READY; server.log:"
  cat server.log
  exit 1
fi
grep "SERVER READY" server.log

echo "=== [run.sh] scenario 1: raknet + embedded (19199) ==="
timeout 120 java $JAVA_OPTS -cp "classes:$CP" TestClient raknet 19199 embedded "$SUITE_DIR/server.log" > client-raknet.log 2>&1
RAK_EXIT=$?
cat client-raknet.log
echo "[run.sh] raknet client exit=$RAK_EXIT"

echo "=== [run.sh] scenario 2: nethernet + skeleton (19200) ==="
timeout 120 java $JAVA_OPTS -cp "classes:$CP" TestClient nethernet 19200 skeleton "$SUITE_DIR/server.log" > client-nethernet.log 2>&1
NN_EXIT=$?
cat client-nethernet.log
echo "[run.sh] nethernet client exit=$NN_EXIT"

kill $SERVER_PID 2>/dev/null || true
wait $SERVER_PID 2>/dev/null || true
trap - EXIT

echo "=== [run.sh] SUMMARY ==="
echo "raknet exit=$RAK_EXIT  nethernet exit=$NN_EXIT"
echo "--- server.log ASSERT lines ---"
grep "^ASSERT" server.log || true
echo "--- client CHECK/RESULT lines ---"
grep -E "^(CHECK|RESULT)" client-raknet.log client-nethernet.log || true

if [ "$RAK_EXIT" = "0" ] && [ "$NN_EXIT" = "0" ]; then
  echo "SUITE RESULT: PASS"
  exit 0
else
  echo "SUITE RESULT: FAIL (raknet=$RAK_EXIT nethernet=$NN_EXIT)"
  exit 1
fi
