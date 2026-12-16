package com.onyx.yandexbooks.core.update;

import android.app.Activity;
import android.app.Dialog;
import android.app.DownloadManager;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.onyx.yandexbooks.R;
import com.onyx.yandexbooks.core.eink.EinkScrollView;
import com.onyx.yandexbooks.core.eink.EpdController;
import com.onyx.yandexbooks.core.network.HttpClientFactory;
import com.onyx.yandexbooks.core.ui.EinkNotice;

import org.jspecify.annotations.Nullable;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Менеджер бесшовного обновления приложения (OTA Self-Update) с GitHub Releases.
 * Позволяет проверять наличие новых версий, скачивать релизный APK и запускать
 * установку без потери сессии, сохраненных книг и прогресса чтения.
 */
public class AppUpdateManager {

    private static final String TAG = "AppUpdateManager";
    private static final String INTERNAL_UPDATE_PREFS = "onyx_update_internal";
    private static final String PREF_PENDING_DOWNGRADE_APK = "pending_downgrade_apk";
    private static final String PREF_PENDING_DOWNGRADE_VER = "pending_downgrade_ver";
    private static final String PREF_PENDING_DOWNGRADE_TS = "pending_downgrade_ts";
    private static final long PENDING_DOWNGRADE_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final String GITHUB_RELEASES_LIST_URL =
            "https://api.github.com/repos/litvaerickson-spec/onyx-yandex-books/releases?per_page=50";
    private static final String GITHUB_RAW_VERSION_URL =
            "https://raw.githubusercontent.com/litvaerickson-spec/onyx-yandex-books/main/version.json";
    private static final String GITHUB_LATEST_RELEASE_URL =
            "https://api.github.com/repos/litvaerickson-spec/onyx-yandex-books/releases/latest";

    private static @Nullable AppUpdateManager instance;
    private final ExecutorService checkExecutor = com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().updateCheck();
    private final ExecutorService downloadExecutor = com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().updateDownload();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile java.lang.ref.@Nullable WeakReference<Dialog> activeModalDialogRef = null;

    private void registerActiveModal(@Nullable Dialog dialog) {
        activeModalDialogRef = dialog != null ? new java.lang.ref.WeakReference<Dialog>(dialog) : null;
    }

    public boolean hasActiveDialog() {
        java.lang.ref.WeakReference<Dialog> ref = activeModalDialogRef;
        Dialog d = ref != null ? ref.get() : null;
        return d != null && d.isShowing();
    }

    private static boolean isActivityAlive(Activity activity) {
        if (activity == null || activity.isFinishing()) return false;
        if (android.os.Build.VERSION.SDK_INT >= 17 && activity.isDestroyed()) return false;
        return true;
    }

    private static boolean isValidApkArchive(File apkFile) {
        if (apkFile == null || !apkFile.exists() || apkFile.length() < 1024L) {
            return false;
        }
        java.util.zip.ZipFile zip = null;
        try {
            zip = new java.util.zip.ZipFile(apkFile);
            return zip.getEntry("AndroidManifest.xml") != null;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (zip != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(zip);
            }
        }
    }

    public static class ReleaseInfo {
        public String tagName = "";       // e.g. "v1.3.0"
        public String versionName = "";   // e.g. "1.3.0"
        public String title = "";         // e.g. "v1.3.0 - ..."
        public String body = "";          // Release notes / changelog
        public String apkDownloadUrl = "";// Direct download URL
        public String apkFileName = "";   // e.g. "yandex-books-lite-v1.3.0.apk"
        public long apkSize;         // bytes
        public String expectedSha256 = "";// optional SHA-256 hex digest from release/version.json
        public boolean prerelease;   // true для тестовых сборок (pre-release / beta / alpha / rc)
    }

    public static String sanitizeApkFileName(String rawName, String fallbackTag) {
        String name = rawName != null ? new File(rawName.trim()).getName() : "";
        name = name.replaceAll("[^A-Za-z0-9._() -]", "-").trim();
        while (name.startsWith(".")) {
            name = name.substring(1);
        }
        if (name.isEmpty() || name.contains("..")) {
            String safeTag = (fallbackTag != null && !fallbackTag.trim().isEmpty())
                    ? fallbackTag.trim().replaceAll("[^A-Za-z0-9._-]", "-")
                    : "update";
            name = "yandex-books-lite-" + safeTag + ".apk";
        }
        if (!name.toLowerCase(java.util.Locale.US).endsWith(".apk")) {
            name = name + ".apk";
        }
        return name;
    }

    public static boolean isTrustedReleaseDownloadUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        try {
            Uri uri = Uri.parse(url.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            String host = uri.getHost();
            if (host == null) return false;
            String lower = host.toLowerCase(java.util.Locale.US);
            return lower.equals("github.com")
                    || lower.endsWith(".github.com")
                    || lower.equals("githubusercontent.com")
                    || lower.endsWith(".githubusercontent.com");
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String extractSha256FromText(@Nullable String text) {
        if (text == null || text.isEmpty()) return "";
        java.util.regex.Matcher labeled = java.util.regex.Pattern
                .compile("(?i)\\bsha-?256[^a-f0-9\\r\\n]{0,24}\\b([a-f0-9]{64})\\b")
                .matcher(text);
        if (labeled.find()) {
            return labeled.group(1).toLowerCase(java.util.Locale.US);
        }
        java.util.regex.Matcher standalone = java.util.regex.Pattern
                .compile("(?im)^\\s*([a-f0-9]{64})(?:\\s+\\*?\\S+\\.apk)?\\s*$")
                .matcher(text);
        if (standalone.find()) {
            return standalone.group(1).toLowerCase(java.util.Locale.US);
        }
        return "";
    }

    private static String computeFileSha256(File file) {
        if (file == null || !file.exists()) return "";
        java.io.InputStream fis = null;
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            fis = new java.io.FileInputStream(file);
            byte[] buf = new byte[8192];
            int r;
            while ((r = fis.read(buf)) != -1) {
                md.update(buf, 0, r);
            }
            byte[] dig = md.digest();
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) {
                sb.append(String.format(java.util.Locale.US, "%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (fis != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(fis);
            }
        }
    }

    @SuppressWarnings("deprecation")
    public static boolean verifyApkSignatureAndPackage(Context context, File apkFile) {
        if (context == null || apkFile == null || !apkFile.exists()) return false;
        try {
            android.content.pm.PackageManager pm = context.getPackageManager();
            PackageInfo archiveInfo = pm.getPackageArchiveInfo(
                    apkFile.getAbsolutePath(),
                    android.content.pm.PackageManager.GET_SIGNATURES);
            if (archiveInfo == null || !context.getPackageName().equals(archiveInfo.packageName)) {
                return false;
            }
            PackageInfo installedInfo = pm.getPackageInfo(
                    context.getPackageName(),
                    android.content.pm.PackageManager.GET_SIGNATURES);
            if (installedInfo != null && installedInfo.signatures != null && installedInfo.signatures.length > 0) {
                if (archiveInfo.signatures == null || archiveInfo.signatures.length == 0) {
                    return false;
                }
                java.util.Set<android.content.pm.Signature> instSet = new java.util.HashSet<android.content.pm.Signature>();
                for (android.content.pm.Signature s : installedInfo.signatures) {
                    if (s != null) instSet.add(s);
                }
                java.util.Set<android.content.pm.Signature> archSet = new java.util.HashSet<android.content.pm.Signature>();
                for (android.content.pm.Signature s : archiveInfo.signatures) {
                    if (s != null) archSet.add(s);
                }
                return !instSet.isEmpty() && instSet.equals(archSet);
            }
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "APK signature check failed: " + t.getMessage());
            return false;
        }
    }

    public static @Nullable String verifyDownloadedApkSecurity(@Nullable Context context, @Nullable File apkFile, @Nullable String expectedSha256) {
        if (apkFile == null || !isValidApkArchive(apkFile)) {
            return "Загруженный файл поврежден и не является корректным APK";
        }
        if (expectedSha256 != null && !expectedSha256.trim().isEmpty()) {
            String actualSha = computeFileSha256(apkFile);
            if (actualSha.isEmpty() || !actualSha.equalsIgnoreCase(expectedSha256.trim())) {
                return "Контрольная сумма SHA-256 загруженного APK не совпадает";
            }
        }
        if (context != null && !verifyApkSignatureAndPackage(context.getApplicationContext(), apkFile)) {
            return "Пакет или цифровая подпись загруженного APK не совпадает с приложением";
        }
        return null;
    }

    public static boolean isPrereleaseTag(String tag) {
        if (TextUtils.isEmpty(tag)) return false;
        String lower = tag.trim().toLowerCase(java.util.Locale.US);
        return lower.matches(".*-(alpha|beta|rc|pre|dev|preview)([0-9._-]*)?$");
    }

    public interface UpdateCheckCallback {
        void onResult(boolean updateAvailable, @Nullable ReleaseInfo release, String message);
    }

    private AppUpdateManager() {}

    public static synchronized AppUpdateManager getInstance() {
        if (instance == null) {
            instance = new AppUpdateManager();
        }
        return instance;
    }

    public String getCurrentVersionName(Context context) {
        try {
            PackageInfo pInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return pInfo.versionName;
        } catch (Exception e) {
            return "1.2.9";
        }
    }

    /**
     * Сравнение семантических версий (SemVer) с поддержкой pre-release суффиксов (-beta, -rc).
     * Возвращает true, если версия latestTag новее, чем currentVersion.
     * Правило SemVer: 1.6.1 > 1.6.1-beta > 1.6.0.
     */
    public static boolean isVersionNewer(String latestTag, String currentVersion) {
        if (latestTag == null || currentVersion == null) return false;
        String l = latestTag.trim().replaceAll("^[vV]", "");
        String c = currentVersion.trim().replaceAll("^[vV]", "");
        int lPlus = l.indexOf('+');
        if (lPlus >= 0) l = l.substring(0, lPlus);
        int cPlus = c.indexOf('+');
        if (cPlus >= 0) c = c.substring(0, cPlus);
        if (l.equalsIgnoreCase(c)) return false;

        int lDash = l.indexOf('-');
        int cDash = c.indexOf('-');
        String lBase = lDash >= 0 ? l.substring(0, lDash) : l;
        String cBase = cDash >= 0 ? c.substring(0, cDash) : c;
        String lPre = lDash >= 0 ? l.substring(lDash + 1) : "";
        String cPre = cDash >= 0 ? c.substring(cDash + 1) : "";

        String[] lParts = lBase.split("\\.");
        String[] cParts = cBase.split("\\.");
        int max = Math.max(lParts.length, cParts.length);
        for (int i = 0; i < max; i++) {
            int lVal = parseIntSafe(i < lParts.length ? lParts[i] : "0");
            int cVal = parseIntSafe(i < cParts.length ? cParts[i] : "0");
            if (lVal > cVal) return true;
            if (lVal < cVal) return false;
        }

        // Базовые версии равны: стабильный релиз (без суффикса) всегда новее pre-release (SemVer 2.0.0)
        boolean lHasPre = !lPre.isEmpty();
        boolean cHasPre = !cPre.isEmpty();
        if (!lHasPre && cHasPre) return true;
        if (lHasPre && !cHasPre) return false;
        if (lHasPre && cHasPre) {
            String[] lPreIds = lPre.split("\\.");
            String[] cPreIds = cPre.split("\\.");
            int minPre = Math.min(lPreIds.length, cPreIds.length);
            for (int i = 0; i < minPre; i++) {
                String li = lPreIds[i];
                String ci = cPreIds[i];
                if (li.equalsIgnoreCase(ci)) continue;
                boolean lNum = isAsciiDigits(li);
                boolean cNum = isAsciiDigits(ci);
                if (lNum && cNum) {
                    int lv = parseIntSafe(li);
                    int cv = parseIntSafe(ci);
                    if (lv != cv) return lv > cv;
                } else if (lNum != cNum) {
                    return !lNum; // по SemVer нечисловые идентификаторы старше числовых
                } else {
                    int cmp = compareAlnumIdentifier(li, ci);
                    if (cmp != 0) return cmp > 0;
                }
            }
            return lPreIds.length > cPreIds.length;
        }
        return false;
    }

    private static int compareAlnumIdentifier(String a, String b) {
        int ia = 0, ib = 0;
        while (ia < a.length() && ib < b.length()) {
            char ca = Character.toLowerCase(a.charAt(ia));
            char cb = Character.toLowerCase(b.charAt(ib));
            boolean da = ca >= '0' && ca <= '9';
            boolean db = cb >= '0' && cb <= '9';
            if (da && db) {
                int sa = ia;
                while (ia < a.length() && a.charAt(ia) >= '0' && a.charAt(ia) <= '9') ia++;
                int sb = ib;
                while (ib < b.length() && b.charAt(ib) >= '0' && b.charAt(ib) <= '9') ib++;
                int va = parseIntSafe(a.substring(sa, ia));
                int vb = parseIntSafe(b.substring(sb, ib));
                if (va != vb) return va > vb ? 1 : -1;
            } else {
                if (ca != cb) return ca > cb ? 1 : -1;
                ia++;
                ib++;
            }
        }
        return a.length() == b.length() ? 0 : (a.length() > b.length() ? 1 : -1);
    }

    private static boolean isAsciiDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    private static int parseIntSafe(String part) {
        if (part == null) return 0;
        String trimmed = part.trim();
        int i = 0;
        while (i < trimmed.length() && trimmed.charAt(i) >= '0' && trimmed.charAt(i) <= '9') {
            i++;
        }
        if (i == 0) return 0;
        try {
            long val = Long.parseLong(trimmed.substring(0, i));
            return val > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) val;
        } catch (Exception ignored) {
            return Integer.MAX_VALUE;
        }
    }

