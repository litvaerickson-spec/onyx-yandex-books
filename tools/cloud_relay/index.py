#!/usr/bin/env python3
"""
Yandex Cloud Functions HTTP relay for anonymous bug & crash reports -> Email.
Uses Python standard library only. Never stores, logs, or forwards user IPs or credentials.
"""

import base64
import email.message
import hashlib
import hmac
import json
import os
import re
import smtplib
import time

MAX_BODY_BYTES = 64 * 1024
PER_IP_HOURLY_LIMIT = 2
GLOBAL_HOURLY_LIMIT = 15
DEDUP_TTL_SECONDS = 3600

ALLOWED_CATEGORIES = {
    "Вылет / зависание",
    "Синхронизация / вход",
    "Книга / текст",
    "Кнопки / другое",
}

REPORT_ID_RE = re.compile(r"^#?RPT-[0-9A-Fa-f]{4,12}$")

# Warm-container in-memory rate limit & deduplication state
_ip_buckets = {}
_global_timestamps = []
_recent_payload_hashes = {}


def _json_response(status_code, payload):
    return {
        "statusCode": status_code,
        "headers": {
            "Content-Type": "application/json; charset=utf-8",
            "Cache-Control": "no-store",
        },
        "body": json.dumps(payload, ensure_ascii=False),
    }


def _clean_header_value(val, max_len=120):
    cleaned = re.sub(r"[\r\n\t]+", " ", str(val or "")).strip()
    return cleaned[:max_len]


def _extract_client_ip(event):
    req_ctx = event.get("requestContext") or {}
    identity = req_ctx.get("identity") or {}
    if identity.get("sourceIp"):
        return str(identity["sourceIp"]).strip()
    headers = {str(k).lower(): str(v) for k, v in (event.get("headers") or {}).items()}
    xff = headers.get("x-forwarded-for", "")
    if xff:
        return xff.split(",")[0].strip()
    return headers.get("x-real-ip", "unknown").strip()


def _hash_ip(raw_ip):
    salt = os.environ.get("RATE_SALT", "")
    if not salt:
        salt = "ybooks-default-ephemeral-salt"
    return hmac.new(salt.encode("utf-8"), raw_ip.encode("utf-8"), hashlib.sha256).hexdigest()[:24]


def _prune_and_check_rate_limits(ip_hash, now_ts):
    cutoff = now_ts - 3600.0

    # Global container limit
    while _global_timestamps and _global_timestamps[0] < cutoff:
        _global_timestamps.pop(0)
    if len(_global_timestamps) >= GLOBAL_HOURLY_LIMIT:
        return False, "global_rate_limit"

    # Per-IP-hash limit (stored in memory as salted one-way HMAC only)
    bucket = _ip_buckets.get(ip_hash, [])
    bucket = [t for t in bucket if t >= cutoff]
    if len(bucket) >= PER_IP_HOURLY_LIMIT:
        _ip_buckets[ip_hash] = bucket
        return False, "ip_rate_limit"

    # Prevent unbounded dict growth in long-lived containers
    if len(_ip_buckets) > 2048:
        stale = [k for k, ts_list in _ip_buckets.items() if not ts_list or ts_list[-1] < cutoff]
        for k in stale:
            _ip_buckets.pop(k, None)

    bucket.append(now_ts)
    _ip_buckets[ip_hash] = bucket
    _global_timestamps.append(now_ts)
    return True, ""


def _check_and_record_dedup(diag_log, category, comment, now_ts):
    cutoff = now_ts - DEDUP_TTL_SECONDS
    expired = [k for k, ts in _recent_payload_hashes.items() if ts < cutoff]
    for k in expired:
        _recent_payload_hashes.pop(k, None)

    digest_src = f"{category}\n{comment}\n{diag_log}".encode("utf-8", errors="replace")
    content_hash = hashlib.sha256(digest_src).hexdigest()
    if content_hash in _recent_payload_hashes:
        return True
    _recent_payload_hashes[content_hash] = now_ts
    return False


