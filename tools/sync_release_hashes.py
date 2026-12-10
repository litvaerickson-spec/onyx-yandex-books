#!/usr/bin/env python3
"""Synchronize SHA256SUMS, version.json, CHECKSUMS.md, and RELEASE_NOTES.md with the built APK."""

import hashlib
import json
import os
import re
import sys

PROJECT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))


def main():
    version = open(os.path.join(PROJECT_DIR, "VERSION"), encoding="utf-8").read().strip()
    apk_name = f"yandex-books-lite-v{version}.apk"
    apk_path = sys.argv[1] if len(sys.argv) > 1 else os.path.join(PROJECT_DIR, apk_name)
    if not os.path.isfile(apk_path):
        print(f"APK not found: {apk_path}", file=sys.stderr)
        return 1

    apk_basename = os.path.basename(apk_path)
    apk_size = os.path.getsize(apk_path)
    apk_sha = hashlib.sha256(open(apk_path, "rb").read()).hexdigest()
    spaced_size = f"{apk_size:,}".replace(",", " ")

    # 1. SHA256SUMS
    sha_file = os.path.join(PROJECT_DIR, "SHA256SUMS")
    with open(sha_file, "w", encoding="utf-8") as f:
        f.write(f"{apk_sha}  {apk_basename}\n")

    # 2. version.json
    vj_file = os.path.join(PROJECT_DIR, "version.json")
    with open(vj_file, encoding="utf-8") as f:
        vj = json.load(f)
    vj["apkSize"] = apk_size
    vj["sha256"] = apk_sha
    vj["apkSha256"] = apk_sha
    with open(vj_file, "w", encoding="utf-8") as f:
        json.dump(vj, f, ensure_ascii=False, indent=2)
        f.write("\n")

    # 3. CHECKSUMS.md
    cs_file = os.path.join(PROJECT_DIR, "CHECKSUMS.md")
    if os.path.isfile(cs_file):
        cs = open(cs_file, encoding="utf-8").read()
        pattern = re.compile(
            r"^\|\s*v" + re.escape(version) + r"\s*\|\s*" + re.escape(apk_basename) + r"\s*\|\s*\d+\s+байт\s*\|\s*[0-9a-f]{64}\s*\|",
            re.MULTILINE,
        )
        repl = f"| v{version}         | {apk_basename}            | {apk_size} байт | {apk_sha} |"
        new_cs, cnt = pattern.subn(repl, cs, count=1)
        if cnt > 0:
            with open(cs_file, "w", encoding="utf-8") as f:
                f.write(new_cs)

    # 4. RELEASE_NOTES.md
    rn_file = os.path.join(PROJECT_DIR, "RELEASE_NOTES.md")
    if os.path.isfile(rn_file):
        rn = open(rn_file, encoding="utf-8").read()
        rn = re.sub(
            r"(\*\*Файл:\*\*\s*`" + re.escape(apk_basename) + r"`\s*\(`versionCode\s*\d+`,\s*`)[\d ]+(?=`\s*байт\))",
            r"\g<1>" + spaced_size,
            rn,
        )
        rn = re.sub(
            r"(\*\*SHA-256:\*\*\s*`)[0-9a-f]{64}(`)",
            r"\g<1>" + apk_sha + r"\g<2>",
            rn,
        )
        with open(rn_file, "w", encoding="utf-8") as f:
            f.write(rn)

    print(f"[SYNC-HASHES] {apk_basename}: size={apk_size} sha256={apk_sha}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
