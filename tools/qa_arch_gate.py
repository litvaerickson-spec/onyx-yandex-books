#!/usr/bin/env python3
"""
Architectural, Security, and Release Metadata Quality Gate for onyx_yandex_books.
Enforces monotonic ratchets on code-health metrics so regressions never sneak back in.
"""

import argparse
import hashlib
import json
import os
import re
import struct
import sys
import zipfile


PROJECT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))

# Monotonic ratchets — tightened at each Phase completion!
# Starting baseline measured at v2.1.0 (commit 7587f6a)
MAX_NEW_THREAD = 0
MAX_EMPTY_CATCH = 265
MAX_SYNCMANAGER_REFS = 0
MAX_NON_STATIC_PATTERN_COMPILE = 0
MIN_NULLMARKED_PACKAGES = 10
MAX_DEX_METHODS = 40000
BANNED_SUBSTRING = "читалк"


def iter_java_files(root):
    for dirpath, _, filenames in os.walk(root):
        for fn in sorted(filenames):
            if fn.endswith(".java"):
                yield os.path.join(dirpath, fn)


def check_banned_terms():
    errors = []
    for base in ("app/src/main", "app/src/test"):
        full_base = os.path.join(PROJECT_DIR, base)
        if not os.path.isdir(full_base):
            continue
        for dirpath, _, filenames in os.walk(full_base):
            for fn in filenames:
                if fn.endswith((".java", ".xml", ".txt", ".md")):
                    p = os.path.join(dirpath, fn)
                    txt = open(p, encoding="utf-8", errors="ignore").read().lower()
                    if BANNED_SUBSTRING in txt:
                        errors.append(f"Banned term '{BANNED_SUBSTRING}' found in {os.path.relpath(p, PROJECT_DIR)}")
    return errors


def check_code_ratchets():
    src_root = os.path.join(PROJECT_DIR, "app/src/main/java")
    new_thread_cnt = 0
    empty_catch_cnt = 0
    sync_mgr_cnt = 0
    pattern_compile_in_methods = 0
    nullmarked_pkg_cnt = 0

    re_new_thread = re.compile(r"\bnew\s+Thread\s*\(")
    re_empty_catch = re.compile(r"catch\s*\([^)]*\)\s*\{\s*\}")
    re_sync_mgr = re.compile(r"\bSyncManager\b")

    for p in iter_java_files(src_root):
        txt = open(p, encoding="utf-8").read()
        if os.path.basename(p) == "package-info.java" and "NullMarked" in txt:
            nullmarked_pkg_cnt += 1
        if os.path.basename(p) != "AppExecutors.java":
            new_thread_cnt += len(re_new_thread.findall(txt))
        empty_catch_cnt += len(re_empty_catch.findall(txt))
        sync_mgr_cnt += len(re_sync_mgr.findall(txt))
        for i, line in enumerate(lines := txt.splitlines()):
            if "Pattern.compile(" in line and "private static final Pattern" not in line and "Pattern.quote" not in line:
                prev_line = lines[i - 1] if i > 0 else ""
                if "private static final Pattern" not in prev_line:
                    pattern_compile_in_methods += 1

    print(
        f"[ARCH-METRICS] newThread={new_thread_cnt}/{MAX_NEW_THREAD} "
        f"emptyCatch={empty_catch_cnt}/{MAX_EMPTY_CATCH} "
        f"syncManagerRefs={sync_mgr_cnt}/{MAX_SYNCMANAGER_REFS} "
        f"nonStaticPatternCompile={pattern_compile_in_methods}/{MAX_NON_STATIC_PATTERN_COMPILE} "
        f"nullMarkedPackages={nullmarked_pkg_cnt}/{MIN_NULLMARKED_PACKAGES}"
    )

    errors = []
    if new_thread_cnt > MAX_NEW_THREAD:
        errors.append(f"new Thread count {new_thread_cnt} exceeded ratchet {MAX_NEW_THREAD}")
    if empty_catch_cnt > MAX_EMPTY_CATCH:
        errors.append(f"empty catch count {empty_catch_cnt} exceeded ratchet {MAX_EMPTY_CATCH}")
    if sync_mgr_cnt > MAX_SYNCMANAGER_REFS:
        errors.append(f"SyncManager refs {sync_mgr_cnt} exceeded ratchet {MAX_SYNCMANAGER_REFS}")
    if pattern_compile_in_methods > MAX_NON_STATIC_PATTERN_COMPILE:
        errors.append(f"non-static Pattern.compile {pattern_compile_in_methods} exceeded ratchet {MAX_NON_STATIC_PATTERN_COMPILE}")
    if nullmarked_pkg_cnt < MIN_NULLMARKED_PACKAGES:
        errors.append(f"@NullMarked packages {nullmarked_pkg_cnt} below ratchet {MIN_NULLMARKED_PACKAGES}")
    return errors


