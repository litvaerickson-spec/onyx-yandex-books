#!/usr/bin/env bash
set -e

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
VERSION="${1:-$(cat "$PROJECT_DIR/VERSION" 2>/dev/null || echo "1.5.8")}"
TARGET_APK="yandex-books-lite-v${VERSION}.apk"

echo "=== Сборка Яндекс Книги APK (Версия: $VERSION) ==="

if [ -d "/opt/android-sdk" ]; then
    SDK_ROOT="/opt/android-sdk"
elif [ -d "/opt/homebrew/share/android-commandlinetools" ]; then
    SDK_ROOT="/opt/homebrew/share/android-commandlinetools"
else
    SDK_ROOT="${ANDROID_HOME:-/opt/android-sdk}"
fi

if [ -z "$JAVA_HOME" ] || [ ! -d "$JAVA_HOME" ]; then
    if [ -d "/usr/lib/jvm/java-21-openjdk-amd64" ]; then
        export JAVA_HOME="/usr/lib/jvm/java-21-openjdk-amd64"
    elif [ -d "/opt/homebrew/opt/openjdk@17" ]; then
        export JAVA_HOME="/opt/homebrew/opt/openjdk@17"
    fi
fi
if [ -n "$JAVA_HOME" ] && [ -d "$JAVA_HOME/bin" ]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi
BUILD_TOOLS="$SDK_ROOT/build-tools/30.0.3"
PLATFORM="$SDK_ROOT/platforms/android-19/android.jar"

# Платформа API >= 26 для упаковки Adaptive Icon (mipmap-anydpi-v26, VectorDrawable, android:roundIcon)
RES_PLATFORM=""
for api in 30 29 28 27 26; do
    for base in "$SDK_ROOT/platforms" "$HOME/.local/share/android-sdk/platforms"; do
        if [ -f "$base/android-${api}/android.jar" ]; then
            RES_PLATFORM="$base/android-${api}/android.jar"
            break 2
        fi
    done
done
if [ -z "$RES_PLATFORM" ]; then
    RES_PLATFORM="$PLATFORM"
fi

cd "$PROJECT_DIR"

