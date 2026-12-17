package com.onyx.yandexbooks.core.diag;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.DisplayMetrics;

import com.onyx.yandexbooks.core.network.SecurityProvider;
import com.onyx.yandexbooks.core.storage.AppSettings;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;

import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.Locale;

/**
 * Формирует анонимный пакет технической диагностики для отправки разработчику
 * или сохранения в локальный файл при отсутствии сети.
 */
public final class BugReportPayload {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_DIAG_LOG_UTF8_BYTES = 36 * 1024;
    private static final int MAX_COMMENT_CHARS = 1500;
    private static final java.nio.charset.Charset UTF_8 = java.nio.charset.Charset.forName("UTF-8");

    public final String reportId;
    public final String category;
    public final String comment;
    public final String appVersion;
    public final int versionCode;
    public final String device;
    public final String androidVersion;
    public final int apiLevel;
    public final String previewLine1;
    public final String previewLine2;
    public final String diagLog;
    public final boolean hasCrash;

    private BugReportPayload(String reportId, String category, String comment,
                             String appVersion, int versionCode, String device,
                             String androidVersion, int apiLevel,
                             String previewLine1, String previewLine2,
                             String diagLog, boolean hasCrash) {
        this.reportId = reportId;
        this.category = category;
        this.comment = comment;
        this.appVersion = appVersion;
        this.versionCode = versionCode;
        this.device = device;
        this.androidVersion = androidVersion;
        this.apiLevel = apiLevel;
        this.previewLine1 = previewLine1;
        this.previewLine2 = previewLine2;
        this.diagLog = diagLog;
        this.hasCrash = hasCrash;
    }

    public static String generateReportId() {
        int val = RANDOM.nextInt(0x1000000);
        return String.format(Locale.US, "#RPT-%06X", val);
    }

    public static BugReportPayload collect(Context context, String category, String rawComment) {
        String id = generateReportId();
        String safeCategory = (category != null && !category.trim().isEmpty())
                ? DiagSanitizer.capLength(DiagSanitizer.sanitize(category.trim()), 80)
                : "Вылет / зависание";
        String safeComment = DiagSanitizer.capLength(
                DiagSanitizer.sanitize(rawComment != null ? rawComment.trim() : ""),
                MAX_COMMENT_CHARS);

        String manufacturer = safeStr(Build.MANUFACTURER);
        String model = safeStr(Build.MODEL);
        String deviceName = safeStr(Build.DEVICE);
        String cpuAbi = safeStr(Build.CPU_ABI);
        String deviceLabel = DiagSanitizer.sanitize(manufacturer + " " + model + " (" + deviceName + ", " + cpuAbi + ")");

        String androidRelease = safeStr(Build.VERSION.RELEASE);
        int sdkInt = Build.VERSION.SDK_INT;
        String androidSummary = androidRelease + " (API " + sdkInt + ")";

        String verName = "2.1.0";
        int verCode = 78;
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            if (pi != null) {
                if (pi.versionName != null && !pi.versionName.trim().isEmpty()) {
                    verName = pi.versionName.trim();
                }
                verCode = pi.versionCode;
            }
        } catch (Throwable ignored) {}
        String appVersionStr = "v" + verName + " (build " + verCode + ")";

        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        int screenW = dm != null ? dm.widthPixels : 0;
        int screenH = dm != null ? dm.heightPixels : 0;
        float density = dm != null ? dm.density : 1.0f;

        AppSettings settings = new AppSettings(context);
        int uiScalePct = Math.round(settings.getUiScale() * 100f);
        String readerMode = settings.getReaderMode();
        boolean useEpubFonts = settings.isUseEpubFonts();
        String tapZone = settings.getTapZoneMode();
        boolean fullscreen = settings.isFullscreenReader();
        boolean bionic = settings.isBionicReading();
        int epdInterval = settings.getEpdFullRefreshInterval();

        boolean conscryptOk = SecurityProvider.isModernTlsAvailable();

        Runtime rt = Runtime.getRuntime();
        long usedMb = Math.max(0L, (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L));
        long maxMb = Math.max(1L, rt.maxMemory() / (1024L * 1024L));

