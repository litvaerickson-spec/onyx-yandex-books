#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
FUZZ_DIR="$PROJECT_DIR/tools/fuzz"
CACHE_DIR="$FUZZ_DIR/.cache"
WORK_DIR="$FUZZ_DIR/.corpus_work"
CLASSES_DIR="$WORK_DIR/classes"
JAZZER_VER="0.22.1"
JAZZER_JAR="$CACHE_DIR/jazzer-${JAZZER_VER}.jar"
JAZZER_API_JAR="$CACHE_DIR/jazzer-api-${JAZZER_VER}.jar"
KXML_JAR="/opt/android-sdk/cmdline-tools/latest/lib/external/net/sf/kxml/kxml2/2.3.0/kxml2-2.3.0.jar"
ANDROID_JAR="/opt/android-sdk/platforms/android-19/android.jar"

RUNS="${1:-500000}"

mkdir -p "$CACHE_DIR" "$CLASSES_DIR" "$WORK_DIR/corpus" "$WORK_DIR/artifacts"

if [ ! -f "$JAZZER_JAR" ] || [ ! -f "$JAZZER_API_JAR" ]; then
    echo "[fuzz] Downloading Jazzer ${JAZZER_VER} standalone + API..."
    curl -fsSL "https://repo1.maven.org/maven2/com/code-intelligence/jazzer/${JAZZER_VER}/jazzer-${JAZZER_VER}.jar" -o "$JAZZER_JAR"
    curl -fsSL "https://repo1.maven.org/maven2/com/code-intelligence/jazzer-api/${JAZZER_VER}/jazzer-api-${JAZZER_VER}.jar" -o "$JAZZER_API_JAR"
fi

# Seed corpus from generated toxic books (first <= 64KB each)
cp -f "$PROJECT_DIR"/tools/test_fixtures/books/*.fb2 "$WORK_DIR/corpus/" 2>/dev/null || true
for f in "$PROJECT_DIR"/tools/test_fixtures/books/*.epub; do
    bn="$(basename "$f")"
    sz="$(wc -c < "$f")"
    if [ "$sz" -lt 131072 ]; then
        cp -f "$f" "$WORK_DIR/corpus/$bn"
    fi
done

echo "[fuzz] Compiling EpubParser, EpubFormatting, ArchiveSafetyGuard + fuzz harness..."
javac -encoding UTF-8 -source 8 -target 8 \
    -cp "$JAZZER_API_JAR:$KXML_JAR:$ANDROID_JAR" \
    -d "$CLASSES_DIR" \
    "$PROJECT_DIR/app/src/test/java/android/util/Log.java" \
    "$PROJECT_DIR/app/src/main/java/com/onyx/yandexbooks/core/diag/DiagSanitizer.java" \
    "$PROJECT_DIR/app/src/main/java/com/onyx/yandexbooks/core/diag/DiagLogger.java" \
    "$PROJECT_DIR/app/src/main/java/com/onyx/yandexbooks/core/epub/ArchiveSafetyGuard.java" \
    "$PROJECT_DIR/app/src/main/java/com/onyx/yandexbooks/core/epub/EpubFormatting.java" \
    "$PROJECT_DIR/app/src/main/java/com/onyx/yandexbooks/core/epub/EpubParser.java" \
    "$FUZZ_DIR/FuzzEpubAndFb2Parser.java"

echo "[fuzz] Running Jazzer for ${RUNS} iterations..."
java -Xmx512m \
    -cp "$JAZZER_JAR:$JAZZER_API_JAR:$CLASSES_DIR:$KXML_JAR" \
    com.code_intelligence.jazzer.Jazzer \
    --target_class=FuzzEpubAndFb2Parser \
    -runs="$RUNS" \
    -max_len=65536 \
    -rss_limit_mb=2048 \
    -artifact_prefix="$WORK_DIR/artifacts/" \
    -timeout=5 \
    "$WORK_DIR/corpus"

echo "[fuzz] PASSED ${RUNS} Jazzer iterations with 0 crashes/OOM/timeouts!"
