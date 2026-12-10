#!/usr/bin/env bash
set -euo pipefail

QA_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$QA_DIR/../.." && pwd)"
GRADLE_VERSION="8.11.1"
GRADLE_SHA256="f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6"
DIST_DIR="$QA_DIR/.gradle-dist"
ZIP_FILE="$DIST_DIR/gradle-${GRADLE_VERSION}-bin.zip"
GRADLE_BIN="$DIST_DIR/gradle-${GRADLE_VERSION}/bin/gradle"

export GRADLE_USER_HOME="$QA_DIR/.gradle-home"
mkdir -p "$DIST_DIR" "$GRADLE_USER_HOME"

if [ ! -x "$GRADLE_BIN" ]; then
    echo "=== Downloading Gradle ${GRADLE_VERSION} (SHA-256 verified) ==="
    curl -fsSL "https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip" -o "$ZIP_FILE"
    ACTUAL_SHA256="$(sha256sum "$ZIP_FILE" | awk '{print $1}')"
    if [ "$ACTUAL_SHA256" != "$GRADLE_SHA256" ]; then
        rm -f "$ZIP_FILE"
        echo "ERROR: Gradle checksum mismatch: expected=$GRADLE_SHA256 actual=$ACTUAL_SHA256" >&2
        exit 1
    fi
    unzip -q -o "$ZIP_FILE" -d "$DIST_DIR"
    rm -f "$ZIP_FILE"
fi

echo "=== Resolving QA plugins/dependencies & running baseline compile + test ==="
cd "$QA_DIR"
"$GRADLE_BIN" --no-daemon testClasses

# Also make jspecify available to javac in build_apk.sh (compile-only, excluded from DEX)
JSPECIFY_JAR="$(find "$GRADLE_USER_HOME/caches" -name 'jspecify-1.0.0.jar' | head -n 1 || true)"
if [ -n "$JSPECIFY_JAR" ] && [ -f "$JSPECIFY_JAR" ]; then
    mkdir -p "$PROJECT_DIR/libs/compile_only"
    cp -f "$JSPECIFY_JAR" "$PROJECT_DIR/libs/compile_only/jspecify-1.0.0.jar"
    echo "Copied jspecify-1.0.0.jar -> libs/compile_only/"
fi

echo "=== QA Toolchain Ready: $GRADLE_BIN ==="
