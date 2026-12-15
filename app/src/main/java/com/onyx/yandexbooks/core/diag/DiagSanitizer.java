package com.onyx.yandexbooks.core.diag;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Санитайзер диагностических логов, стектрейсов и пользовательских комментариев.
 * Удаляет OAuth-токены, пароли, заголовки авторизации, email, IP/MAC-адреса,
 * идентификаторы устройств и пользовательские пути до сохранения или отправки отчёта.
 */
public final class DiagSanitizer {

    private static final Pattern YANDEX_TOKEN_Y0 = Pattern.compile("y0(?:_|%5[fF])[A-Za-z0-9_%-]{10,}");
    private static final Pattern YANDEX_TOKEN_AQAD = Pattern.compile("AQAD[A-Za-z0-9_-]{8,}");
    private static final Pattern AUTH_HEADER = Pattern.compile(
            "(?i)\\b(Authorization|Auth-Token|X-Auth-Token|X-OAuth-Token|X-Yandex-Token|X-Ya-User-Ticket|X-Session-Id|Session-Id)\\b\\s*[:=]\\s*(?:(?:Bearer|OAuth|Basic)\\s+)?[^\\s\\r\\n,;]+");
    private static final Pattern BEARER_SCHEME = Pattern.compile(
            "(?i)\\b(Bearer|OAuth)\\s+[^\\s\\r\\n,;]+");
    private static final Pattern COOKIE_HEADER = Pattern.compile(
            "(?i)\\b(Cookie|Set-Cookie)\\b\\s*[:=]\\s*[^\\r\\n]+");
    private static final Pattern QUERY_SECRET = Pattern.compile(
            "(?i)\\b(access_token|refresh_token|oauth_token|auth_token|x_auth_token|token|password|passwd|secret|client_secret|cookie|session_id|sessionid|sid|csrf_token|yandexuid|user_login|uid|login|email)\\s*(?:=|%3[dD])\\s*[^&\\s,;\"']+");
    private static final Pattern JSON_SECRET = Pattern.compile(
            "(?i)\"(access_token|refresh_token|oauth_token|auth_token|x_auth_token|token|password|passwd|secret|client_secret|cookie|session_id|sessionid|sid|csrf_token|yandexuid|user_login|uid|login|email)\"\\s*:\\s*(?:\"[^\"]*\"|[0-9]+)");
    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern PHONE_PATTERN = Pattern.compile(
            "(?<!\\d)(?:\\+\\d[\\s()-]*(?:\\d[\\s()-]*){8,14}|(?:\\+7|8)[\\s()-]*(?:\\d[\\s()-]*){10})(?!\\d)");
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b");
    private static final Pattern IPV6_PATTERN = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_:])(?:(?:[0-9A-F]{1,4}:){3,7}[0-9A-F]{1,4}|(?:[0-9A-F]{1,4}:){1,7}:|(?:[0-9A-F]{1,4}:){1,6}:[0-9A-F]{1,4}|(?:[0-9A-F]{1,4}:){1,5}(?::[0-9A-F]{1,4}){1,2}|(?:[0-9A-F]{1,4}:){1,4}(?::[0-9A-F]{1,4}){1,3}|(?:[0-9A-F]{1,4}:){1,3}(?::[0-9A-F]{1,4}){1,4}|(?:[0-9A-F]{1,4}:){1,2}(?::[0-9A-F]{1,4}){1,5}|[0-9A-F]{1,4}:(?::[0-9A-F]{1,4}){1,6}|:(?::[0-9A-F]{1,4}){1,7})(?![A-Za-z0-9_:])");
    private static final Pattern MAC_PATTERN = Pattern.compile(
            "\\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\\b");
    private static final Pattern DEVICE_ID_KV = Pattern.compile(
            "(?i)\\b(android_id|serial|ro\\.serialno|imei|imsi|hardware_id)\\b\\s*[:=]\\s*[A-Za-z0-9._-]+");
    private static final Pattern USER_PATH_PATTERN = Pattern.compile(
            "(?i)/(users|home)/[^/\\s]+");
    private static final Pattern CACHED_BOOK_PATH_PATTERN = Pattern.compile(
            "(?i)/(?:files|cache)/cached_books/[^\\s\"'<>]+");
    private static final Pattern SDCARD_BOOK_PATH_PATTERN = Pattern.compile(
            "(?i)/(?:sdcard|storage/(?:emulated/\\d+|[A-Za-z0-9-]+)|mnt/[^/\\s]+)/[^\\r\\n\"'<>]+?\\.(?:fb2\\.zip|epub|fb2|pdf|txt|mobi|djvu|zip)");

    private DiagSanitizer() {}

    /**
     * Полностью очищает строку от персональных данных, токенов и идентификаторов устройства.
     */
    public static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String s = raw;
        s = YANDEX_TOKEN_Y0.matcher(s).replaceAll("<TOKEN>");
        s = YANDEX_TOKEN_AQAD.matcher(s).replaceAll("<TOKEN>");
        s = JSON_SECRET.matcher(s).replaceAll("\"$1\":\"<REDACTED>\"");
        s = QUERY_SECRET.matcher(s).replaceAll("$1=<REDACTED>");
        s = AUTH_HEADER.matcher(s).replaceAll("$1: <REDACTED>");
        s = BEARER_SCHEME.matcher(s).replaceAll("$1 <REDACTED>");
        s = COOKIE_HEADER.matcher(s).replaceAll("$1: <REDACTED>");
        s = EMAIL_PATTERN.matcher(s).replaceAll("<EMAIL>");
        s = PHONE_PATTERN.matcher(s).replaceAll("<PHONE>");
        s = MAC_PATTERN.matcher(s).replaceAll("<MAC>");
        s = IPV6_PATTERN.matcher(s).replaceAll("<IPv6>");
        s = IPV4_PATTERN.matcher(s).replaceAll("<IP>");
        s = DEVICE_ID_KV.matcher(s).replaceAll("$1=<REDACTED>");
        s = USER_PATH_PATTERN.matcher(s).replaceAll("/$1/<USER>");
        s = CACHED_BOOK_PATH_PATTERN.matcher(s).replaceAll("/cached_books/<REDACTED>");
        s = SDCARD_BOOK_PATH_PATTERN.matcher(s).replaceAll("/<STORAGE>/<FILE>");
        return s;
    }

    /**
     * Обрезает строку до безопасного максимума символов.
     */
    public static String capLength(String value, int maxChars) {
        if (value == null) return "";
        if (maxChars <= 0 || value.length() <= maxChars) return value;
        return value.substring(0, maxChars) + "...[truncated]";
    }

    /**
     * Выделяет первую информативную строку исключения для краткой технической сводки.
     */
    public static String extractFirstExceptionLine(String crashText) {
        if (crashText == null || crashText.trim().isEmpty()) {
            return "Неизвестная ошибка запуска";
        }
        String sanitized = sanitize(crashText);
        String[] lines = sanitized.split("\\r?\\n");
        String firstException = "";
        String firstAtFrame = "";
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i] != null ? lines[i].trim() : "";
            if (line.isEmpty() || line.startsWith("Device:") || line.startsWith("Android:")
                    || line.startsWith("App:") || line.startsWith("Heap:") || line.startsWith("---")) {
                continue;
            }
            if (firstException.isEmpty() && (line.contains("Exception") || line.contains("Error") || line.startsWith("java.") || line.startsWith("android."))) {
                firstException = line;
                int colon = firstException.indexOf(':');
                String shortClass = colon > 0 ? firstException.substring(0, colon) : firstException;
                int lastDot = shortClass.lastIndexOf('.');
                if (lastDot >= 0 && lastDot + 1 < shortClass.length()) {
                    shortClass = shortClass.substring(lastDot + 1);
                }
                firstException = shortClass;
            } else if (firstAtFrame.isEmpty() && line.startsWith("at com.onyx.yandexbooks.")) {
                int lp = line.lastIndexOf('(');
                int rp = line.lastIndexOf(')');
                if (lp >= 0 && rp > lp + 1) {
                    firstAtFrame = line.substring(lp + 1, rp);
                }
            }
            if (!firstException.isEmpty() && !firstAtFrame.isEmpty()) {
                break;
            }
        }
        if (firstException.isEmpty()) {
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i] != null ? lines[i].trim() : "";
                if (!line.isEmpty() && !line.startsWith("Device:") && !line.startsWith("Android:") && !line.startsWith("App:")) {
                    firstException = line;
                    break;
                }
            }
        }
        if (firstException.isEmpty()) {
            return "Необработанное исключение";
        }
        String combined = firstAtFrame.isEmpty()
                ? firstException
                : String.format(Locale.US, "%s (%s)", firstException, firstAtFrame);
        return capLength(combined, 110);
    }
}
