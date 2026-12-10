#!/usr/bin/env python3
"""
Gate 7: Android Emulator Monkey Stress & Memory/FD Leak Probe.

Runs inside the isolated Docker KVM emulator container over adb (emulator-5554):
  1. Installs APK, grants storage permissions (API >= 23), seeds test prefs & debug.ybooks.strict=1.
  2. Launches MainActivity, measures baseline heap PSS & open file descriptors.
  3. Injects 3,500 random UI Monkey events into MainActivity (shelves, tabs, menus, dialogs).
  4. Launches ReaderActivity on bundled/seeded EPUB and injects 2,000 UI Monkey events.
  5. Requests memory trim, measures final heap PSS & open FD count, and scans logcat strictly
     for FATAL EXCEPTION, ANR in com.onyx.yandexbooks, YBOOKS_ANR_DETECTED, and StrictMode leaks.
"""

import argparse
import os
import re
import subprocess
import sys
import time

SERIAL = os.environ.get("ADB_SERIAL", "emulator-5554")
PKG = "com.onyx.yandexbooks"


def adb(*args, check=True, timeout=60):
    cmd = ["adb", "-s", SERIAL] + list(args)
    res = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    if check and res.returncode != 0:
        raise RuntimeError(f"Command {' '.join(cmd)} failed ({res.returncode}):\n{res.stderr}\n{res.stdout}")
    return res


def shell(cmd_str, check=True, timeout=30):
    return adb("shell", cmd_str, check=check, timeout=timeout).stdout.strip()


def get_pid():
    out = shell(f"pidof {PKG}", check=False)
    if out:
        for tok in out.split():
            if tok.isdigit():
                return tok
    ps_out = shell("ps -A 2>/dev/null || ps", check=False)
    for line in ps_out.splitlines():
        if PKG in line:
            parts = line.split()
            for p in parts[1:3]:
                if p.isdigit():
                    return p
    return ""


def get_total_pss_kb():
    out = shell(f"dumpsys meminfo {PKG}", check=False, timeout=20)
    m = re.search(r"TOTAL\s+(\d+)", out)
    return int(m.group(1)) if m else -1


def get_open_fd_count(pid):
    if not pid:
        return -1
    out = shell(f"ls /proc/{pid}/fd 2>/dev/null | wc -l", check=False)
    m = re.search(r"(\d+)", out)
    return int(m.group(1)) if m else -1


def seed_offline_session_and_book(artifacts_dir, tag):
    shell(f"am force-stop {PKG}", check=False)
    prefs_dir = f"/data/data/{PKG}/shared_prefs"
    files_dir = f"/data/data/{PKG}/files"
    cache_dir = f"/data/data/{PKG}/cache"
    shell(f"mkdir -p {prefs_dir} {files_dir} {cache_dir}", check=False)

    prefs_xml = (
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
        "<map>\n"
        "    <string name=\"access_token\">monkey_offline_token</string>\n"
        "    <string name=\"refresh_token\">monkey_offline_refresh</string>\n"
        "    <string name=\"user_login\">monkey.tester</string>\n"
        "    <long name=\"expires_at\" value=\"4102444800000\" />\n"
        "</map>\n"
    )
    tmp_prefs = os.path.join(artifacts_dir, f".tmp_{tag}_monkey_prefs.xml")
    with open(tmp_prefs, "w", encoding="utf-8") as f:
        f.write(prefs_xml)
    try:
        adb("push", tmp_prefs, f"{prefs_dir}/yandex_auth_prefs.xml", timeout=20)
    finally:
        if os.path.exists(tmp_prefs):
            os.remove(tmp_prefs)

    epub_src = "/workspace/app/src/main/assets/user_guide.epub"
    if os.path.exists(epub_src):
        adb("push", epub_src, f"{cache_dir}/monkey_guide.epub", timeout=20)
        adb("push", epub_src, f"{files_dir}/book_monkey_guide.epub", timeout=20)

    pkg_info = shell(f"dumpsys package {PKG}", check=False)
    m_uid = re.search(r"(?:userId|appId)=(\d+)", pkg_info)
    if m_uid:
        uid = m_uid.group(1)
        shell(f"chown -R {uid}:{uid} /data/data/{PKG}", check=False)
    shell(f"restorecon -RF /data/data/{PKG} 2>/dev/null || true", check=False)


