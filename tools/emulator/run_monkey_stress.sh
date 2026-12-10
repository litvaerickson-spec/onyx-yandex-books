#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/../.." && pwd)"

IMAGE_NAME="${IMAGE_NAME:-onyx-yandex-books-emulator:latest}"
AVD_NAME="${MONKEY_AVD:-onyx_darwin7_api28}"
TAG_PREFIX="${TAG_PREFIX:-${AVD_NAME}_monkey}"
APK_PATH="${1:-}"

if [[ -z "${APK_PATH}" ]]; then
    APK_PATH="$(find "${PROJECT_DIR}" -maxdepth 1 -name 'yandex-books-lite-v*.apk' -printf '%T@ %p\n' | sort -nr | head -n1 | awk '{print $2}')"
fi

if [[ -z "${APK_PATH}" ]] || [[ ! -f "${APK_PATH}" ]]; then
    echo "ERROR: APK file not found in ${PROJECT_DIR}." >&2
    exit 1
fi

APK_BASENAME="$(basename "${APK_PATH}")"
ARTIFACTS_DIR="${ARTIFACTS_DIR:-${PROJECT_DIR}/docs/emulator_verify/${TAG_PREFIX}}"
mkdir -p "${ARTIFACTS_DIR}"

echo "=== Running Gate 7: Emulator Monkey Stress (${AVD_NAME}) ==="
timeout "${MONKEY_TIMEOUT:-420}" docker run --rm \
    --network=host \
    --device /dev/kvm:/dev/kvm \
    --shm-size=1g \
    -e "AVD_NAME=${AVD_NAME}" \
    -e "BOOT_TIMEOUT=${BOOT_TIMEOUT:-180}" \
    -v "${PROJECT_DIR}:/workspace:ro" \
    -v "${ARTIFACTS_DIR}:/artifacts" \
    "${IMAGE_NAME}" \
    python3 -u /workspace/tools/emulator/monkey_stress.py \
        --apk "/workspace/${APK_BASENAME}" \
        --artifacts "/artifacts" \
        --tag "${TAG_PREFIX}" \
        --main-events "${MONKEY_MAIN_EVENTS:-3500}" \
        --reader-events "${MONKEY_READER_EVENTS:-2000}" \
        --throttle "${MONKEY_THROTTLE:-25}"
