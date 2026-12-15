package com.onyx.yandexbooks.core.diag;

import android.content.Context;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;

import com.onyx.yandexbooks.core.network.HttpClientFactory;
import com.onyx.yandexbooks.core.storage.AppSettings;

import org.jspecify.annotations.Nullable;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.Charset;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Сетевой клиент и локальный экспортер анонимных отчётов об ошибках.
 * Получает актуальный URL ретранслятора из AppSettings (синхронизируется через version.json)
 * с fallback на резервную константу, отправляет JSON через Conscrypt OkHttp и поддерживает
 * сохранение отчёта в локальный текстовый файл при отсутствии интернета.
 */
public final class BugReportClient {

    private static final String TAG = "BugReportClient";
    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse("application/json; charset=utf-8");
    private static final Charset UTF_8 = Charset.forName("UTF-8");

    /**
     * Резервный URL Yandex Cloud Functions (переопределяется полем reportUrl в version.json).
     */
    public static final String DEFAULT_REPORT_URL = "https://functions.yandexcloud.net/d4edrj1nusj5icj144c6";
    public static final String DEFAULT_SUPPORT_URL = "https://pay.cloudtips.ru/p/e9104d63";
    private static final String REMOTE_VERSION_JSON_URL =
            "https://raw.githubusercontent.com/litvaerickson-spec/onyx-yandex-books/main/version.json";

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private BugReportClient() {}

    public interface SendCallback {
        void onSuccess(String reportId);
        void onError(String message);
    }

    public static String resolveReportUrl(Context context) {
        if (context != null) {
            try {
                String cached = new AppSettings(context).getReportUrl();
                if (isValidReportUrl(cached)) {
                    return cached.trim();
                }
            } catch (Throwable ignored) {}
        }
        return isValidReportUrl(DEFAULT_REPORT_URL) ? DEFAULT_REPORT_URL.trim() : "";
    }

    public static String resolveSupportUrl(Context context) {
        if (context != null) {
            try {
                String cached = new AppSettings(context).getSupportUrl();
                if (isValidSupportUrl(cached)) {
                    return cached.trim();
                }
            } catch (Throwable ignored) {}
        }
        return DEFAULT_SUPPORT_URL;
    }

    public static boolean isValidReportUrl(@Nullable String url) {
        return isTrustedHttpsHost(url, false);
    }

    public static boolean isValidSupportUrl(@Nullable String url) {
        return isTrustedHttpsHost(url, true);
    }