def _send_email(subject, body_text, attachment_name, attachment_text):
    smtp_host = os.environ.get("SMTP_HOST", "smtp.yandex.ru").strip() or "smtp.yandex.ru"
    smtp_port = int(os.environ.get("SMTP_PORT", "465"))
    smtp_user = os.environ.get("SMTP_USER", "").strip()
    smtp_pass = os.environ.get("SMTP_APP_PASSWORD", "").strip()
    target_email = os.environ.get("TARGET_EMAIL", "").strip()

    if not smtp_user or not smtp_pass or not target_email:
        raise RuntimeError("SMTP environment variables are not configured")

    msg = email.message.EmailMessage()
    msg["Subject"] = _clean_header_value(subject, 180)
    msg["From"] = f"YBooks Relay <{smtp_user}>"
    msg["To"] = target_email
    msg.set_content(body_text, charset="utf-8")
    msg.add_attachment(
        attachment_text.encode("utf-8"),
        maintype="text",
        subtype="plain",
        filename=_clean_header_value(attachment_name, 64),
    )

    if smtp_port == 465:
        with smtplib.SMTP_SSL(smtp_host, smtp_port, timeout=10) as server:
            server.login(smtp_user, smtp_pass)
            server.send_message(msg)
    else:
        with smtplib.SMTP(smtp_host, smtp_port, timeout=10) as server:
            server.starttls()
            server.login(smtp_user, smtp_pass)
            server.send_message(msg)


def _validate_payload(data):
    if not isinstance(data, dict):
        return "Payload must be a JSON object"

    required = ("reportId", "category", "appVersion", "device", "android", "diagLog")
    for key in required:
        val = data.get(key)
        if not isinstance(val, str) or not val.strip():
            return f"Missing or invalid field: {key}"

    report_id = data["reportId"].strip()
    if not REPORT_ID_RE.match(report_id):
        return "Invalid reportId format"

    category = data["category"].strip()
    if category not in ALLOWED_CATEGORIES:
        return "Unsupported category"

    comment = data.get("comment", "")
    if comment is None:
        comment = ""
    if not isinstance(comment, str) or len(comment) > 2000:
        return "Invalid comment"

    if len(data["appVersion"]) > 64 or len(data["device"]) > 120 or len(data["android"]) > 64:
        return "Metadata field exceeds maximum length"

    if len(data["diagLog"].encode("utf-8")) > 48 * 1024:
        return "diagLog exceeds maximum allowed size"

    return ""


def handler(event, context):
    event = event or {}
    method = str(event.get("httpMethod") or "POST").upper()
    if method != "POST":
        return _json_response(405, {"ok": False, "error": "Method Not Allowed"})

    headers = {str(k).lower(): str(v) for k, v in (event.get("headers") or {}).items()}
    ctype = headers.get("content-type", "")
    if ctype and "application/json" not in ctype.lower():
        return _json_response(415, {"ok": False, "error": "Unsupported Media Type"})

    raw_body = event.get("body") or ""
    if event.get("isBase64Encoded"):
        try:
            raw_bytes = base64.b64decode(raw_body)
        except Exception:
            return _json_response(400, {"ok": False, "error": "Invalid base64 body"})
    else:
        raw_bytes = str(raw_body).encode("utf-8", errors="replace")

    if len(raw_bytes) > MAX_BODY_BYTES:
        return _json_response(413, {"ok": False, "error": "Payload Too Large"})

    try:
        data = json.loads(raw_bytes.decode("utf-8"))
    except Exception:
        return _json_response(400, {"ok": False, "error": "Malformed JSON"})

    validation_err = _validate_payload(data)
    if validation_err:
        return _json_response(400, {"ok": False, "error": validation_err})

    now_ts = time.time()
    ip_hash = _hash_ip(_extract_client_ip(event))
    allowed, reason = _prune_and_check_rate_limits(ip_hash, now_ts)
    if not allowed:
        return _json_response(429, {"ok": False, "error": "Rate limit exceeded", "reason": reason})

    report_id = data["reportId"].strip()
    if not report_id.startswith("#"):
        report_id = "#" + report_id
    category = data["category"].strip()
    comment = (data.get("comment") or "").strip()
    app_version = _clean_header_value(data["appVersion"], 64)
    device = _clean_header_value(data["device"], 96)
    android_ver = _clean_header_value(data["android"], 48)
    diag_log = data["diagLog"]

    if _check_and_record_dedup(diag_log, category, comment, now_ts):
        return _json_response(200, {"ok": True, "deduplicated": True, "reportId": report_id})

    subject = f"[YBooks Bug] {device} · Android {android_ver} · {app_version} · {category}"
    body_text = (
        f"ID: {report_id}\n"
        f"Категория: {category}\n"
        f"Устройство: {device}\n"
        f"Android: {android_ver}\n"
        f"Приложение: {app_version}\n"
        f"Комментарий: {comment if comment else '(не указан)'}\n\n"
        "Полный санитизированный технический лог приложен во вложении.\n"
    )
    clean_id = report_id.lstrip("#")
    _send_email(subject, body_text, f"diag_{clean_id}.txt", diag_log)

    return _json_response(200, {"ok": True, "reportId": report_id})