        int cReading = 0, cToRead = 0, cDone = 0, cUser = 0, qSize = 0;
        try {
            DatabaseHelper db = DatabaseHelper.getInstance(context);
            cReading = db.getBooksCountByShelf("reading");
            cToRead = db.getBooksCountByShelf("to_read");
            cDone = db.getBooksCountByShelf("done");
            cUser = db.getBooksCountByShelf("user_books");
            qSize = db.getPendingSyncQueue().size();
        } catch (Throwable ignored) {}

        String pendingCrash = CrashHandler.readPendingCrash(context);
        boolean hasCrash = !pendingCrash.trim().isEmpty();

        StringBuilder diag = new StringBuilder();
        diag.append("ID: ").append(id).append('\n');
        diag.append("Категория: ").append(safeCategory).append('\n');
        diag.append("Устройство: ").append(deviceLabel).append('\n');
        diag.append(String.format(Locale.US, "Система: Android %s · %dx%d · density %.2f · масштаб %d%%\n",
                androidSummary, screenW, screenH, density, uiScalePct));
        diag.append("Приложение: ").append(appVersionStr)
                .append(" · Conscrypt TLS: ").append(conscryptOk ? "OK" : "SystemFallback").append('\n');
        diag.append(String.format(Locale.US, "Память: %d / %d MB · Полки: %d/%d/%d/%d · Очередь: %d\n",
                usedMb, maxMb, cReading, cToRead, cDone, cUser, qSize));
        diag.append("Настройки: режим=").append(readerMode)
                .append(", epubFonts=").append(useEpubFonts)
                .append(", tapZones=").append(tapZone)
                .append(", fullscreen=").append(fullscreen)
                .append(", bionic=").append(bionic)
                .append(", epdRefresh=").append(epdInterval).append('\n');

        if (!safeComment.isEmpty()) {
            diag.append("Комментарий: ").append(safeComment).append('\n');
        }
        if (hasCrash) {
            diag.append("\n=== LAST CRASH ===\n").append(pendingCrash).append('\n');
        }
        diag.append("\n=== RING LOG ===\n").append(DiagLogger.dumpFormatted());

        String finalDiag = capUtf8Bytes(DiagSanitizer.sanitize(diag.toString()), MAX_DIAG_LOG_UTF8_BYTES);
        String line1 = DiagSanitizer.sanitize(manufacturer + " " + model + " · Android " + androidSummary);
        String line2 = String.format(Locale.US, "Lite v%s · RAM %d/%d MB · %s",
                verName, usedMb, maxMb, hasCrash ? "Лог сбоя" : "Лог работы");

        return new BugReportPayload(
                id,
                capUtf8Bytes(safeCategory, 64),
                capUtf8Bytes(safeComment, 2000),
                capUtf8Bytes(appVersionStr, 64),
                verCode,
                capUtf8Bytes(deviceLabel, 120),
                capUtf8Bytes(androidSummary, 64),
                sdkInt,
                line1,
                line2,
                finalDiag,
                hasCrash
        );
    }

    public static String capUtf8Bytes(String value, int maxBytes) {
        if (value == null) return "";
        if (maxBytes <= 0) return "";
        byte[] utf8 = value.getBytes(UTF_8);
        if (utf8.length <= maxBytes) return value;
        String suffix = "...[truncated]";
        byte[] sfxBytes = suffix.getBytes(UTF_8);
        int limit = Math.max(0, maxBytes - sfxBytes.length);
        while (limit > 0 && (utf8[limit] & 0xC0) == 0x80) {
            limit--;
        }
        return new String(utf8, 0, limit, UTF_8) + suffix;
    }

    public JSONObject toJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("reportId", reportId);
            obj.put("category", category);
            obj.put("comment", comment);
            obj.put("appVersion", appVersion);
            obj.put("device", device);
            obj.put("android", androidVersion);
            obj.put("diagLog", diagLog);
        } catch (Exception ignored) {}
        return obj;
    }

    private static String safeStr(String s) {
        return (s != null && !s.trim().isEmpty()) ? s.trim() : "unknown";
    }
}
