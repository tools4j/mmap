#!/usr/bin/env bash
#
# Temporary: times appends and polls at file ends with sync mapping and 8 MB payload files, mirror mapping AUTO
# against OFF (FileEndHarness.java), twice each, in every directory given; writes a Markdown report, one section per
# directory, mode and round. Builds mmap-perf's distribution first.
#
# Usage: file-end-harness.sh run <report.md> <dir>...
set -euo pipefail

if [ "${1:-}" != "run" ] || [ $# -lt 3 ]; then
    sed -n '3,7p' "$0" | sed 's/^# \{0,1\}//'
    exit 1
fi
REPORT="$2"
shift 2
SCRIPTS="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$SCRIPTS/../.." && pwd)"
WARMUP="${WARMUP:-500000}"
ENTRIES="${ENTRIES:-3000000}"

(cd "$ROOT" && ./gradlew -q :mmap-perf:installDist)
LIB="$ROOT/mmap-perf/build/install/mmap-perf/lib"
CP="$(ls "$LIB"/mmap-core-*.jar "$LIB"/mmap-mapping-*.jar "$LIB"/mmap-queue-*.jar "$LIB"/slf4j-*.jar | tr '\n' ':')"
CLASSES="$(mktemp -d)"
javac -d "$CLASSES" -cp "$CP" "$SCRIPTS/FileEndHarness.java"

echo "# File ends with sync mapping" > "$REPORT"
for dir in "$@"; do
    for round in 1 2; do
        for mode in AUTO OFF; do
            queues="$dir/file-end-harness-$mode"
            rm -rf "$queues"
            mkdir -p "$queues"
            echo "file-end-harness: $dir, mirror mapping $mode, round $round"
            {
                echo
                echo "## $dir, mirror mapping $mode, round $round"
                echo
                echo '```'
                java -Dorg.slf4j.simpleLogger.defaultLogLevel=warn -Dmmap.mapping.mirrorMapping=$mode \
                    --enable-native-access=ALL-UNNAMED \
                    --add-opens java.base/jdk.internal.misc=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED \
                    --add-opens java.base/sun.nio.ch=ALL-UNNAMED --add-exports java.base/jdk.internal.ref=ALL-UNNAMED \
                    --add-exports java.base/sun.nio.ch=ALL-UNNAMED \
                    --add-exports java.base/jdk.internal.misc=ALL-UNNAMED \
                    -cp "$CLASSES:$CP" FileEndHarness "$queues" "$WARMUP" "$ENTRIES" 2>&1
                echo '```'
            } >> "$REPORT"
            rm -rf "$queues"
        done
    done
done
cat "$REPORT"