def check_dex_budget(apk_path):
    errors = []
    if not os.path.isfile(apk_path):
        return [f"APK not found: {apk_path}"]
    with zipfile.ZipFile(apk_path) as zf:
        dex_names = [n for n in zf.namelist() if re.match(r"classes\d*\.dex$", n)]
        if dex_names != ["classes.dex"]:
            errors.append(f"Expected single classes.dex without multidex on API 17, got: {dex_names}")
        for n in dex_names:
            data = zf.read(n)
            method_ids = struct.unpack_from("<I", data, 88)[0]
            field_ids = struct.unpack_from("<I", data, 80)[0]
            type_ids = struct.unpack_from("<I", data, 64)[0]
            print(f"[DEX] {n}: methods={method_ids}/{MAX_DEX_METHODS} (limit 65536), fields={field_ids}, types={type_ids}")
            if method_ids > MAX_DEX_METHODS:
                errors.append(f"{n} method count {method_ids} exceeds budget {MAX_DEX_METHODS}")
    return errors


def check_apk_metadata(apk_path, require_sync):
    errors = []
    version = open(os.path.join(PROJECT_DIR, "VERSION"), encoding="utf-8").read().strip()
    manifest = open(os.path.join(PROJECT_DIR, "app/src/main/AndroidManifest.xml"), encoding="utf-8").read()
    gradle = open(os.path.join(PROJECT_DIR, "app/build.gradle"), encoding="utf-8").read()

    if f'android:versionName="{version}"' not in manifest:
        errors.append(f"AndroidManifest versionName does not match VERSION ({version})")
    if f'versionName "{version}"' not in gradle:
        errors.append(f"app/build.gradle versionName does not match VERSION ({version})")

    if os.path.isfile(apk_path):
        apk_bytes = os.path.getsize(apk_path)
        apk_sha = hashlib.sha256(open(apk_path, "rb").read()).hexdigest()
        vj = json.load(open(os.path.join(PROJECT_DIR, "version.json"), encoding="utf-8"))
        sha_sums = open(os.path.join(PROJECT_DIR, "SHA256SUMS"), encoding="utf-8").read().strip()
        basename = os.path.basename(apk_path)
        expected_line = f"{apk_sha}  {basename}"
        print(f"[APK] {basename}: size={apk_bytes}, sha256={apk_sha}")
        if require_sync:
            if vj.get("versionName") != version:
                errors.append(f"version.json versionName {vj.get('versionName')} != VERSION {version}")
            if vj.get("apkSize") != apk_bytes or vj.get("sha256") != apk_sha or vj.get("apkSha256") != apk_sha:
                errors.append("version.json apkSize/sha256 out of sync with built APK")
            if expected_line not in sha_sums:
                errors.append(f"SHA256SUMS out of sync (expected '{expected_line}')")
    return errors


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apk", default="", help="Path to APK to verify")
    ap.add_argument("--require-apk-sync", action="store_true", help="Fail if version.json/SHA256SUMS do not match APK")
    args = ap.parse_args()

    version = open(os.path.join(PROJECT_DIR, "VERSION"), encoding="utf-8").read().strip()
    apk_path = args.apk or os.path.join(PROJECT_DIR, f"yandex-books-lite-v{version}.apk")

    errors = []
    errors.extend(check_banned_terms())
    errors.extend(check_code_ratchets())
    errors.extend(check_dex_budget(apk_path))
    errors.extend(check_apk_metadata(apk_path, args.require_apk_sync))

    if errors:
        print("ARCH GATE FAILED:", file=sys.stderr)
        for e in errors:
            print("  -", e, file=sys.stderr)
        return 1

    print("QA_ARCH_GATE_PASSED")
    return 0


if __name__ == "__main__":
    sys.exit(main())