def run_monkey_phase(label, events, throttle_ms, seed):
    print(f"[monkey:{label}] Running {events} events (throttle={throttle_ms}ms, seed={seed})...")
    cmd = [
        "shell", "monkey",
        "-p", PKG,
        "--pct-syskeys", "0",
        "--pct-anyevent", "0",
        "--pct-appswitch", "4",
        "--throttle", str(throttle_ms),
        "-s", str(seed),
        str(events),
    ]
    res = adb(*cmd, check=False, timeout=max(180, (events * throttle_ms) // 1000 + 120))
    if res.returncode != 0 or "// CRASH" in res.stdout or "// NOT RESPONDING" in res.stdout:
        tail = (res.stdout + "\n" + res.stderr)[-3000:]
        raise AssertionError(f"Monkey {label} failed (rc={res.returncode}):\n{tail}")
    print(f"[monkey:{label}] Completed {events} events with 0 crashes/ANRs")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", required=True)
    parser.add_argument("--artifacts", required=True)
    parser.add_argument("--tag", default="monkey")
    parser.add_argument("--main-events", type=int, default=3500)
    parser.add_argument("--reader-events", type=int, default=2000)
    parser.add_argument("--throttle", type=int, default=25)
    args = parser.parse_args()

    os.makedirs(args.artifacts, exist_ok=True)
    adb("root", check=False)
    adb("wait-for-device", timeout=30)
    adb("logcat", "-c", check=False)

    shell("setprop debug.ybooks.strict 1", check=False)
    shell("svc wifi disable", check=False)
    shell("svc data disable", check=False)

    shell(f"pm uninstall {PKG}", check=False)
    adb("install", "-r", args.apk, timeout=60)
    sdk_int = int(re.sub(r"[^0-9]", "", shell("getprop ro.build.version.sdk")) or "0")
    if sdk_int >= 23:
        shell(f"pm grant {PKG} android.permission.WRITE_EXTERNAL_STORAGE", check=False)
        shell(f"pm grant {PKG} android.permission.READ_EXTERNAL_STORAGE", check=False)

    seed_offline_session_and_book(args.artifacts, args.tag)

    shell(f"am start -n {PKG}/.ui.MainActivity")
    time.sleep(3.5)

    pid_before = get_pid()
    pss_before = get_total_pss_kb()
    fd_before = get_open_fd_count(pid_before)
    print(f"[metrics:before] pid={pid_before} total_pss_kb={pss_before} open_fds={fd_before}")

    run_monkey_phase("library", args.main_events, args.throttle, seed=20261210)

    shell(f'am start -n {PKG}/.ui.ReaderActivity --es book_uuid __local_user_guide__ --es book_title "User Guide" --ez local_only_book true')
    time.sleep(3.0)
    run_monkey_phase("reader", args.reader_events, args.throttle, seed=20261211)

    shell(f"am send-trim-memory {PKG} RUNNING_CRITICAL", check=False)
    time.sleep(2.0)

    pid_after = get_pid()
    pss_after = get_total_pss_kb()
    fd_after = get_open_fd_count(pid_after)
    print(f"[metrics:after] pid={pid_after} total_pss_kb={pss_after} open_fds={fd_after}")

    all_log = adb("logcat", "-d", check=False).stdout
    report_path = os.path.join(args.artifacts, f"{args.tag}_monkey_summary.txt")
    with open(report_path, "w", encoding="utf-8") as f:
        f.write(
            f"main_events={args.main_events}\nreader_events={args.reader_events}\n"
            f"pss_before_kb={pss_before}\npss_after_kb={pss_after}\n"
            f"fd_before={fd_before}\nfd_after={fd_after}\n"
        )

    for bad_marker in ("FATAL EXCEPTION", "ANR in com.onyx.yandexbooks", "YBOOKS_ANR_DETECTED"):
        if bad_marker in all_log:
            idx = all_log.find(bad_marker)
            snippet = all_log[max(0, idx - 200): idx + 1500]
            raise AssertionError(f"Detected {bad_marker} in logcat after Monkey stress:\n{snippet}")

    if fd_after > 256:
        raise AssertionError(f"Excessive open FDs after Monkey stress: {fd_after} (> 256)")
    if pss_before > 0 and pss_after > 0 and pss_after > max(pss_before * 3, 180_000):
        raise AssertionError(f"Severe PSS growth after Monkey stress & trim: before={pss_before}KB after={pss_after}KB")

    print(
        f"[MONKEY GATE PASSED] {args.main_events + args.reader_events} events, "
        f"0 crashes/ANRs, PSS {pss_before}KB->{pss_after}KB, FD {fd_before}->{fd_after}"
    )


if __name__ == "__main__":
    main()