rm -rf build/classes build/lib build/classes.dex build/res_compiled.zip
mkdir -p build/classes build/lib
rm -f "$PROJECT_DIR"/build/*.apk*

echo "[1/6] Компиляция ресурсов и генерация R.java через AAPT2..."
USER_GUIDE_EPUB_SRC="docs/guides/YandexBooksLite_UserGuide_v${VERSION}.epub"
if [ ! -f "$USER_GUIDE_EPUB_SRC" ]; then
  USER_GUIDE_EPUB_SRC="$(ls -t docs/guides/YandexBooksLite_UserGuide*.epub 2>/dev/null | head -n1 || true)"
fi
if [ -n "$USER_GUIDE_EPUB_SRC" ] && [ -f "$USER_GUIDE_EPUB_SRC" ]; then
  mkdir -p app/src/main/assets
  cp -f "$USER_GUIDE_EPUB_SRC" app/src/main/assets/user_guide.epub
fi
rm -f app/src/main/assets/user_guide.pdf

"$BUILD_TOOLS/aapt2" compile \
  --dir app/src/main/res \
  -o build/res_compiled.zip

"$BUILD_TOOLS/aapt2" link \
  --manifest app/src/main/AndroidManifest.xml \
  -I "$RES_PLATFORM" \
  -A app/src/main/assets \
  --java app/src/main/java \
  --min-sdk-version 17 \
  --target-sdk-version 28 \
  --no-version-vectors \
  -o build/unaligned.apk \
  build/res_compiled.zip

  echo "[2/6] Компиляция Java исходников (strict -Xlint)..."
  EXTRA_CP=""
  if [ -d "libs/compile_only" ]; then
    for j in libs/compile_only/*.jar; do
      [ -f "$j" ] && EXTRA_CP="${EXTRA_CP}:$j"
    done
  fi
  JAVAC_LOG="build/javac_warnings.log"
  "$JAVA_HOME/bin/javac" \
    -Xlint:all,-options \
    -source 8 -target 8 \
    -bootclasspath "$PLATFORM" \
    -cp "libs/okhttp-3.12.13.jar:libs/okio-1.15.0.jar:libs/zxing-core-3.4.1.jar:libs/conscrypt.jar${EXTRA_CP}" \
    -d build/classes \
    $(find app/src/main/java -name "*.java") 2>&1 | tee "$JAVAC_LOG"
  JAVAC_STATUS=${PIPESTATUS[0]}
  if [ "$JAVAC_STATUS" -ne 0 ]; then
    exit "$JAVAC_STATUS"
  fi
  python3 - "$JAVAC_LOG" <<'PYEOF'
import re, sys
with open(sys.argv[1], "r", encoding="utf-8", errors="replace") as f:
    lines = f.read().splitlines()
unexpected = [
    ln for ln in lines
    if "warning:" in ln and not re.search(r"unknown enum constant ElementType\.(TYPE_USE|MODULE)", ln)
]
if unexpected:
    sys.stderr.write("Unexpected javac warnings (-Werror policy):\n" + "\n".join(unexpected) + "\n")
    sys.exit(1)
PYEOF

  echo "[2.5/6] Безопасная нормализация MethodParameters в constant pool для D8..."
  python3 -c "
import os
TAG_OLD = b'\x01\x00\x10MethodParameters'
TAG_NEW = b'\x01\x00\x10XethodParameters'
for root, dirs, files in os.walk('build/classes'):
    for f in files:
        if f.endswith('.class'):
            p = os.path.join(root, f)
            with open(p, 'rb') as fp:
                d = fp.read()
            if TAG_OLD in d:
                d = d.replace(TAG_OLD, TAG_NEW)
                with open(p, 'wb') as fp:
                    fp.write(d)
"

echo "[3/6] Конвертация в Dalvik DEX (D8)..."
"$BUILD_TOOLS/d8" \
  --min-api 17 \
  --lib "$PLATFORM" \
  --output build/ \
  $(find build/classes -name "*.class") \
  libs/okhttp-3.12.13.jar libs/okio-1.15.0.jar libs/zxing-core-3.4.1.jar libs/conscrypt.jar

echo "[4/6] Упаковка DEX и JNI-библиотек в APK..."
cd build
"$BUILD_TOOLS/aapt" add unaligned.apk classes.dex
mkdir -p lib
cp -r ../libs/jni/* lib/
"$BUILD_TOOLS/aapt" add unaligned.apk \
  lib/armeabi-v7a/libconscrypt_jni.so \
  lib/arm64-v8a/libconscrypt_jni.so \
  lib/x86/libconscrypt_jni.so \
  lib/x86_64/libconscrypt_jni.so
cd ..

echo "[5/6] Выравнивание байтов (zipalign)..."
"$BUILD_TOOLS/zipalign" -f -p 4 build/unaligned.apk build/aligned.apk

echo "[6/6] Подпись нового APK (v1 + v2 схемы)..."
rm -f "$PROJECT_DIR"/yandex-books-lite*.apk*

if [ ! -f debug.keystore ]; then
  "$JAVA_HOME/bin/keytool" -genkey -v -keystore debug.keystore \
    -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
fi

"$BUILD_TOOLS/apksigner" sign \
  --ks debug.keystore \
  --ks-pass pass:android \
  --ks-key-alias androiddebugkey \
  --key-pass pass:android \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$TARGET_APK" \
  build/aligned.apk

# Очистка промежуточных файлов из build/ и sidecar-подписи .idsig
rm -f build/unaligned.apk build/aligned.apk "${TARGET_APK}.idsig"

echo "=== Проверка цифровой подписи ==="
"$BUILD_TOOLS/apksigner" verify --verbose "$TARGET_APK"

echo "🎉 Готово! Собрано: $PROJECT_DIR/$TARGET_APK"
ls -lh "$TARGET_APK"