    /**
     * Парсит объект релиза из JSON (поддерживает формат GitHub API Releases, а также статический version.json).
     * Возвращает null, если релиз является черновиком или не содержит валидного APK файла.
     */
    public static @Nullable ReleaseInfo parseReleaseFromJson(@Nullable JSONObject json) {
        if (json == null) return null;
        if (json.optBoolean("draft", false)) return null;

        ReleaseInfo release = new ReleaseInfo();
        release.tagName = json.optString("tag_name", "");
        if (TextUtils.isEmpty(release.tagName)) {
            release.tagName = json.optString("tagName", "");
        }
        if (TextUtils.isEmpty(release.tagName)) return null;

        release.versionName = release.tagName.replaceAll("^[vV]", "");
        release.title = json.optString("name", release.tagName);
        if (TextUtils.isEmpty(release.title)) {
            release.title = json.optString("title", release.tagName);
        }
        release.body = json.optString("body", "");
        if (TextUtils.isEmpty(release.body)) {
            release.body = json.optString("changelog", "");
        }
        release.prerelease = json.optBoolean("prerelease", false) || isPrereleaseTag(release.tagName);

        // 1. Проверяем прямые поля (например, из version.json)
        String directApkUrl = json.optString("apkUrl", "");
        if (!TextUtils.isEmpty(directApkUrl)) {
            release.apkDownloadUrl = directApkUrl;
            release.apkFileName = sanitizeApkFileName(
                    json.optString("apkFileName", "yandex-books-lite-" + release.tagName + ".apk"),
                    release.tagName);
            release.apkSize = json.optLong("apkSize", 0);
            String sha = json.optString("sha256", "");
            if (TextUtils.isEmpty(sha)) sha = json.optString("apkSha256", "");
            if (TextUtils.isEmpty(sha)) sha = extractSha256FromText(release.body);
            release.expectedSha256 = sha;
            return release;
        }

        // 2. Проверяем массив assets (GitHub Releases API)
        JSONArray assets = json.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) continue;
                String assetName = asset.optString("name", "");
                if (assetName.endsWith(".apk")) {
                    release.apkDownloadUrl = asset.optString("browser_download_url", "");
                    release.apkFileName = sanitizeApkFileName(assetName, release.tagName);
                    release.apkSize = asset.optLong("size", 0);
                    String sha = asset.optString("sha256", "");
                    if (TextUtils.isEmpty(sha)) sha = extractSha256FromText(release.body);
                    release.expectedSha256 = sha;
                    break;
                }
            }
        }

        if (TextUtils.isEmpty(release.apkDownloadUrl)) {
            return null;
        }
        return release;
    }

    /**
     * Выбирает самую свежую версию из массива релизов GitHub API с учётом флага includePrereleases.
     * Если includePrereleases == false, тестовые сборки (prerelease == true или тег -beta/-alpha/-rc) пропускаются.
     */
    public static @Nullable ReleaseInfo selectLatestReleaseFromList(@Nullable JSONArray array, boolean includePrereleases) {
        if (array == null) return null;
        ReleaseInfo foundRelease = null;
        for (int i = 0; i < array.length(); i++) {
            JSONObject relObj = array.optJSONObject(i);
            ReleaseInfo rel = parseReleaseFromJson(relObj);
            if (rel == null) continue;
            if (!includePrereleases && rel.prerelease) continue;
            if (foundRelease == null || isVersionNewer(rel.tagName, foundRelease.tagName)) {
                foundRelease = rel;
            }
        }
        return foundRelease;
    }

    /**
     * Мульти-стратегический запрос последней версии с GitHub с учётом настройки пользователя:
     * получать ли тестовые версии (pre-release).
     */
    public void fetchLatestRelease(final Context context, final UpdateCheckCallback callback) {
        boolean includePrereleases = context != null
                && new com.onyx.yandexbooks.core.storage.AppSettings(context).isIncludePrereleasesEnabled();
        fetchLatestRelease(context, includePrereleases, callback);
    }

    /**
     * Мульти-стратегический запрос последней версии с GitHub.
     * 1) Сначала запрашивает список релизов (для стабильного канала берёт только release, при opt-in — и pre-release).
     * 2) В случае сбоя или лимитов обращается к CDN version.json на raw.githubusercontent.com.
     * 3) В крайнем случае делает fallback на /releases/latest.
     */
    public void fetchLatestRelease(final Context context, final boolean includePrereleases, final UpdateCheckCallback callback) {
        checkExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (context != null && !com.onyx.yandexbooks.core.sync.SyncOrchestrator.isNetworkConnected(context)) {
                    postResult(callback, false, null, "Не удалось проверить обновления: нет подключения к интернету");
                    return;
                }
                ReleaseInfo foundRelease = null;
                String lastError = null;
                boolean anyHttp200 = false;
                OkHttpClient client = HttpClientFactory.getClient();
                String currentVer = getInstance().getCurrentVersionName(context);

                // Стратегия 1: GitHub Releases List
                Response response1 = null;
                try {
                    Request request = new Request.Builder()
                            .url(GITHUB_RELEASES_LIST_URL)
                            .header("User-Agent", "OnyxYandexBooks-App/" + currentVer)
                            .header("Accept", "application/vnd.github.v3+json")
                            .header("Cache-Control", "no-cache")
                            .build();

                    response1 = client.newCall(request).execute();
                    if (response1.isSuccessful() && response1.body() != null) {
                        anyHttp200 = true;
                        String jsonStr = response1.body().string();
                        JSONArray array = new JSONArray(jsonStr);
                        foundRelease = selectLatestReleaseFromList(array, includePrereleases);
                    } else {
                        lastError = "GitHub API: HTTP " + (response1 != null ? response1.code() : "null");
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Releases list fetch failed, falling back to version.json / latest", e);
                    lastError = e.getMessage();
                    if (context != null && !com.onyx.yandexbooks.core.sync.SyncOrchestrator.isNetworkConnected(context)) {
                        postResult(callback, false, null, "Не удалось проверить обновления: нет подключения к интернету");
                        return;
                    }
                } finally {
                    if (response1 != null) {
                        com.onyx.yandexbooks.core.util.IoQuietly.close(response1);
                    }
                }

                // Стратегия 2: Запрашиваем version.json на raw.githubusercontent.com для актуализации конфигурации
                // (reportUrl / supportUrl / expectedSha256) и fallback-метаданных релиза.
                Response response2 = null;
                try {
                    Request request = new Request.Builder()
                            .url(GITHUB_RAW_VERSION_URL)
                            .header("User-Agent", "OnyxYandexBooks-App/" + currentVer)
                            .header("Cache-Control", "no-cache")
                            .build();
                    response2 = client.newCall(request).execute();
                    if (response2.isSuccessful() && response2.body() != null) {
                        anyHttp200 = true;
                        String jsonStr = response2.body().string();
                        JSONObject json = new JSONObject(jsonStr);
                        syncRemoteConfigFromVersionJson(context, json);
                        ReleaseInfo candidate = parseReleaseFromJson(json);
                        if (foundRelease == null) {
                            if (candidate != null && (includePrereleases || !candidate.prerelease)) {
                                foundRelease = candidate;
                            }
                        } else if (candidate != null && TextUtils.isEmpty(foundRelease.expectedSha256)
                                && !TextUtils.isEmpty(candidate.expectedSha256)
                                && foundRelease.versionName != null
                                && foundRelease.versionName.equalsIgnoreCase(candidate.versionName)) {
                            foundRelease.expectedSha256 = candidate.expectedSha256;
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Raw version.json fetch failed", e);
                    if (lastError == null) {
                        lastError = e.getMessage();
                    }
                } finally {
                    if (response2 != null) {
                        com.onyx.yandexbooks.core.util.IoQuietly.close(response2);
                    }
                }

                // Стратегия 3: Fallback на /releases/latest
                if (foundRelease == null
                        && (context == null || com.onyx.yandexbooks.core.sync.SyncOrchestrator.isNetworkConnected(context))) {
                    Response response3 = null;
                    try {
                        Request request = new Request.Builder()
                                .url(GITHUB_LATEST_RELEASE_URL)
                                .header("User-Agent", "OnyxYandexBooks-App/" + currentVer)
                                .header("Accept", "application/vnd.github.v3+json")
                                .header("Cache-Control", "no-cache")
                                .build();
                        response3 = client.newCall(request).execute();
                        if (response3.isSuccessful() && response3.body() != null) {
                            anyHttp200 = true;
                            String jsonStr = response3.body().string();
                            JSONObject json = new JSONObject(jsonStr);
                            ReleaseInfo candidate = parseReleaseFromJson(json);
                            if (candidate != null && (includePrereleases || !candidate.prerelease)) {
                                foundRelease = candidate;
                            }
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Releases latest fallback failed", e);
                    } finally {
                        if (response3 != null) {
                            com.onyx.yandexbooks.core.util.IoQuietly.close(response3);
                        }
                    }
                }

                if (foundRelease == null) {
                    if (anyHttp200) {
                        postResult(callback, false, null, "У вас последняя версия");
                        return;
                    }
                    if (context == null || com.onyx.yandexbooks.core.sync.SyncOrchestrator.isNetworkConnected(context)) {
                        com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Update check failed: " + (lastError != null ? lastError : "offline"));
                    }
                    postResult(callback, false, null, "Не удалось проверить обновления: " + (lastError != null ? lastError : "нет связи"));
                    return;
                }

                boolean isNewer = isVersionNewer(foundRelease.tagName, currentVer);
                postResult(callback, isNewer, foundRelease, isNewer ? "Доступно обновление" : "У вас последняя версия");
            }
        });
    }

    private static void syncRemoteConfigFromVersionJson(Context context, JSONObject json) {
        if (context == null || json == null) return;
        try {
            com.onyx.yandexbooks.core.storage.AppSettings settings =
                    new com.onyx.yandexbooks.core.storage.AppSettings(context);
            String reportUrl = json.optString("reportUrl", "").trim();
            if (com.onyx.yandexbooks.core.diag.BugReportClient.isValidReportUrl(reportUrl)) {
                settings.setReportUrl(reportUrl);
            }
            String supportUrl = json.optString("supportUrl", "").trim();
            if (com.onyx.yandexbooks.core.diag.BugReportClient.isValidSupportUrl(supportUrl)) {
                settings.setSupportUrl(supportUrl);
            }
        } catch (Throwable ignored) {}
    }

    private void postResult(final @Nullable UpdateCheckCallback callback, final boolean updateAvailable,
                            final @Nullable ReleaseInfo release, final String message) {
        if (callback == null) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                callback.onResult(updateAvailable, release, message);
            }
        });
    }

    /**
     * Очищает Markdown-разметку, блочные цитаты (>), хэштеги заголовков (#/##/###), теги [!WARNING]
     * и спецсимволы эмодзи из описания релиза в чистый читаемый текст (безопасно для JVM и E-Ink).
     */
    public static String cleanReleaseNotes(String raw) {
        java.util.List<MarkdownLine> lines = preprocessReleaseMarkdownLines(raw);
        if (lines.isEmpty()) {
            return "Улучшение стабильности, интерфейса и синхронизации.";
        }
        StringBuilder sb = new StringBuilder();
        for (MarkdownLine line : lines) {
            String plain = stripInlineBoldMarkers(line.text);
            if (sb.length() > 0 && !plain.isEmpty()) {
                sb.append("\n");
            }
            sb.append(plain);
        }
        String res = sb.toString().replaceAll("\n{3,}", "\n\n").trim();
        return res.isEmpty() ? "Улучшение стабильности, интерфейса и синхронизации." : res;
    }

    /**
     * Форматирует Markdown-описание релиза для E-Ink TextView с настоящим жирным начертанием
     * заголовков (#/##/###), предупреждений [!WARNING] и **выделений**, полностью убирая
     * сырые служебные символы Markdown.
     */
    public static CharSequence formatReleaseNotesRich(String raw) {
        try {
            java.util.List<MarkdownLine> lines = preprocessReleaseMarkdownLines(raw);
            if (lines.isEmpty()) {
                return "Улучшение стабильности, интерфейса и синхронизации.";
            }
            android.text.SpannableStringBuilder ssb = new android.text.SpannableStringBuilder();
            for (int i = 0; i < lines.size(); i++) {
                MarkdownLine ml = lines.get(i);
                if (ssb.length() > 0 && ml.text.isEmpty()) {
                    // Сохраняем единичный пустой абзац для читаемости
                    if (ssb.length() >= 2 && ssb.charAt(ssb.length() - 1) == '\n' && ssb.charAt(ssb.length() - 2) == '\n') {
                        continue;
                    }
                    ssb.append('\n');
                    continue;
                }
                if (ssb.length() > 0 && ssb.charAt(ssb.length() - 1) != '\n') {
                    ssb.append('\n');
                }
                int lineStart = ssb.length();
                appendBoldParsedLine(ssb, ml.text, ml.isHeading || ml.isWarning);
                int lineEnd = ssb.length();
                if (ml.isHeading && lineEnd > lineStart) {
                    ssb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), lineStart, lineEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    ssb.setSpan(new android.text.style.RelativeSizeSpan(1.14f), lineStart, lineEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else if (ml.isWarning && lineEnd > lineStart) {
                    ssb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), lineStart, lineEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
            while (ssb.length() > 0 && (ssb.charAt(ssb.length() - 1) == '\n' || ssb.charAt(ssb.length() - 1) == ' ')) {
                ssb.delete(ssb.length() - 1, ssb.length());
            }
            return ssb.length() == 0 ? "Улучшение стабильности, интерфейса и синхронизации." : ssb;
        } catch (Throwable ignored) {
            // Fallback для окружения без Android Framework (например, JVM unit-тесты)
            return cleanReleaseNotes(raw);
        }
    }

    private static final class MarkdownLine {
        final String text;
        final boolean isHeading;
        final boolean isWarning;
        MarkdownLine(String text, boolean isHeading, boolean isWarning) {
            this.text = text;
            this.isHeading = isHeading;
            this.isWarning = isWarning;
        }
    }

    private static java.util.List<MarkdownLine> preprocessReleaseMarkdownLines(String raw) {
        java.util.List<MarkdownLine> out = new java.util.ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;

        String normalized = raw.replace("\r\n", "\n").replace("\r", "\n");
        String[] rawLines = normalized.split("\n", -1);
        boolean inQuoteAlert = false;

        for (String rLine : rawLines) {
            String line = rLine.trim();
            boolean isQuoted = false;
            while (line.startsWith(">")) {
                isQuoted = true;
                line = line.substring(1).trim();
            }
            if (!isQuoted) {
                inQuoteAlert = false;
            }
            if (line.equalsIgnoreCase("[!WARNING]") || line.equalsIgnoreCase("[!IMPORTANT]")
                    || line.equalsIgnoreCase("[!CAUTION]") || line.equalsIgnoreCase("[!NOTE]")) {
                inQuoteAlert = true;
                continue;
            }
            // Убираем горизонтальные разделители --- / ***
            if (line.matches("^[-*_]{3,}$")) {
                if (!out.isEmpty() && !out.get(out.size() - 1).text.isEmpty()) {
                    out.add(new MarkdownLine("", false, false));
                }
                continue;
            }

            boolean isHeading = false;
            if (line.matches("^#{1,6}\\s+.*")) {
                isHeading = true;
                line = line.replaceFirst("^#{1,6}\\s+", "").trim();
            } else if (line.startsWith("#")) {
                isHeading = true;
                line = line.replaceFirst("^#+\\s*", "").trim();
            }

            // Очищаем ссылки [текст](url), inline `код`, маркеры списков и эмодзи
            line = line.replaceAll("\\[([^\\]]+)\\]\\([^\\)]+\\)", "$1");
            line = line.replaceAll("`([^`]+)`", "$1");
            line = line.replaceAll("\\\\([_*#\\[\\]()~`>-])", "$1");
            line = line.replaceAll("^[\\s]*[-*]\\s+", "• ");
            line = stripEmojiChars(line).trim();
            // Заменяем одиночные курсивные *слово* (после сохранения **bold**)
            line = replaceSingleAsteriskItalics(line);

            if (line.isEmpty()) {
                if (!out.isEmpty() && !out.get(out.size() - 1).text.isEmpty()) {
                    out.add(new MarkdownLine("", false, false));
                }
                continue;
            }
            if (isHeading && !out.isEmpty() && !out.get(out.size() - 1).text.isEmpty()) {
                out.add(new MarkdownLine("", false, false));
            }
            out.add(new MarkdownLine(line, isHeading, isQuoted || inQuoteAlert));
        }
        while (!out.isEmpty() && out.get(out.size() - 1).text.isEmpty()) {
            out.remove(out.size() - 1);
        }
        return out;
    }

    private static String stripEmojiChars(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        int len = s.length();
        while (i < len) {
            int cp = Character.codePointAt(s, i);
            i += Character.charCount(cp);
            if (cp == 0xFE0F || cp == 0x200D
                    || (cp >= 0x2600 && cp <= 0x27BF)
                    || (cp >= 0x1F000 && cp <= 0x1FAFF)) {
                continue;
            }
            sb.appendCodePoint(cp);
        }
        return sb.toString();
    }

    private static String replaceSingleAsteriskItalics(String s) {
        if (s == null || s.indexOf('*') < 0) return s;
        // Временно экранируем двойные звездочки **, чистим одиночные *, возвращаем **
        String token = "\u0007BOLD\u0007";
        String tmp = s.replace("**", token);
        tmp = tmp.replaceAll("\\*([^*]+)\\*", "$1").replace("*", "");
        return tmp.replace(token, "**");
    }

    private static String stripInlineBoldMarkers(String s) {
        if (s == null) return "";
        return s.replace("**", "");
    }

    private static void appendBoldParsedLine(android.text.SpannableStringBuilder ssb, String line, boolean alreadyAllBold) {
        if (line == null || line.isEmpty()) return;
        int pos = 0;
        int len = line.length();
        while (pos < len) {
            int open = line.indexOf("**", pos);
            if (open < 0) {
                ssb.append(line.substring(pos));
                break;
            }
            int close = line.indexOf("**", open + 2);
            if (close < 0) {
                // Непарная **: добавляем без неё
                ssb.append(line.substring(pos).replace("**", ""));
                break;
            }
            if (open > pos) {
                ssb.append(line.substring(pos, open));
            }
            String inner = line.substring(open + 2, close);
            int spanStart = ssb.length();
            ssb.append(inner);
            int spanEnd = ssb.length();
            if (!alreadyAllBold && spanEnd > spanStart) {
                ssb.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), spanStart, spanEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            pos = close + 2;
        }
    }

    /**
     * Показывает диалог с информацией о релизе и кнопкой «Обновить».
     */
    public void showUpdateDialog(final Activity activity, final ReleaseInfo release) {
        if (activity == null || activity.isFinishing()) return;

        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setWindowAnimations(0);
        }

        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        float density = dm.density;

        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int padH = (int) (16 * density);
        int padV = (int) (14 * density);
        root.setPadding(padH, padV, padH, padV);

        // Заголовок
        TextView titleView = new TextView(activity);
        titleView.setText((release.prerelease ? "Вышла тестовая версия: " : "Вышла новая версия: ") + release.tagName);
        titleView.setTextSize(15);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        root.addView(titleView);

        // Инфо: размер и версия
        String currentVer = getCurrentVersionName(activity);
        String sizeMb = String.format(java.util.Locale.US, "%.1f МБ", release.apkSize / (1024.0 * 1024.0));
        TextView infoView = new TextView(activity);
        infoView.setText("Текущая: v" + currentVer + "  •  Новая: " + release.tagName + " (" + sizeMb + ")"
                + (release.prerelease ? " [ТЕСТ]" : ""));
        infoView.setTextSize(12);
        infoView.setTypeface(null, Typeface.BOLD);
        infoView.setTextColor(Color.BLACK);
        infoView.setSingleLine(true);
        infoView.setPadding(0, (int) (3 * density), 0, (int) (5 * density));
        root.addView(infoView);

        // Разделитель
        View divider = new View(activity);
        divider.setBackgroundColor(Color.BLACK);
        root.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(2, 2 * density)));

        // Описание изменений (Scrollable)
        final EinkScrollView scrollView = new EinkScrollView(activity);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        scrollLp.setMargins(0, (int) (6 * density), 0, (int) (6 * density));
        scrollView.setLayoutParams(scrollLp);

        TextView notesView = new TextView(activity);
        notesView.setText(formatReleaseNotesRich(release.body));
        notesView.setTextSize(13);
        notesView.setTextColor(Color.BLACK);
        notesView.setLineSpacing(3f, 1.25f);
        notesView.setPadding(0, (int) (2 * density), 0, (int) (4 * density));
        scrollView.addView(notesView);
        root.addView(scrollView);

        // Разделитель
        View divider2 = new View(activity);
        divider2.setBackgroundColor(Color.BLACK);
        root.addView(divider2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(2, 2 * density)));

        // Кнопки действий
        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (40 * density)));
        btnRow.setPadding(0, (int) (6 * density), 0, 0);

        Button btnInstall = new Button(activity);
        btnInstall.setText("Обновить");
        btnInstall.setTextSize(12.0f);
        btnInstall.setTypeface(null, Typeface.BOLD);
        btnInstall.setTextColor(Color.BLACK);
        btnInstall.setBackgroundResource(R.drawable.btn_eink_primary);
        btnInstall.setPadding(0, 0, 0, 0);
        btnInstall.setSingleLine(true);
        LinearLayout.LayoutParams lpInst = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        lpInst.setMargins(0, 0, (int) (4 * density), 0);
        btnInstall.setLayoutParams(lpInst);
        btnInstall.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                downloadAndInstallApk(activity, release);
            }
        });
        btnRow.addView(btnInstall);

        Button btnCancel = new Button(activity);
        btnCancel.setText("Ознакомился");
        btnCancel.setTextSize(12.0f);
        btnCancel.setTypeface(null, Typeface.BOLD);
        btnCancel.setTextColor(Color.BLACK);
        btnCancel.setBackgroundResource(R.drawable.btn_eink);
        btnCancel.setPadding(0, 0, 0, 0);
        btnCancel.setSingleLine(true);
        LinearLayout.LayoutParams lpCancel = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        lpCancel.setMargins((int) (4 * density), 0, 0, 0);
        btnCancel.setLayoutParams(lpCancel);
        btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        btnRow.addView(btnCancel);

        root.addView(btnRow);

        Button btnArchive = new Button(activity);
        btnArchive.setText("Архив версий и откат ПО");
        btnArchive.setTextSize(11.5f);
        btnArchive.setTypeface(null, Typeface.BOLD);
        btnArchive.setTextColor(Color.BLACK);
        btnArchive.setBackgroundResource(R.drawable.btn_eink);
        btnArchive.setPadding(0, 0, 0, 0);
        btnArchive.setSingleLine(true);
        LinearLayout.LayoutParams lpArch = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (34 * density));
        lpArch.setMargins(0, (int) (6 * density), 0, 0);
        btnArchive.setLayoutParams(lpArch);
        btnArchive.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                showReleaseArchiveDialog(activity);
            }
        });
        root.addView(btnArchive);

        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final int targetW = (int) (dm.widthPixels * 0.90);
        final int targetH = (int) (dm.heightPixels * 0.82);

        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                        || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP
                        || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        boolean down = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_DOWN);
                        scrollView.pageScrollEink(down);
                    }
                    return true;
                }
                return false;
            }
        });

        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                if (dialog.getWindow() != null) {
                    dialog.getWindow().setLayout(targetW, targetH);
                }
                EpdController.requestFullRefresh(activity, root);
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                EpdController.requestFullRefresh(activity, null);
            }
        });

        dialog.show();
        registerActiveModal(dialog);

        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, targetH);
        }
    }

    /**
     * Скачивание APK с отображением прогресса и последующий вызов системного установщика.
     */
    public void downloadAndInstallApk(final Activity activity, final ReleaseInfo release) {
        if (!isActivityAlive(activity) || release == null) return;
        final Context appCtx = activity.getApplicationContext();

        final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<okhttp3.Call> activeCallRef =
                new java.util.concurrent.atomic.AtomicReference<>();

        final ProgressDialog progressDialog = new ProgressDialog(activity);
        progressDialog.setTitle("Яндекс Книги");
        progressDialog.setMessage("Скачивание обновления " + release.tagName + "...");
        progressDialog.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progressDialog.setMax(100);
        progressDialog.setProgress(0);
        progressDialog.setCancelable(true);
        progressDialog.setCanceledOnTouchOutside(false);
        progressDialog.setButton(DialogInterface.BUTTON_NEGATIVE, "Отмена", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                cancelled.set(true);
                okhttp3.Call c = activeCallRef.get();
                if (c != null) { com.onyx.yandexbooks.core.util.IoQuietly.cancel(c); }
            }
        });
        progressDialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface dialog) {
                cancelled.set(true);
                okhttp3.Call c = activeCallRef.get();
                if (c != null) { com.onyx.yandexbooks.core.util.IoQuietly.cancel(c); }
            }
        });
        if (progressDialog.getWindow() != null) {
            progressDialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        progressDialog.show();
        registerActiveModal(progressDialog);

        downloadExecutor.execute(new Runnable() {
            @Override
            public void run() {
                File targetFile = null;
                File tmpFile = null;
                Response response = null;
                InputStream in = null;
                FileOutputStream out = null;
                try {
                    if (!isTrustedReleaseDownloadUrl(release.apkDownloadUrl)) {
                        throw new Exception("Недопустимый источник загрузки обновления (требуется HTTPS GitHub)");
                    }
                    final String fname = sanitizeApkFileName(release.apkFileName, release.tagName);
                    clearPendingDowngrade(activity);
                    cleanupObsoleteApksSync(activity, fname);

                    File downloadDir = resolveOtaStagingDir(activity);
                    targetFile = new File(downloadDir, fname);
                    tmpFile = new File(downloadDir, fname + ".tmp");

                    boolean alreadyDownloaded = targetFile.exists()
                            && release.apkSize > 0
                            && targetFile.length() == release.apkSize
                            && verifyDownloadedApkSecurity(appCtx, targetFile, release.expectedSha256) == null;

                    if (!alreadyDownloaded) {
                        ensureStorageAvailableOrThrow(downloadDir, release.apkSize);
                        OkHttpClient client = HttpClientFactory.getDownloadClient();
                        Request request = new Request.Builder()
                                .url(release.apkDownloadUrl)
                                .header("User-Agent", "OnyxYandexBooks-App/" + getCurrentVersionName(appCtx))
                                .build();

                        okhttp3.Call call = client.newCall(request);
                        activeCallRef.set(call);
                        response = call.execute();
                        if (!response.isSuccessful() || response.body() == null) {
                            throw new Exception("HTTP " + (response != null ? response.code() + " " + response.message() : "null"));
                        }

                        long contentLength = response.body().contentLength();
                        if (contentLength <= 0 && release.apkSize > 0) {
                            contentLength = release.apkSize;
                        }

                        in = response.body().byteStream();
                        out = new FileOutputStream(tmpFile);
                        byte[] buffer = new byte[8192];
                        long totalRead = 0;
                        int lastUiPct = -1;
                        long lastUiPostMs = 0L;
                        int read;

                        while (!cancelled.get() && (read = in.read(buffer)) != -1) {
                            out.write(buffer, 0, read);
                            totalRead += read;
                            if (contentLength > 0) {
                                final int pct = Math.min(100, (int) ((totalRead * 100) / contentLength));
                                long nowMs = System.currentTimeMillis();
                                if (pct != lastUiPct && (nowMs - lastUiPostMs >= 150L || pct == 100)) {
                                    lastUiPct = pct;
                                    lastUiPostMs = nowMs;
                                    final long curBytes = totalRead;
                                    final long totBytes = contentLength;
                                    mainHandler.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (isActivityAlive(activity) && progressDialog.isShowing()) {
                                                progressDialog.setProgress(pct);
                                                progressDialog.setMessage(String.format("Скачивание: %d%% (%.1f / %.1f МБ)",
                                                        pct, curBytes / (1024.0 * 1024.0), totBytes / (1024.0 * 1024.0)));
                                            }
                                        }
                                    });
                                }
                            }
                        }

                        out.flush();
                        out.close();
                        out = null;
                        in.close();
                        in = null;
                        response.close();
                        response = null;

                        if (cancelled.get()) {
                            if (tmpFile.exists()) tmpFile.delete();
                            mainHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (isActivityAlive(activity) && progressDialog.isShowing()) {
                                        com.onyx.yandexbooks.core.util.IoQuietly.dismiss(progressDialog);
                                    }
                                }
                            });
                            return;
                        }

                        if (totalRead <= 0 || (release.apkSize > 0 && totalRead != release.apkSize)) {
                            throw new Exception("Размер загруженного APK не совпадает (" + totalRead + " / " + release.apkSize + ")");
                        }
                        String secErr = verifyDownloadedApkSecurity(appCtx, tmpFile, release.expectedSha256);
                        if (secErr != null) {
                            throw new Exception(secErr);
                        }
                        if (targetFile.exists()) {
                            targetFile.delete();
                        }
                        if (!tmpFile.renameTo(targetFile)) {
                            throw new Exception("Не удалось сохранить итоговый APK в " + targetFile.getAbsolutePath());
                        }
                    }

                    // Даем права на чтение системному PackageInstaller и защищаем свежий staged APK от автоочистки
                    targetFile.setReadable(true, false);
                    markPendingDowngrade(appCtx, targetFile.getName(), release.versionName);

                    final File finalFile = targetFile;
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (progressDialog.isShowing()) {
                                com.onyx.yandexbooks.core.util.IoQuietly.dismiss(progressDialog);
                            }
                            if (isActivityAlive(activity) && !cancelled.get()) {
                                installApk(activity, finalFile);
                            }
                        }
                    });

                } catch (final Exception e) {
                    Log.e(TAG, "Failed to download update APK", e);
                    if (tmpFile != null && tmpFile.exists()) {
                        tmpFile.delete();
                    }
                    if (targetFile != null && targetFile.exists()) {
                        targetFile.delete();
                    }
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (progressDialog.isShowing()) {
                                com.onyx.yandexbooks.core.util.IoQuietly.dismiss(progressDialog);
                            }
                            if (isActivityAlive(activity) && !cancelled.get()) {
                                EinkNotice.show(activity, "Сбой обновления", "Сбой загрузки обновления:\n" + e.getMessage());
                            }
                        }
                    });
                } finally {
                    activeCallRef.set(null);
                    if (out != null) { com.onyx.yandexbooks.core.util.IoQuietly.close(out); }
                    if (in != null) { com.onyx.yandexbooks.core.util.IoQuietly.close(in); }
                    if (response != null) { com.onyx.yandexbooks.core.util.IoQuietly.close(response); }
                }
            }
        });
    }

    public static class ApkCleanupResult {
        public int deletedFiles;
        public long freedBytes;
    }

    /**
     * Определяет, является ли файл установочным APK или недокачанным хвостом нашего приложения.
     * Сторонние APK пользователя (NeoReader, AlReader и т.п.), книги и бэкапы никогда не затрагиваются.
     */
    public static boolean isAppInstallerArtifact(String fileName) {
        if (TextUtils.isEmpty(fileName)) return false;
        String trimmed = fileName.trim();
        if (trimmed.contains("/") || trimmed.contains("\\")) return false;
        String lower = trimmed.toLowerCase(java.util.Locale.US);
        boolean matchesPrefix = lower.startsWith("yandex-books-lite")
                || lower.startsWith("yandex-books-update")
                || lower.startsWith("yandex_books_lite")
                || lower.startsWith("yandex_books_update");
        if (!matchesPrefix) return false;
        return lower.endsWith(".apk") || lower.endsWith(".apk.tmp") || lower.endsWith(".apk.part");
    }

    /**
     * Выбирает кэш-каталог для временного хранения APK при прямом OTA-обновлении,
     * чтобы установочные файлы не накапливались в публичной папке /sdcard/Download.
     */
    private static File resolveOtaStagingDir(Context context) {
        File[] candidates = (android.os.Build.VERSION.SDK_INT >= 24)
                ? new File[]{
                        context.getExternalCacheDir(),
                        context.getCacheDir(),
                        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                }
                : new File[]{
                        context.getExternalCacheDir(),
                        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        new File("/sdcard/Download"),
                        context.getCacheDir()
                };
        for (File dir : candidates) {
            if (dir == null) continue;
            if ((dir.exists() || dir.mkdirs()) && dir.canWrite()) {
                return dir;
            }
        }
        return context.getCacheDir();
    }

    /**
     * Асинхронно удаляет устаревшие APK-файлы приложения в фоновом потоке (сериализовано с downloadExecutor).
     */
    public void cleanupObsoleteApksAsync(final Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();
        downloadExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    cleanupObsoleteApksSync(appCtx, null);
                } catch (Throwable t) {
                    Log.w(TAG, "Background APK cleanup failed: " + t.getMessage());
                }
            }
        });
    }

    /**
     * Удаляет устаревшие установочные APK и .apk.tmp файлы нашего приложения
     * из указанной директории, сохраняя при необходимости keepFileName.
     */
    public static ApkCleanupResult cleanupApksInDirectory(@Nullable File dir, @Nullable String keepFileName) {
        ApkCleanupResult result = new ApkCleanupResult();
        if (dir == null || !dir.exists() || !dir.isDirectory()) return result;
        File[] files = dir.listFiles();
        if (files == null) return result;
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            String name = f.getName();
            if (!isAppInstallerArtifact(name)) continue;
            if (keepFileName != null && keepFileName.equalsIgnoreCase(name)) continue;
            long len = Math.max(0L, f.length());
            if (f.delete()) {
                result.deletedFiles++;
                result.freedBytes += len;
            }
        }
        return result;
    }

    /**
     * Полная синхронная очистка устаревших APK нашего приложения из публичной папки Загрузок
     * и всех внутренних/внешних кэшей приложения, включая удаление записей из DownloadManager и MTP.
     */
    public static ApkCleanupResult cleanupObsoleteApksSync(@Nullable Context context, @Nullable String explicitKeepFileName) {
        ApkCleanupResult total = new ApkCleanupResult();
        if (context == null) return total;

        String protectedPublicApk = (explicitKeepFileName != null && !explicitKeepFileName.trim().isEmpty())
                ? explicitKeepFileName.trim()
                : resolveProtectedDowngradeFileName(context);

        java.util.LinkedHashSet<String> seenCanonical = new java.util.LinkedHashSet<>();
        java.util.List<String> deletedPublicPaths = new java.util.ArrayList<>();

        File[] publicDirs = new File[]{
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                new File("/sdcard/Download")
        };
        for (File dir : publicDirs) {
            if (dir == null || !dir.exists() || !dir.isDirectory()) continue;
            String canon = safeCanonicalPath(dir);
            if (!seenCanonical.add(canon)) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f == null || !f.isFile()) continue;
                String name = f.getName();
                if (!isAppInstallerArtifact(name)) continue;
                if (protectedPublicApk != null && protectedPublicApk.equalsIgnoreCase(name)) continue;

                long len = Math.max(0L, f.length());
                String absPath = f.getAbsolutePath();
                removeApkFromDownloadManager(context, f);
                boolean removed = !f.exists() || f.delete();
                if (removed) {
                    total.deletedFiles++;
                    total.freedBytes += len;
                    deletedPublicPaths.add(absPath);
                }
            }
        }

        File[] privateDirs = new File[]{
                context.getExternalCacheDir(),
                context.getCacheDir(),
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                context.getExternalFilesDir(null)
        };
        for (File dir : privateDirs) {
            if (dir == null || !dir.exists() || !dir.isDirectory()) continue;
            String canon = safeCanonicalPath(dir);
            if (!seenCanonical.add(canon)) continue;
            ApkCleanupResult part = cleanupApksInDirectory(dir, protectedPublicApk);
            total.deletedFiles += part.deletedFiles;
            total.freedBytes += part.freedBytes;
        }

        if (!deletedPublicPaths.isEmpty()) {
            try {
                MediaScannerConnection.scanFile(
                        context.getApplicationContext(),
                        deletedPublicPaths.toArray(new String[0]),
                        null,
                        null
                );
            } catch (Throwable ignored) {}
        }

        if (total.deletedFiles > 0) {
            String msg = String.format(
                    java.util.Locale.US,
                    "Auto-cleaned %d obsolete APK(s), freed %.2f MB",
                    total.deletedFiles,
                    total.freedBytes / (1024.0 * 1024.0)
            );
            Log.i(TAG, msg);
            com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, msg);
        }
        return total;
    }

    private static String safeCanonicalPath(File dir) {
        try {
            return dir.getCanonicalPath();
        } catch (Throwable ignored) {
            return dir.getAbsolutePath();
        }
    }

    private static void markPendingDowngrade(Context context, String apkFileName, String targetVersion) {
        if (context == null || TextUtils.isEmpty(apkFileName)) return;
        try {
            context.getApplicationContext()
                    .getSharedPreferences(INTERNAL_UPDATE_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(PREF_PENDING_DOWNGRADE_APK, apkFileName.trim())
                    .putString(PREF_PENDING_DOWNGRADE_VER, targetVersion != null ? targetVersion.trim() : "")
                    .putLong(PREF_PENDING_DOWNGRADE_TS, System.currentTimeMillis())
                    .apply();
        } catch (Throwable ignored) {}
    }

    private static void clearPendingDowngrade(Context context) {
        if (context == null) return;
        try {
            context.getApplicationContext()
                    .getSharedPreferences(INTERNAL_UPDATE_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .remove(PREF_PENDING_DOWNGRADE_APK)
                    .remove(PREF_PENDING_DOWNGRADE_VER)
                    .remove(PREF_PENDING_DOWNGRADE_TS)
                    .apply();
        } catch (Throwable ignored) {}
    }

    private static @Nullable String resolveProtectedDowngradeFileName(@Nullable Context context) {
        if (context == null) return null;
        try {
            android.content.SharedPreferences sp = context.getApplicationContext()
                    .getSharedPreferences(INTERNAL_UPDATE_PREFS, Context.MODE_PRIVATE);
            String apk = sp.getString(PREF_PENDING_DOWNGRADE_APK, "");
            if (TextUtils.isEmpty(apk)) return null;
            String targetVer = sp.getString(PREF_PENDING_DOWNGRADE_VER, "");
            long ts = sp.getLong(PREF_PENDING_DOWNGRADE_TS, 0L);
            long age = System.currentTimeMillis() - ts;
            String currentVer = getInstance().getCurrentVersionName(context);
            if (age < -300000L || age > PENDING_DOWNGRADE_TTL_MS
                    || (!TextUtils.isEmpty(targetVer) && targetVer.equalsIgnoreCase(currentVer))) {
                clearPendingDowngrade(context);
                return null;
            }
            return apk;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void removeApkFromDownloadManager(Context context, File apkFile) {
        if (context == null || apkFile == null) return;
        android.database.Cursor c = null;
        try {
            DownloadManager dm = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return;
            DownloadManager.Query q = new DownloadManager.Query();
            c = dm.query(q);
            if (c == null) return;
            int idIdx = c.getColumnIndex(DownloadManager.COLUMN_ID);
            int titleIdx = c.getColumnIndex(DownloadManager.COLUMN_TITLE);
            int uriIdx = c.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI);
            String targetName = apkFile.getName();
            while (c.moveToNext()) {
                if (idIdx < 0) continue;
                String rowTitle = titleIdx >= 0 ? c.getString(titleIdx) : null;
                String rowUri = uriIdx >= 0 ? c.getString(uriIdx) : null;
                boolean match = targetName.equalsIgnoreCase(rowTitle)
                        || (rowUri != null && rowUri.toLowerCase(java.util.Locale.US)
                        .endsWith("/" + targetName.toLowerCase(java.util.Locale.US)));
                if (match) {
                    long id = c.getLong(idIdx);
                    try {
                        dm.remove(id);
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(c);
            }
        }
    }

    public static boolean hasSufficientStorageBytes(long availableBytes, long apkSizeBytes) {
        if (availableBytes < 0L) {
            return true;
        }
        long safeApkSize = apkSizeBytes > 0L ? apkSizeBytes : (20L * 1024L * 1024L);
        long requiredBytes = Math.max(50L * 1024L * 1024L, safeApkSize * 3L);
        return availableBytes >= requiredBytes;
    }

    public static long queryAvailableStorageBytes(@org.jspecify.annotations.Nullable File dir) {
        if (dir == null) return -1L;
        try {
            File target = dir;
            while (!target.exists() && target.getParentFile() != null) {
                target = target.getParentFile();
            }
            if (!target.exists()) return -1L;
            long usable = target.getUsableSpace();
            if (android.os.Build.VERSION.SDK_INT >= 18) {
                android.os.StatFs statFs = new android.os.StatFs(target.getAbsolutePath());
                long statAvail = statFs.getAvailableBytes();
                if (statAvail >= 0L) {
                    return usable >= 0L ? Math.min(statAvail, usable) : statAvail;
                }
            }
            return usable >= 0L ? usable : -1L;
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static void ensureStorageAvailableOrThrow(File dir, long apkSizeBytes) throws Exception {
        long availableBytes = queryAvailableStorageBytes(dir);
        if (!hasSufficientStorageBytes(availableBytes, apkSizeBytes)) {
            long safeApkSize = apkSizeBytes > 0L ? apkSizeBytes : (20L * 1024L * 1024L);
            long requiredMb = Math.max(50L, (safeApkSize * 3L + 1024L * 1024L - 1L) / (1024L * 1024L));
            long availMb = Math.max(0L, availableBytes / (1024L * 1024L));
            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG,
                    "OTA blocked due to low storage: availMB=" + availMb + " reqMB=" + requiredMb);
            throw new Exception("Недостаточно свободной памяти (" + availMb + " МБ доступно, требуется минимум "
                    + requiredMb + " МБ). Освободите место и повторите попытку.");
        }
    }

    private static File resolveWritableDownloadDir(Context context, boolean allowPrivateFallback) {
        File[] candidates = allowPrivateFallback
                ? new File[]{
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        new File("/sdcard/Download"),
                        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                        context.getCacheDir()
                }
                : new File[]{
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        new File("/sdcard/Download")
                };
        for (File dir : candidates) {
            if (dir == null) continue;
            if ((dir.exists() || dir.mkdirs()) && dir.canWrite()) {
                return dir;
            }
        }
        return allowPrivateFallback ? context.getCacheDir() : Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
    }

    /**
     * Запуск нативного PackageInstaller Android для обновления поверх существующей версии.
     * При обновлении без удаления приложения все данные (база SQLite, SharedPreferences, книги)
     * полностью сохраняются.
     */
    public static void installApk(final Context context, final File apkFile) {
        if (context == null) {
            return;
        }
        if (apkFile == null || !apkFile.exists()) {
            EinkNotice.show(context, "Установка обновления", "Файл APK обновления не найден.");
            return;
        }
        if (!isValidApkArchive(apkFile)) {
            EinkNotice.show(context, "Установка обновления", "Установочный файл APK поврежден или скачан не полностью.");
            return;
        }
        if (!verifyApkSignatureAndPackage(context.getApplicationContext(), apkFile)) {
            EinkNotice.show(context, "Проверка безопасности", "Пакет или цифровая подпись APK не совпадает с приложением. Установка отменена.");
            return;
        }

        if (android.os.Build.VERSION.SDK_INT >= 26) {
            try {
                Object pm = context.getPackageManager();
                java.lang.reflect.Method canInstallMethod = (pm != null) ? pm.getClass().getMethod("canRequestPackageInstalls") : null;
                boolean canInstall = canInstallMethod != null && Boolean.TRUE.equals(canInstallMethod.invoke(pm));
                if (pm != null && !canInstall) {
                    markPendingDowngrade(context, apkFile.getName(), "");
                    final Intent settingsIntent = new Intent("android.settings.MANAGE_UNKNOWN_APP_SOURCES");
                    settingsIntent.setData(Uri.parse("package:" + context.getPackageName()));
                    settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    if (settingsIntent.resolveActivity((android.content.pm.PackageManager) pm) != null) {
                        EinkNotice.showConfirm(
                                context,
                                "Разрешение установки",
                                "На Android 8+ необходимо разрешить установку приложений из этого источника, затем повторить запуск обновления.\n\nФайл сохранён:\n" + apkFile.getAbsolutePath(),
                                "Открыть настройки",
                                "Отмена",
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        try {
                                            context.startActivity(settingsIntent);
                                        } catch (Exception ignored) {}
                                    }
                                },
                                null
                        );
                        return;
                    }
                }
            } catch (Throwable ignored) {}
        }

        try {
            apkFile.setReadable(true, false);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            Uri uri = (android.os.Build.VERSION.SDK_INT >= 24)
                    ? LocalFileProvider.getUriForFile(apkFile)
                    : Uri.fromFile(apkFile);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.startActivity(intent);
        } catch (Exception e) {
            Log.e(TAG, "Error launching package installer", e);
            EinkNotice.show(context, "Установка обновления", "Не удалось запустить установщик:\n" + e.getMessage() + "\n\nФайл сохранен:\n" + apkFile.getAbsolutePath());
        }
    }

    public interface ReleaseArchiveCallback {
        void onResult(java.util.List<ReleaseInfo> releases, @Nullable String errorMessage);
    }

    /**
     * Загружает полный список всех опубликованных релизов с GitHub (включая стабильные и бета-версии)
     * для предоставления пользователю возможности отката на любую предыдущую версию.
     */
    public void fetchAllReleases(final Context context, final ReleaseArchiveCallback callback) {
        checkExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final java.util.List<ReleaseInfo> list = new java.util.ArrayList<>();
                String err = null;
                OkHttpClient client = HttpClientFactory.getClient();
                String currentVer = getInstance().getCurrentVersionName(context);

                Response response = null;
                try {
                    Request request = new Request.Builder()
                            .url(GITHUB_RELEASES_LIST_URL)
                            .header("User-Agent", "OnyxYandexBooks-App/" + currentVer)
                            .header("Accept", "application/vnd.github.v3+json")
                            .header("Cache-Control", "no-cache")
                            .build();

                    response = client.newCall(request).execute();
                    if (response.isSuccessful() && response.body() != null) {
                        String jsonStr = response.body().string();
                        JSONArray array = new JSONArray(jsonStr);
                        for (int i = 0; i < array.length(); i++) {
                            JSONObject relObj = array.optJSONObject(i);
                            ReleaseInfo rel = parseReleaseFromJson(relObj);
                            if (rel != null) {
                                list.add(rel);
                            }
                        }
                    } else {
                        err = "HTTP " + (response != null ? response.code() : "null");
                    }
                } catch (Exception e) {
                    err = e.getMessage();
                } finally {
                    if (response != null) {
                        com.onyx.yandexbooks.core.util.IoQuietly.close(response);
                    }
                }

                final String finalErr = err;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (callback != null) {
                            callback.onResult(list, finalErr);
                        }
                    }
                });
            }
        });
    }

    /**
     * Показывает окно «Архив версий и откат ПО» со списком всех доступных версий на GitHub.
     * Перед откатом на более раннюю версию автоматически выполняет резервное копирование БД и токена.
     */
    public void showReleaseArchiveDialog(final Activity activity) {
        if (activity == null || activity.isFinishing()) return;

        final ProgressDialog loading = new ProgressDialog(activity);
        loading.setTitle("Архив версий");
        loading.setMessage("Загрузка списка релизов с GitHub...");
        loading.setCancelable(true);
        loading.show();
        registerActiveModal(loading);

        fetchAllReleases(activity, new ReleaseArchiveCallback() {
            @Override
            public void onResult(final java.util.List<ReleaseInfo> releases, @Nullable String errorMessage) {
                if (loading.isShowing()) {
                    com.onyx.yandexbooks.core.util.IoQuietly.dismiss(loading);
                }
                if (releases == null || releases.isEmpty()) {
                    EinkNotice.show(activity, "Архив версий", "Не удалось загрузить список версий с GitHub:\n" + (errorMessage != null ? errorMessage : "нет подключения к сети"));
                    return;
                }
                renderReleaseArchiveDialog(activity, releases);
            }
        });
    }

    private void renderReleaseArchiveDialog(final Activity activity, final java.util.List<ReleaseInfo> releases) {
        if (activity == null || activity.isFinishing()) return;

        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setWindowAnimations(0);
        }

        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        final float density = dm.density;
        final String currentVer = getCurrentVersionName(activity);

        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int padH = (int) (14 * density);
        int padV = (int) (12 * density);
        root.setPadding(padH, padV, padH, padV);

        TextView titleView = new TextView(activity);
        titleView.setText("Архив версий и откат ПО");
        titleView.setTextSize(15);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        root.addView(titleView);

        TextView subView = new TextView(activity);
        subView.setText("Установлена: v" + currentVer + " • Выберите любую версию для установки или отката");
        subView.setTextSize(11);
        subView.setTextColor(Color.BLACK);
        subView.setGravity(Gravity.CENTER);
        subView.setPadding(0, (int) (3 * density), 0, (int) (6 * density));
        root.addView(subView);

        View div1 = new View(activity);
        div1.setBackgroundColor(Color.BLACK);
        root.addView(div1, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(2, 2 * density)));

        final EinkScrollView scrollView = new EinkScrollView(activity);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        scrollLp.setMargins(0, (int) (6 * density), 0, (int) (6 * density));
        scrollView.setLayoutParams(scrollLp);

        LinearLayout listLayout = new LinearLayout(activity);
        listLayout.setOrientation(LinearLayout.VERTICAL);

        for (int i = 0; i < releases.size(); i++) {
            final ReleaseInfo rel = releases.get(i);
            final boolean isCurrent = rel.versionName != null && rel.versionName.equalsIgnoreCase(currentVer);
            final boolean isNewer = isVersionNewer(rel.tagName, currentVer);

            String tagLabel = rel.tagName;
            if (isCurrent) {
                tagLabel += "  [ТЕКУЩАЯ]";
            } else if (isNewer) {
                tagLabel += "  [НОВАЯ]";
            } else {
                tagLabel += "  [ОТКАТ]";
            }
            if (rel.apkSize > 0) {
                tagLabel += String.format(java.util.Locale.US, " (%.1f МБ)", rel.apkSize / (1024.0 * 1024.0));
            }

            Button btnRel = new Button(activity);
            btnRel.setText(tagLabel);
            btnRel.setTextSize(12);
            btnRel.setTypeface(null, Typeface.BOLD);
            btnRel.setTextColor(Color.BLACK);
            btnRel.setBackgroundResource(isCurrent ? R.drawable.btn_eink_primary : R.drawable.btn_eink);
            btnRel.setSingleLine(true);
            btnRel.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (36 * density));
            lp.setMargins(0, 0, 0, (int) (5 * density));
            btnRel.setLayoutParams(lp);

            btnRel.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    if (isCurrent) {
                        EinkNotice.show(activity, "Версия ПО", "Эта версия (" + rel.tagName + ") уже установлена на вашем устройстве.");
                    } else if (isNewer) {
                        downloadAndInstallApk(activity, rel);
                    } else {
                        confirmAndPerformDowngrade(activity, rel);
                    }
                }
            });
            listLayout.addView(btnRel);
        }

        scrollView.addView(listLayout);
        root.addView(scrollView);

        View div2 = new View(activity);
        div2.setBackgroundColor(Color.BLACK);
        root.addView(div2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(2, 2 * density)));

        Button btnClose = new Button(activity);
        btnClose.setText("Закрыть");
        btnClose.setTextSize(12);
        btnClose.setTypeface(null, Typeface.BOLD);
        btnClose.setTextColor(Color.BLACK);
        btnClose.setBackgroundResource(R.drawable.btn_eink);
        LinearLayout.LayoutParams lpClose = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (36 * density));
        lpClose.setMargins(0, (int) (6 * density), 0, 0);
        btnClose.setLayoutParams(lpClose);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        root.addView(btnClose);

        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        final int targetW = (int) (dm.widthPixels * 0.90);
        final int targetH = (int) (dm.heightPixels * 0.82);

        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                        || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP
                        || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        boolean down = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_DOWN);
                        scrollView.pageScrollEink(down);
                    }
                    return true;
                }
                return false;
            }
        });

        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                if (!isActivityAlive(activity)) return;
                if (dialog.getWindow() != null) {
                    dialog.getWindow().setLayout(targetW, targetH);
                }
                EpdController.requestFullRefresh(activity, root);
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (isActivityAlive(activity)) {
                    EpdController.requestFullRefresh(activity, null);
                }
            }
        });
        dialog.show();
        registerActiveModal(dialog);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, targetH);
        }
    }

    /**
     * Проверяет, поддерживает ли выбранная версия автоматический подхват
     * резервной копии из /sdcard/Books/YandexBooks/backup/ при первом запуске (>= 1.6.1-beta).
     */
    public static boolean supportsAutoBackupRestore(String tagOrVersion) {
        if (tagOrVersion == null || tagOrVersion.trim().isEmpty()) return false;
        return !isVersionNewer("1.6.1-beta", tagOrVersion);
    }

    private static String buildDowngradeRestoreNotice(String targetTag) {
        if (supportsAutoBackupRestore(targetTag)) {
            return "• **Авторизация, полки и закладки:** версия " + targetTag + " автоматически подхватит резервную копию из /sdcard/Books/YandexBooks/backup/ при первом запуске (после выдачи доступа к памяти).\n" +
                    "• **Внимание про книги в кэше:** скачанные книги, которые хранились только во внутреннем кэше самой программы, система Android удалит при удалении текущей версии — их потребуется скачать заново (файлы в общей памяти /sdcard/ останутся).";
        }
        return "• **Важно для версии " + targetTag + ":** стабильная версия 1.6.0 и более ранние сборки НЕ умеют автоматически подтягивать авторизацию и настройки из резервной копии. После её установки потребуется заново войти в аккаунт Яндекса (затем полки и облачный прогресс загрузятся с сервера).\n" +
                "• **Внимание про книги в кэше:** скачанные книги, которые хранились во внутреннем кэше самой программы, при удалении текущей версии будут удалены системой Android — их нужно будет скачать повторно (резервная копия базы и файлы в общей памяти /sdcard/ сохранятся).";
    }

    /**
     * Подтверждение и выполнение безопасного отката (Downgrade) на предыдущую версию.
     * Перед скачиванием выполняет checkpoint WAL-журнала БД, проверяет резервную копию в
     * /sdcard/Books/YandexBooks/backup/ и сохраняет APK выбранной версии в /sdcard/Download/.
     */
    private void confirmAndPerformDowngrade(final Activity activity, final ReleaseInfo targetRelease) {
        String msg = "Вы выбрали откат на версию " + targetRelease.tagName + ".\n\n" +
                "1. Приложение сохранит резервную копию базы данных (книги, закладки, прогресс и сессия) в /sdcard/Books/YandexBooks/backup/.\n" +
                "2. Скачает файл " + targetRelease.apkFileName + " в папку «Загрузки» (/sdcard/Download/). Если файл с таким же размером уже скачан, повторная загрузка не потребуется.\n" +
                "3. Android запрещает устанавливать старую версию поверх новой (возникает ошибка «Приложение не установлено»), поэтому далее нужно удалить текущую версию и открыть скачанный APK в «Загрузках».\n\n" +
                buildDowngradeRestoreNotice(targetRelease.tagName);

        EinkNotice.showConfirm(
                activity,
                "Откат на " + targetRelease.tagName,
                msg,
                "Сохранить копию и скачать",
                "Отмена",
                new Runnable() {
                    @Override
                    public void run() {
                        downloadAndInstallDowngradeApk(activity, targetRelease);
                    }
                },
                null
        );
    }

    private void downloadAndInstallDowngradeApk(final Activity activity, final ReleaseInfo release) {
        if (!isActivityAlive(activity) || release == null) return;
        final Context appCtx = activity.getApplicationContext();

        final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<okhttp3.Call> activeCallRef =
                new java.util.concurrent.atomic.AtomicReference<>();

        final ProgressDialog progressDialog = new ProgressDialog(activity);
        progressDialog.setTitle("Подготовка отката " + release.tagName);
        progressDialog.setMessage("Сохранение резервной копии и подготовка APK...");
        progressDialog.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progressDialog.setMax(100);
        progressDialog.setProgress(0);
        progressDialog.setCancelable(true);
        progressDialog.setCanceledOnTouchOutside(false);
        progressDialog.setButton(DialogInterface.BUTTON_NEGATIVE, "Отмена", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                cancelled.set(true);
                okhttp3.Call c = activeCallRef.get();
                if (c != null) { com.onyx.yandexbooks.core.util.IoQuietly.cancel(c); }
            }
        });
        progressDialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface dialog) {
                cancelled.set(true);
                okhttp3.Call c = activeCallRef.get();
                if (c != null) { com.onyx.yandexbooks.core.util.IoQuietly.cancel(c); }
            }
        });
        if (progressDialog.getWindow() != null) {
            progressDialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        progressDialog.show();
        registerActiveModal(progressDialog);

        downloadExecutor.execute(new Runnable() {
            @Override
            public void run() {
                File tmpFile = null;
                try {
                    if (!isTrustedReleaseDownloadUrl(release.apkDownloadUrl)) {
                        throw new Exception("Недопустимый источник загрузки (требуется HTTPS GitHub)");
                    }
                    final com.onyx.yandexbooks.core.storage.DatabaseHelper.BackupSummary backupSummary =
                            com.onyx.yandexbooks.core.storage.DatabaseHelper.getInstance(appCtx)
                                    .exportBackupWithSummary(appCtx);
                    if (backupSummary == null || !backupSummary.success) {
                        throw new Exception("Не удалось сохранить резервную копию в /sdcard/Books/YandexBooks/backup/. Проверьте разрешение доступа к памяти в настройках Android.");
                    }

                    File downloadDir = resolveWritableDownloadDir(appCtx, false);
                    if (downloadDir == null || !downloadDir.canWrite()) {
                        throw new Exception("Нет прав на запись в папку «Загрузки» (/sdcard/Download). Выдайте разрешение памяти приложению.");
                    }
                    final String fname = sanitizeApkFileName(release.apkFileName, release.tagName);
                    // Удаляем все остальные устаревшие APK, оставляя только целевой файл отката
                    cleanupObsoleteApksSync(activity, fname);
                    final File targetFile = new File(downloadDir, fname);
                    tmpFile = new File(downloadDir, fname + ".tmp");

                    boolean alreadyDownloaded = targetFile.exists()
                            && release.apkSize > 0
                            && targetFile.length() == release.apkSize
                            && verifyDownloadedApkSecurity(appCtx, targetFile, release.expectedSha256) == null;

                    if (!alreadyDownloaded) {
                        ensureStorageAvailableOrThrow(downloadDir, release.apkSize);
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (isActivityAlive(activity) && progressDialog.isShowing()) {
                                    progressDialog.setMessage("Скачивание " + fname + " в Загрузки...");
                                }
                            }
                        });

                        OkHttpClient client = HttpClientFactory.getDownloadClient();
                        Request request = new Request.Builder()
                                .url(release.apkDownloadUrl)
                                .header("User-Agent", "OnyxYandexBooks-App/" + getCurrentVersionName(appCtx))
                                .build();

                        Response response = null;
                        InputStream in = null;
                        FileOutputStream out = null;
                        long totalRead = 0;
                        int lastUiPct = -1;
                        long lastUiPostMs = 0L;
                        try {
                            okhttp3.Call call = client.newCall(request);
                            activeCallRef.set(call);
                            response = call.execute();
                            if (!response.isSuccessful() || response.body() == null) {
                                throw new Exception("HTTP " + (response != null ? response.code() : "null"));
                            }

                            long contentLength = response.body().contentLength();
                            if (contentLength <= 0 && release.apkSize > 0) contentLength = release.apkSize;

                            in = response.body().byteStream();
                            out = new FileOutputStream(tmpFile);
                            byte[] buffer = new byte[8192];
                            int read;
                            while (!cancelled.get() && (read = in.read(buffer)) != -1) {
                                out.write(buffer, 0, read);
                                totalRead += read;
                                if (contentLength > 0) {
                                    final int pct = Math.min(100, (int) ((totalRead * 100) / contentLength));
                                    long nowMs = System.currentTimeMillis();
                                    if (pct != lastUiPct && (nowMs - lastUiPostMs >= 150L || pct == 100)) {
                                        lastUiPct = pct;
                                        lastUiPostMs = nowMs;
                                        mainHandler.post(new Runnable() {
                                            @Override
                                            public void run() {
                                                if (isActivityAlive(activity) && progressDialog.isShowing()) {
                                                    progressDialog.setProgress(pct);
                                                }
                                            }
                                        });
                                    }
                                }
                            }
                            out.flush();
                        } finally {
                            activeCallRef.set(null);
                            if (out != null) { com.onyx.yandexbooks.core.util.IoQuietly.close(out); }
                            if (in != null) { com.onyx.yandexbooks.core.util.IoQuietly.close(in); }
                            if (response != null) { com.onyx.yandexbooks.core.util.IoQuietly.close(response); }
                        }

                        if (cancelled.get()) {
                            if (tmpFile.exists()) tmpFile.delete();
                            mainHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (isActivityAlive(activity) && progressDialog.isShowing()) {
                                        com.onyx.yandexbooks.core.util.IoQuietly.dismiss(progressDialog);
                                    }
                                }
                            });
                            return;
                        }

                        if (totalRead <= 0 || (release.apkSize > 0 && totalRead != release.apkSize)) {
                            throw new Exception("Размер загруженного APK не совпадает (" + totalRead + " / " + release.apkSize + ")");
                        }
                        String secErr = verifyDownloadedApkSecurity(appCtx, tmpFile, release.expectedSha256);
                        if (secErr != null) {
                            throw new Exception(secErr);
                        }
                        if (targetFile.exists()) {
                            targetFile.delete();
                        }
                        if (!tmpFile.renameTo(targetFile)) {
                            throw new Exception("Не удалось сохранить APK в " + targetFile.getAbsolutePath());
                        }
                    } else {
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (isActivityAlive(activity) && progressDialog.isShowing()) {
                                    progressDialog.setProgress(100);
                                }
                            }
                        });
                    }
                    targetFile.setReadable(true, false);
                    markPendingDowngrade(activity, fname, release.versionName);

                    boolean registeredInDm = registerApkInSystemDownloads(appCtx, targetFile, release.tagName);

                    final String loginLabel = (backupSummary.userLogin != null && !backupSummary.userLogin.isEmpty())
                            ? backupSummary.userLogin : "сохранена";
                    final String dmStatusNote = (android.os.Build.VERSION.SDK_INT < 29 && !registeredInDm)
                            ? "\n(Если системное окно «Загрузки» не покажет APK — откройте «Внутренняя память -> Download» в диспетчере файлов Onyx)\n"
                            : "";
                    final String readyMsg = "Резервная копия проверена и сохранена:\n" +
                            "• Книг в базе: " + backupSummary.booksCount + "\n" +
                            "• Закладок и прогресса: " + backupSummary.bookmarksCount + "\n" +
                            "• Аккаунт: " + loginLabel + "\n\n" +
                            "Установочный файл " + release.tagName + " находится в папке «Загрузки»:\n" +
                            targetFile.getAbsolutePath() + "\n" + dmStatusNote + "\n" +
                            "Как завершить откат в 2 шага:\n" +
                            "1. Нажмите «Удалить и откатить» и подтвердите удаление текущей версии.\n" +
                            "2. Откройте файл " + fname + " в «Загрузках» и нажмите «Установить».\n\n" +
                            buildDowngradeRestoreNotice(release.tagName);

                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (progressDialog.isShowing()) {
                                com.onyx.yandexbooks.core.util.IoQuietly.dismiss(progressDialog);
                            }
                            if (!isActivityAlive(activity)) return;
                            EinkNotice.showConfirm(
                                    activity,
                                    "Готово к откату на " + release.tagName,
                                    readyMsg,
                                    "Удалить и откатить",
                                    "Показать в Загрузках",
                                    new Runnable() {
                                        @Override
                                        public void run() {
                                            openDownloadsFolder(activity, targetFile, true);
                                            launchPackageUninstall(activity, targetFile);
                                        }
                                    },
                                    new Runnable() {
                                        @Override
                                        public void run() {
                                            openDownloadsFolder(activity, targetFile, false);
                                        }
                                    }
                            );
                        }
                    });
                } catch (final Exception e) {
                    if (tmpFile != null && tmpFile.exists()) {
                        tmpFile.delete();
                    }
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (progressDialog.isShowing()) {
                                com.onyx.yandexbooks.core.util.IoQuietly.dismiss(progressDialog);
                            }
                            if (isActivityAlive(activity)) {
                                EinkNotice.show(activity, "Ошибка отката", "Не удалось подготовить откат на версию " + release.tagName + ":\n" + e.getMessage());
                            }
                        }
                    });
                }
            }
        });
    }

    private static boolean queryDownloadManagerHasFile(DownloadManager dm, File apkFile) {
        if (dm == null || apkFile == null) return false;
        android.database.Cursor c = null;
        try {
            DownloadManager.Query q = new DownloadManager.Query()
                    .setFilterByStatus(DownloadManager.STATUS_SUCCESSFUL);
            try {
                java.lang.reflect.Method visMethod = q.getClass().getMethod("setOnlyIncludeVisibleInDownloadsUi", boolean.class);
                visMethod.invoke(q, true);
            } catch (Throwable ignored) {}
            c = dm.query(q);
            if (c == null) return false;
            int titleIdx = c.getColumnIndex(DownloadManager.COLUMN_TITLE);
            int uriIdx = c.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI);
            int sizeIdx = c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES);
            String targetName = apkFile.getName();
            long targetSize = apkFile.length();
            while (c.moveToNext()) {
                String rowTitle = titleIdx >= 0 ? c.getString(titleIdx) : null;
                String rowUri = uriIdx >= 0 ? c.getString(uriIdx) : null;
                long rowSize = sizeIdx >= 0 ? c.getLong(sizeIdx) : -1L;
                boolean nameMatch = targetName.equals(rowTitle)
                        || (rowUri != null && rowUri.endsWith("/" + targetName));
                if (nameMatch && (targetSize <= 0 || rowSize == targetSize || rowSize <= 0)) {
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "queryDownloadManagerHasFile failed: " + t.getMessage());
        } finally {
            if (c != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(c);
            }
        }
        return false;
    }

    private static boolean registerApkInSystemDownloads(@Nullable Context context, @Nullable File apkFile, @Nullable String tagName) {
        if (context == null || apkFile == null || !apkFile.exists()) return false;
        try {
            MediaScannerConnection.scanFile(
                    context.getApplicationContext(),
                    new String[]{apkFile.getAbsolutePath()},
                    new String[]{"application/vnd.android.package-archive"},
                    null
            );
        } catch (Throwable ignored) {}

        // На Android < 10 системное окно «Загрузки» (ACTION_VIEW_DOWNLOADS) читает только БД DownloadProvider.
        // Вызываем addCompletedDownload(..., showNotification=true), чтобы избежать SecurityException на VISIBILITY_HIDDEN,
        // а также проверяем реальное наличие записи через DownloadManager.Query вместо слепого кэша.
        if (android.os.Build.VERSION.SDK_INT < 29) {
            try {
                DownloadManager dm = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
                if (dm == null) return false;

                if (queryDownloadManagerHasFile(dm, apkFile)) {
                    return true;
                }

                String title = apkFile.getName();
                String desc = "Яндекс Книги Lite " + (tagName != null ? tagName : "APK");
                long size = apkFile.length();
                String[] candidatePaths;
                String abs = apkFile.getAbsolutePath();
                String can = abs;
                try {
                    can = apkFile.getCanonicalPath();
                } catch (Throwable ignored) {}
                candidatePaths = can.equals(abs) ? new String[]{abs} : new String[]{abs, can};

                for (String path : candidatePaths) {
                    try {
                        long id = dm.addCompletedDownload(
                                title,
                                desc,
                                true,
                                "application/vnd.android.package-archive",
                                path,
                                size,
                                true
                        );
                        if (id > 0 || queryDownloadManagerHasFile(dm, apkFile)) {
                            return true;
                        }
                    } catch (Throwable primaryErr) {
                        Log.w(TAG, "addCompletedDownload(showNotif=true) failed for " + path + ": " + primaryErr.getMessage());
                        try {
                            long id = dm.addCompletedDownload(
                                    title,
                                    desc,
                                    true,
                                    "application/vnd.android.package-archive",
                                    path,
                                    size,
                                    false
                            );
                            if (id > 0 || queryDownloadManagerHasFile(dm, apkFile)) {
                                return true;
                            }
                        } catch (Throwable fallbackErr) {
                            Log.w(TAG, "addCompletedDownload(showNotif=false) failed for " + path + ": " + fallbackErr.getMessage());
                        }
                    }
                }
                return queryDownloadManagerHasFile(dm, apkFile);
            } catch (Throwable t) {
                Log.w(TAG, "registerApkInSystemDownloads error: " + t.getMessage());
                return false;
            }
        }
        return true;
    }

    private void openDownloadsFolder(Activity activity, File apkFile, boolean silentFallback) {
        if (activity == null || activity.isFinishing()) return;
        android.content.pm.PackageManager pm = activity.getPackageManager();
        File downloadDir = (apkFile != null) ? apkFile.getParentFile() : null;

        // 1. Сначала пробуем открыть реальную папку Download в диспетчере файлов (только Android < 7, без StrictMode-хаков)
        if (android.os.Build.VERSION.SDK_INT < 24 && downloadDir != null && downloadDir.exists()) {
            try {
                Intent folderIntent = new Intent(Intent.ACTION_VIEW);
                folderIntent.setDataAndType(Uri.fromFile(downloadDir), "resource/folder");
                folderIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (pm != null && folderIntent.resolveActivity(pm) != null) {
                    activity.startActivity(folderIntent);
                    return;
                }
            } catch (Throwable ignored) {}
        }

        // 2. Проверяем регистрацию в системной БД DownloadManager перед запуском ACTION_VIEW_DOWNLOADS
        // (на Android 8-10 передача .../document/primary%3ADownload через ACTION_VIEW роняла системный DocumentsUI FilesActivity)
        boolean dmReady = android.os.Build.VERSION.SDK_INT >= 29;
        if (!dmReady && apkFile != null && apkFile.exists()) {
            dmReady = registerApkInSystemDownloads(activity, apkFile, null);
        }

        if (dmReady) {
            try {
                Intent dl = new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS);
                dl.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (pm == null || dl.resolveActivity(pm) != null) {
                    activity.startActivity(dl);
                    return;
                }
            } catch (Exception ignored) {}
        }

        // 3. Резервный вариант для Android 8+: корень Downloads в DocumentsUI
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            try {
                Intent rootIntent = new Intent(Intent.ACTION_VIEW);
                rootIntent.setDataAndType(
                        Uri.parse("content://com.android.providers.downloads.documents/root/downloads"),
                        "vnd.android.document/root"
                );
                rootIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (pm != null && rootIntent.resolveActivity(pm) != null) {
                    activity.startActivity(rootIntent);
                    return;
                }
            } catch (Throwable ignored) {}
        }

        if (!silentFallback && apkFile != null) {
            EinkNotice.show(
                    activity,
                    "Папка «Загрузки»",
                    "Установочный файл сохранён на устройстве:\n" + apkFile.getAbsolutePath() +
                            "\n\nОткройте диспетчер файлов Onyx («Внутренняя память» -> «Download») и запустите этот файл после удаления текущей версии."
            );
        }
    }

    private void launchPackageUninstall(Activity activity, File fallbackApk) {
        if (activity == null || activity.isFinishing()) return;
        try {
            Intent uninstall = new Intent(Intent.ACTION_DELETE);
            uninstall.setData(Uri.parse("package:" + activity.getPackageName()));
            uninstall.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(uninstall);
        } catch (Exception e) {
            EinkNotice.show(
                    activity,
                    "Удаление не запущено",
                    "Удалите текущую версию через «Настройки» -> «Приложения», затем откройте файл:\n" + fallbackApk.getAbsolutePath()
            );
        }
    }
}