    private static boolean isTrustedHttpsHost(@Nullable String url, boolean supportMode) {
        if (url == null) return false;
        String trimmed = url.trim();
        if (!trimmed.startsWith("https://") || trimmed.length() <= 12) return false;
        try {
            java.net.URI uri = java.net.URI.create(trimmed);
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) return false;
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return false;
            String h = host.toLowerCase(java.util.Locale.US);
            if (supportMode) {
                return "cloudtips.ru".equals(h) || h.endsWith(".cloudtips.ru")
                        || "github.com".equals(h) || h.endsWith(".github.com")
                        || "yandexcloud.net".equals(h) || h.endsWith(".yandexcloud.net");
            }
            return "functions.yandexcloud.net".equals(h) || h.endsWith(".yandexcloud.net");
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void sendReportAsync(final Context context, final BugReportPayload payload, final SendCallback callback) {
        if (payload == null) {
            postError(callback, "Пустой отчёт");
            return;
        }
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
            @Override
            public void run() {
                String endpoint = resolveReportUrl(context);
                if (endpoint.isEmpty()) {
                    endpoint = fetchReportUrlFromVersionJson(context);
                }
                if (endpoint.isEmpty()) {
                    DiagLogger.w(TAG, "Report endpoint URL is not configured; using local file fallback");
                    postError(callback, "Сервер приёма отчётов недоступен или ещё не настроен.");
                    return;
                }
                executeSendWithFailover(context, endpoint, payload, callback);
            }
        });
    }

    private static String fetchReportUrlFromVersionJson(Context context) {
        Response resp = null;
        try {
            OkHttpClient quickClient = HttpClientFactory.getClient().newBuilder()
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(6, TimeUnit.SECONDS)
                    .build();
            Request req = new Request.Builder()
                    .url(REMOTE_VERSION_JSON_URL)
                    .header("Cache-Control", "no-cache")
                    .build();
            resp = quickClient.newCall(req).execute();
            if (resp.isSuccessful() && resp.body() != null) {
                JSONObject json = new JSONObject(resp.body().string());
                if (context != null) {
                    AppSettings settings = new AppSettings(context);
                    String sup = json.optString("supportUrl", "").trim();
                    if (isValidSupportUrl(sup)) {
                        settings.setSupportUrl(sup);
                    }
                    String rep = json.optString("reportUrl", "").trim();
                    if (isValidReportUrl(rep)) {
                        settings.setReportUrl(rep);
                        return rep;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (resp != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
            }
        }
        return "";
    }

    private static final class SendOutcome {
        final boolean delivered;
        final boolean retryable;
        final String reportIdOrError;

        SendOutcome(boolean delivered, boolean retryable, String reportIdOrError) {
            this.delivered = delivered;
            this.retryable = retryable;
            this.reportIdOrError = reportIdOrError;
        }
    }

    private static void executeSendWithFailover(Context context, String endpoint, BugReportPayload payload, SendCallback callback) {
        SendOutcome first = executeSendAttempt(endpoint, payload);
        if (first.delivered) {
            postSuccess(callback, first.reportIdOrError);
            return;
        }
        if (first.retryable && context != null) {
            String freshEndpoint = fetchReportUrlFromVersionJson(context);
            if (!freshEndpoint.isEmpty() && !freshEndpoint.equals(endpoint)) {
                SendOutcome second = executeSendAttempt(freshEndpoint, payload);
                if (second.delivered) {
                    postSuccess(callback, second.reportIdOrError);
                    return;
                }
                postError(callback, second.reportIdOrError);
                return;
            }
        }
        postError(callback, first.reportIdOrError);
    }

    private static SendOutcome executeSendAttempt(String endpoint, final BugReportPayload payload) {
        try {
            OkHttpClient baseClient = HttpClientFactory.getClient();
            OkHttpClient shortClient = baseClient.newBuilder()
                    .connectTimeout(12, TimeUnit.SECONDS)
                    .readTimeout(15, TimeUnit.SECONDS)
                    .writeTimeout(12, TimeUnit.SECONDS)
                    .build();

            RequestBody body = RequestBody.create(JSON_MEDIA_TYPE, payload.toJson().toString());
            Request request = new Request.Builder()
                    .url(endpoint)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("User-Agent", "OnyxYandexBooks-Diag/" + payload.appVersion)
                    .post(body)
                    .build();

            Response response = null;
            try {
                response = shortClient.newCall(request).execute();
                int code = response.code();
                String respStr = response.body() != null ? response.body().string() : "";
                if (code == 200 || code == 202) {
                    String effectiveId = payload.reportId;
                    try {
                        JSONObject resJson = new JSONObject(respStr);
                        String serverId = resJson.optString("reportId", "").trim();
                        if (!serverId.isEmpty()) {
                            effectiveId = serverId.startsWith("#") ? serverId : ("#" + serverId);
                        }
                    } catch (Throwable ignored) {}
                    DiagLogger.i(TAG, "Bug report accepted: " + effectiveId);
                    return new SendOutcome(true, false, effectiveId);
                } else if (code == 429) {
                    DiagLogger.w(TAG, "Bug report rate-limited (429)");
                    return new SendOutcome(false, false, "Слишком много отчётов подряд. Попробуйте позже или сохраните файл.");
                } else {
                    DiagLogger.w(TAG, "Bug report rejected HTTP " + code);
                    return new SendOutcome(false, code >= 500 || code == 404, "Сервер вернул код HTTP " + code);
                }
            } finally {
                if (response != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(response);
                }
            }
        } catch (Throwable t) {
            DiagLogger.w(TAG, "Report upload failed: " + t.getMessage());
            return new SendOutcome(false, true, "Не удалось связаться с сервером: " + t.getMessage());
        }
    }

    /**
     * Сохраняет очищенный отчёт в /sdcard/Books/YandexBooks/bug_report_<ID>.txt
     * (или в каталог приложения, если внешнее хранилище недоступно).
     */
    public static @Nullable File saveReportToFile(@Nullable Context context, @Nullable BugReportPayload payload) {
        if (context == null || payload == null) return null;
        String safeId = payload.reportId.replace("#", "").replaceAll("[^A-Za-z0-9_-]", "");
        if (safeId.isEmpty()) safeId = String.valueOf(System.currentTimeMillis());
        String fileName = "bug_report_" + safeId + ".txt";

        File[] candidateDirs = new File[] {
                new File(Environment.getExternalStorageDirectory(), "Books/YandexBooks"),
                new File("/sdcard/Books/YandexBooks"),
                context.getExternalFilesDir(null),
                context.getFilesDir()
        };

        byte[] bytes = payload.diagLog.getBytes(UTF_8);
        for (File dir : candidateDirs) {
            if (dir == null) continue;
            FileOutputStream fos = null;
            try {
                if (!dir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                }
                if (!dir.exists() || !dir.isDirectory()) continue;
                File outFile = new File(dir, fileName);
                fos = new FileOutputStream(outFile, false);
                fos.write(bytes);
                fos.flush();
                return outFile;
            } catch (Throwable ignored) {
            } finally {
                if (fos != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(fos);
                }
            }
        }
        return null;
    }

    private static void postSuccess(final SendCallback cb, final String reportId) {
        if (cb == null) return;
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                cb.onSuccess(reportId);
            }
        });
    }

    private static void postError(final SendCallback cb, final String err) {
        if (cb == null) return;
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                cb.onError(err);
            }
        });
    }
}
