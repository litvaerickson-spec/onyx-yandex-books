package com.onyx.yandexbooks.core.api;

import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.Log;

import com.onyx.yandexbooks.YandexBooksApp;
import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.api.models.Chapter;
import com.onyx.yandexbooks.core.api.models.Quote;
import com.onyx.yandexbooks.core.api.models.ReadingProgress;
import com.onyx.yandexbooks.core.auth.TokenStorage;
import com.onyx.yandexbooks.core.network.HttpClientFactory;
import com.onyx.yandexbooks.core.network.ServerTimeClock;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;

import org.jspecify.annotations.Nullable;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Клиент API сервиса Яндекс Книги (Bookmate).
 */
public class YandexBooksApiClient {

    private static final Pattern P_FRAG_DOC = Pattern.compile("(?:^|&)d=([A-Za-z0-9_-]+)");

    private static final String TAG = "YandexBooksApi";
    private static final ExecutorService PROGRESS_SYNC_EXECUTOR =
            com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().sync();
    private static final String BASE_URL = "https://api.bookmate.yandex.net/api/v5";
    private static final String REST_GATEWAY_URL = "https://api-gateway-rest.bookmate.yandex.net/api/v5";
    private static final String PRIMARY_GRAPHQL_URL = "https://api-gateway.bookmate.yandex.net/graphql";
    private static final String GRAPHQL_URL = "https://books.yandex.ru/node-api/p-graphql/";
    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse("application/json; charset=utf-8");

    public static final String GQL_GET_PROGRESS =
            "\nquery GetTextbookProgress($uuid: ID!) {\n" +
            "  textBook(uuid: $uuid) {\n" +
            "    document {\n" +
            "      currentPosition {\n" +
            "        cfi {\n" +
            "          start\n" +
            "          end\n" +
            "        }\n" +
            "      }\n" +
            "    }\n" +
            "  }\n" +
            "}\n";

    public static final String GQL_GET_DOC_UUID =
            "\nquery GetTextbookDocUuid($uuid: ID!) {\n" +
            "  textBook(uuid: $uuid) {\n" +
            "    document {\n" +
            "      uuid\n" +
            "    }\n" +
            "  }\n" +
            "}\n";

    public static final String GQL_PROGRESS_UPDATED =
            "\nmutation ProgressUpdated(\n" +
            "    $textbookProgresses: [TextbookProgressUpdatedInput!],\n" +
            "    $textSerialProgresses: [TextSerialProgressUpdatedInput!],\n" +
            "    $audiobookProgresses: [AudiobookProgressUpdatedInput!]\n" +
            ") {\n" +
            "    progressUpdated(\n" +
            "        textbookProgresses: $textbookProgresses,\n" +
            "        textSerialProgresses: $textSerialProgresses,\n" +
            "        audiobookProgresses: $audiobookProgresses\n" +
            "    ) {\n" +
            "        value\n" +
            "    }\n" +
            "}\n";

    public interface ApiCallback<T> {
        void onSuccess(T result);
        void onError(String errorMessage);
    }

    public interface AuthExpiredListener {
        void onAuthExpired();
    }

    private static volatile AuthExpiredListener authExpiredListener;
    private static volatile long lastExpiredAuthEpoch = -1L;
    private static volatile long pendingExpiredAuthEpoch = -1L;
    private static String cachedAndroidId = null;

    public static void setAuthExpiredListener(final AuthExpiredListener listener) {
        final long triggerEpoch;
        synchronized (YandexBooksApiClient.class) {
            authExpiredListener = listener;
            final long curEpoch = TokenStorage.getCurrentAuthEpoch();
            if (listener != null && pendingExpiredAuthEpoch == curEpoch && curEpoch > 0L) {
                pendingExpiredAuthEpoch = -1L;
                lastExpiredAuthEpoch = curEpoch;
                triggerEpoch = curEpoch;
            } else {
                triggerEpoch = -1L;
            }
        }
        if (listener != null && triggerEpoch > 0L) {
            Runnable fire = new Runnable() {
                @Override
                public void run() {
                    try { listener.onAuthExpired(); } catch (Throwable ignored) {}
                }
            };
            Looper mainLooper = null;
            try { mainLooper = Looper.getMainLooper(); } catch (Throwable ignored) {}
            if (mainLooper != null) {
                new Handler(mainLooper).post(fire);
            } else {
                fire.run();
            }
        }
    }

    public static void clearLastExpiredAuthEpoch() {
        synchronized (YandexBooksApiClient.class) {
            lastExpiredAuthEpoch = -1L;
            pendingExpiredAuthEpoch = -1L;
        }
    }

    public static void clearAuthExpiredListenerIfSame(final AuthExpiredListener expected) {
        synchronized (YandexBooksApiClient.class) {
            if (authExpiredListener == expected) {
                authExpiredListener = null;
            }
        }
    }

    public static final class EndpointConfig {
        public final String baseUrl;
        public final String restGatewayUrl;
        public final String primaryGraphqlUrl;
        public final String fallbackGraphqlUrl;

        public EndpointConfig(String baseUrl, String restGatewayUrl, String primaryGraphqlUrl, String fallbackGraphqlUrl) {
            this.baseUrl = baseUrl;
            this.restGatewayUrl = restGatewayUrl;
            this.primaryGraphqlUrl = primaryGraphqlUrl;
            this.fallbackGraphqlUrl = fallbackGraphqlUrl;
        }
    }

    private final OkHttpClient httpClient;
    private final OkHttpClient downloadHttpClient;
    private final OkHttpClient fastFallbackHttpClient;
    private final OkHttpClient quickProgressHttpClient;
    private final TokenStorage tokenStorage;
    private final Handler mainHandler;
    private final EndpointConfig endpointOverrides;
    private volatile String lastCountersSignature = "";

    public YandexBooksApiClient(TokenStorage tokenStorage) {
        this(tokenStorage, null, null);
    }

    public YandexBooksApiClient(TokenStorage tokenStorage, OkHttpClient customClient, EndpointConfig endpointOverrides) {
        this.httpClient = customClient != null ? customClient : HttpClientFactory.getClient();
        this.downloadHttpClient = customClient != null ? customClient : HttpClientFactory.getDownloadClient();
        // Резервные эндпоинты книг/загрузок не должны обрываться по 3-секундному таймауту; 3s строго для quickProgressHttpClient
        this.fastFallbackHttpClient = customClient != null ? customClient : HttpClientFactory.getClient();
        this.quickProgressHttpClient = customClient != null ? customClient : HttpClientFactory.getFastClient();
        this.tokenStorage = tokenStorage;
        this.endpointOverrides = endpointOverrides;
        Handler h = null;
        try {
            Looper l = Looper.getMainLooper();
            if (l != null) {
                h = new Handler(l);
            }
        } catch (Throwable ignored) {
            h = null;
        }
        this.mainHandler = h;
    }

    private String rewriteEndpointUrl(String url) {
        if (endpointOverrides == null || url == null) return url;
        if (endpointOverrides.baseUrl != null && url.startsWith(BASE_URL)) {
            return endpointOverrides.baseUrl + url.substring(BASE_URL.length());
        }
        if (endpointOverrides.restGatewayUrl != null && url.startsWith(REST_GATEWAY_URL)) {
            return endpointOverrides.restGatewayUrl + url.substring(REST_GATEWAY_URL.length());
        }
        if (endpointOverrides.primaryGraphqlUrl != null && url.startsWith(PRIMARY_GRAPHQL_URL)) {
            return endpointOverrides.primaryGraphqlUrl + url.substring(PRIMARY_GRAPHQL_URL.length());
        }
        if (endpointOverrides.fallbackGraphqlUrl != null && url.startsWith(GRAPHQL_URL)) {
            return endpointOverrides.fallbackGraphqlUrl + url.substring(GRAPHQL_URL.length());
        }
        return url;
    }

    private void postToMainThread(Runnable r) {
        if (r == null) return;
        if (mainHandler != null) {
            mainHandler.post(r);
        } else {
            r.run();
        }
    }

    private static String getDeviceAndroidId() {
        if (cachedAndroidId != null) return cachedAndroidId;
        String id = "";
        try {
            YandexBooksApp app = YandexBooksApp.getInstance();
            if (app != null) {
                String raw = Settings.Secure.getString(app.getContentResolver(), Settings.Secure.ANDROID_ID);
                if (raw != null) id = raw.trim();
            }
        } catch (Throwable ignored) {}
        cachedAndroidId = id;
        return id;
    }

    private static String sanitizeHeaderToken(String raw, String fallback) {
        if (raw == null) return fallback;
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == ' ') {
                sb.append('_');
            } else if (c >= 0x21 && c <= 0x7E) {
                sb.append(c);
            }
        }
        String res = sb.toString().trim();
        return res.isEmpty() ? fallback : res;
    }

    private static String buildOfficialAppUserAgent() {
        String manuf = sanitizeHeaderToken(Build.MANUFACTURER, "ONYX");
        String model = sanitizeHeaderToken(Build.MODEL, "Darwin");
        String rel = sanitizeHeaderToken(Build.VERSION.RELEASE, "4.4.4");
        return manuf + "/" + model + " Android/" + rel + " Bookmate/6.89";
    }

    private void checkAuthExpired(int httpCode, String jsonBody, long requestEpoch) {
        if (tokenStorage == null || !tokenStorage.isAuthorized()) return;
        boolean expired = (httpCode == 401);
        if (!expired && jsonBody != null) {
            expired = containsGraphQlTokenExpired(jsonBody);
        }
        if (expired && isEpochActive(requestEpoch)) {
            final AuthExpiredListener l;
            synchronized (YandexBooksApiClient.class) {
                if (lastExpiredAuthEpoch == requestEpoch) return;
                l = authExpiredListener;
                if (l == null) {
                    pendingExpiredAuthEpoch = requestEpoch;
                    return;
                }
                lastExpiredAuthEpoch = requestEpoch;
                pendingExpiredAuthEpoch = -1L;
            }
            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Session expired signal detected (http=" + httpCode + ")");
            postToMainThread(new Runnable() {
                @Override
                public void run() {
                    try { l.onAuthExpired(); } catch (Throwable ignored) {}
                }
            });
        }
    }

    public static boolean containsGraphQlTokenExpired(String jsonBody) {
        if (jsonBody == null || jsonBody.trim().isEmpty()) return false;
        try {
            JSONObject obj = new JSONObject(jsonBody.trim());
            JSONArray errs = obj.optJSONArray("errors");
            if (errs == null) return false;
            for (int i = 0; i < errs.length(); i++) {
                JSONObject e = errs.optJSONObject(i);
                if (e == null) continue;
                String msg = e.optString("message", "");
                if (msg.toUpperCase(Locale.US).contains("TOKEN_EXPIRED")) return true;
                JSONObject ext = e.optJSONObject("extensions");
                if (ext != null && ext.optString("code", "").toUpperCase(Locale.US).contains("TOKEN_EXPIRED")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Отменяет все активные и ожидающие HTTP-запросы загрузки конкретной книги.
     */
    public void cancelBookDownloads(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        String targetTag = "dl:" + bookUuid;
        cancelTaggedCalls(downloadHttpClient, targetTag);
        cancelTaggedCalls(fastFallbackHttpClient, targetTag);
        cancelTaggedCalls(httpClient, targetTag);
    }

    public void cancelQuickProgressCheck(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        cancelTaggedCalls(quickProgressHttpClient, "qp:" + bookUuid);
    }

    private static void cancelTaggedCalls(OkHttpClient client, String targetTag) {
        if (client == null || targetTag == null) return;
        try {
            for (Call call : client.dispatcher().queuedCalls()) {
                if (targetTag.equals(call.request().tag())) {
                    call.cancel();
                }
            }
            for (Call call : client.dispatcher().runningCalls()) {
                if (targetTag.equals(call.request().tag())) {
                    call.cancel();
                }
            }
        } catch (Throwable ignored) {}
    }

    private long currentAuthEpoch() {
        return tokenStorage != null ? TokenStorage.getCurrentAuthEpoch() : 0L;
    }

    private boolean isEpochActive(long requestEpoch) {
        return tokenStorage == null || TokenStorage.getCurrentAuthEpoch() == requestEpoch;
    }

    private <T> void postSuccessIfEpoch(final ApiCallback<T> callback, final T result, final long requestEpoch) {
        if (callback == null || !isEpochActive(requestEpoch)) return;
        postToMainThread(new Runnable() {
            @Override
            public void run() {
                if (!isEpochActive(requestEpoch)) {
                    return;
                }
                try {
                    callback.onSuccess(result);
                } catch (Throwable t) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "Unhandled exception in ApiCallback.onSuccess", t);
                }
            }
        });
    }

    private <T> void postErrorIfEpoch(final ApiCallback<T> callback, final String message, final long requestEpoch) {
        if (callback == null || !isEpochActive(requestEpoch)) return;
        postToMainThread(new Runnable() {
            @Override
            public void run() {
                if (!isEpochActive(requestEpoch)) {
                    return;
                }
                try {
                    callback.onError(message);
                } catch (Throwable t) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "Unhandled exception in ApiCallback.onError", t);
                }
            }
        });
    }

    private void applyCommonClientHeaders(Request.Builder builder) {
        String token = tokenStorage != null ? tokenStorage.getAccessToken() : null;
        if (token != null && !token.isEmpty()) {
            builder.addHeader("Auth-Token", token);
            builder.addHeader("Authorization", "OAuth " + token);
        }
        String rel = (Build.VERSION.RELEASE != null && !Build.VERSION.RELEASE.trim().isEmpty())
                ? Build.VERSION.RELEASE.trim() : "4.4.4";
        String country = ServerTimeClock.getInstance().getSubscriptionCountry();
        builder.addHeader("App-User-Agent", buildOfficialAppUserAgent());
        builder.addHeader("Bookmate-Version", "20200305");
        builder.addHeader("Bookmate-Websocket-Version", "20190601");
        builder.addHeader("App-Version", "6.89");
        builder.addHeader("App-Platform", "android");
        builder.addHeader("App-Name", "ru.plus.bookmate");
        builder.addHeader("Device-Os", "Android");
        builder.addHeader("Device-Os-Version", rel);
        builder.addHeader("App-Locale", "ru");
        builder.addHeader("App-Language", "ru");
        builder.addHeader("Accept-Language", "ru-RU,ru");
        builder.addHeader("Subscription-Country", (country != null && !country.isEmpty()) ? country : "RU");
        builder.addHeader("IMEI", getDeviceAndroidId());
        builder.addHeader("Accept", "application/json");
    }

    private Request.Builder createAuthRequestBuilder(String url) {
        Request.Builder builder = new Request.Builder().url(rewriteEndpointUrl(url));
        applyCommonClientHeaders(builder);
        builder.addHeader("User-Agent", "okhttp/3.12.13");
        return builder;
    }

    private Request.Builder createGraphQLRequestBuilder(String url) {
        Request.Builder builder = new Request.Builder().url(rewriteEndpointUrl(url));
        applyCommonClientHeaders(builder);
        builder.addHeader("Apollo-Require-Preflight", "true");
        builder.addHeader("Content-Type", "application/json; charset=utf-8");
        if (url != null && url.contains("api-gateway.bookmate.yandex.net")) {
            builder.addHeader("User-Agent", "okhttp/3.12.13");
        } else {
            builder.addHeader("Origin", "https://books.yandex.ru");
            builder.addHeader("Referer", "https://books.yandex.ru/");
            builder.addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36");
        }
        return builder;
    }

    /**
     * Выполняет GraphQL-запрос с приоритетом нативного шлюза PRIMARY_GRAPHQL_URL (api-gateway.bookmate.yandex.net)
     * и автоматическим fallback на веб-прокси GRAPHQL_URL (books.yandex.ru) при 403/5xx/HTML-капче/ошибке сети.
     */
    private String executeGraphQLWithFallbackSync(JSONObject gqlBody) {
        if (gqlBody == null) return null;
        long epoch = currentAuthEpoch();
        String jsonStr = gqlBody.toString();
        String[] endpoints = new String[]{PRIMARY_GRAPHQL_URL, GRAPHQL_URL};
        String fallbackBody = null;
        for (int i = 0; i < endpoints.length; i++) {
            Response resp = null;
            try {
                Request req = createGraphQLRequestBuilder(endpoints[i])
                        .post(RequestBody.create(JSON_MEDIA_TYPE, jsonStr))
                        .build();
                resp = httpClient.newCall(req).execute();
                if (!isEpochActive(epoch)) return null;
                int code = resp.code();
                if (code == 401) {
                    checkAuthExpired(code, null, epoch);
                    return null;
                }
                String body = resp.body() != null ? resp.body().string() : null;
                if (body != null) {
                    String trimmed = body.trim();
                    if (trimmed.startsWith("{")) {
                        if (containsGraphQlTokenExpired(trimmed)) {
                            checkAuthExpired(code, trimmed, epoch);
                            return trimmed;
                        }
                        if (resp.isSuccessful()) {
                            JSONObject rj = new JSONObject(trimmed);
                            JSONArray errs = rj.optJSONArray("errors");
                            boolean hasErrors = (errs != null && errs.length() > 0);
                            JSONObject data = rj.optJSONObject("data");
                            if (!hasErrors && data != null) {
                                // Проверяем, не вернул ли шлюз пустую заглушку data: {textBook: null} / {progressUpdated: null}
                                boolean allNull = data.length() == 0;
                                if (!allNull && data.length() == 1) {
                                    String onlyKey = String.valueOf(data.keys().next());
                                    if (data.isNull(onlyKey)) {
                                        allNull = true;
                                    }
                                }
                                if (!allNull) {
                                    return trimmed;
                                }
                            }
                            if (fallbackBody == null) {
                                fallbackBody = trimmed;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (resp != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                }
            }
        }
        return fallbackBody;
    }

    /**
     * Загрузка всех книг пользователя с полной постраничной пагинацией (независимо от лимита per_page сервера).
     */
    public void getAllUserBooks(final ApiCallback<List<Book>> callback) {
        getAllUserBooks(callback, null);
    }

    public void getAllUserBooks(final ApiCallback<List<Book>> callback,
                                final java.util.concurrent.atomic.AtomicBoolean isCompleteSnapshot) {
        final List<Book> allBooks = new ArrayList<>();
        final java.util.Set<String> seenUuids = new java.util.HashSet<>();
        final java.util.Set<String> seenRawCardKeys = new java.util.HashSet<>();
        final long epoch = currentAuthEpoch();
        if (isCompleteSnapshot != null) {
            isCompleteSnapshot.set(false);
        }
        loadLibraryPage(1, allBooks, seenUuids, seenRawCardKeys, epoch, isCompleteSnapshot, callback);
    }

    private static final int LIBRARY_PAGE_SIZE = 25;
    private static final int LIBRARY_MAX_PAGES = 200;

    private static boolean shouldSkipHeavyJsonField(String key) {
        if (key == null) return false;
        return "labels".equals(key)
                || "access_restrictions".equals(key)
                || "last_read_excerpt".equals(key)
                || "impressions".equals(key)
                || "quotes".equals(key)
                || "reviews".equals(key)
                || "similar_books".equals(key)
                || "bookshelves".equals(key)
                || "topics".equals(key)
                || "translators_objects".equals(key)
                || "publisher_object".equals(key);
    }

    private static JSONArray readCompactAuthorsArray(JsonReader reader) throws IOException, org.json.JSONException {
        JSONArray arr = new JSONArray();
        reader.beginArray();
        while (reader.hasNext()) {
            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                JSONObject item = new JSONObject();
                reader.beginObject();
                while (reader.hasNext()) {
                    String k = reader.nextName();
                    if ("uuid".equals(k) || "name".equals(k) || "full_name".equals(k)) {
                        if (reader.peek() == JsonToken.STRING) {
                            item.put(k, reader.nextString());
                        } else {
                            reader.skipValue();
                        }
                    } else {
                        reader.skipValue();
                    }
                }
                reader.endObject();
                arr.put(item);
            } else {
                reader.skipValue();
            }
        }
        reader.endArray();
        return arr;
    }

    private static JSONObject readPrunedJsonObject(JsonReader reader, int depth) throws IOException, org.json.JSONException {
        JSONObject obj = new JSONObject();
        reader.beginObject();
        while (reader.hasNext()) {
            String key = reader.nextName();
            if ("authors_objects".equals(key) && reader.peek() == JsonToken.BEGIN_ARRAY) {
                obj.put(key, readCompactAuthorsArray(reader));
                continue;
            }
            if (depth <= 2 && shouldSkipHeavyJsonField(key)) {
                reader.skipValue();
                continue;
            }
            Object val = readPrunedJsonValue(reader, depth + 1);
            if (val != null) {
                obj.put(key, val);
            }
        }
        reader.endObject();
        return obj;
    }

    private static JSONArray readPrunedJsonArray(JsonReader reader, int depth) throws IOException, org.json.JSONException {
        JSONArray arr = new JSONArray();
        reader.beginArray();
        while (reader.hasNext()) {
            Object val = readPrunedJsonValue(reader, depth + 1);
            arr.put(val != null ? val : JSONObject.NULL);
        }
        reader.endArray();
        return arr;
    }

    private static Object readPrunedJsonValue(JsonReader reader, int depth) throws IOException, org.json.JSONException {
        if (depth > 8) {
            reader.skipValue();
            return null;
        }
        JsonToken token = reader.peek();
        switch (token) {
            case BEGIN_OBJECT:
                return readPrunedJsonObject(reader, depth);
            case BEGIN_ARRAY:
                return readPrunedJsonArray(reader, depth);
            case STRING:
                return reader.nextString();
            case NUMBER: {
                String numStr = reader.nextString();
                if (numStr.indexOf('.') >= 0 || numStr.indexOf('e') >= 0 || numStr.indexOf('E') >= 0) {
                    try { return Double.parseDouble(numStr); } catch (NumberFormatException ignored) { return numStr; }
                }
                try { return Long.parseLong(numStr); } catch (NumberFormatException ignored) {
                    try { return Double.parseDouble(numStr); } catch (NumberFormatException ignored2) { return numStr; }
                }
            }
            case BOOLEAN:
                return reader.nextBoolean();
            case NULL:
                reader.nextNull();
                return JSONObject.NULL;
            default:
                reader.skipValue();
                return null;
        }
    }

    private static String extractRawCardIdentityKey(JSONObject card) {
        if (card == null) return "";
        String cardUuid = card.optString("uuid", "").trim();
        if (!cardUuid.isEmpty()) return "c:" + cardUuid;
        String[] subKeys = new String[]{"book", "audiobook", "comicbook", "text_book"};
        for (String sk : subKeys) {
            JSONObject sub = card.optJSONObject(sk);
            if (sub != null) {
                String su = sub.optString("uuid", "").trim();
                if (!su.isEmpty()) return sk + ":" + su;
            }
        }
        String bu = card.optString("book_uuid", "").trim();
        return bu.isEmpty() ? "" : "b:" + bu;
    }

    /**
     * Потоковый разбор одной страницы /profile/library_cards через android.util.JsonReader.
     * Не аллоцирует всю строку ответа и DOM JSONObject целиком, защищая устройства с 48 MB Heap от OOM.
     * Возвращает массив [countOnPage, newlyAdded, totalExpected, freshRawCards].
     */
    public int[] streamLibraryPageInto(Reader inputReader, List<Book> accumulated, java.util.Set<String> seenUuids)
            throws IOException, org.json.JSONException {
        return streamLibraryPageInto(inputReader, accumulated, seenUuids, null);
    }

    public int[] streamLibraryPageInto(
            Reader inputReader,
            List<Book> accumulated,
            java.util.Set<String> seenUuids,
            java.util.Set<String> seenRawCardKeys)
            throws IOException, org.json.JSONException {
        int countOnPage = 0;
        int newlyAdded = 0;
        int totalExpected = -1;
        int freshRawCards = 0;
        JsonReader jr = new JsonReader(inputReader);
        try {
            jr.setLenient(true);
            if (jr.peek() != JsonToken.BEGIN_OBJECT) {
                return new int[]{0, 0, -1, 0};
            }
            jr.beginObject();
            while (jr.hasNext()) {
                String topKey = jr.nextName();
                if (("library_cards".equals(topKey) || "items".equals(topKey)) && jr.peek() == JsonToken.BEGIN_ARRAY) {
                    jr.beginArray();
                    while (jr.hasNext()) {
                        if (jr.peek() == JsonToken.BEGIN_OBJECT) {
                            countOnPage++;
                            JSONObject card = readPrunedJsonObject(jr, 1);
                            String rawKey = extractRawCardIdentityKey(card);
                            if (!rawKey.isEmpty() && (seenRawCardKeys == null || seenRawCardKeys.add(rawKey))) {
                                freshRawCards++;
                            }
                            Book book = parseBookFromCard(card);
                            if (book != null && book.getUuid() != null && seenUuids.add(book.getUuid())) {
                                accumulated.add(book);
                                newlyAdded++;
                            }
                        } else {
                            jr.skipValue();
                        }
                    }
                    jr.endArray();
                } else if ("meta".equals(topKey) && jr.peek() == JsonToken.BEGIN_OBJECT) {
                    jr.beginObject();
                    while (jr.hasNext()) {
                        String mk = jr.nextName();
                        if ("total".equals(mk) && jr.peek() == JsonToken.NUMBER) {
                            totalExpected = jr.nextInt();
                        } else {
                            jr.skipValue();
                        }
                    }
                    jr.endObject();
                } else {
                    jr.skipValue();
                }
            }
            jr.endObject();
        } finally {
            com.onyx.yandexbooks.core.util.IoQuietly.close(jr);
        }
        return new int[]{countOnPage, newlyAdded, totalExpected, freshRawCards};
    }

    private void loadLibraryPage(
            final int page,
            final List<Book> accumulated,
            final java.util.Set<String> seenUuids,
            final java.util.Set<String> seenRawCardKeys,
            final long requestEpoch,
            final java.util.concurrent.atomic.AtomicBoolean isCompleteSnapshot,
            final ApiCallback<List<Book>> callback) {
        if (!isEpochActive(requestEpoch)) {
            return;
        }
        String endpoint = BASE_URL + "/profile/library_cards?per_page=" + LIBRARY_PAGE_SIZE + "&page=" + page;
        Request request = createAuthRequestBuilder(endpoint).get().build();

        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, final IOException e) {
                if (!isEpochActive(requestEpoch)) return;
                if (isCompleteSnapshot != null) isCompleteSnapshot.set(false);
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Library page " + page + " IO error: "
                        + (e != null ? e.getMessage() : "unknown") + "; partial=" + accumulated.size());
                if (!accumulated.isEmpty()) {
                    postSuccessIfEpoch(callback, accumulated, requestEpoch);
                } else {
                    postErrorIfEpoch(callback, "Ошибка сети: " + e.getMessage(), requestEpoch);
                }
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                try {
                    if (!isEpochActive(requestEpoch)) return;
                    if (!response.isSuccessful()) {
                        int code = response.code();
                        if (code == 401) {
                            checkAuthExpired(code, null, requestEpoch);
                        }
                        if (isCompleteSnapshot != null) isCompleteSnapshot.set(false);
                        com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Library page " + page + " HTTP " + code
                                + "; partial=" + accumulated.size());
                        if (!accumulated.isEmpty()) {
                            postSuccessIfEpoch(callback, accumulated, requestEpoch);
                        } else {
                            postErrorIfEpoch(callback, "Ошибка загрузки библиотеки: HTTP " + code, requestEpoch);
                        }
                        return;
                    }

                    int countOnPage = 0;
                    int newlyAdded = 0;
                    int totalExpected = -1;
                    int freshRawCards = 0;
                    if (response.body() != null) {
                        Reader bodyReader = new BufferedReader(
                                new InputStreamReader(response.body().byteStream(), "UTF-8"), 8192);
                        int[] stats = streamLibraryPageInto(bodyReader, accumulated, seenUuids, seenRawCardKeys);
                        countOnPage = stats[0];
                        newlyAdded = stats[1];
                        totalExpected = stats[2];
                        freshRawCards = stats[3];
                    }

                    // Сервер Bookmate v5 может ограничивать per_page: продолжаем запрашивать следующие страницы,
                    // пока приходят новые карточки (в т.ч. аудиокниги до текстовых) или не достигнут total из meta.
                    boolean hasMoreByMeta = (totalExpected > 0 && accumulated.size() < totalExpected && countOnPage > 0);
                    boolean hasMoreByNewItems = (countOnPage > 0 && (newlyAdded > 0 || freshRawCards > 0));
                    if ((hasMoreByMeta || hasMoreByNewItems) && page < LIBRARY_MAX_PAGES) {
                        loadLibraryPage(page + 1, accumulated, seenUuids, seenRawCardKeys, requestEpoch, isCompleteSnapshot, callback);
                    } else {
                        int totalRaw = seenRawCardKeys != null ? seenRawCardKeys.size() : accumulated.size();
                        int skippedNonText = Math.max(0, totalRaw - accumulated.size());
                        com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "Library sync OK: pages=" + page
                                + ", cards=" + totalRaw + ", text=" + accumulated.size()
                                + ", skippedNonText=" + skippedNonText);
                        if (isCompleteSnapshot != null) {
                            isCompleteSnapshot.set(!(hasMoreByMeta || hasMoreByNewItems));
                        }
                        postSuccessIfEpoch(callback, accumulated, requestEpoch);
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "Error parsing library page " + page, t);
                    com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "Library page " + page + " parse error", t);
                    if (t instanceof OutOfMemoryError) {
                        com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "OOM while parsing library page " + page);
                    }
                    if (isCompleteSnapshot != null) isCompleteSnapshot.set(false);
                    if (!accumulated.isEmpty()) {
                        postSuccessIfEpoch(callback, accumulated, requestEpoch);
                    } else {
                        postErrorIfEpoch(callback, "Ошибка загрузки библиотеки: " + t.getMessage(), requestEpoch);
                    }
                } finally {
                    response.close();
                }
            }
        });
    }

    /**
     * Загрузка списка книг для заданной полки (reading, to_read, done).
     */
    public void getShelfBooks(final String shelfType, final ApiCallback<List<Book>> callback) {
        getAllUserBooks(new ApiCallback<List<Book>>() {
            @Override
            public void onSuccess(List<Book> allBooks) {
                if (callback == null) return;
                List<Book> filtered = new ArrayList<>();
                for (Book b : allBooks) {
                    if (shelfType.equals(b.getShelfType())) {
                        filtered.add(b);
                    }
                }
                postSuccess(callback, filtered);
            }

            @Override
            public void onError(String errorMessage) {
                postError(callback, errorMessage);
            }
        });
    }

    public static class ParsedProgress {
        public double percent = 0.0;
        public int chapterIndex = 0;
        public int paragraphIndex = 0;
        public long timestamp = 0L;
        public String cfi = "";
        public String documentUuid = "";
    }

    public static class CfiPosition extends ApiCfiCodec.CfiPosition {
        public CfiPosition(int chapterIndex, int paragraphIndex, String rawCfi) {
            super(chapterIndex, paragraphIndex, rawCfi);
        }

        public CfiPosition(int chapterIndex, int paragraphIndex, int charOffset, String opfItemId, String rawCfi) {
            super(chapterIndex, paragraphIndex, charOffset, opfItemId, rawCfi);
        }
    }

    public static CfiPosition parseCfiPosition(String cfi) {
        ApiCfiCodec.CfiPosition res = ApiCfiCodec.parseCfiPosition(cfi);
        return new CfiPosition(res.chapterIndex, res.paragraphIndex, res.charOffset, res.opfItemId, res.rawCfi);
    }

    public static String buildCanonicalCfiWithDomPath(int originalOpfSpineIndex, String opfItemId, String domElemPath, int charOffset) {
        return ApiCfiCodec.buildCanonicalCfiWithDomPath(originalOpfSpineIndex, opfItemId, domElemPath, charOffset);
    }

    public static String buildCanonicalCfi(int originalOpfSpineIndex, String opfItemId, int paragraphDomIndex, int charOffset) {
        return ApiCfiCodec.buildCanonicalCfi(originalOpfSpineIndex, opfItemId, paragraphDomIndex, charOffset);
    }

    public static String buildCanonicalCfiEnd(int originalOpfSpineIndex, String opfItemId, int paragraphDomIndex, int charOffset) {
        return ApiCfiCodec.buildCanonicalCfiEnd(originalOpfSpineIndex, opfItemId, paragraphDomIndex, charOffset);
    }

    public static String buildCanonicalCfiEndFromStart(String startCfi, int fallbackSpine, String fallbackItemId, int fallbackPar, int fallbackOffset) {
        return ApiCfiCodec.buildCanonicalCfiEndFromStart(startCfi, fallbackSpine, fallbackItemId, fallbackPar, fallbackOffset);
    }

    public static String generateCfi(int chapterIndex, int paragraphIndex) {
        return ApiCfiCodec.generateCfi(chapterIndex, paragraphIndex);
    }

    public static String generateCfiEnd(int chapterIndex, int paragraphIndex) {
        return ApiCfiCodec.generateCfiEnd(chapterIndex, paragraphIndex);
    }

    private static String normalizeOutgoingCfi(String rawCfi, int chapterIndex, int paragraphIndex) {
        return ApiCfiCodec.normalizeOutgoingCfi(rawCfi, chapterIndex, paragraphIndex);
    }

    public static String stripEpubCfiWrapper(String cfi) {
        return ApiCfiCodec.stripEpubCfiWrapper(cfi);
    }

    public static String formatIsoWithTimezone(long timestamp) {
        return ApiCfiCodec.formatIsoWithTimezone(timestamp);
    }

    public static String generateSessionId() {
        return ApiCfiCodec.generateSessionId();
    }

    private static String extractDocumentUuidFromJson(JSONObject obj) {
        if (obj == null) return "";
        String direct = optCleanString(obj, "document_uuid");
        if (direct.isEmpty()) direct = optCleanString(obj, "documentUuid");
        if (!direct.isEmpty()) {
            return direct;
        }
        String[] nestedKeys = new String[] { "document", "book", "textbook", "text_book" };
        for (String key : nestedKeys) {
            JSONObject sub = obj.optJSONObject(key);
            if (sub != null) {
                if ("document".equals(key)) {
                    String u = optCleanString(sub, "uuid");
                    if (u.isEmpty()) u = optCleanString(sub, "id");
                    if (!u.isEmpty()) return u;
                }
                String nested = extractDocumentUuidFromJson(sub);
                if (!nested.isEmpty()) return nested;
            }
        }
        return "";
    }

    public static String extractCleanCoverUrl(@Nullable JSONObject bObj) {
        if (bObj == null) return "";
        String coverUrl = "";
        JSONObject coverObj = bObj.optJSONObject("cover");
        if (coverObj != null) {
            String[] keys = new String[]{"medium", "large", "small", "thumbnail", "url"};
            for (String k : keys) {
                String candidate = optCleanString(coverObj, k);
                if (!candidate.isEmpty() && !candidate.startsWith("{")) {
                    coverUrl = candidate;
                    break;
                }
            }
        }
        if (coverUrl.isEmpty()) {
            String direct = optCleanString(bObj, "cover_url");
            if (!direct.isEmpty() && !direct.startsWith("{")) {
                coverUrl = direct;
            }
        }
        if (coverUrl.isEmpty()) {
            Object rawCover = bObj.opt("cover");
            if (rawCover instanceof String) {
                String s = ((String) rawCover).trim();
                if (!s.isEmpty() && !"null".equalsIgnoreCase(s) && !s.startsWith("{")) {
                    coverUrl = s;
                }
            }
        }
        return coverUrl;
    }

    private static @Nullable String optCleanNullableUrl(JSONObject obj, String... keys) {
        if (obj == null || keys == null) return null;
        for (int i = 0; i < keys.length; i++) {
            String v = optCleanString(obj, keys[i]);
            if (!v.isEmpty()) return v;
        }
        return null;
    }

    public String fetchDocumentUuidSync(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return "";
        // 1. Получаем реальный document_uuid из REST-эндпоинтов Bookmate v5 (не подменяя его на bookUuid)
        String[] docEndpoints = new String[] {
                BASE_URL + "/books/" + bookUuid + "/metadata/v4",
                BASE_URL + "/books/" + bookUuid + "/manifest",
                BASE_URL + "/books/" + bookUuid
        };
        for (String url : docEndpoints) {
            Response response = null;
            try {
                Request req = createAuthRequestBuilder(url).get().build();
                response = httpClient.newCall(req).execute();
                if (response.code() == 401) {
                    checkAuthExpired(401, null, currentAuthEpoch());
                    return "";
                }
                if (response.isSuccessful() && response.body() != null) {
                    String body = response.body().string();
                    JSONObject json = new JSONObject(body);
                    String extracted = extractDocumentUuidFromJson(json);
                    if (!extracted.isEmpty() && !extracted.equals(bookUuid)) {
                        return extracted;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (response != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(response);
                }
            }
        }

        // 2. Fallback через whitelisted GraphQL TextBookCurrentProgress
        try {
            JSONObject gqlBody = GraphQLQueries.buildTextBookCurrentProgressBody(bookUuid);
            String gqlResp = executeGraphQLWithFallbackSync(gqlBody);
            if (gqlResp != null) {
                JSONObject rj = new JSONObject(gqlResp);
                JSONArray errs = rj.optJSONArray("errors");
                if (errs == null || errs.length() == 0) {
                    JSONObject data = rj.optJSONObject("data");
                    JSONObject tb = data != null ? data.optJSONObject("textBook") : null;
                    JSONObject doc = tb != null ? tb.optJSONObject("document") : null;
                    String docUuid = doc != null ? doc.optString("uuid", "") : "";
                    if (!docUuid.isEmpty() && !"null".equalsIgnoreCase(docUuid) && !docUuid.equals(bookUuid)) {
                        return docUuid;
                    }
                }
            }
        } catch (Exception ignored) {}

        return "";
    }

    public static String extractLibraryCardId(JSONObject card, JSONObject bObj, String bookUuid) {
        if (card == null) return "";
        String resolvedBookUuid = bookUuid;
        if ((resolvedBookUuid == null || resolvedBookUuid.isEmpty()) && bObj != null && bObj != card) {
            resolvedBookUuid = bObj.optString("uuid", "");
        }

        // 1. Проверяем вложенные обертки library_card / lc (в т.ч. внутри bObj для GET /books/{uuid})
        JSONObject[] wrappers = new JSONObject[] {
            card.optJSONObject("library_card"),
            card.optJSONObject("lc"),
            (bObj != null && bObj != card) ? bObj.optJSONObject("library_card") : null,
            (bObj != null && bObj != card) ? bObj.optJSONObject("lc") : null,
            card
        };
        boolean hasNestedBookObject = card.has("book") || card.has("audiobook") || card.has("comicbook") || card.has("text_book");

        for (JSONObject obj : wrappers) {
            if (obj == null) continue;
            for (String key : new String[]{"library_card_uuid", "library_card_id", "card_uuid", "card_id"}) {
                String v = obj.optString(key, "");
                if (!v.isEmpty() && !"null".equalsIgnoreCase(v)) {
                    return v;
                }
            }
            if (obj != card || hasNestedBookObject) {
                String u = obj.optString("uuid", "");
                if (!u.isEmpty() && !"null".equalsIgnoreCase(u)) {
                    return u;
                }
            } else {
                String u = obj.optString("uuid", "");
                if (!u.isEmpty() && !"null".equalsIgnoreCase(u) && resolvedBookUuid != null && !resolvedBookUuid.isEmpty() && !u.equals(resolvedBookUuid)) {
                    return u;
                }
            }
            String idStr = obj.optString("id", "");
            if (idStr.isEmpty() || "null".equalsIgnoreCase(idStr)) {
                long numId = obj.optLong("id", -1L);
                if (numId > 0) idStr = String.valueOf(numId);
            }
            if (!idStr.isEmpty() && !"null".equalsIgnoreCase(idStr)) {
                if (obj != card || hasNestedBookObject || resolvedBookUuid == null || resolvedBookUuid.isEmpty() || !idStr.equals(resolvedBookUuid)) {
                    return idStr;
                }
            }
        }
        return "";
    }

    private static double extractPositivePercentFromJson(JSONObject obj, String state, boolean allowPercentageKey) {
        if (obj == null) return 0.0;
        if (obj.has("reading_progress") && !obj.isNull("reading_progress")) {
            double rp = obj.optDouble("reading_progress", -1.0);
            if (!Double.isNaN(rp) && rp > 0.0) {
                if (rp < 1.0) {
                    return rp * 100.0;
                } else if (rp == 1.0) {
                    if ("finished".equalsIgnoreCase(state) || "read".equalsIgnoreCase(state)
                            || "completed".equalsIgnoreCase(state) || "done".equalsIgnoreCase(state)) {
                        return 100.0;
                    }
                    return 1.0;
                }
                return Math.min(100.0, rp);
            }
        }
        String[] keys = allowPercentageKey
                ? new String[] { "percent", "progress_percent", "percentage", "progress" }
                : new String[] { "percent", "progress_percent", "progress" };
        for (String key : keys) {
            if (!obj.has(key) || obj.isNull(key)) continue;
            double p = obj.optDouble(key, -1.0);
            if (Double.isNaN(p) || p <= 0.0) continue;
            if (p < 1.0) {
                if (obj.has("reading_progress")) {
                    return p;
                }
                return p * 100.0;
            } else if (p == 1.0) {
                if ("finished".equalsIgnoreCase(state) || "read".equalsIgnoreCase(state)
                        || "completed".equalsIgnoreCase(state) || "done".equalsIgnoreCase(state)) {
                    return 100.0;
                }
                return 1.0;
            }
            return Math.min(100.0, p);
        }
        return 0.0;
    }

    public static ParsedProgress extractProgress(JSONObject card, JSONObject bObj) {
        ParsedProgress result = new ParsedProgress();
        if (card == null) return result;

        JSONObject lcObj = card.optJSONObject("library_card");
        if (lcObj == null) lcObj = card.optJSONObject("lc");
        if (lcObj == null && bObj != null && bObj != card) {
            lcObj = bObj.optJSONObject("library_card");
            if (lcObj == null) lcObj = bObj.optJSONObject("lc");
        }

        String state = card.optString("state", "");
        if ((state.isEmpty() || "null".equalsIgnoreCase(state)) && lcObj != null) {
            state = lcObj.optString("state", "");
        }

        String lastReadAt = card.optString("last_read_at", "");
        boolean hasLastRead = !lastReadAt.isEmpty() && !"null".equalsIgnoreCase(lastReadAt);
        boolean hasUpdatedOrAdded = card.has("updated_at") || card.has("added_at")
                || card.has("accessed_at") || card.has("started_at") || card.has("finished_at")
                || (lcObj != null && (lcObj.has("updated_at") || lcObj.has("added_at")
                || lcObj.has("accessed_at") || lcObj.has("started_at") || lcObj.has("finished_at")));
        boolean hasPosObject = card.has("last_reading_position") || card.has("reading_position") || card.has("position")
                || (lcObj != null && (lcObj.has("last_reading_position") || lcObj.has("reading_position") || lcObj.has("position")));
        boolean hasNestedBook = card.has("book") || card.has("audiobook") || card.has("comicbook") || card.has("text_book");
        boolean isUserCard = hasLastRead || hasPosObject || lcObj != null
                || (hasNestedBook && (hasUpdatedOrAdded || card.has("reading_progress") || card.has("progress")))
                || (!state.isEmpty() && !"null".equalsIgnoreCase(state) && !"catalog".equalsIgnoreCase(state) && !"search".equalsIgnoreCase(state));

        // Если это не карточка пользователя (а элемент каталога или публичной полки), прогресс строго нулевой
        if (!isUserCard) {
            return result;
        }

        // 1. Приоритетные вложенные объекты позиции чтения (как в мобильном приложении на телефоне)
        JSONObject[] positionObjects = new JSONObject[] {
            card.optJSONObject("last_reading_position"),
            card.optJSONObject("reading_position"),
            card.optJSONObject("position"),
            lcObj != null ? lcObj.optJSONObject("last_reading_position") : null,
            lcObj != null ? lcObj.optJSONObject("reading_position") : null,
            lcObj != null ? lcObj.optJSONObject("position") : null
        };

        // 1. Поиск процента прочитанного в специализированных объектах позиции
        for (JSONObject obj : positionObjects) {
            if (obj == null) continue;
            double extracted = extractPositivePercentFromJson(obj, state, true);
            if (extracted > 0.0) {
                result.percent = extracted;
                break;
            }
        }

        // 2. Если во вложенных объектах процент не найден, проверяем свойства самой пользовательской карточки LibraryCard
        // В Bookmate API v5 GET /profile/library_cards возвращает карточки с полем reading_progress (0.0..1.0) и updated_at (unix sec) без last_read_at!
        boolean isPendingState = "pending".equalsIgnoreCase(state);
        boolean isPlannedOnly = ("to_read".equalsIgnoreCase(state) || "want_to_read".equalsIgnoreCase(state)
                || "planned".equalsIgnoreCase(state) || isPendingState);
        boolean allowCardPercentage = hasLastRead || hasPosObject || lcObj != null;
        if (result.percent <= 0.0 && (!isPlannedOnly || hasPosObject || isPendingState)) {
            JSONObject[] cardCandidates = new JSONObject[] { lcObj, card };
            for (JSONObject cObj : cardCandidates) {
                if (cObj == null) continue;
                double extracted = extractPositivePercentFromJson(cObj, state, allowCardPercentage || isPendingState);
                if (extracted > 0.0 && (!isPendingState || hasPosObject || extracted >= 0.5)) {
                    result.percent = extracted;
                    break;
                }
            }
        }

        // 3. Статус завершенности книги
        if (result.percent <= 0.0) {
            if ("finished".equalsIgnoreCase(state) || "read".equalsIgnoreCase(state) || "completed".equalsIgnoreCase(state) || "done".equalsIgnoreCase(state)) {
                result.percent = 100.0;
            }
        }

        // 4. Поиск индекса главы в объектах позиции чтения и самой карточке (но никогда не в метаданных книги bObj!)
        JSONObject[] allCandidates = new JSONObject[] {
            positionObjects[0], positionObjects[1], positionObjects[2],
            positionObjects[3], positionObjects[4], positionObjects[5],
            lcObj, card
        };

        for (JSONObject obj : allCandidates) {
            if (obj == null) continue;
            if (result.cfi.isEmpty() && obj.has("cfi") && !obj.isNull("cfi")) {
                JSONObject cfiSub = obj.optJSONObject("cfi");
                String cfiStr = (cfiSub != null) ? cfiSub.optString("start", "") : obj.optString("cfi", "");
                if (cfiStr != null && !cfiStr.trim().isEmpty() && !"null".equalsIgnoreCase(cfiStr.trim())) {
                    result.cfi = cfiStr.trim();
                }
            }
            if (result.documentUuid.isEmpty()) {
                String docStr = obj.optString("document_uuid", obj.optString("documentUuid", ""));
                if (docStr != null && !docStr.trim().isEmpty() && !"null".equalsIgnoreCase(docStr.trim())) {
                    result.documentUuid = docStr.trim();
                }
            }
            // В Bookmate v5 карточка часто содержит поле fragment вида "d=<documentUuid>&i=<fragId>:<percent>"
            if (obj.has("fragment") && !obj.isNull("fragment")) {
                String frag = obj.optString("fragment", "").trim();
                if (!frag.isEmpty() && !"null".equalsIgnoreCase(frag)) {
                    if (result.documentUuid.isEmpty()) {
                        Matcher dm = P_FRAG_DOC.matcher(frag);
                        if (dm.find()) {
                            result.documentUuid = dm.group(1);
                        }
                    }
                    if (result.percent <= 0.0 && !isPlannedOnly) {
                        int colon = frag.lastIndexOf(':');
                        if (colon > 0 && colon + 1 < frag.length()) {
                            try {
                                double fp = Double.parseDouble(frag.substring(colon + 1).trim());
                                if (!Double.isNaN(fp) && fp > 0.0 && fp <= 100.0) {
                                    result.percent = fp;
                                }
                            } catch (NumberFormatException ignored) {}
                        }
                    }
                }
            }
        }

        for (JSONObject obj : allCandidates) {
            if (obj == null) continue;
            int ch = -1;
            if (obj.has("chapter_index")) ch = obj.optInt("chapter_index", -1);
            else if (obj.has("chapter")) ch = obj.optInt("chapter", -1);
            else if (obj.has("chap_index")) ch = obj.optInt("chap_index", -1);
            else if (obj.has("chapter_number")) ch = obj.optInt("chapter_number", -1);

            if (ch >= 0) {
                result.chapterIndex = ch;
                break;
            }
        }

        // 5. Поиск параграфа / смещения
        for (JSONObject obj : allCandidates) {
            if (obj == null) continue;
            int par = -1;
            if (obj.has("paragraph_index")) par = obj.optInt("paragraph_index", -1);
            else if (obj.has("paragraph")) par = obj.optInt("paragraph", -1);
            else if (obj.has("point")) par = obj.optInt("point", -1);
            else if (obj.has("offset")) par = obj.optInt("offset", -1);

            if (par >= 0) {
                result.paragraphIndex = par;
                break;
            }
        }

        if (!result.cfi.isEmpty() && (result.chapterIndex == 0 || result.paragraphIndex == 0)) {
            CfiPosition parsedFromCard = parseCfiPosition(result.cfi);
            if (parsedFromCard != null) {
                if (result.chapterIndex == 0 && parsedFromCard.chapterIndex > 0) {
                    result.chapterIndex = parsedFromCard.chapterIndex;
                }
                if (result.paragraphIndex == 0 && parsedFromCard.paragraphIndex > 0) {
                    result.paragraphIndex = parsedFromCard.paragraphIndex;
                }
            }
        }

        // 6. Поиск максимальной временной метки (long timestamp, unix seconds или ISO-8601 строка)
        // в объектах позиции и самой карточке (включая added_at для newly added карточек)
        final boolean isPlannedState = isPlannedShelfState(state);
        long maxTs = 0L;
        JSONObject[] tsCandidates = new JSONObject[] {
            positionObjects[0], positionObjects[1], positionObjects[2],
            positionObjects[3], positionObjects[4], positionObjects[5],
            lcObj, card
        };
        String[] tsKeys = new String[] {
            "timestamp", "last_read_at", "updated_at", "read_at",
            "accessed_at", "finished_at", "started_at", "added_at"
        };
        for (JSONObject obj : tsCandidates) {
            if (obj == null) continue;
            for (String key : tsKeys) {
                if (!obj.has(key) || obj.isNull(key)) continue;
                long ts = obj.optLong(key, 0L);
                if (ts == 0L) ts = parseIsoTimestamp(obj.optString(key, null));
                if (ts > 0L) {
                    if (ts < 100000000000L) ts *= 1000L;
                    if (ts > maxTs) maxTs = ts;
                }
            }
        }
        if (maxTs > 0L) {
            result.timestamp = maxTs;
        } else if (isPlannedState && result.timestamp > 0L) {
            // noop
        }
        // ВАЖНО: Если сервер не прислал timestamp, оставляем 0L, а НЕ System.currentTimeMillis()!
        // Иначе чужая карточка со свежим текущим временем затрет реальный локальный прогресс чтения.
        if (result.timestamp <= 0) {
            result.timestamp = 0L;
        }

        // 7. Защита от искажения 100% (только если позиция чтения пуста при state="reading" и chapter==0 и ровно >=99.9%)
        if (result.percent >= 99.9 && "reading".equalsIgnoreCase(state) && result.chapterIndex == 0 && !hasPosObject && !hasLastRead) {
            result.percent = 0.0;
        }
        if ("finished".equalsIgnoreCase(state) || "read".equalsIgnoreCase(state) || "completed".equalsIgnoreCase(state) || "done".equalsIgnoreCase(state)) {
            result.percent = 100.0;
        }

        return result;
    }

    /**
     * Проверяет, является ли карточка каталога/библиотеки аудиокнигой, подкастом, комиксом
     * или иным нетекстовым изданием, которое нельзя скачать и открыть как текстовую книгу.
     * Загруженные личные файлы пользователя (isUploadedUserBook) никогда не отсеиваются.
     */
    public static boolean isNonTextOrAudioBookCard(JSONObject card, JSONObject bObj, boolean isUploadedUserBook) {
        if (isUploadedUserBook) return false;
        if (card == null) return true;
        if (card.has("audiobook") && !card.has("book") && !card.has("text_book")) {
            return true;
        }
        if (card.has("comicbook") && !card.has("book") && !card.has("text_book")) {
            return true;
        }
        if (card.optBoolean("is_audiobook", false)) return true;
        if (bObj != null && bObj.optBoolean("is_audiobook", false)) return true;

        String[] typeCandidates = new String[] {
                card.optString("type", ""),
                card.optString("kind", ""),
                card.optString("__typename", ""),
                bObj != null ? bObj.optString("type", "") : "",
                bObj != null ? bObj.optString("kind", "") : "",
                bObj != null ? bObj.optString("__typename", "") : ""
        };
        for (String raw : typeCandidates) {
            if (raw == null || raw.isEmpty()) continue;
            String t = raw.trim().toLowerCase(Locale.US);
            if ("audiobook".equals(t) || "audio_book".equals(t) || "audio".equals(t)
                    || "podcast".equals(t) || "podcast_episode".equals(t)
                    || "comicbook".equals(t) || "comic_book".equals(t) || "comic".equals(t)) {
                return true;
            }
        }
        if (bObj != null) {
            if (bObj.has("can_be_read") && !bObj.isNull("can_be_read") && !bObj.optBoolean("can_be_read", true)) {
                return true;
            }
        }
        return false;
    }

    private Book parseBookFromCard(JSONObject card) {
        if (card == null) return null;

        JSONObject bObj = card.optJSONObject("book");
        if (bObj == null) bObj = card.optJSONObject("text_book");
        if (bObj == null) bObj = card;

        String fileUrl = bObj.optString("file_url", bObj.optString("download_url", bObj.optString("document_url", "")));
        if (fileUrl.isEmpty() || "null".equalsIgnoreCase(fileUrl)) {
            fileUrl = card.optString("file_url", card.optString("download_url", card.optString("document_url", "")));
        }
        if ("null".equalsIgnoreCase(fileUrl)) fileUrl = "";

        // ВАЖНО: bObj.is_uploaded / bObj.uploaded на сервере Яндекса нередко true и у обычных издательских книг каталога;
        // признаком личного файла считаем только флаги самой карточки (card), fileUrl или bObj.is_user_book/is_private/kind.
        boolean isUploadedUserBook = card.optBoolean("is_user_book", false)
                || card.optBoolean("is_uploaded", false)
                || card.optBoolean("uploaded", false)
                || card.optBoolean("is_private", false)
                || bObj.optBoolean("is_user_book", false)
                || bObj.optBoolean("is_private", false)
                || "user_book".equalsIgnoreCase(card.optString("kind", ""))
                || "user_book".equalsIgnoreCase(bObj.optString("kind", ""))
                || !fileUrl.isEmpty();

        if (isNonTextOrAudioBookCard(card, bObj, isUploadedUserBook)) {
            return null;
        }

        String uuid = bObj.optString("uuid", card.optString("book_uuid", card.optString("uuid", "")));
        if (uuid == null || uuid.isEmpty()) return null;

        String title = bObj.optString("title", bObj.optString("name", "Без названия"));

        // Комплексный парсинг полного ФИО авторов
        String authorText = parseAuthorString(bObj, card);

        // Корректный парсинг обложки (без преобразования JSONObject.NULL в "null" или объекта в "{...}")
        String coverUrl = extractCleanCoverUrl(bObj);

        // Комплексный парсинг прогресса и позиции чтения из всех возможных полей Bookmate
        ParsedProgress pr = extractProgress(card, bObj);

        // Определение полки по состоянию Bookmate (учитываем вложенный bObj.library_card из GET /books/{uuid})
        JSONObject lc = card.optJSONObject("library_card");
        if (lc == null) lc = card.optJSONObject("lc");
        if (lc == null && bObj != card) {
            lc = bObj.optJSONObject("library_card");
            if (lc == null) lc = bObj.optJSONObject("lc");
        }
        String state = optCleanString(card, "state");
        if (state.isEmpty() && lc != null) {
            state = optCleanString(lc, "state");
        }
        if (state.isEmpty() && bObj != card) {
            state = optCleanString(bObj, "state");
        }
        String mappedShelf;
        if ("want_to_read".equalsIgnoreCase(state) || "to_read".equalsIgnoreCase(state)
                || "planned".equalsIgnoreCase(state) || "pending".equalsIgnoreCase(state)
                || "wishlist".equalsIgnoreCase(state) || "in_library".equalsIgnoreCase(state)
                || "saved".equalsIgnoreCase(state)) {
            mappedShelf = isUploadedUserBook ? "user_books" : "to_read";
            // Если карточка на сервере явно в «Ещё не читаю / В планах», остаточный 100% от прошлого чтения
            // не имеет права перекидывать её обратно в «Законченные»
            if (pr.percent >= 99.0) {
                pr.percent = 0.0;
                pr.chapterIndex = 0;
                pr.paragraphIndex = 0;
            }
        } else if ("finished".equalsIgnoreCase(state) || "read".equalsIgnoreCase(state) || "completed".equalsIgnoreCase(state) || "done".equalsIgnoreCase(state)) {
            mappedShelf = "done";
            if (pr.percent >= 99.0) pr.percent = 100.0;
        } else if ("reading".equalsIgnoreCase(state) || "in_progress".equalsIgnoreCase(state) || "listening".equalsIgnoreCase(state)) {
            mappedShelf = "reading";
            if (pr.percent >= 99.5 && pr.chapterIndex == 0) {
                pr.percent = 0.0;
            }
        } else if (pr.percent >= 99.5 && pr.chapterIndex > 0) {
            mappedShelf = "done";
            pr.percent = 100.0;
        } else if (pr.percent > 0.0 && pr.percent < 99.5) {
            mappedShelf = "reading";
        } else if (isUploadedUserBook) {
            mappedShelf = "user_books";
        } else {
            mappedShelf = "to_read";
        }

        // Парсинг аннотации (ограничиваем длину для экономии RAM на 48 MB устройствах с 1000+ книгами)
        String rawAnn = bObj.optString("annotation", bObj.optString("editor_annotation", bObj.optString("description", "")));
        String cleanAnn = "";
        if (rawAnn != null && !rawAnn.trim().isEmpty() && !rawAnn.equals("null")) {
            if (rawAnn.length() > 2400) {
                rawAnn = rawAnn.substring(0, 2400);
            }
            cleanAnn = android.text.Html.fromHtml(rawAnn).toString().trim().replaceAll("\\s+", " ");
            if (cleanAnn.length() > 800) {
                cleanAnn = cleanAnn.substring(0, 797).trim() + "…";
            }
        }

        Book book = new Book();
        book.setUuid(uuid);
        book.setUserBook(isUploadedUserBook);
        if (!fileUrl.isEmpty()) {
            book.setFileUrl(fileUrl);
        }

        String cardId = extractLibraryCardId(card, bObj, uuid);
        if (!cardId.isEmpty()) {
            book.setLibraryCardId(cardId);
        }

        String docUuid = bObj.optString("document_uuid", card.optString("document_uuid", ""));
        if ((docUuid == null || docUuid.isEmpty() || "null".equalsIgnoreCase(docUuid))
                && pr.documentUuid != null && !pr.documentUuid.isEmpty()) {
            docUuid = pr.documentUuid;
        }
        if (docUuid != null && !docUuid.isEmpty() && !"null".equalsIgnoreCase(docUuid)) {
            book.setDocumentUuid(docUuid);
        }
        if (pr.cfi != null && !pr.cfi.isEmpty()) {
            book.setCfi(pr.cfi);
        }

        book.setTitle(title);
        book.setAuthor(authorText);
        book.setAnnotation(cleanAnn);
        book.setCoverUrl(coverUrl);
        book.setPercent(pr.percent);
        book.setCurrentChapterIndex(pr.chapterIndex);
        book.setCurrentParagraphIndex(pr.paragraphIndex);
        book.setShelfType(mappedShelf);
        book.setLastReadTimestamp(pr.timestamp);
        if ("removed".equalsIgnoreCase(state)
                || card.optBoolean("removed", false)
                || (lc != null && lc.optBoolean("removed", false))) {
            book.setRemoved(true);
            book.setShelfType("removed");
        }
        long changesCount = card.optLong("changes_count", 0L);
        if (changesCount <= 0L && lc != null) changesCount = lc.optLong("changes_count", 0L);
        if (changesCount <= 0L && bObj != card) changesCount = bObj.optLong("changes_count", 0L);
        if (changesCount > 0L) book.setChangesCount(changesCount);
        long updatedMs = extractFieldTimestampMs(card, "updated_at");
        if (updatedMs <= 0L) updatedMs = extractFieldTimestampMs(card, "accessed_at");
        if (updatedMs <= 0L && lc != null) {
            updatedMs = extractFieldTimestampMs(lc, "updated_at");
            if (updatedMs <= 0L) updatedMs = extractFieldTimestampMs(lc, "accessed_at");
        }
        if (updatedMs <= 0L && bObj != card) {
            updatedMs = extractFieldTimestampMs(bObj, "updated_at");
            if (updatedMs <= 0L) updatedMs = extractFieldTimestampMs(bObj, "accessed_at");
        }
        if (updatedMs <= 0L) updatedMs = pr.timestamp;
        book.setUpdatedAtMs(updatedMs);
        long addedMs = extractFieldTimestampMs(card, "created_at");
        if (addedMs <= 0L) addedMs = extractFieldTimestampMs(card, "added_at");
        if (addedMs <= 0L) addedMs = extractFieldTimestampMs(card, "started_at");
        if (addedMs <= 0L && lc != null) {
            addedMs = extractFieldTimestampMs(lc, "created_at");
            if (addedMs <= 0L) addedMs = extractFieldTimestampMs(lc, "added_at");
            if (addedMs <= 0L) addedMs = extractFieldTimestampMs(lc, "started_at");
        }
        if (addedMs <= 0L && bObj != card) {
            addedMs = extractFieldTimestampMs(bObj, "created_at");
            if (addedMs <= 0L) addedMs = extractFieldTimestampMs(bObj, "added_at");
            if (addedMs <= 0L) addedMs = extractFieldTimestampMs(bObj, "started_at");
        }
        if (addedMs <= 0L) addedMs = updatedMs;
        book.setAddedAtMs(addedMs);
        extractSeriesAndAuthorMeta(card, bObj, book);

        AudioMeta audioMeta = extractLinkedAudioMeta(card, bObj);
        if (audioMeta != null && audioMeta.hasAudio()) {
            book.setLinkedAudioUuid(audioMeta.audioUuid);
            book.setAudioPercent(audioMeta.percent);
            book.setAudioUpdatedAt(audioMeta.updatedAt);
        }

        return book;
    }

    public static void extractSeriesAndAuthorMeta(JSONObject card, JSONObject bObj, Book book) {
        if (book == null) return;
        JSONObject srcBook = (bObj != null) ? bObj : card;
        if (srcBook == null) return;

        JSONArray seriesArr = srcBook.optJSONArray("series_list");
        if ((seriesArr == null || seriesArr.length() == 0) && card != null && card != srcBook) {
            seriesArr = card.optJSONArray("series_list");
        }
        if (seriesArr != null && seriesArr.length() > 0) {
            JSONObject s0 = seriesArr.optJSONObject(0);
            if (s0 != null) {
                String sUuid = s0.optString("uuid", "").trim();
                String sTitle = s0.optString("title", s0.optString("name", "")).trim();
                int pos = s0.optInt("position", -1);
                String posLabel = s0.optString("position_label", "").trim();
                int totalParts = s0.optInt("parts_count", 0);
                int order = (pos >= 0) ? (pos + 1) : 0;
                if (order == 0 && !posLabel.isEmpty()) {
                    try {
                        order = Integer.parseInt(posLabel.replaceAll("[^0-9].*$", ""));
                    } catch (Exception ignored) {}
                }
                if (!sUuid.isEmpty() && !"null".equalsIgnoreCase(sUuid)) {
                    book.setSeriesUuid(sUuid);
                }
                if (!sTitle.isEmpty() && !"null".equalsIgnoreCase(sTitle)) {
                    book.setSeriesTitle(sTitle);
                }
                if (order > 0) {
                    book.setSeriesOrder(order);
                }
                if (!posLabel.isEmpty() && !"null".equalsIgnoreCase(posLabel)) {
                    book.setSeriesOrderLabel(posLabel);
                } else if (order > 0) {
                    book.setSeriesOrderLabel(String.valueOf(order));
                }
                if (totalParts > 0) {
                    book.setSeriesTotal(totalParts);
                }
            }
        }

        JSONArray authArr = srcBook.optJSONArray("authors_objects");
        if (authArr == null || authArr.length() == 0) {
            authArr = srcBook.optJSONArray("authors");
        }
        if (authArr != null && authArr.length() > 0) {
            StringBuilder au = new StringBuilder();
            for (int i = 0; i < authArr.length(); i++) {
                JSONObject aObj = authArr.optJSONObject(i);
                if (aObj == null) continue;
                String aUuid = aObj.optString("uuid", "").trim();
                if (!aUuid.isEmpty() && !"null".equalsIgnoreCase(aUuid)) {
                    if (au.length() > 0) au.append(',');
                    au.append(aUuid);
                }
            }
            if (au.length() > 0) {
                book.setAuthorUuids(au.toString());
            }
        }
    }

    private static class AudioMeta {
        String audioUuid = "";
        double percent = 0.0;
        long updatedAt = 0L;

        boolean hasAudio() {
            return audioUuid != null && !audioUuid.isEmpty() && !"null".equalsIgnoreCase(audioUuid);
        }
    }

    private AudioMeta extractLinkedAudioMeta(JSONObject card, JSONObject bObj) {
        try {
            AudioMeta meta = new AudioMeta();
            JSONObject audioObj = null;
            JSONObject[] containers = new JSONObject[] { bObj, card };
            String[] objKeys = new String[] { "linked_audiobook", "linkedAudioBook", "audio_book", "audiobook" };
            for (JSONObject c : containers) {
                if (c == null) continue;
                for (String k : objKeys) {
                    JSONObject sub = c.optJSONObject(k);
                    if (sub != null) {
                        audioObj = sub;
                        break;
                    }
                }
                if (audioObj != null) break;
            }
            // Если сама карточка является текстовой книгой, аудиообъект внутри card.optJSONObject("audiobook")
            // или связанные поля audiobook_uuid / linked_audio_uuid могут присутствовать опционально.
            if (audioObj != null) {
                meta.audioUuid = audioObj.optString("uuid", audioObj.optString("id", ""));
                ParsedProgress apr = extractProgress(audioObj, audioObj.optJSONObject("progress"));
                meta.percent = apr.percent;
                meta.updatedAt = apr.timestamp;
            }
            if (!meta.hasAudio()) {
                String[] idKeys = new String[] { "linked_audio_uuid", "audiobook_uuid", "linked_audiobook_uuid" };
                for (JSONObject c : containers) {
                    if (c == null) continue;
                    for (String k : idKeys) {
                        String val = c.optString(k, "");
                        if (val != null && !val.isEmpty() && !"null".equalsIgnoreCase(val)) {
                            meta.audioUuid = val;
                            break;
                        }
                    }
                    if (meta.hasAudio()) break;
                }
            }
            if (meta.hasAudio() && meta.percent <= 0.0) {
                for (JSONObject c : containers) {
                    if (c == null) continue;
                    JSONObject ap = c.optJSONObject("audio_progress");
                    if (ap != null) {
                        double p = ap.optDouble("percent", ap.optDouble("progress", 0.0));
                        if (p > 0.0 && p <= 1.0) p *= 100.0;
                        meta.percent = Math.max(0.0, Math.min(100.0, p));
                        long ts = ap.optLong("updated_at", 0L);
                        if (ts <= 0L) ts = parseIsoTimestamp(ap.optString("updated_at", null));
                        if (ts > 0 && ts < 100000000000L) ts *= 1000L;
                        if (ts > 0L) meta.updatedAt = ts;
                        break;
                    }
                }
            }
            return meta.hasAudio() ? meta : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String parseAuthorString(JSONObject bObj, JSONObject card) {
        // 1. Проверяем authors_text
        String authorsText = bObj != null ? bObj.optString("authors_text", "") : "";
        if (authorsText.isEmpty() && card != null) {
            authorsText = card.optString("authors_text", "");
        }

        // 2. Извлекаем авторов из массива authors / authors_objects
        JSONArray arr = bObj != null ? bObj.optJSONArray("authors") : null;
        if (arr == null && bObj != null) arr = bObj.optJSONArray("authors_objects");
        if (arr == null && card != null) arr = card.optJSONArray("authors");

        String fullFromArr = "";
        if (arr != null && arr.length() > 0) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                Object item = arr.opt(i);
                String name = extractPersonName(item);
                if (!name.isEmpty()) {
                    if (sb.length() > 0) sb.append(", ");
                    sb.append(name);
                }
            }
            fullFromArr = sb.toString().trim();
        }

        // 3. Извлекаем автора из одиночного объекта author
        JSONObject aObj = bObj != null ? bObj.optJSONObject("author") : null;
        if (aObj == null && card != null) aObj = card.optJSONObject("author");
        String fullFromObj = "";
        if (aObj != null) {
            fullFromObj = extractPersonName(aObj);
        }

        // Выбираем наиболее информативное имя
        if (!fullFromArr.isEmpty()) {
            return fullFromArr;
        }
        if (!fullFromObj.isEmpty()) {
            return fullFromObj;
        }
        if (isValidAuthor(authorsText)) {
            return authorsText.trim();
        }

        String singleAuthor = bObj != null ? bObj.optString("author", "") : "";
        if (isValidAuthor(singleAuthor)) {
            return singleAuthor.trim();
        }

        if (bObj != null && bObj.has("authors") && bObj.opt("authors") instanceof String) {
            String sAuthors = bObj.optString("authors", "");
            if (isValidAuthor(sAuthors)) {
                return sAuthors.trim();
            }
        }

        return "Автор не указан";
    }

    private String extractPersonName(Object item) {
        if (item == null) return "";
        if (item instanceof String) {
            return ((String) item).trim();
        }
        if (item instanceof JSONObject) {
            JSONObject obj = (JSONObject) item;
            String fn = obj.optString("first_name", "").trim();
            String mn = obj.optString("middle_name", "").trim();
            String ln = obj.optString("last_name", "").trim();
            String full = obj.optString("full_name", obj.optString("name", "")).trim();

            if (!ln.isEmpty() && !fn.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                sb.append(fn).append(" ");
                if (!mn.isEmpty()) sb.append(mn).append(" ");
                sb.append(ln);
                return sb.toString().trim();
            }
            if (!full.isEmpty()) {
                if (!ln.isEmpty() && !full.contains(ln)) {
                    return (full + " " + ln).trim();
                }
                return full;
            }
            if (!ln.isEmpty()) return ln;
            if (!fn.isEmpty()) return fn;
        }
        return "";
    }

    private static long parseIsoTimestamp(String iso) {
        return ServerTimeClock.parseIso8601ToEpochMs(iso);
    }

    private static long extractFieldTimestampMs(JSONObject obj, String key) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) return 0L;
        long raw = obj.optLong(key, 0L);
        if (raw == 0L) raw = ServerTimeClock.parseIso8601ToEpochMs(obj.optString(key, null));
        if (raw > 0L && raw < 100_000_000_000L) raw *= 1000L;
        return raw;
    }

    private boolean isValidAuthor(String text) {
        if (text == null) return false;
        String t = text.trim();
        return !t.isEmpty() && !"null".equalsIgnoreCase(t) && !"undefined".equalsIgnoreCase(t);
    }

    /**
     * Ищет в массиве library_cards карточку, принадлежащую конкретной книге bookUuid.
     * В Bookmate API v5 GET /profile/library_cards?book_uuid=... может вернуть общий список всех карточек,
     * поэтому брать arr.getJSONObject(0) без сверки book.uuid нельзя!
     */
    public static JSONObject findMatchingLibraryCardInArray(JSONArray arr, String bookUuid) {
        if (arr == null || arr.length() == 0) return null;
        if (bookUuid == null || bookUuid.isEmpty()) return arr.optJSONObject(0);

        for (int i = 0; i < arr.length(); i++) {
            JSONObject card = arr.optJSONObject(i);
            if (card == null) continue;
            JSONObject bObj = card.optJSONObject("book");
            if (bObj == null) bObj = card.optJSONObject("audiobook");
            if (bObj == null) bObj = card.optJSONObject("comicbook");
            if (bObj == null) bObj = card.optJSONObject("text_book");

            String candidateBookUuid = bObj != null ? bObj.optString("uuid", "") : "";
            if (candidateBookUuid.isEmpty()) {
                candidateBookUuid = card.optString("book_uuid", "");
            }
            if (bookUuid.equals(candidateBookUuid)) {
                return card;
            }
            // На случай если сама карточка индексирована по bookUuid
            if (bObj == null && bookUuid.equals(card.optString("uuid", ""))) {
                return card;
            }
        }
        return null;
    }

    private JSONObject findLibraryCardObjectForBookSync(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return null;
        long epoch = currentAuthEpoch();
        java.util.Set<String> seenCardKeys = new java.util.HashSet<>();
        for (int pass = 0; pass <= LIBRARY_MAX_PAGES; pass++) {
            if (!isEpochActive(epoch)) return null;
            String url = (pass == 0)
                    ? (BASE_URL + "/profile/library_cards?book_uuid=" + bookUuid + "&per_page=" + LIBRARY_PAGE_SIZE)
                    : (BASE_URL + "/profile/library_cards?per_page=" + LIBRARY_PAGE_SIZE + "&page=" + pass);
            Response resp = null;
            try {
                Request req = createAuthRequestBuilder(url).get().build();
                resp = httpClient.newCall(req).execute();
                if (resp.code() == 401) {
                    checkAuthExpired(401, null, epoch);
                    return null;
                }
                if (!resp.isSuccessful() || resp.body() == null) {
                    if (pass == 0) continue;
                    break;
                }
                String body = resp.body().string();
                if (body.isEmpty()) {
                    if (pass == 0) continue;
                    break;
                }
                JSONObject json = new JSONObject(body);
                JSONArray arr = json.optJSONArray("library_cards");
                if (arr == null) arr = json.optJSONArray("objects");
                if (arr == null) arr = json.optJSONArray("items");
                if (arr == null || arr.length() == 0) {
                    if (pass == 0) continue;
                    break;
                }
                JSONObject matched = findMatchingLibraryCardInArray(arr, bookUuid);
                if (matched != null) {
                    return matched;
                }
                if (pass > 0) {
                    int newOnPage = 0;
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject c = arr.optJSONObject(i);
                        if (c == null) continue;
                        String k = c.optString("uuid", c.optString("id", ""));
                        if (!k.isEmpty() && seenCardKeys.add(k)) {
                            newOnPage++;
                        }
                    }
                    if (newOnPage == 0) {
                        break;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (resp != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                }
            }
        }
        return null;
    }

    /**
     * Синхронный поиск UUID карточки библиотеки (library_card.uuid) для заданной книги.
     */
    private String findLibraryCardUuidForBookSync(String bookUuid) {
        JSONObject matched = findLibraryCardObjectForBookSync(bookUuid);
        if (matched != null) {
            String resolved = extractLibraryCardId(matched, matched.optJSONObject("book"), bookUuid);
            if (!resolved.isEmpty()) {
                return resolved;
            }
        }
        return "";
    }

    /**
     * Запрос актуальной позиции чтения из облака Яндекса с поддержкой GraphQL (EPUB CFI) и Bookmate API.
     */
    public void getReadingProgress(final String bookUuid, final ApiCallback<ReadingProgress> callback) {
        if (bookUuid == null || bookUuid.isEmpty()) {
            postError(callback, "Пустой UUID книги");
            return;
        }
        final long requestEpoch = currentAuthEpoch();
        if (!com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().tryExecuteNetwork(new Runnable() {
            @Override
            public void run() {
                if (!isEpochActive(requestEpoch)) {
                    postError(callback, "auth_epoch_changed");
                    return;
                }
                try {
                    if (!isEpochActive(requestEpoch)) return;
                    // 1. Попытка запроса точной позиции чтения через GraphQL Gateway с автоматическим fallback
                    String gqlCfiStart = null;
                    try {
                        JSONObject gqlBody = GraphQLQueries.buildTextBookCurrentProgressBody(bookUuid);

                        String respStr = executeGraphQLWithFallbackSync(gqlBody);
                        if (respStr != null) {
                            JSONObject rj = new JSONObject(respStr);
                            JSONObject data = rj.optJSONObject("data");
                            if (data != null) {
                                JSONObject tb = data.optJSONObject("textBook");
                                if (tb != null) {
                                    JSONObject doc = tb.optJSONObject("document");
                                    if (doc != null) {
                                        JSONObject curPos = doc.optJSONObject("currentPosition");
                                        if (curPos != null) {
                                            JSONObject cfiObj = curPos.optJSONObject("cfi");
                                            if (cfiObj != null) {
                                                gqlCfiStart = cfiObj.optString("start", null);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Exception ignored) {}

                    // 2. Запрос карточки библиотеки для извлечения процента и cardId (с постраничным поиском)
                    double cardPercent = 0.0;
                    String cardId = "";
                    long cardTs = 0L;
                    int cardChapter = 0;
                    int cardParagraph = 0;
                    String cardCfi = "";
                    String cardDocUuid = "";
                    AudioMeta linkedAudioMeta = null;

                    try {
                        JSONObject card = findLibraryCardObjectForBookSync(bookUuid);
                        if (card != null) {
                            JSONObject bObj = card.optJSONObject("book");
                            ParsedProgress pr = extractProgress(card, bObj);
                            cardPercent = pr.percent;
                            cardChapter = pr.chapterIndex;
                            cardParagraph = pr.paragraphIndex;
                            cardTs = pr.timestamp;
                            cardCfi = pr.cfi != null ? pr.cfi : "";
                            cardDocUuid = pr.documentUuid != null ? pr.documentUuid : "";
                            cardId = extractLibraryCardId(card, bObj, bookUuid);
                            linkedAudioMeta = extractLinkedAudioMeta(card, bObj);
                        }
                    } catch (Exception ignored) {}

                    // 3. Синтез наиболее точного прогресса
                    String effectiveCfi = (gqlCfiStart != null && !gqlCfiStart.isEmpty()) ? gqlCfiStart : cardCfi;
                    int finalChapter = cardChapter;
                    int finalParagraph = cardParagraph;
                    if (effectiveCfi != null && !effectiveCfi.isEmpty()) {
                        CfiPosition pos = parseCfiPosition(effectiveCfi);
                        finalChapter = pos.chapterIndex;
                        finalParagraph = pos.paragraphIndex;
                    }

                    if ((effectiveCfi != null && !effectiveCfi.isEmpty()) || cardPercent > 0.0 || !cardId.isEmpty()) {
                        // Не подставляем System.currentTimeMillis() при отсутствии серверного времени — оставляем 0L,
                        // чтобы облачный прогресс без таймштампа не перезаписывал свежее локальное чтение
                        final ReadingProgress progress = new ReadingProgress(
                                bookUuid, cardPercent, finalChapter, finalParagraph, 0,
                                cardTs > 0 ? cardTs : 0L
                        );
                        if (!cardId.isEmpty()) {
                            progress.setLibraryCardId(cardId);
                        }
                        if (!cardDocUuid.isEmpty()) {
                            progress.setDocumentUuid(cardDocUuid);
                        }
                        if (effectiveCfi != null && !effectiveCfi.isEmpty()) {
                            progress.setCfi(effectiveCfi);
                        }
                        if (linkedAudioMeta != null && linkedAudioMeta.hasAudio()) {
                            progress.setLinkedAudioUuid(linkedAudioMeta.audioUuid);
                            progress.setAudioPercent(linkedAudioMeta.percent);
                            progress.setAudioUpdatedAt(linkedAudioMeta.updatedAt);
                        }
                        progress.setSyncedWithServer(true);
                        postSuccessIfEpoch(callback, progress, requestEpoch);
                        return;
                    }

                    // 4. Если ничего не найдено, запускаем fallback
                    if (isEpochActive(requestEpoch)) {
                        getReadingProgressFallback(bookUuid, requestEpoch, callback);
                    }
                } catch (Exception e) {
                    if (isEpochActive(requestEpoch)) {
                        getReadingProgressFallback(bookUuid, requestEpoch, callback);
                    }
                }
            }
        })) {
            postError(callback, "Очередь сетевых запросов переполнена");
        }
    }

    private void getReadingProgressFallback(final String bookUuid, final long requestEpoch, final ApiCallback<ReadingProgress> callback) {
        String endpoint = BASE_URL + "/books/" + bookUuid + "/state";
        Request request = createAuthRequestBuilder(endpoint).get().build();

        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                if (isEpochActive(requestEpoch)) {
                    getReadingProgressFallbackCards(bookUuid, requestEpoch, callback);
                }
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                if (!isEpochActive(requestEpoch)) {
                    response.close();
                    return;
                }
                if (response.code() == 401) {
                    checkAuthExpired(401, null, requestEpoch);
                    response.close();
                    postErrorIfEpoch(callback, "HTTP 401", requestEpoch);
                    return;
                }
                if (!response.isSuccessful()) {
                    response.close();
                    getReadingProgressFallbackCards(bookUuid, requestEpoch, callback);
                    return;
                }
                try {
                    String body = response.body().string();
                    JSONObject json = new JSONObject(body);
                    JSONObject card = json.optJSONObject("library_card");
                    if (card == null) card = json;
                    ParsedProgress pr = extractProgress(card, card.optJSONObject("book"));
                    final ReadingProgress progress = new ReadingProgress(bookUuid, pr.percent, pr.chapterIndex, pr.paragraphIndex, 0, pr.timestamp);
                    if (pr.cfi != null && !pr.cfi.isEmpty()) progress.setCfi(pr.cfi);
                    if (pr.documentUuid != null && !pr.documentUuid.isEmpty()) progress.setDocumentUuid(pr.documentUuid);
                    String cardId = extractLibraryCardId(card, card.optJSONObject("book"), bookUuid);
                    if (!cardId.isEmpty()) {
                        progress.setLibraryCardId(cardId);
                    }
                    progress.setSyncedWithServer(true);
                    postSuccessIfEpoch(callback, progress, requestEpoch);
                } catch (Exception e) {
                    getReadingProgressFallbackCards(bookUuid, requestEpoch, callback);
                } finally {
                    response.close();
                }
            }
        });
    }

    private void getReadingProgressFallbackCards(final String bookUuid, final long requestEpoch, final ApiCallback<ReadingProgress> callback) {
        String endpoint = BASE_URL + "/profile/library_cards/" + bookUuid;
        Request request = createAuthRequestBuilder(endpoint).get().build();

        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                postErrorIfEpoch(callback, "Сетевая ошибка: " + e.getMessage(), requestEpoch);
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                if (!isEpochActive(requestEpoch)) {
                    response.close();
                    return;
                }
                if (!response.isSuccessful()) {
                    int code = response.code();
                    if (code == 401) checkAuthExpired(401, null, requestEpoch);
                    response.close();
                    postErrorIfEpoch(callback, "HTTP " + code, requestEpoch);
                    return;
                }
                try {
                    String body = response.body().string();
                    JSONObject json = new JSONObject(body);
                    JSONObject card = json.optJSONObject("library_card");
                    if (card == null) card = json;
                    ParsedProgress pr = extractProgress(card, card.optJSONObject("book"));
                    final ReadingProgress progress = new ReadingProgress(bookUuid, pr.percent, pr.chapterIndex, pr.paragraphIndex, 0, pr.timestamp);
                    if (pr.cfi != null && !pr.cfi.isEmpty()) progress.setCfi(pr.cfi);
                    if (pr.documentUuid != null && !pr.documentUuid.isEmpty()) progress.setDocumentUuid(pr.documentUuid);
                    String cardId = extractLibraryCardId(card, card.optJSONObject("book"), bookUuid);
                    if (!cardId.isEmpty()) {
                        progress.setLibraryCardId(cardId);
                    }
                    progress.setSyncedWithServer(true);
                    postSuccessIfEpoch(callback, progress, requestEpoch);
                } catch (Exception e) {
                    postErrorIfEpoch(callback, "Ошибка парсинга fallback прогресса: " + e.getMessage(), requestEpoch);
                } finally {
                    response.close();
                }
            }
        });
    }

    public static class DownloadResult {
        public final boolean success;
        public final String errorMessage;
        public final File file;

        public DownloadResult(boolean success, String errorMessage, File file) {
            this.success = success;
            this.errorMessage = errorMessage;
            this.file = file;
        }

        public static DownloadResult ok(File file) {
            return new DownloadResult(true, null, file);
        }

        public static DownloadResult error(String msg) {
            return new DownloadResult(false, msg, null);
        }
    }

    private final java.util.concurrent.atomic.AtomicBoolean lastUserUploadsComplete =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public boolean wasLastUserUploadsComplete() {
        return lastUserUploadsComplete.get();
    }

    /**
     * Загрузка списка пользовательских загруженных файлов (Модуль 8: User Uploads).
     * Последовательно опрашивает реальные эндпоинты Bookmate v5:
     * /profile/uploads -> /profile/books -> /users/{login}/books (с поддержкой постраничной пагинации).
     */
    public void fetchUserUploadedBooks(final ApiCallback<List<Book>> callback) {
        final long requestEpoch = currentAuthEpoch();
        lastUserUploadsComplete.set(false);
        if (!com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().tryExecuteNetwork(new Runnable() {
            @Override
            public void run() {
                if (!isEpochActive(requestEpoch)) {
                    postError(callback, "auth_epoch_changed");
                    return;
                }
                try {
                    List<Book> collected = new ArrayList<>();
                    java.util.Set<String> seenUuids = new java.util.HashSet<>();

                    // 1. Основной эндпоинт личных загрузок Bookmate v5: /profile/uploads
                    boolean uploadsOk = fetchPaginatedUserBooksSync(BASE_URL + "/profile/uploads", false, collected, seenUuids, requestEpoch);
                    if (!isEpochActive(requestEpoch)) {
                        postErrorIfEpoch(callback, "auth_epoch_changed", requestEpoch);
                        return;
                    }
                    lastUserUploadsComplete.set(uploadsOk);
                    boolean anyEndpointWorked = uploadsOk;

                    // 2. Всегда добираем личные загрузки из /profile/books (даже если /profile/uploads непустой)
                    if (fetchPaginatedUserBooksSync(BASE_URL + "/profile/books", true, collected, seenUuids, requestEpoch)) {
                        anyEndpointWorked = true;
                    }
                    if (!isEpochActive(requestEpoch)) {
                        postErrorIfEpoch(callback, "auth_epoch_changed", requestEpoch);
                        return;
                    }

                    // 3. Также пробуем /users/{login}/books, если /profile/uploads не завершился чисто или пустой
                    if (!uploadsOk || collected.isEmpty()) {
                        String login = ensureUserLoginSync();
                        if (login != null && !login.isEmpty() && isEpochActive(requestEpoch)) {
                            String encLogin = java.net.URLEncoder.encode(login, "UTF-8").replace("+", "%20");
                            if (fetchPaginatedUserBooksSync(BASE_URL + "/users/" + encLogin + "/books", true, collected, seenUuids, requestEpoch)) {
                                anyEndpointWorked = true;
                            }
                        }
                    }

                    if (!anyEndpointWorked) {
                        com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "User uploads sync failed: all endpoints unavailable");
                        postErrorIfEpoch(callback, "Сервер личных файлов недоступен", requestEpoch);
                        return;
                    }
                    com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "User uploads sync OK: count=" + collected.size());
                    postSuccessIfEpoch(callback, collected, requestEpoch);
                } catch (Exception e) {
                    Log.e(TAG, "Error loading user uploaded books", e);
                    postErrorIfEpoch(callback, "Ошибка загрузки «Мои файлы»: " + e.getMessage(), requestEpoch);
                }
            }
        })) {
            postError(callback, "Очередь сетевых запросов переполнена");
        }
    }

    private boolean fetchPaginatedUserBooksSync(String baseEndpoint, boolean filterPersonalOnly,
                                                List<Book> out, java.util.Set<String> seenUuids,
                                                long requestEpoch) {
        boolean reachedCleanEnd = false;
        java.util.Set<String> seenRawIds = new java.util.HashSet<>();
        for (int page = 1; page <= 80; page++) {
            if (!isEpochActive(requestEpoch)) {
                return false;
            }
            String url = baseEndpoint + "?per_page=" + LIBRARY_PAGE_SIZE + "&page=" + page;
            Response resp = null;
            try {
                Request req = createAuthRequestBuilder(url).get().build();
                resp = httpClient.newCall(req).execute();
                if (resp.code() == 401) {
                    checkAuthExpired(401, null, requestEpoch);
                    return false;
                }
                if (!resp.isSuccessful()) {
                    return false;
                }
                String body = resp.body() != null ? resp.body().string() : "";
                int[] rawStats = countRawUploadArrayStats(body, seenRawIds);
                List<Book> pageItems = parseUserUploadedBooksJson(body, filterPersonalOnly);
                for (Book b : pageItems) {
                    if (b != null && b.getUuid() != null && seenUuids.add(b.getUuid())) {
                        out.add(b);
                    }
                }
                // Останавливаемся только если сырой массив сервера пустой или не дал новых UUID
                // (отфильтрованная неличная страница с filterPersonalOnly=true не должна прерывать пагинацию)
                if (rawStats[0] == 0 || rawStats[1] == 0) {
                    reachedCleanEnd = true;
                    break;
                }
            } catch (Throwable t) {
                if (t instanceof OutOfMemoryError) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "OOM in fetchPaginatedUserBooksSync");
                }
                return false;
            } finally {
                if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
            }
        }
        return reachedCleanEnd;
    }

    private int[] countRawUploadArrayStats(String jsonBody, java.util.Set<String> seenRawIds) throws org.json.JSONException {
        if (jsonBody == null || jsonBody.trim().isEmpty()) return new int[]{0, 0};
        JSONObject json = new JSONObject(jsonBody);
        JSONArray arr = json.optJSONArray("uploads");
        if (arr == null) arr = json.optJSONArray("user_books");
        if (arr == null) arr = json.optJSONArray("documents");
        if (arr == null) arr = json.optJSONArray("files");
        if (arr == null) arr = json.optJSONArray("books");
        if (arr == null) arr = json.optJSONArray("items");
        if (arr == null) arr = json.optJSONArray("library_cards");
        if (arr == null) return new int[]{0, 0};
        int newIds = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String id = optCleanString(it, "uuid");
            if (id.isEmpty()) {
                JSONObject bk = it.optJSONObject("book");
                if (bk != null) id = optCleanString(bk, "uuid");
            }
            if (id.isEmpty()) id = "idx:" + arr.length() + ":" + it.optString("title", "");
            if (seenRawIds.add(id)) newIds++;
        }
        return new int[]{arr.length(), newIds};
    }

    private String ensureUserLoginSync() {
        return fetchProfileAndLoginSync(false);
    }

    /**
     * Обновляет данные профиля и дату окончания подписки Плюс (GET /api/v5/profile) для 28-дневного офлайн-доступа.
     */
    public boolean refreshProfileSubscriptionSync() {
        String login = fetchProfileAndLoginSync(true);
        return login != null && !login.isEmpty();
    }

    /**
     * Загружает счётчик активных дней чтения за месяц с Яндекс Книг (GET /engagement) и сохраняет в sync_meta.
     */
    public boolean fetchEngagementStatsSync(com.onyx.yandexbooks.core.sync.SyncLibraryStore db) {
        if (db == null) return false;
        long epoch = currentAuthEpoch();
        String url = (endpointOverrides != null && endpointOverrides.restGatewayUrl != null)
                ? (endpointOverrides.restGatewayUrl + "/engagement")
                : "https://api-gateway-rest.bookmate.yandex.net/engagement";
        Response resp = null;
        try {
            resp = httpClient.newCall(createAuthRequestBuilder(url).get().build()).execute();
            if (resp.code() == 401) {
                checkAuthExpired(401, null, epoch);
                return false;
            }
            if (!resp.isSuccessful() || resp.body() == null || !isEpochActive(epoch)) {
                return false;
            }
            JSONObject obj = new JSONObject(resp.body().string());
            int days = Math.max(0, obj.optInt("daysReadingInMonth", obj.optInt("days_reading_in_month", 0)));
            long updatedMs = 0L;
            String updStr = optCleanString(obj, "updatedAt");
            if (updStr.isEmpty()) updStr = optCleanString(obj, "updated_at");
            if (!updStr.isEmpty()) {
                updatedMs = ServerTimeClock.parseIso8601ToEpochMs(updStr);
            }
            if (updatedMs <= 0L) {
                updatedMs = ServerTimeClock.getInstance().calibratedNowMs();
            }
            db.setSyncMeta("engagement_days_month", String.valueOf(days));
            db.setSyncMeta("engagement_updated_at", String.valueOf(updatedMs));
            com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "engagement daysInMonth=" + days);
            return true;
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "fetchEngagementStatsSync failed: " + t.getMessage());
            return false;
        } finally {
            if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
        }
    }

    private String fetchProfileAndLoginSync(boolean forceProfileRefresh) {
        String cached = tokenStorage != null ? tokenStorage.getUserLogin() : "";
        if (!forceProfileRefresh && cached != null && !cached.trim().isEmpty()) {
            return cached.trim();
        }
        Response resp = null;
        long reqEpoch = currentAuthEpoch();
        try {
            Request req = createAuthRequestBuilder(BASE_URL + "/profile").get().build();
            resp = httpClient.newCall(req).execute();
            if (resp.code() == 401) {
                checkAuthExpired(401, null, reqEpoch);
                return cached != null ? cached.trim() : "";
            }
            if (resp.isSuccessful() && resp.body() != null && isEpochActive(reqEpoch)) {
                String body = resp.body().string();
                JSONObject json = new JSONObject(body);
                JSONObject u = json.optJSONObject("user");
                if (u == null) u = json;
                try {
                    long subExpMs = extractFieldTimestampMs(u, "subscription_expires_at");
                    if (subExpMs <= 0L) subExpMs = extractFieldTimestampMs(u, "expires_at");
                    JSONObject subObj = u.optJSONObject("subscription");
                    if (subExpMs <= 0L && subObj != null) {
                        subExpMs = extractFieldTimestampMs(subObj, "expires_at");
                        if (subExpMs <= 0L) subExpMs = extractFieldTimestampMs(subObj, "available_until_with_grace_period");
                    }
                    YandexBooksApp app = YandexBooksApp.getInstance();
                    if (app != null) {
                        com.onyx.yandexbooks.core.storage.AppSettings st = new com.onyx.yandexbooks.core.storage.AppSettings(app);
                        if (subExpMs > 0L) {
                            st.setSubscriptionExpiresAtMs(subExpMs);
                        } else if (u.has("subscription") && u.isNull("subscription")) {
                            st.setSubscriptionExpiresAtMs(0L);
                        }
                    }
                } catch (Throwable ignored) {}
                String login = u.optString("login", u.optString("username", ""));
                if (login != null && !login.trim().isEmpty() && !"null".equalsIgnoreCase(login)) {
                    if (tokenStorage != null) {
                        tokenStorage.setUserLogin(login.trim());
                    }
                    return login.trim();
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
        }
        return cached != null ? cached.trim() : "";
    }

    public List<Book> parseUserUploadedBooksJson(String jsonBody) throws org.json.JSONException {
        return parseUserUploadedBooksJson(jsonBody, false);
    }

    public List<Book> parseUserUploadedBooksJson(String jsonBody, boolean filterPersonalOnly) throws org.json.JSONException {
        List<Book> result = new ArrayList<>();
        if (jsonBody == null || jsonBody.trim().isEmpty()) return result;
        JSONObject json = new JSONObject(jsonBody);
        JSONArray arr = json.optJSONArray("uploads");
        if (arr == null) arr = json.optJSONArray("user_books");
        if (arr == null) arr = json.optJSONArray("documents");
        if (arr == null) arr = json.optJSONArray("files");
        if (arr == null) arr = json.optJSONArray("books");
        if (arr == null) arr = json.optJSONArray("items");
        if (arr == null) arr = json.optJSONArray("library_cards");
        if (arr == null) return result;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) continue;
            // Запись истории загрузок (/profile/uploads) без связанной книги («"book": null» после удаления)
            // не является книгой — пропускаем, чтобы не создавать фантомные карточки «Без названия».
            if ((item.has("book") && item.isNull("book"))
                    || (item.has("text_book") && item.isNull("text_book"))) {
                continue;
            }
            String uploadState = item.optString("state", item.optString("status", ""));
            if ("failed".equalsIgnoreCase(uploadState)
                    || "error".equalsIgnoreCase(uploadState)
                    || "deleted".equalsIgnoreCase(uploadState)) {
                continue;
            }
            JSONObject bObj = item.optJSONObject("book");
            String uploadUuid = (bObj != null) ? item.optString("uuid", "") : "";
            if ("null".equalsIgnoreCase(uploadUuid)) uploadUuid = "";
            String fileUrl = item.optString("file_url", item.optString("download_url", item.optString("document_url", "")));
            if (fileUrl.isEmpty() && bObj != null) {
                fileUrl = bObj.optString("file_url", bObj.optString("download_url", bObj.optString("document_url", "")));
            }
            if ("null".equalsIgnoreCase(fileUrl)) fileUrl = "";

            boolean looksPersonal = !fileUrl.isEmpty()
                    || item.optBoolean("is_user_book", false)
                    || item.optBoolean("uploaded", false)
                    || item.optBoolean("is_private", false)
                    || "user_book".equalsIgnoreCase(item.optString("kind", ""))
                    || "upload".equalsIgnoreCase(item.optString("kind", ""))
                    || (bObj != null && (bObj.optBoolean("is_user_book", false)
                    || bObj.optBoolean("is_private", false)
                    || "user_book".equalsIgnoreCase(bObj.optString("kind", ""))));

            if (filterPersonalOnly && !looksPersonal) {
                continue;
            }

            Book book = parseBookFromCard(item);
            if (book == null) continue;
            if (!uploadUuid.isEmpty() && (book.getLibraryCardId() == null || book.getLibraryCardId().isEmpty())) {
                book.setLibraryCardId(uploadUuid);
            }
            book.setUserBook(true);
            if (!"reading".equals(book.getShelfType()) && !"done".equals(book.getShelfType())) {
                // Непрочитанные загруженные файлы показываются и в «Хочу прочитать», и в «Мои файлы» (по флагу is_user_book=1)
                book.setShelfType("to_read");
            }
            if (!fileUrl.isEmpty()) {
                book.setFileUrl(fileUrl);
            }
            if (book.getAuthor() == null || book.getAuthor().trim().isEmpty()) {
                book.setAuthor("Личный файл");
            }
            result.add(book);
        }
        return result;
    }

    /**
     * Прямое синхронное скачивание книги в текущем потоке (для фонового пакетного загрузчика).
     */
    public DownloadResult downloadBookEpubSync(final String bookUuid, final File destFile) {
        return downloadBookEpubSync(bookUuid, null, destFile);
    }

    public static boolean isYandexOrBookmateHost(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        try {
            java.net.URI uri = java.net.URI.create(url.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            String host = uri.getHost();
            if (host == null) return false;
            String low = host.toLowerCase(java.util.Locale.US);
            return low.equals("api.bookmate.yandex.net")
                    || low.endsWith(".bookmate.yandex.net")
                    || low.equals("bookmate.com")
                    || low.endsWith(".bookmate.com")
                    || low.equals("books.yandex.ru")
                    || low.endsWith(".books.yandex.ru");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Request.Builder buildBookDownloadRequestBuilder(String url, String tag) {
        Request.Builder b;
        if (isYandexOrBookmateHost(url)) {
            b = createAuthRequestBuilder(url);
        } else {
            // Внешние pre-signed S3/CDN ссылки могут отклонять лишний заголовок Authorization: OAuth
            b = new Request.Builder()
                    .url(url)
                    .header("User-Agent", "okhttp/3.12.13");
        }
        b.header("Accept", "*/*");
        if (tag != null && !tag.isEmpty()) {
            b.tag(tag);
        }
        return b;
    }

    public DownloadResult downloadBookEpubSync(final String bookUuid, final String directFileUrl, final File destFile) {
        // 0. Если это пользовательский файл (user_books) с прямым file_url — качаем напрямую
        if (directFileUrl != null && !directFileUrl.trim().isEmpty()) {
            DownloadResult directRes = tryDownloadSync(directFileUrl.trim(), destFile);
            if (directRes.success) return directRes;
        }
        // 1. Попытка v4: /books/{uuid}/content/v4
        DownloadResult res = tryDownloadSync(BASE_URL + "/books/" + bookUuid + "/content/v4", destFile);
        if (res.success) return res;

        // 2. Если ошибка (например 403 при отсутствии карточки в библиотеке), регистрируем в профиле
        tryAddBookToLibrarySync(bookUuid);

        // Повторная попытка v4
        res = tryDownloadSync(BASE_URL + "/books/" + bookUuid + "/content/v4", destFile);
        if (res.success) return res;

        // 3. Fallback: /books/{uuid}/file
        res = tryDownloadSync(BASE_URL + "/books/" + bookUuid + "/file", destFile);
        if (res.success) return res;

        // 4. Fallback: /books/{uuid}/content
        res = tryDownloadSync(BASE_URL + "/books/" + bookUuid + "/content", destFile);
        if (res.success) return res;

        // 5. Fallback: /uploads/{uuid}/file и /books/{uuid}/download
        res = tryDownloadSync(BASE_URL + "/uploads/" + bookUuid + "/file", destFile);
        if (res.success) return res;

        res = tryDownloadSync(BASE_URL + "/books/" + bookUuid + "/download", destFile);
        if (res.success) return res;

        return DownloadResult.error(res.errorMessage != null ? res.errorMessage : "Не удалось загрузить книгу");
    }

    private DownloadResult tryDownloadSync(String url, File destFile) {
        Response response = null;
        try {
            Request request = buildBookDownloadRequestBuilder(url, null)
                    .get()
                    .build();
            response = downloadHttpClient.newCall(request).execute();
            if (response.code() == 401) {
                checkAuthExpired(401, null, currentAuthEpoch());
                return DownloadResult.error("HTTP 401");
            }
            if (!response.isSuccessful()) {
                return DownloadResult.error("HTTP " + response.code());
            }

            String contentType = response.header("Content-Type", "");
            if (contentType != null && (contentType.contains("json") || contentType.contains("html"))) {
                String bodyStr = response.body() != null ? response.body().string() : "";
                try {
                    JSONObject json = new JSONObject(bodyStr);
                    String redirectUrl = optCleanNullableUrl(json, "url", "download_url", "file_url", "content_url");
                    if (redirectUrl == null && json.has("file")) {
                        redirectUrl = optCleanNullableUrl(json.optJSONObject("file"), "url", "download_url");
                    }
                    if (redirectUrl == null && json.has("upload")) {
                        redirectUrl = optCleanNullableUrl(json.optJSONObject("upload"), "file_url", "download_url", "url");
                    }
                    if (redirectUrl == null && json.has("book")) {
                        redirectUrl = optCleanNullableUrl(json.optJSONObject("book"), "file_url", "download_url", "url");
                    }
                    if (redirectUrl == null && json.has("data")) {
                        redirectUrl = optCleanNullableUrl(json.optJSONObject("data"), "url", "file_url");
                    }

                    if (redirectUrl != null && (redirectUrl.startsWith("http://") || redirectUrl.startsWith("https://"))) {
                        Request redirReq = buildBookDownloadRequestBuilder(redirectUrl, null)
                                .get()
                                .build();
                        Response redirResp = null;
                        try {
                            redirResp = downloadHttpClient.newCall(redirReq).execute();
                            if (redirResp.isSuccessful()) {
                                return saveSyncResponseBody(redirResp, destFile);
                            } else {
                                return DownloadResult.error("Редирект HTTP " + redirResp.code());
                            }
                        } finally {
                            if (redirResp != null) {
                                com.onyx.yandexbooks.core.util.IoQuietly.close(redirResp);
                            }
                        }
                    }
                } catch (Exception ignored) {}
                return DownloadResult.error("Сервер вернул сообщение: " + (bodyStr.length() > 60 ? bodyStr.substring(0, 60) : bodyStr));
            }

            return saveSyncResponseBody(response, destFile);
        } catch (Exception e) {
            return DownloadResult.error("Ошибка сети: " + e.getMessage());
        } finally {
            if (response != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(response);
            }
        }
    }

    private DownloadResult saveSyncResponseBody(Response response, File destFile) {
        File tempFile = new File(destFile.getAbsolutePath() + "." + System.nanoTime() + ".tmp");
        try {
            if (response == null || response.body() == null) {
                return DownloadResult.error("Пустой ответ сервера");
            }
            File parent = destFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }

            InputStream in = null;
            FileOutputStream out = null;
            try {
                in = response.body().byteStream();
                out = new FileOutputStream(tempFile);
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                out.flush();
            } catch (Exception e) {
                if (tempFile.exists()) tempFile.delete();
                return DownloadResult.error("Ошибка записи: " + e.getMessage());
            } finally {
                if (out != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(out);
                }
                if (in != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(in);
                }
            }

            if (tempFile.exists() && tempFile.length() > 500) {
                if (!com.onyx.yandexbooks.core.epub.EpubParser.isSupportedBookFile(tempFile)) {
                    tempFile.delete();
                    return DownloadResult.error("Файл не является EPUB/FB2");
                }
                if (destFile.exists()) {
                    destFile.delete();
                }
                boolean renamed = tempFile.renameTo(destFile);
                if (renamed && destFile.exists()) {
                    return DownloadResult.ok(destFile);
                } else {
                    if (tempFile.exists()) tempFile.delete();
                    return DownloadResult.error("Не удалось сохранить файл книги");
                }
            } else {
                if (tempFile.exists()) tempFile.delete();
                return DownloadResult.error("Файл книги пуст (< 500 байт)");
            }
        } finally {
            if (tempFile.exists()) {
                com.onyx.yandexbooks.core.util.IoQuietly.delete(tempFile);
            }
            if (response != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(response);
            }
        }
    }

    private void tryAddBookToLibrarySync(String bookUuid) {
        Response resp = null;
        try {
            String endpoint = BASE_URL + "/profile/library_cards";
            JSONObject bodyJson = new JSONObject();
            bodyJson.put("book_uuid", bookUuid);
            bodyJson.put("state", "want_to_read");
            RequestBody body = RequestBody.create(JSON_MEDIA_TYPE, bodyJson.toString());
            Request request = createAuthRequestBuilder(endpoint).post(body).build();
            resp = httpClient.newCall(request).execute();
        } catch (Exception ignored) {
        } finally {
            if (resp != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
            }
        }
    }

    /**
     * Скачивание файла книги в формате EPUB с автоматической привязкой к библиотеке и каскадным fallback.
     */
    public void downloadBookEpub(final String bookUuid, final File destFile, final ApiCallback<File> callback) {
        downloadBookEpub(bookUuid, null, false, destFile, callback);
    }

    public void downloadBookEpub(final String bookUuid, final String directFileUrl, final File destFile, final ApiCallback<File> callback) {
        downloadBookEpub(bookUuid, directFileUrl, false, destFile, callback);
    }

    public void downloadBookEpub(final String bookUuid, final String directFileUrl, final boolean isUserBook, final File destFile, final ApiCallback<File> callback) {
        final String dlTag = "dl:" + bookUuid;
        final long deadlineMs = System.currentTimeMillis() + (isUserBook ? 28000L : 45000L);
        com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "Start book download (userBook=" + isUserBook
                + ", hasDirectUrl=" + (directFileUrl != null && !directFileUrl.trim().isEmpty()) + ")");
        if (directFileUrl != null && !directFileUrl.trim().isEmpty()) {
            Request directReq = buildBookDownloadRequestBuilder(directFileUrl.trim(), dlTag)
                    .get()
                    .build();
            downloadHttpClient.newCall(directReq).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    if (call.isCanceled()) {
                        postError(callback, "Загрузка отменена");
                        return;
                    }
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Direct file_url failed, falling back to content/v4");
                    attemptDownloadBookEpub(bookUuid, isUserBook, destFile, callback, false, deadlineMs);
                }

                @Override
                public void onResponse(Call call, Response response) throws IOException {
                    if (call.isCanceled()) {
                        response.close();
                        postError(callback, "Загрузка отменена");
                        return;
                    }
                    if (!response.isSuccessful()) {
                        int code = response.code();
                        response.close();
                        com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Direct file_url HTTP " + code + ", falling back to content/v4");
                        attemptDownloadBookEpub(bookUuid, isUserBook, destFile, callback, false, deadlineMs);
                        return;
                    }
                    saveResponseBodyToFile(bookUuid, call, response, destFile, callback, new Runnable() {
                        @Override
                        public void run() {
                            attemptDownloadBookEpub(bookUuid, isUserBook, destFile, callback, false, deadlineMs);
                        }
                    }, 0);
                }
            });
            return;
        }
        attemptDownloadBookEpub(bookUuid, isUserBook, destFile, callback, false, deadlineMs);
    }

    private void attemptDownloadBookEpub(final String bookUuid, final boolean isUserBook, final File destFile, final ApiCallback<File> callback, final boolean isRetryAfterAdd, final long deadlineMs) {
        if (System.currentTimeMillis() >= deadlineMs) {
            postError(callback, "Превышено время ожидания загрузки книги с сервера");
            return;
        }
        String urlV4 = BASE_URL + "/books/" + bookUuid + "/content/v4";
        Request request = createAuthRequestBuilder(urlV4)
                .header("Accept", "*/*")
                .tag("dl:" + bookUuid)
                .get()
                .build();

        // Основной эндпоинт content/v4 всегда качаем через downloadHttpClient (25s readTimeout):
        // личные загруженные файлы без directFileUrl тоже скачиваются отсюда (подтверждено #RPT-C864)
        downloadHttpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                if (call.isCanceled()) {
                    postError(callback, "Загрузка отменена");
                    return;
                }
                downloadBookEpubFallback(bookUuid, isUserBook, destFile, callback, e.getMessage(), isRetryAfterAdd, deadlineMs);
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                if (call.isCanceled()) {
                    response.close();
                    postError(callback, "Загрузка отменена");
                    return;
                }
                if (!response.isSuccessful()) {
                    int code = response.code();
                    response.close();
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "content/v4 HTTP " + code);
                    downloadBookEpubFallback(bookUuid, isUserBook, destFile, callback, "HTTP " + code, isRetryAfterAdd, deadlineMs);
                    return;
                }

                saveResponseBodyToFile(bookUuid, call, response, destFile, callback, new Runnable() {
                    @Override
                    public void run() {
                        downloadBookEpubFallback(bookUuid, isUserBook, destFile, callback, "v4 вернул некорректный файл", isRetryAfterAdd, deadlineMs);
                    }
                }, 0);
            }
        });
    }

    private void downloadBookEpubFallback(final String bookUuid, final boolean isUserBook, final File destFile, final ApiCallback<File> callback, final String initialError, final boolean isRetryAfterAdd, final long deadlineMs) {
        if (System.currentTimeMillis() >= deadlineMs) {
            postError(callback, "Превышено время ожидания загрузки книги (" + initialError + ")");
            return;
        }
        boolean isAuthOrCardHttpError = initialError != null
                && (initialError.contains("HTTP 401") || initialError.contains("HTTP 403")
                || initialError.contains("HTTP 404") || initialError.contains("HTTP 422"));
        // Для личных загруженных файлов (user_books) НЕ тратим время на регистрацию карточки каталога:
        // сразу идём по альтернативным эндпоинтам /content, /file и /uploads/{uuid}/file.
        // Для каталожных книг используем быстрый отменяемый POST с тегом dl:<uuid> (без 16-страничного перебора).
        if (!isUserBook && !isRetryAfterAdd && isAuthOrCardHttpError) {
            try {
                JSONObject postJson = new JSONObject();
                postJson.put("book_uuid", bookUuid);
                postJson.put("state", "reading");
                JSONObject lcObj = new JSONObject();
                lcObj.put("state", "reading");
                lcObj.put("progress", 0);
                postJson.put("lc", lcObj);
                Request postReq = createAuthRequestBuilder(BASE_URL + "/profile/library_cards")
                        .tag("dl:" + bookUuid)
                        .post(RequestBody.create(JSON_MEDIA_TYPE, postJson.toString()))
                        .build();
                final long reqEpoch = currentAuthEpoch();
                fastFallbackHttpClient.newCall(postReq).enqueue(new Callback() {
                    @Override
                    public void onFailure(Call call, IOException e) {
                        if (call.isCanceled()) {
                            postError(callback, "Загрузка отменена");
                            return;
                        }
                        tryAlternativeEndpoints(bookUuid, isUserBook, destFile, callback, initialError, deadlineMs);
                    }

                    @Override
                    public void onResponse(Call call, Response response) throws IOException {
                        int code = response.code();
                        boolean ok = response.isSuccessful();
                        com.onyx.yandexbooks.core.util.IoQuietly.close(response);
                        if (code == 401) {
                            checkAuthExpired(401, null, reqEpoch);
                            postError(callback, "Сессия истекла (HTTP 401)");
                            return;
                        }
                        if (call.isCanceled()) {
                            postError(callback, "Загрузка отменена");
                            return;
                        }
                        if (ok) {
                            attemptDownloadBookEpub(bookUuid, false, destFile, callback, true, deadlineMs);
                        } else {
                            tryAlternativeEndpoints(bookUuid, false, destFile, callback, initialError, deadlineMs);
                        }
                    }
                });
                return;
            } catch (Exception ignored) {}
        }

        tryAlternativeEndpoints(bookUuid, isUserBook, destFile, callback, initialError, deadlineMs);
    }

    private void tryAlternativeEndpoints(final String bookUuid, final boolean isUserBook, final File destFile, final ApiCallback<File> callback, final String initialError, final long deadlineMs) {
        if (System.currentTimeMillis() >= deadlineMs) {
            postError(callback, "Превышено время ожидания загрузки книги (" + initialError + ")");
            return;
        }
        String fallbackUrl = BASE_URL + "/books/" + bookUuid + "/content";
        Request request = createAuthRequestBuilder(fallbackUrl)
                .header("Accept", "*/*")
                .tag("dl:" + bookUuid)
                .get()
                .build();

        final long reqEpoch = currentAuthEpoch();
        downloadHttpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                if (call.isCanceled()) {
                    postError(callback, "Загрузка отменена");
                    return;
                }
                tryFileEndpoint(bookUuid, isUserBook, destFile, callback, initialError + " -> " + e.getMessage(), deadlineMs);
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                if (call.isCanceled()) {
                    response.close();
                    postError(callback, "Загрузка отменена");
                    return;
                }
                if (!response.isSuccessful()) {
                    int code = response.code();
                    response.close();
                    if (code == 401) {
                        checkAuthExpired(401, null, reqEpoch);
                        postError(callback, "Сессия истекла (HTTP 401)");
                        return;
                    }
                    tryFileEndpoint(bookUuid, isUserBook, destFile, callback, initialError + " -> HTTP " + code, deadlineMs);
                    return;
                }
                saveResponseBodyToFile(bookUuid, call, response, destFile, callback, new Runnable() {
                    @Override
                    public void run() {
                        tryFileEndpoint(bookUuid, isUserBook, destFile, callback, initialError + " -> content non-epub", deadlineMs);
                    }
                }, 0);
            }
        });
    }

    private void tryFileEndpoint(final String bookUuid, final boolean isUserBook, final File destFile, final ApiCallback<File> callback, final String initialError, final long deadlineMs) {
        if (System.currentTimeMillis() >= deadlineMs) {
            postError(callback, "Превышено время ожидания загрузки книги (" + initialError + ")");
            return;
        }
        String fileUrl = BASE_URL + "/books/" + bookUuid + "/file";
        Request request = createAuthRequestBuilder(fileUrl)
                .header("Accept", "*/*")
                .tag("dl:" + bookUuid)
                .get()
                .build();

        final long reqEpoch = currentAuthEpoch();
        downloadHttpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                if (call.isCanceled()) {
                    postError(callback, "Загрузка отменена");
                    return;
                }
                if (isUserBook) {
                    tryUploadEndpoints(bookUuid, destFile, callback, initialError + " -> " + e.getMessage(), 0, deadlineMs);
                } else {
                    postError(callback, "Ошибка загрузки книги: " + initialError + " -> " + e.getMessage());
                }
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                if (call.isCanceled()) {
                    response.close();
                    postError(callback, "Загрузка отменена");
                    return;
                }
                if (!response.isSuccessful()) {
                    int code = response.code();
                    response.close();
                    if (code == 401) {
                        checkAuthExpired(401, null, reqEpoch);
                        postError(callback, "Сессия истекла (HTTP 401)");
                        return;
                    }
                    if (isUserBook) {
                        tryUploadEndpoints(bookUuid, destFile, callback, initialError + " -> HTTP " + code, 0, deadlineMs);
                    } else {
                        postError(callback, "Ошибка скачивания книги: " + initialError + " -> HTTP " + code);
                    }
                    return;
                }
                Runnable nextFallback = isUserBook ? new Runnable() {
                    @Override
                    public void run() {
                        tryUploadEndpoints(bookUuid, destFile, callback, initialError + " -> file non-epub", 0, deadlineMs);
                    }
                } : null;
                saveResponseBodyToFile(bookUuid, call, response, destFile, callback, nextFallback, 0);
            }
        });
    }

    private void tryUploadEndpoints(final String bookUuid, final File destFile, final ApiCallback<File> callback, final String initialError, final int step, final long deadlineMs) {
        final String[] uploadPaths = new String[]{
                BASE_URL + "/uploads/" + bookUuid + "/file",
                BASE_URL + "/uploads/" + bookUuid + "/content",
                BASE_URL + "/books/" + bookUuid + "/download"
        };
        if (step >= uploadPaths.length || System.currentTimeMillis() >= deadlineMs) {
            postError(callback, "Личный файл недоступен для скачивания (" + initialError + ")");
            return;
        }
        Request request = createAuthRequestBuilder(uploadPaths[step])
                .header("Accept", "*/*")
                .tag("dl:" + bookUuid)
                .get()
                .build();
        downloadHttpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                if (call.isCanceled()) {
                    postError(callback, "Загрузка отменена");
                    return;
                }
                tryUploadEndpoints(bookUuid, destFile, callback, initialError + " -> " + e.getMessage(), step + 1, deadlineMs);
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                if (call.isCanceled()) {
                    response.close();
                    postError(callback, "Загрузка отменена");
                    return;
                }
                if (!response.isSuccessful()) {
                    int code = response.code();
                    response.close();
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "upload fallback[" + step + "] HTTP " + code);
                    tryUploadEndpoints(bookUuid, destFile, callback, initialError + " -> HTTP " + code, step + 1, deadlineMs);
                    return;
                }
                Runnable next = (step + 1 < uploadPaths.length) ? new Runnable() {
                    @Override
                    public void run() {
                        tryUploadEndpoints(bookUuid, destFile, callback, initialError + " -> upload non-book", step + 1, deadlineMs);
                    }
                } : null;
                saveResponseBodyToFile(bookUuid, call, response, destFile, callback, next, 0);
            }
        });
    }

    private void saveResponseBodyToFile(final String bookUuid, final @Nullable Call activeCall, Response response, final File destFile, final ApiCallback<File> callback, final Runnable onFallback, final int redirectDepth) {
        try {
            if (activeCall != null && activeCall.isCanceled()) {
                postError(callback, "Загрузка отменена");
                return;
            }
            String contentType = response.header("Content-Type", "");
            if (contentType != null && (contentType.contains("json") || contentType.contains("html"))) {
                String bodyStr = response.body().string();
                try {
                    JSONObject json = new JSONObject(bodyStr);
                    String redirectUrl = optCleanNullableUrl(json, "url", "download_url", "file_url", "content_url");
                    if (redirectUrl == null && json.has("file")) {
                        redirectUrl = optCleanNullableUrl(json.optJSONObject("file"), "url", "download_url");
                    }
                    if (redirectUrl == null && json.has("upload")) {
                        redirectUrl = optCleanNullableUrl(json.optJSONObject("upload"), "file_url", "download_url", "url");
                    }
                    if (redirectUrl == null && json.has("book")) {
                        redirectUrl = optCleanNullableUrl(json.optJSONObject("book"), "file_url", "download_url", "url");
                    }
                    if (redirectUrl == null && json.has("data")) {
                        redirectUrl = optCleanNullableUrl(json.optJSONObject("data"), "url", "file_url");
                    }

                    if (redirectDepth < 3 && redirectUrl != null && (redirectUrl.startsWith("http://") || redirectUrl.startsWith("https://"))) {
                        Request redirReq = buildBookDownloadRequestBuilder(redirectUrl, "dl:" + bookUuid)
                                .get()
                                .build();
                        downloadHttpClient.newCall(redirReq).enqueue(new Callback() {
                            @Override
                            public void onFailure(Call call, IOException e) {
                                if (call.isCanceled()) {
                                    postError(callback, "Загрузка отменена");
                                    return;
                                }
                                if (onFallback != null) {
                                    onFallback.run();
                                } else {
                                    postError(callback, "Ошибка загрузки по редиректу: " + e.getMessage());
                                }
                            }

                            @Override
                            public void onResponse(Call call, Response redirResp) throws IOException {
                                if (call.isCanceled()) {
                                    redirResp.close();
                                    postError(callback, "Загрузка отменена");
                                    return;
                                }
                                if (!redirResp.isSuccessful()) {
                                    int code = redirResp.code();
                                    redirResp.close();
                                    if (onFallback != null) {
                                        onFallback.run();
                                    } else {
                                        postError(callback, "Редирект HTTP " + code);
                                    }
                                    return;
                                }
                                saveResponseBodyToFile(bookUuid, call, redirResp, destFile, callback, onFallback, redirectDepth + 1);
                            }
                        });
                        return;
                    }
                } catch (Exception ignored) {}

                if (onFallback != null) {
                    onFallback.run();
                } else {
                    postError(callback, "Сервер вернул сообщение вместо книги: " + (bodyStr.length() > 60 ? bodyStr.substring(0, 60) : bodyStr));
                }
                return;
            }

            File parent = destFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }

            File tempFile = new File(destFile.getAbsolutePath() + "." + System.nanoTime() + ".tmp");
            try {
                InputStream in = null;
                FileOutputStream out = null;
                try {
                    in = response.body().byteStream();
                    out = new FileOutputStream(tempFile);
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                    }
                    out.flush();
                } finally {
                    if (out != null) {
                        com.onyx.yandexbooks.core.util.IoQuietly.close(out);
                    }
                    if (in != null) {
                        com.onyx.yandexbooks.core.util.IoQuietly.close(in);
                    }
                }

                if (activeCall != null && activeCall.isCanceled()) {
                    if (tempFile.exists()) tempFile.delete();
                    postError(callback, "Загрузка отменена");
                    return;
                }
                if (tempFile.exists() && tempFile.length() > 500) {
                    if (!com.onyx.yandexbooks.core.epub.EpubParser.isSupportedBookFile(tempFile)) {
                        com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Downloaded non-book payload (" + tempFile.length() + " B)");
                        tempFile.delete();
                        if (onFallback != null) {
                            onFallback.run();
                        } else {
                            postError(callback, "Неподдерживаемый формат файла (ожидается EPUB или FB2)");
                        }
                        return;
                    }
                    boolean renamed = tempFile.renameTo(destFile);
                    if (!renamed && destFile.exists()) {
                        destFile.delete();
                        renamed = tempFile.renameTo(destFile);
                    }
                    if (renamed && destFile.exists()) {
                        com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "Book downloaded OK (" + destFile.length() + " B)");
                        postSuccess(callback, destFile);
                    } else {
                        if (tempFile.exists()) tempFile.delete();
                        if (onFallback != null) {
                            onFallback.run();
                        } else {
                            postError(callback, "Не удалось сохранить файл книги");
                        }
                    }
                } else {
                    if (tempFile.exists()) tempFile.delete();
                    if (onFallback != null) {
                        onFallback.run();
                    } else {
                        postError(callback, "Файл книги пуст (< 500 байт)");
                    }
                }
            } finally {
                if (tempFile.exists()) {
                    com.onyx.yandexbooks.core.util.IoQuietly.delete(tempFile);
                }
            }
        } catch (Exception e) {
            if (activeCall != null && activeCall.isCanceled()) {
                postError(callback, "Загрузка отменена");
                return;
            }
            if (onFallback != null) {
                onFallback.run();
            } else {
                postError(callback, "Ошибка записи файла книги: " + e.getMessage());
            }
        } finally {
            if (response != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(response);
            }
        }
    }

    /**
     * Формирование полного объекта карточки библиотеки для синхронизации прогресса Bookmate v5 API.
     */
    private JSONObject buildReadingProgressCardJson(ReadingProgress progress) throws Exception {
        return buildReadingProgressCardJson(progress, null);
    }

    private JSONObject buildReadingProgressCardJson(ReadingProgress progress, String targetStateOverride) throws Exception {
        double rawPercent = progress.getPercent();
        double normalizedFraction = Math.min(1.0, Math.max(0.0, rawPercent / 100.0));
        long ts = progress.getTimestamp() > 0 ? progress.getTimestamp() : System.currentTimeMillis();

        JSONObject cardObj = new JSONObject();
        if (progress.getLibraryCardId() != null && !progress.getLibraryCardId().isEmpty()) {
            cardObj.put("id", progress.getLibraryCardId());
            cardObj.put("uuid", progress.getLibraryCardId());
        }
        cardObj.put("book_uuid", progress.getBookUuid());

        JSONObject bookInner = new JSONObject();
        bookInner.put("uuid", progress.getBookUuid());
        cardObj.put("book", bookInner);

        cardObj.put("state", "reading");
        if (targetStateOverride != null && !targetStateOverride.isEmpty()) {
            cardObj.put("state", targetStateOverride);
        } else if (rawPercent >= 99.0 && progress.getChapterIndex() > 0) {
            cardObj.put("state", "finished");
        }
        cardObj.put("percent", rawPercent);
        cardObj.put("reading_progress", normalizedFraction);
        cardObj.put("percentage", rawPercent);
        cardObj.put("chapter_index", progress.getChapterIndex());
        cardObj.put("chapter", progress.getChapterIndex());
        cardObj.put("paragraph_index", progress.getParagraphIndex());
        cardObj.put("paragraph", progress.getParagraphIndex());
        cardObj.put("point", progress.getParagraphIndex());
        cardObj.put("timestamp", ts);

        SimpleDateFormat isoFmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        isoFmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        String isoDate = isoFmt.format(new Date(ts));
        cardObj.put("updated_at", isoDate);
        cardObj.put("last_read_at", isoDate);

        JSONObject posObj = new JSONObject();
        posObj.put("chapter", progress.getChapterIndex());
        posObj.put("chapter_index", progress.getChapterIndex());
        posObj.put("paragraph", progress.getParagraphIndex());
        posObj.put("paragraph_index", progress.getParagraphIndex());
        posObj.put("point", progress.getParagraphIndex());
        posObj.put("percent", rawPercent);
        posObj.put("reading_progress", normalizedFraction);
        posObj.put("timestamp", ts);
        posObj.put("updated_at", isoDate);
        posObj.put("last_read_at", isoDate);

        if (progress.getCfi() != null && !progress.getCfi().isEmpty()) {
            String cleanCardCfi = stripEpubCfiWrapper(progress.getCfi());
            cardObj.put("cfi", cleanCardCfi);
            posObj.put("cfi", cleanCardCfi);
        }
        if (progress.getDocumentUuid() != null && !progress.getDocumentUuid().isEmpty()) {
            cardObj.put("document_uuid", progress.getDocumentUuid());
            posObj.put("document_uuid", progress.getDocumentUuid());
        }

        cardObj.put("position", posObj);
        cardObj.put("reading_position", posObj);
        cardObj.put("last_reading_position", posObj);

        return cardObj;
    }

    private static boolean isPlannedShelfState(String s) {
        return "pending".equalsIgnoreCase(s) || "want_to_read".equalsIgnoreCase(s)
                || "to_read".equalsIgnoreCase(s) || "planned".equalsIgnoreCase(s);
    }

    private static JSONObject wrapLcPayload(JSONObject lcBody) {
        JSONObject wrapper = new JSONObject();
        try {
            wrapper.put("lc", lcBody);
        } catch (org.json.JSONException e) {
            throw new IllegalStateException("Failed to wrap lc payload", e);
        }
        return wrapper;
    }

    private static JSONObject buildLcPutPayload(String apiState, double percent, String unwrappedCfi, long timestampMs) {
        JSONObject lc = new JSONObject();
        try {
            lc.put("state", apiState);
            if (isPlannedShelfState(apiState)) {
                lc.put("progress", 0);
            } else if ("finished".equalsIgnoreCase(apiState)) {
                lc.put("progress", 100);
            } else if (percent >= 0.0) {
                int intProgress = (int) Math.round(Math.max(0.0, Math.min(100.0, percent)));
                lc.put("progress", intProgress);
            }
            if (unwrappedCfi != null && !unwrappedCfi.isEmpty()) {
                lc.put("cfi", stripEpubCfiWrapper(unwrappedCfi));
            }
            long tsSec = (timestampMs > 0L ? timestampMs : System.currentTimeMillis()) / 1000L;
            lc.put("accessed_at", tsSec);
        } catch (org.json.JSONException e) {
            throw new IllegalStateException("Failed to build lc payload", e);
        }
        return wrapLcPayload(lc);
    }

    private boolean isCardStateMatchingResponse(String respBody, String expectedState) {
        if (respBody == null || respBody.isEmpty() || expectedState == null) return false;
        try {
            JSONObject json = new JSONObject(respBody);
            JSONObject card = json.optJSONObject("library_card");
            if (card == null) card = json.optJSONObject("lc");
            if (card == null) card = json;
            String actualState = card.optString("state", "");
            if (actualState.isEmpty()) return true;
            if (expectedState.equalsIgnoreCase(actualState)) return true;
            if (isPlannedShelfState(expectedState) && isPlannedShelfState(actualState)) return true;
            if ("finished".equalsIgnoreCase(expectedState) && ("done".equalsIgnoreCase(actualState) || "read".equalsIgnoreCase(actualState))) return true;
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    private boolean isCardProgressAndStateMatchingResponse(String respBody, String expectedState, double expectedPercent) {
        if (!isCardStateMatchingResponse(respBody, expectedState)) {
            return false;
        }
        if (expectedPercent < 90.0 && respBody != null && !respBody.trim().isEmpty()) {
            try {
                JSONObject json = new JSONObject(respBody);
                JSONObject card = json.optJSONObject("library_card");
                if (card == null) card = json.optJSONObject("lc");
                if (card == null) card = json;
                if (card.has("reading_progress") && !card.isNull("reading_progress")) {
                    double rp = card.optDouble("reading_progress", -1.0);
                    if (!Double.isNaN(rp) && ((rp >= 0.98 && rp <= 1.0) || rp >= 98.0)) {
                        return false;
                    }
                }
                if (card.has("percent") && !card.isNull("percent")) {
                    double p = card.optDouble("percent", -1.0);
                    if (!Double.isNaN(p) && p >= 98.0) {
                        return false;
                    }
                }
                if (card.has("progress") && !card.isNull("progress")) {
                    double pr = card.optDouble("progress", -1.0);
                    if (!Double.isNaN(pr) && (pr >= 98.0 || (pr >= 0.98 && pr <= 1.0))) {
                        return false;
                    }
                }
            } catch (Exception ignored) {}
        }
        return true;
    }

    private boolean executeProgressUpdatedSync(String bookUuid, String docUuid, String startCfi, String endCfi, long timestampMs) {
        return executeProgressUpdatedSync(bookUuid, docUuid, startCfi, endCfi, timestampMs, 15000L, null);
    }

    private boolean executeProgressUpdatedSync(String bookUuid, String docUuid, String startCfi, String endCfi,
                                               long timestampMs, long timespentMs, String sessionId) {
        try {
            JSONObject item = new JSONObject();
            item.put("uuid", bookUuid);
            item.put("documentUuid", (docUuid != null && !docUuid.isEmpty()) ? docUuid : bookUuid);

            JSONObject cfiObj = new JSONObject();
            cfiObj.put("start", stripEpubCfiWrapper(startCfi));
            cfiObj.put("end", stripEpubCfiWrapper(endCfi));
            item.put("cfi", cfiObj);

            item.put("consumptionType", "CONSUMPTION");
            long nowTs = timestampMs > 0 ? timestampMs : System.currentTimeMillis();
            item.put("readAt", formatIsoWithTimezone(nowTs));
            item.put("timezoneId", TimeZone.getDefault().getID());
            String effectiveSid = (sessionId != null && !sessionId.trim().isEmpty())
                    ? sessionId.trim() : generateSessionId();
            item.put("sessionId", effectiveSid);
            long safeTimespent = (timespentMs > 0L)
                    ? Math.max(3000L, Math.min(timespentMs, 1800000L))
                    : 15000L;
            item.put("timespent", safeTimespent);

            JSONArray progArr = new JSONArray();
            progArr.put(item);

            JSONObject gqlBody = GraphQLQueries.buildProgressUpdatedBody(progArr);

            String respStr = executeGraphQLWithFallbackSync(gqlBody);
            if (respStr != null) {
                JSONObject rj = new JSONObject(respStr);
                JSONArray errs = rj.optJSONArray("errors");
                boolean hasErr = (errs != null && errs.length() > 0);
                JSONObject dataObj = rj.optJSONObject("data");
                if (!hasErr && dataObj != null && dataObj.has("progressUpdated")) {
                    if (dataObj.isNull("progressUpdated")) {
                        // Нативный GraphQL Яндекс Книг возвращает {"data":{"progressUpdated":null}} при успешном приёме позиции
                        return true;
                    }
                    JSONObject pu = dataObj.optJSONObject("progressUpdated");
                    if (pu == null || !pu.has("value") || pu.isNull("value") || pu.optBoolean("value", true)) {
                        return true;
                    }
                    Log.w(TAG, "GraphQL ProgressUpdated returned value=false: " + respStr);
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "ProgressUpdated value=false");
                } else if (hasErr) {
                    Log.w(TAG, "GraphQL ProgressUpdated returned errors: " + errs);
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "ProgressUpdated GQL error: " + errs);
                }
            } else {
                Log.w(TAG, "GraphQL ProgressUpdated returned null response");
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "ProgressUpdated null response");
            }
        } catch (Exception e) {
            Log.w(TAG, "GraphQL ProgressUpdated exception: " + e.getMessage());
            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "ProgressUpdated exception: " + e.getMessage());
        }
        return false;
    }

    /**
     * Отправка позиции чтения в облако Яндекса с поддержкой формата Bookmate.
     */
    public void sendReadingProgress(final ReadingProgress progress, final ApiCallback<Boolean> callback) {
        sendReadingProgress(progress, null, callback);
    }

    public void sendReadingProgress(final ReadingProgress progress, final String desiredShelfState, final ApiCallback<Boolean> callback) {
        if (progress == null || progress.getBookUuid() == null || progress.getBookUuid().isEmpty()) {
            postError(callback, "Некорректные данные прогресса чтения");
            return;
        }
        final long requestEpoch = currentAuthEpoch();

        PROGRESS_SYNC_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                executeReadingProgressTask(progress, desiredShelfState, requestEpoch, callback);
            }
        });
    }

    /**
     * Синхронный запуск отправки прогресса на текущем потоке оркестратора (без повторной постановки в single-thread sync()).
     */
    public void sendReadingProgressOnSyncThread(final ReadingProgress progress, final String desiredShelfState, final ApiCallback<Boolean> callback) {
        if (progress == null || progress.getBookUuid() == null || progress.getBookUuid().isEmpty()) {
            postError(callback, "Некорректные данные прогресса чтения");
            return;
        }
        executeReadingProgressTask(progress, desiredShelfState, currentAuthEpoch(), callback);
    }

    private void executeReadingProgressTask(
            final ReadingProgress progress,
            final String desiredShelfState,
            final long requestEpoch,
            final ApiCallback<Boolean> callback) {
        if (!isEpochActive(requestEpoch)) {
            postError(callback, "auth_epoch_changed");
            return;
        }
        try {
                    String bookUuid = progress.getBookUuid();
                    String cardId = progress.getLibraryCardId();
                    if (cardId == null || cardId.isEmpty() || cardId.equals(bookUuid)) {
                        String resolved = findLibraryCardUuidForBookSync(bookUuid);
                        if (resolved != null && !resolved.isEmpty()) {
                            cardId = resolved;
                            progress.setLibraryCardId(cardId);
                        }
                    }

                    final String targetState;
                    if (isPlannedShelfState(desiredShelfState)) {
                        targetState = "pending";
                    } else if ("finished".equalsIgnoreCase(desiredShelfState) || "done".equalsIgnoreCase(desiredShelfState)) {
                        targetState = "finished";
                    } else if ("reading".equalsIgnoreCase(desiredShelfState)) {
                        targetState = "reading";
                    } else {
                        targetState = (progress.getPercent() >= 99.9
                                || (progress.getPercent() >= 99.0 && progress.getChapterIndex() > 0))
                                ? "finished" : "reading";
                    }

                    // Если карточка еще не создана в облаке, создаем ее через POST /profile/library_cards
                    boolean initCardStateConfirmed = false;
                    if (cardId == null || cardId.isEmpty() || cardId.equals(bookUuid)) {
                        Response postInitResp = null;
                        try {
                            JSONObject initBody = new JSONObject();
                            initBody.put("book_uuid", bookUuid);
                            initBody.put("state", targetState);
                            Request reqInit = createAuthRequestBuilder(BASE_URL + "/profile/library_cards")
                                    .post(RequestBody.create(JSON_MEDIA_TYPE, initBody.toString()))
                                    .build();
                            postInitResp = httpClient.newCall(reqInit).execute();
                            if (postInitResp.code() == 401) {
                                checkAuthExpired(401, null, requestEpoch);
                                postErrorIfEpoch(callback, "HTTP 401", requestEpoch);
                                return;
                            }
                            String initStr = (postInitResp.body() != null) ? postInitResp.body().string() : "";
                            if (postInitResp.isSuccessful() && !initStr.isEmpty()) {
                                JSONObject initJson = new JSONObject(initStr);
                                String extracted = extractLibraryCardId(initJson, initJson.optJSONObject("book"), bookUuid);
                                if (!extracted.isEmpty()) {
                                    cardId = extracted;
                                    progress.setLibraryCardId(cardId);
                                }
                                if (isCardStateMatchingResponse(initStr, targetState)) {
                                    initCardStateConfirmed = true;
                                }
                            } else if (!postInitResp.isSuccessful()) {
                                Log.w(TAG, "POST /profile/library_cards init HTTP " + postInitResp.code() + " for " + bookUuid);
                            }
                        } catch (Exception e) {
                            Log.w(TAG, "POST /profile/library_cards init exception: " + e.getMessage());
                        } finally {
                            if (postInitResp != null) {
                                com.onyx.yandexbooks.core.util.IoQuietly.close(postInitResp);
                            }
                        }
                    }

                    // 1. Официальный GraphQL-запрос ProgressUpdated с каноническим epubcfi, documentUuid и реальным временем чтения
                    String docUuid = progress.getDocumentUuid();
                    if (docUuid == null || docUuid.isEmpty() || docUuid.equals(bookUuid)) {
                        String fetchedDoc = fetchDocumentUuidSync(bookUuid);
                        if (fetchedDoc != null && !fetchedDoc.isEmpty() && !fetchedDoc.equals(bookUuid)) {
                            docUuid = fetchedDoc;
                            progress.setDocumentUuid(docUuid);
                        } else if (docUuid == null || docUuid.equals(bookUuid)) {
                            docUuid = "";
                        }
                    }

                    String startCfi = normalizeOutgoingCfi(progress.getCfi(), progress.getChapterIndex(), progress.getParagraphIndex());
                    progress.setCfi(startCfi);
                    String endCfi;
                    if ("pending".equals(targetState) && progress.getPercent() <= 0.05) {
                        // При сбросе книги фиксируем канонический диапазон первой страницы ("/6/2!/4/2/1:0" .. "/6/2!/4/2/1:1")
                        startCfi = "epubcfi(/6/2!/4/2/1:0)";
                        endCfi = "epubcfi(/6/2!/4/2/1:1)";
                        progress.setCfi(startCfi);
                    } else if (startCfi.startsWith("epubcfi(")) {
                        CfiPosition parsedStart = parseCfiPosition(startCfi);
                        int cIdx = (parsedStart.chapterIndex >= 0) ? parsedStart.chapterIndex : progress.getChapterIndex();
                        String itemId = parsedStart.opfItemId;
                        int pIdx = parsedStart.paragraphIndex;
                        int chOff = parsedStart.charOffset;
                        endCfi = buildCanonicalCfiEndFromStart(startCfi, cIdx, itemId, pIdx, chOff);
                    } else {
                        endCfi = generateCfiEnd(progress.getChapterIndex(), progress.getParagraphIndex());
                    }

                    final String cleanStartCfi = stripEpubCfiWrapper(startCfi);
                    final JSONObject cardObj = buildReadingProgressCardJson(progress, targetState);
                    boolean anySuccess = initCardStateConfirmed;
                    boolean stateConfirmed = initCardStateConfirmed;
                    boolean explicitRejectByServer = false;

                    // 1. Сначала обновляем статус и accessed_at конкретной карточки библиотеки (PUT /profile/library_cards/{cardUuid}),
                    // чтобы к моменту GraphQL ProgressUpdated карточка уже была в актуальном состоянии (reading/pending/finished)
                    if (cardId != null && !cardId.isEmpty() && !cardId.equals(bookUuid)) {
                        String cardUrl = BASE_URL + "/profile/library_cards/" + cardId;
                        JSONObject lcPutPayload = buildLcPutPayload(targetState, progress.getPercent(), cleanStartCfi, progress.getTimestamp());
                        boolean cardHttpOk = false;
                        Response putResp = null;
                        try {
                            Request reqPut = createAuthRequestBuilder(cardUrl)
                                    .put(RequestBody.create(JSON_MEDIA_TYPE, lcPutPayload.toString()))
                                    .build();
                            putResp = httpClient.newCall(reqPut).execute();
                            if (putResp.code() == 401) {
                                checkAuthExpired(401, null, requestEpoch);
                                postErrorIfEpoch(callback, "HTTP 401", requestEpoch);
                                return;
                            }
                            if (putResp.isSuccessful()) {
                                anySuccess = true;
                                cardHttpOk = true;
                                String rb = putResp.body() != null ? putResp.body().string() : "";
                                if (rb.trim().isEmpty() || isCardProgressAndStateMatchingResponse(rb, targetState, progress.getPercent())) {
                                    stateConfirmed = true;
                                } else {
                                    explicitRejectByServer = true;
                                }
                            }
                        } catch (Exception ignored) {
                        } finally {
                            if (putResp != null) {
                                com.onyx.yandexbooks.core.util.IoQuietly.close(putResp);
                            }
                        }

                        if (!stateConfirmed) {
                            Response patchResp = null;
                            try {
                                Request reqPatch = createAuthRequestBuilder(cardUrl)
                                        .patch(RequestBody.create(JSON_MEDIA_TYPE, lcPutPayload.toString()))
                                        .build();
                                patchResp = httpClient.newCall(reqPatch).execute();
                                if (patchResp.isSuccessful()) {
                                    anySuccess = true;
                                    cardHttpOk = true;
                                    String rb = patchResp.body() != null ? patchResp.body().string() : "";
                                    if (rb.trim().isEmpty() || isCardProgressAndStateMatchingResponse(rb, targetState, progress.getPercent())) {
                                        stateConfirmed = true;
                                        explicitRejectByServer = false;
                                    } else {
                                        explicitRejectByServer = true;
                                    }
                                }
                            } catch (Exception e) {
                                Log.w(TAG, "updateBookShelfState PUT ex: " + e.getMessage());
                            } finally {
                                if (patchResp != null) {
                                    com.onyx.yandexbooks.core.util.IoQuietly.close(patchResp);
                                }
                            }
                        }

                        // Если сервер явно отказал в смене состояния/сбросе 100% (напр. застрявшая карточка "finished" или "want_to_read"),
                        // безопасно пересоздаем карточку (DELETE + POST + PUT прогресса) — строго при подтверждённом отказе, никогда при сбое сети!
                        if (!stateConfirmed && explicitRejectByServer && cardHttpOk) {
                            Response delResp = null;
                            try {
                                Request delReq = createAuthRequestBuilder(cardUrl).delete().build();
                                delResp = httpClient.newCall(delReq).execute();
                            } catch (Exception e) {
                                Log.w(TAG, "updateBookShelfState PUT ex: " + e.getMessage());
                            } finally {
                                if (delResp != null) {
                                    com.onyx.yandexbooks.core.util.IoQuietly.close(delResp);
                                }
                            }

                            Response recreateResp = null;
                            try {
                                JSONObject postCreate = new JSONObject();
                                postCreate.put("book_uuid", bookUuid);
                                postCreate.put("state", targetState);
                                Request reqRecreate = createAuthRequestBuilder(BASE_URL + "/profile/library_cards")
                                        .post(RequestBody.create(JSON_MEDIA_TYPE, postCreate.toString()))
                                        .build();
                                recreateResp = httpClient.newCall(reqRecreate).execute();
                                if (recreateResp.isSuccessful()) {
                                    anySuccess = true;
                                    String rb = recreateResp.body() != null ? recreateResp.body().string() : "";
                                    if (!rb.isEmpty()) {
                                        JSONObject rj = new JSONObject(rb);
                                        String newCardUuid = extractLibraryCardId(rj, rj.optJSONObject("book"), bookUuid);
                                        if (!newCardUuid.isEmpty()) {
                                            cardId = newCardUuid;
                                            progress.setLibraryCardId(newCardUuid);
                                            cardObj.put("id", newCardUuid);
                                            cardObj.put("uuid", newCardUuid);
                                        }
                                    }
                                    Response applyPut = null;
                                    try {
                                        String newCardUrl = BASE_URL + "/profile/library_cards/" + cardId;
                                        JSONObject recreateLcPayload = buildLcPutPayload(targetState, progress.getPercent(), cleanStartCfi, progress.getTimestamp());
                                        Request reqApply = createAuthRequestBuilder(newCardUrl)
                                                .put(RequestBody.create(JSON_MEDIA_TYPE, recreateLcPayload.toString()))
                                                .build();
                                        applyPut = httpClient.newCall(reqApply).execute();
                                        if (applyPut.isSuccessful()) {
                                            String applyRb = applyPut.body() != null ? applyPut.body().string() : "";
                                            if (applyRb.trim().isEmpty() || isCardProgressAndStateMatchingResponse(applyRb, targetState, progress.getPercent())) {
                                                stateConfirmed = true;
                                                explicitRejectByServer = false;
                                            }
                                        }
                                    } finally {
                                        if (applyPut != null) {
                                            com.onyx.yandexbooks.core.util.IoQuietly.close(applyPut);
                                        }
                                    }
                                }
                            } catch (Exception e) {
                                Log.w(TAG, "updateBookShelfState PUT ex: " + e.getMessage());
                            } finally {
                                if (recreateResp != null) {
                                    com.onyx.yandexbooks.core.util.IoQuietly.close(recreateResp);
                                }
                            }
                        } else if (!stateConfirmed) {
                            Response recreateResp = null;
                            try {
                                Request reqRecreate = createAuthRequestBuilder(BASE_URL + "/profile/library_cards")
                                        .post(RequestBody.create(JSON_MEDIA_TYPE, cardObj.toString()))
                                        .build();
                                recreateResp = httpClient.newCall(reqRecreate).execute();
                                if (recreateResp.isSuccessful()) {
                                    anySuccess = true;
                                    String rb = recreateResp.body() != null ? recreateResp.body().string() : "";
                                    if (!rb.isEmpty()) {
                                        JSONObject rj = new JSONObject(rb);
                                        String newCardUuid = extractLibraryCardId(rj, rj.optJSONObject("book"), bookUuid);
                                        if (!newCardUuid.isEmpty()) {
                                            cardId = newCardUuid;
                                            progress.setLibraryCardId(newCardUuid);
                                            cardObj.put("id", newCardUuid);
                                            cardObj.put("uuid", newCardUuid);
                                        }
                                    }
                                    if (rb.trim().isEmpty() || isCardProgressAndStateMatchingResponse(rb, targetState, progress.getPercent())) {
                                        stateConfirmed = true;
                                    }
                                }
                            } catch (Exception e) {
                                Log.w(TAG, "updateBookShelfState PUT ex: " + e.getMessage());
                            } finally {
                                if (recreateResp != null) {
                                    com.onyx.yandexbooks.core.util.IoQuietly.close(recreateResp);
                                }
                            }
                        }
                    }

                    // 2. Авторитетная запись позиции чтения в Reading Engine Яндекс Книг (GraphQL ProgressUpdated)
                    // с чистым CFI без epubcfi(...) и без [opfItemId] — именно её читает официальное мобильное приложение.
                    boolean gqlConfirmed = executeProgressUpdatedSync(
                            bookUuid, docUuid, startCfi, endCfi,
                            progress.getTimestamp(), progress.getTimespentMs(), progress.getSessionId()
                    );
                    if (gqlConfirmed) {
                        anySuccess = true;
                    }

                    // 3. Fallback: bulk PATCH и /books/{uuid}/progress вызываем только если карточка или GraphQL не подтверждены
                    if (!stateConfirmed || !gqlConfirmed) {
                        String endpointBulk = BASE_URL + "/profile/library_cards/bulk";
                        JSONObject bulkBody = new JSONObject();
                        JSONArray cardsArray = new JSONArray();
                        cardsArray.put(cardObj);
                        bulkBody.put("library_cards", cardsArray);

                        Response bulkResp = null;
                        try {
                            RequestBody bulkReqBody = RequestBody.create(JSON_MEDIA_TYPE, bulkBody.toString());
                            Request requestBulk = createAuthRequestBuilder(endpointBulk).patch(bulkReqBody).build();
                            bulkResp = httpClient.newCall(requestBulk).execute();
                            if (bulkResp.isSuccessful()) {
                                String brb = bulkResp.body() != null ? bulkResp.body().string() : "";
                                if (brb.trim().isEmpty() || isCardProgressAndStateMatchingResponse(brb, targetState, progress.getPercent())) {
                                    anySuccess = true;
                                    stateConfirmed = true;
                                }
                            }
                        } catch (Exception ignored) {
                        } finally {
                            if (bulkResp != null) {
                                com.onyx.yandexbooks.core.util.IoQuietly.close(bulkResp);
                            }
                        }

                        Response bookProgResp = null;
                        try {
                            JSONObject progPayload = new JSONObject();
                            progPayload.put("percent", progress.getPercent());
                            progPayload.put("reading_progress", Math.max(0.0, Math.min(1.0, progress.getPercent() / 100.0)));
                            progPayload.put("chapter_index", progress.getChapterIndex());
                            progPayload.put("paragraph_index", progress.getParagraphIndex());
                            progPayload.put("cfi", cleanStartCfi);
                            progPayload.put("document_uuid", docUuid);
                            progPayload.put("timestamp", progress.getTimestamp() > 0 ? progress.getTimestamp() / 1000L : System.currentTimeMillis() / 1000L);
                            Request bookProgReq = createAuthRequestBuilder(BASE_URL + "/books/" + bookUuid + "/progress")
                                    .post(RequestBody.create(JSON_MEDIA_TYPE, progPayload.toString()))
                                    .build();
                            bookProgResp = httpClient.newCall(bookProgReq).execute();
                            if (bookProgResp.isSuccessful()) {
                                anySuccess = true;
                            }
                        } catch (Exception ignored) {
                        } finally {
                            if (bookProgResp != null) {
                                com.onyx.yandexbooks.core.util.IoQuietly.close(bookProgResp);
                            }
                        }
                    }

                    Log.i(TAG, "sendReadingProgress[" + bookUuid + "] target=" + targetState
                            + " cardId=" + cardId + " docUuid=" + docUuid
                            + " gql=" + gqlConfirmed + " stateConfirmed=" + stateConfirmed + " anySuccess=" + anySuccess);

                    boolean requiresStateChange = (desiredShelfState != null && !desiredShelfState.trim().isEmpty());
                    boolean ok = requiresStateChange
                            ? stateConfirmed
                            : (gqlConfirmed || stateConfirmed || (anySuccess && !explicitRejectByServer));
                    if (ok) {
                        postSuccess(callback, true);
                    } else {
                        sendReadingProgressFallbackPost(progress, cardObj, callback);
                    }
        } catch (Exception e) {
            postError(callback, e.getMessage());
        }
    }

    private void sendReadingProgressFallbackPost(final ReadingProgress progress, final JSONObject cardObj, final ApiCallback<Boolean> callback) {
        // 2. Fallback 1: POST /profile/library_cards
        String endpointPost = BASE_URL + "/profile/library_cards";
        try {
            RequestBody postReqBody = RequestBody.create(JSON_MEDIA_TYPE, cardObj.toString());
            Request requestPost = createAuthRequestBuilder(endpointPost).post(postReqBody).build();

            httpClient.newCall(requestPost).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    sendReadingProgressFallbackPatchCard(progress, cardObj, callback);
                }

                @Override
                public void onResponse(Call call, Response response) {
                    try {
                        if (response.isSuccessful()) {
                            postSuccess(callback, true);
                        } else {
                            sendReadingProgressFallbackPatchCard(progress, cardObj, callback);
                        }
                    } finally {
                        response.close();
                    }
                }
            });
        } catch (Exception e) {
            sendReadingProgressFallbackPatchCard(progress, cardObj, callback);
        }
    }

    private void sendReadingProgressFallbackPatchCard(final ReadingProgress progress, final JSONObject cardObj, final ApiCallback<Boolean> callback) {
        // 3. Fallback 2: PATCH /profile/library_cards/{cardId_or_bookUuid}
        String targetId = (progress.getLibraryCardId() != null && !progress.getLibraryCardId().isEmpty())
                ? progress.getLibraryCardId()
                : progress.getBookUuid();
        String endpointPatch = BASE_URL + "/profile/library_cards/" + targetId;

        try {
            RequestBody patchReqBody = RequestBody.create(JSON_MEDIA_TYPE, cardObj.toString());
            Request requestPatch = createAuthRequestBuilder(endpointPatch).patch(patchReqBody).build();

            httpClient.newCall(requestPatch).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    sendReadingProgressFallbackPutCard(progress, cardObj, callback);
                }

                @Override
                public void onResponse(Call call, Response response) {
                    try {
                        if (response.isSuccessful()) {
                            postSuccess(callback, true);
                        } else {
                            sendReadingProgressFallbackPutCard(progress, cardObj, callback);
                        }
                    } finally {
                        response.close();
                    }
                }
            });
        } catch (Exception e) {
            sendReadingProgressFallbackPutCard(progress, cardObj, callback);
        }
    }

    private void sendReadingProgressFallbackPutCard(final ReadingProgress progress, final JSONObject cardObj, final ApiCallback<Boolean> callback) {
        // 4. Fallback 3: PUT /profile/library_cards/bulk
        String endpointPut = BASE_URL + "/profile/library_cards/bulk";
        try {
            JSONObject bulkBody = new JSONObject();
            JSONArray cardsArray = new JSONArray();
            cardsArray.put(cardObj);
            bulkBody.put("library_cards", cardsArray);

            RequestBody putReqBody = RequestBody.create(JSON_MEDIA_TYPE, bulkBody.toString());
            Request requestPut = createAuthRequestBuilder(endpointPut).put(putReqBody).build();

            httpClient.newCall(requestPut).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    postError(callback, "Ошибка отправки прогресса: " + e.getMessage());
                }

                @Override
                public void onResponse(Call call, Response response) {
                    try {
                        if (response.isSuccessful()) {
                            postSuccess(callback, true);
                        } else {
                            postError(callback, "Ошибка сервера при синхронизации прогресса: HTTP " + response.code());
                        }
                    } finally {
                        response.close();
                    }
                }
            });
        } catch (Exception e) {
            postError(callback, e.getMessage());
        }
    }

    private static final String GQL_SEARCH =
            "query Search($query: SearchParamsInput!) {\n" +
            "    search(query: $query) {\n" +
            "        page {\n" +
            "            __typename\n" +
            "            ...searchSnippetAudioBookFragment\n" +
            "            ...searchSnippetTextBookFragment\n" +
            "            ...searchSnippetComicBookFragment\n" +
            "            ...searchSnippetTextSerialFragment\n" +
            "            ...bookshelfFragment\n" +
            "            ...personFragment\n" +
            "            ...publisherFragment\n" +
            "            ...seriesFragment\n" +
            "            ...topicFragment\n" +
            "            ...userFragment\n" +
            "        }\n" +
            "        cursor\n" +
            "        rankedFilter { filterType }\n" +
            "        misspell { correctedText correctionType }\n" +
            "    }\n" +
            "}\n" +
            "fragment coverFragment on Cover { url ratio backgroundColorHex }\n" +
            "fragment personFragment on Person { avatar { __typename ...coverFragment } name uuid worksCount roles }\n" +
            "fragment bookFragment on Book { annotation name cover { __typename ...coverFragment } uuid authors { __typename ...personFragment } ageRestriction editorAnnotation }\n" +
            "fragment publisherFragment on Publisher { avatar { __typename ...coverFragment } name uuid worksCount }\n" +
            "fragment publisherBookFragment on Book { publisher { __typename ...publisherFragment } }\n" +
            "fragment translatorsBookFragment on Book { translators { __typename ...personFragment } }\n" +
            "fragment topicsBookFragment on Book { topics { name totalBook uuid } }\n" +
            "fragment subscriptionLevelsFragment on Book { subscriptionLevels }\n" +
            "fragment snippetBookFragment on Book { __typename ...bookFragment ...publisherBookFragment ...translatorsBookFragment ...topicsBookFragment ...subscriptionLevelsFragment }\n" +
            "fragment bookTagFragment on Tag { name value }\n" +
            "fragment narratorsAudioBookFragment on AudioBook { narrators { __typename ...personFragment } }\n" +
            "fragment progressFragment on Progress { finished inLibrary progress isPublic }\n" +
            "fragment progressAudioBookFragment on AudioBook { progress { __typename ...progressFragment } }\n" +
            "fragment listenersCountAudioBookFragment on AudioBook { listenersCount }\n" +
            "fragment searchSnippetAudioBookFragment on AudioBook { __typename book { __typename ...snippetBookFragment tags { __typename ...bookTagFragment } } ...narratorsAudioBookFragment ...progressAudioBookFragment ...listenersCountAudioBookFragment }\n" +
            "fragment progressTextBookFragment on TextBook { progress { __typename ...progressFragment } }\n" +
            "fragment readersCountTextBookFragment on TextBook { readersCount }\n" +
            "fragment searchSnippetTextBookFragment on TextBook { __typename book { __typename ...snippetBookFragment tags { __typename ...bookTagFragment } } ...progressTextBookFragment ...readersCountTextBookFragment }\n" +
            "fragment progressComicBookFragment on ComicBook { progress { __typename ...progressFragment } }\n" +
            "fragment readersCountComicBookFragment on ComicBook { readersCount }\n" +
            "fragment searchSnippetComicBookFragment on ComicBook { __typename book { __typename ...snippetBookFragment tags { __typename ...bookTagFragment } } ...progressComicBookFragment ...readersCountComicBookFragment }\n" +
            "fragment textSerialFragment on TextSerial { book { __typename ...bookFragment } }\n" +
            "fragment episodesTextSerialFragment on TextSerial { episodes { total } }\n" +
            "fragment readersCountTextSerialFragment on TextSerial { readersCount }\n" +
            "fragment searchSnippetTextSerialFragment on TextSerial { __typename book { __typename ...snippetBookFragment tags { __typename ...bookTagFragment } } ...textSerialFragment ...episodesTextSerialFragment ...readersCountTextSerialFragment }\n" +
            "fragment userFragment on User { avatar { __typename ...coverFragment } name uuid followersCount login }\n" +
            "fragment bookshelfFragment on Bookshelf { cover { __typename ...coverFragment } name uuid user { __typename ...userFragment } posts { total } followersCount description }\n" +
            "fragment seriesFragment on Series { authors { __typename ...personFragment } cover { __typename ...coverFragment } name uuid items { followersCount total } }\n" +
            "fragment topicFragment on Topic { name slug totalBook uuid parent { name slug totalBook uuid } }\n";

    public static class CatalogCategory {
        public final String uuid;
        public final String title;

        public CatalogCategory(String uuid, String title) {
            this.uuid = uuid;
            this.title = title;
        }
    }

    public static final String DEFAULT_CATALOG_SHELF_UUID = "ySg3hPn4";
    public static final String AUTO_POPULAR_SHELF_UUID = "__popular__";
    public static final String TOPIC_CATEGORY_PREFIX = "topic:";
    private static final long CATALOG_CATEGORIES_CACHE_TTL_MS = 30L * 60L * 1000L;
    private volatile List<CatalogCategory> cachedCatalogCategories;
    private volatile long cachedCatalogCategoriesAtMs = 0L;

    private static boolean isExcludedCatalogTopicSlug(String slug) {
        if (slug == null) return false;
        String s = slug.toLowerCase(Locale.US);
        return s.contains("podkast") || s.contains("podcast")
                || s.contains("audiospektakl") || s.contains("audiobook")
                || s.contains("rasskazchik") || s.contains("yandexart")
                || s.contains("sinhronizirovano") || s.contains("inoagent")
                || "luch-ru".equals(s) || "kniga-kino-ru".equals(s)
                || "predreliz-ru".equals(s) || "serial-ru".equals(s)
                || "biblii-ru".equals(s) || "normativno-pravovye-akty-ru".equals(s)
                || "antichnaya-literatura-ru".equals(s) || "drevnerusskaya-literatura-ru".equals(s)
                || "svyaschennye-teksty-ru".equals(s) || "nezavisimye-avtory-ru".equals(s)
                || "podrostkovyy-non-fikshn-ru".equals(s) || "spravochniki-ru".equals(s)
                || "kollektsionirovanie-ru".equals(s) || "sobraniya-sochineniy-ru".equals(s)
                || "transport-ru".equals(s) || "ezoterika-ru".equals(s);
    }

    /**
     * Возвращает полный актуальный список категорий, жанров и динамических подборок каталога Яндекс Книг:
     * /popular_searches/ru + /topics/PNZcAxtW/bookshelves + все актуальные темы/поджанры из /api/v5/catalog.
     */
    public void getCatalogCategories(final ApiCallback<List<CatalogCategory>> callback) {
        List<CatalogCategory> cached = cachedCatalogCategories;
        if (cached != null && !cached.isEmpty()
                && (System.currentTimeMillis() - cachedCatalogCategoriesAtMs) < CATALOG_CATEGORIES_CACHE_TTL_MS) {
            postSuccess(callback, new ArrayList<>(cached));
            return;
        }
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                List<CatalogCategory> categories = new ArrayList<>();
                java.util.Set<String> seenUuids = new java.util.HashSet<>();

                // 1. Первая рубрика — актуальные рекомендации с витрины /api/v5/popular_searches/ru
                addCategoryUnique(categories, seenUuids, AUTO_POPULAR_SHELF_UUID, "Популярное");

                // 2. Динамические редакционные подборки напрямую из /api/v5/popular_searches/ru
                Response popResp = null;
                try {
                    Request req = createAuthRequestBuilder(BASE_URL + "/popular_searches/ru").get().build();
                    popResp = httpClient.newCall(req).execute();
                    if (popResp.isSuccessful() && popResp.body() != null) {
                        JSONObject json = new JSONObject(popResp.body().string());
                        JSONObject pop = json.optJSONObject("popular_searches");
                        if (pop != null) {
                            JSONArray res = pop.optJSONArray("resources");
                            if (res != null) {
                                for (int i = 0; i < res.length(); i++) {
                                    JSONObject item = res.optJSONObject(i);
                                    if (item == null) continue;
                                    String url = item.optString("url", "");
                                    String title = item.optString("title", "").replace('\u00A0', ' ').trim();
                                    if (url.contains("/bookshelves/") && !title.isEmpty()) {
                                        String[] parts = url.split("/bookshelves/");
                                        if (parts.length > 1) {
                                            String u = parts[1].trim();
                                            if (u.contains("?")) u = u.substring(0, u.indexOf('?'));
                                            addCategoryUnique(categories, seenUuids, u, title);
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (popResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(popResp);
                }

                // 3. Актуальные тематические полки каталога (/api/v5/topics/PNZcAxtW/bookshelves)
                Response shelvesResp = null;
                try {
                    Request req = createAuthRequestBuilder(BASE_URL + "/topics/PNZcAxtW/bookshelves?per_page=30").get().build();
                    shelvesResp = httpClient.newCall(req).execute();
                    if (shelvesResp.isSuccessful() && shelvesResp.body() != null) {
                        JSONObject json = new JSONObject(shelvesResp.body().string());
                        JSONArray shelves = json.optJSONArray("bookshelves");
                        if (shelves != null) {
                            for (int i = 0; i < shelves.length(); i++) {
                                JSONObject sh = shelves.optJSONObject(i);
                                if (sh == null) continue;
                                if (sh.optInt("books_count", 1) <= 0) continue;
                                String u = sh.optString("uuid", "").trim();
                                String t = sh.optString("title", "").replace('\u00A0', ' ').trim();
                                addCategoryUnique(categories, seenUuids, u, t);
                            }
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (shelvesResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(shelvesResp);
                }

                // 4. Все актуальные жанры, рубрики и поджанры напрямую с сервера (/api/v5/catalog)
                Response catResp = null;
                try {
                    Request req = createAuthRequestBuilder(BASE_URL + "/catalog").get().build();
                    catResp = httpClient.newCall(req).execute();
                    if (catResp.isSuccessful() && catResp.body() != null) {
                        JSONObject json = new JSONObject(catResp.body().string());
                        JSONArray topics = json.optJSONArray("topics");
                        if (topics != null) {
                            java.util.Set<String> seenTopicTitles = new java.util.HashSet<>();
                            for (int i = 0; i < topics.length(); i++) {
                                JSONObject tObj = topics.optJSONObject(i);
                                if (tObj == null) continue;
                                String slug = tObj.optString("slug", "").trim();
                                if (isExcludedCatalogTopicSlug(slug)) continue;
                                String tUuid = tObj.optString("uuid", "").trim();
                                String tTitle = tObj.optString("title", "").replace('\u00A0', ' ').trim();
                                JSONArray subtopics = tObj.optJSONArray("subtopics");
                                boolean hasSub = subtopics != null && subtopics.length() > 0;
                                boolean hasLegacyBg = !tObj.isNull("background");
                                if (hasLegacyBg && !hasSub) continue;
                                if (!hasSub && "proza-ru".equalsIgnoreCase(slug)) continue;
                                if (!tUuid.isEmpty() && !tTitle.isEmpty()) {
                                    String normTitle = tTitle.toLowerCase(Locale.US);
                                    if (seenTopicTitles.add(normTitle)) {
                                        addCategoryUnique(categories, seenUuids, TOPIC_CATEGORY_PREFIX + tUuid, tTitle);
                                    }
                                    if (hasSub) {
                                        for (int j = 0; j < subtopics.length(); j++) {
                                            JSONObject sub = subtopics.optJSONObject(j);
                                            if (sub == null) continue;
                                            String sSlug = sub.optString("slug", "").trim();
                                            if (isExcludedCatalogTopicSlug(sSlug)) continue;
                                            String sUuid = sub.optString("uuid", "").trim();
                                            String sTitle = sub.optString("title", "").replace('\u00A0', ' ').trim();
                                            if (!sUuid.isEmpty() && !sTitle.isEmpty()) {
                                                addCategoryUnique(categories, seenUuids,
                                                        TOPIC_CATEGORY_PREFIX + sUuid, "  — " + sTitle);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Catalog categories parse skipped: " + t.getClass().getSimpleName());
                } finally {
                    if (catResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(catResp);
                }

                // 5. Резервные проверенные полки API v5 на случай недоступности сети/части эндпоинтов
                addCategoryUnique(categories, seenUuids, "ySg3hPn4", "Только в Яндекс Книгах");
                addCategoryUnique(categories, seenUuids, "ACX4QPxo", "Главные новинки");
                addCategoryUnique(categories, seenUuids, "L6asjavK", "Подборка редакции");
                addCategoryUnique(categories, seenUuids, "oRidVXsN", "Лучшие триллеры XXI века");
                addCategoryUnique(categories, seenUuids, "JUzuIVzn", "Нобелевская премия");
                addCategoryUnique(categories, seenUuids, "XLLytQg2", "Славянское фэнтези");
                addCategoryUnique(categories, seenUuids, "byugcjMZ", "Новинки Яндекс Книг");

                if (categories.size() > 8) {
                    cachedCatalogCategories = new ArrayList<>(categories);
                    cachedCatalogCategoriesAtMs = System.currentTimeMillis();
                }
                postSuccess(callback, categories);
            }
        });
    }

    private static void addCategoryUnique(List<CatalogCategory> list, java.util.Set<String> seen, String uuid, String title) {
        if (uuid == null || uuid.trim().isEmpty() || title == null || title.trim().isEmpty()) return;
        if (seen.add(uuid.trim())) {
            list.add(new CatalogCategory(uuid.trim(), title.trim()));
        }
    }

    public void getCatalogBooksByShelf(String shelfUuid, final ApiCallback<List<Book>> callback) {
        if (shelfUuid == null || shelfUuid.trim().isEmpty() || AUTO_POPULAR_SHELF_UUID.equals(shelfUuid.trim())) {
            getRecommendations(callback);
            return;
        }
        String trimmed = shelfUuid.trim();
        if (trimmed.startsWith(TOPIC_CATEGORY_PREFIX)) {
            String topicUuid = trimmed.substring(TOPIC_CATEGORY_PREFIX.length()).trim();
            if (topicUuid.isEmpty()) {
                getRecommendations(callback);
            } else {
                loadTopicBooks(topicUuid, callback);
            }
            return;
        }
        loadBookshelfByUuid(trimmed, true, callback);
    }

    private void loadTopicBooks(final String topicUuid, final ApiCallback<List<Book>> callback) {
        String endpoint = BASE_URL + "/topics/" + topicUuid + "/books?per_page=30";
        Request request = createAuthRequestBuilder(endpoint).get().build();

        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                loadTopicFirstBookshelfFallback(topicUuid, callback);
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                try {
                    if (!response.isSuccessful()) {
                        loadTopicFirstBookshelfFallback(topicUuid, callback);
                        return;
                    }
                    String body = response.body().string();
                    JSONObject json = new JSONObject(body);
                    JSONArray booksArray = json.optJSONArray("books");
                    List<Book> books = new ArrayList<>();
                    if (booksArray != null) {
                        for (int i = 0; i < booksArray.length(); i++) {
                            JSONObject bObj = booksArray.getJSONObject(i);
                            Book book = parseBookFromCard(bObj);
                            if (book != null) {
                                book.setPercent(0.0);
                                book.setCurrentChapterIndex(0);
                                book.setCurrentParagraphIndex(0);
                                book.setShelfType("catalog");
                                books.add(book);
                            }
                        }
                    }
                    if (books.isEmpty()) {
                        loadTopicFirstBookshelfFallback(topicUuid, callback);
                        return;
                    }
                    postSuccess(callback, books);
                } catch (Throwable t) {
                    if (t instanceof OutOfMemoryError) {
                        com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "OOM loading topic shelf");
                    }
                    loadTopicFirstBookshelfFallback(topicUuid, callback);
                } finally {
                    response.close();
                }
            }
        });
    }

    private void loadTopicFirstBookshelfFallback(final String topicUuid, final ApiCallback<List<Book>> callback) {
        String endpoint = BASE_URL + "/topics/" + topicUuid + "/bookshelves?per_page=10";
        Request request = createAuthRequestBuilder(endpoint).get().build();

        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                loadBookshelfByUuid(DEFAULT_CATALOG_SHELF_UUID, false, callback);
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                try {
                    if (!response.isSuccessful()) {
                        loadBookshelfByUuid(DEFAULT_CATALOG_SHELF_UUID, false, callback);
                        return;
                    }
                    String body = response.body().string();
                    JSONObject json = new JSONObject(body);
                    JSONArray shelves = json.optJSONArray("bookshelves");
                    if (shelves != null) {
                        for (int i = 0; i < shelves.length(); i++) {
                            JSONObject sh = shelves.optJSONObject(i);
                            if (sh == null) continue;
                            String shUuid = sh.optString("uuid", "").trim();
                            if (!shUuid.isEmpty() && sh.optInt("books_count", 1) > 0) {
                                loadBookshelfByUuid(shUuid, true, callback);
                                return;
                            }
                        }
                    }
                    loadBookshelfByUuid(DEFAULT_CATALOG_SHELF_UUID, false, callback);
                } catch (Exception e) {
                    loadBookshelfByUuid(DEFAULT_CATALOG_SHELF_UUID, false, callback);
                } finally {
                    response.close();
                }
            }
        });
    }

    /**
     * Загрузка рекомендаций и популярных книг каталога Яндекс Книг.
     */
    public void getRecommendations(final ApiCallback<List<Book>> callback) {
        String endpoint = BASE_URL + "/popular_searches/ru";
        Request request = createAuthRequestBuilder(endpoint).get().build();

        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                loadBookshelfByUuid(DEFAULT_CATALOG_SHELF_UUID, false, callback);
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                try {
                    if (!response.isSuccessful()) {
                        loadBookshelfByUuid(DEFAULT_CATALOG_SHELF_UUID, false, callback);
                        return;
                    }
                    String body = response.body().string();
                    JSONObject json = new JSONObject(body);
                    JSONObject pop = json.optJSONObject("popular_searches");
                    String shelfUuid = DEFAULT_CATALOG_SHELF_UUID;
                    if (pop != null) {
                        JSONArray res = pop.optJSONArray("resources");
                        if (res != null && res.length() > 0) {
                            for (int i = 0; i < res.length(); i++) {
                                JSONObject item = res.getJSONObject(i);
                                String url = item.optString("url", "");
                                if (url.contains("/bookshelves/")) {
                                    String[] parts = url.split("/bookshelves/");
                                    if (parts.length > 1 && !parts[1].trim().isEmpty()) {
                                        String cand = parts[1].trim();
                                        if (cand.contains("?")) cand = cand.substring(0, cand.indexOf('?'));
                                        if (!cand.isEmpty()) {
                                            shelfUuid = cand;
                                            break;
                                        }
                                    }
                                }
                            }
                        }
                    }
                    loadBookshelfByUuid(shelfUuid, true, callback);
                } catch (Exception e) {
                    loadBookshelfByUuid(DEFAULT_CATALOG_SHELF_UUID, false, callback);
                } finally {
                    response.close();
                }
            }
        });
    }

    private void loadBookshelfByUuid(final String shelfUuid, final boolean allowFallback, final ApiCallback<List<Book>> callback) {
        String endpoint = BASE_URL + "/bookshelves/" + shelfUuid + "/books?per_page=30";
        Request request = createAuthRequestBuilder(endpoint).get().build();

        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                postError(callback, "Ошибка сети: " + e.getMessage());
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                try {
                    if (!response.isSuccessful()) {
                        int code = response.code();
                        if (allowFallback && !DEFAULT_CATALOG_SHELF_UUID.equals(shelfUuid)) {
                            loadBookshelfByUuid(DEFAULT_CATALOG_SHELF_UUID, false, callback);
                            return;
                        }
                        postError(callback, "Ошибка загрузки каталога: HTTP " + code);
                        return;
                    }
                    String body = response.body().string();
                    JSONObject json = new JSONObject(body);
                    JSONArray booksArray = json.optJSONArray("books");
                    List<Book> books = new ArrayList<>();
                    if (booksArray != null) {
                        for (int i = 0; i < booksArray.length(); i++) {
                            JSONObject bObj = booksArray.getJSONObject(i);
                            Book book = parseBookFromCard(bObj);
                            if (book != null) {
                                book.setPercent(0.0);
                                book.setCurrentChapterIndex(0);
                                book.setCurrentParagraphIndex(0);
                                book.setShelfType("catalog");
                                books.add(book);
                            }
                        }
                    }
                    if (books.isEmpty() && allowFallback && !DEFAULT_CATALOG_SHELF_UUID.equals(shelfUuid)) {
                        loadBookshelfByUuid(DEFAULT_CATALOG_SHELF_UUID, false, callback);
                        return;
                    }
                    postSuccess(callback, books);
                } catch (Throwable t) {
                    if (t instanceof OutOfMemoryError) {
                        com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "OOM loading catalog shelf");
                    }
                    postError(callback, "Ошибка парсинга каталога: " + t.getMessage());
                } finally {
                    response.close();
                }
            }
        });
    }

    /**
     * Глобальный поиск книг по базе Яндекс Книг (GraphQL API).
     */
    public void searchBooks(final String query, final ApiCallback<List<Book>> callback) {
        if (query == null || query.trim().isEmpty()) {
            postSuccess(callback, new ArrayList<Book>());
            return;
        }

        try {
            JSONObject variables = new JSONObject();
            JSONObject queryObj = new JSONObject();
            queryObj.put("query", query.trim());
            queryObj.put("noMisspell", false);
            queryObj.put("cursor", "");
            variables.put("query", queryObj);

            JSONObject payload = new JSONObject();
            payload.put("operationName", "Search");
            payload.put("variables", variables);
            payload.put("query", GQL_SEARCH);

            RequestBody body = RequestBody.create(JSON_MEDIA_TYPE, payload.toString());
            Request request = createGraphQLRequestBuilder(PRIMARY_GRAPHQL_URL)
                    .post(body)
                    .build();

            final long requestEpoch = currentAuthEpoch();
            httpClient.newCall(request).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    postErrorIfEpoch(callback, "Ошибка сети: " + e.getMessage(), requestEpoch);
                }

                @Override
                public void onResponse(Call call, Response response) throws IOException {
                    try {
                        if (!isEpochActive(requestEpoch)) return;
                        if (!response.isSuccessful()) {
                            int code = response.code();
                            if (code == 401) {
                                checkAuthExpired(401, null, requestEpoch);
                            }
                            postErrorIfEpoch(callback, "Ошибка поиска: HTTP " + code, requestEpoch);
                            return;
                        }

                        String bodyStr = response.body() != null ? response.body().string() : "";
                        if (containsGraphQlTokenExpired(bodyStr)) {
                            checkAuthExpired(response.code(), bodyStr, requestEpoch);
                            postErrorIfEpoch(callback, "Сессия истекла", requestEpoch);
                            return;
                        }
                        JSONObject json = new JSONObject(bodyStr);
                        JSONObject data = json.optJSONObject("data");
                        if (data == null) {
                            postSuccess(callback, new ArrayList<Book>());
                            return;
                        }
                        JSONObject search = data.optJSONObject("search");
                        if (search == null) {
                            postSuccess(callback, new ArrayList<Book>());
                            return;
                        }
                        JSONArray page = search.optJSONArray("page");
                        List<Book> books = new ArrayList<>();
                        List<Book> extraEntities = new ArrayList<>();
                        if (page != null) {
                            for (int i = 0; i < page.length(); i++) {
                                JSONObject item = page.getJSONObject(i);
                                String type = item.optString("__typename", "");
                                if ("Series".equals(type)) {
                                    String sUuid = item.optString("uuid", "").trim();
                                    String sName = item.optString("name", "").trim();
                                    JSONObject coverObj = item.optJSONObject("cover");
                                    String coverUrl = coverObj != null ? optCleanString(coverObj, "url") : "";
                                    double coverRatio = coverObj != null ? coverObj.optDouble("ratio", 0.0) : 0.0;
                                    String lowerCover = coverUrl.toLowerCase(Locale.US);
                                    boolean isNonTextSeries = lowerCover.contains("audiobooks-covers")
                                            || lowerCover.contains("comics-covers")
                                            || lowerCover.contains("podcasts-covers")
                                            || (coverRatio >= 0.92 && coverRatio <= 1.08);
                                    if (!isNonTextSeries && !sUuid.isEmpty() && !sName.isEmpty()) {
                                        Book seriesEntry = new Book();
                                        seriesEntry.setEntryType("series");
                                        seriesEntry.setUuid("series:" + sUuid);
                                        seriesEntry.setSeriesUuid(sUuid);
                                        seriesEntry.setSeriesTitle(sName);
                                        seriesEntry.setTitle(sName);
                                        seriesEntry.setAuthor(joinGraphqlPersonNames(item.optJSONArray("authors")));
                                        JSONObject itemsObj = item.optJSONObject("items");
                                        if (itemsObj != null) {
                                            seriesEntry.setSeriesTotal(itemsObj.optInt("total", 0));
                                        }
                                        if (!coverUrl.isEmpty()) {
                                            seriesEntry.setCoverUrl(coverUrl);
                                        }
                                        seriesEntry.setShelfType("search");
                                        extraEntities.add(seriesEntry);
                                    }
                                    continue;
                                }
                                if ("Person".equals(type)) {
                                    String pUuid = item.optString("uuid", "").trim();
                                    String pName = item.optString("name", "").trim();
                                    int worksCount = item.optInt("worksCount", 0);
                                    boolean isAuthorRole = false;
                                    JSONArray rolesArr = item.optJSONArray("roles");
                                    if (rolesArr != null && rolesArr.length() > 0) {
                                        for (int r = 0; r < rolesArr.length(); r++) {
                                            String role = rolesArr.optString(r, "");
                                            if ("author".equalsIgnoreCase(role) || "translator".equalsIgnoreCase(role)) {
                                                isAuthorRole = true;
                                                break;
                                            }
                                        }
                                    } else {
                                        isAuthorRole = worksCount > 0;
                                    }
                                    if (!pUuid.isEmpty() && !pName.isEmpty() && worksCount > 0 && isAuthorRole) {
                                        Book personEntry = new Book();
                                        personEntry.setEntryType("person");
                                        personEntry.setUuid("person:" + pUuid);
                                        personEntry.setAuthorUuids(pUuid);
                                        personEntry.setTitle(pName);
                                        personEntry.setAuthor("Автор • " + worksCount + " произв.");
                                        personEntry.setSeriesTotal(worksCount);
                                        JSONObject avatarObj = item.optJSONObject("avatar");
                                        if (avatarObj != null) {
                                            personEntry.setCoverUrl(optCleanString(avatarObj, "url"));
                                        }
                                        personEntry.setShelfType("search");
                                        extraEntities.add(personEntry);
                                    }
                                    continue;
                                }
                                JSONObject bObj = null;
                                if ("TextBook".equals(type) || "TextSerial".equals(type)) {
                                    bObj = item.optJSONObject("book");
                                } else if ("Book".equals(type)) {
                                    bObj = item;
                                }
                                if (bObj != null) {
                                    if (isNonTextOrAudioBookCard(item, bObj, false)) continue;
                                    String uuid = bObj.optString("uuid", "");
                                    if (uuid.isEmpty()) continue;
                                    String title = bObj.optString("name", bObj.optString("title", "Без названия"));

                                    String authorText = joinGraphqlPersonNames(bObj.optJSONArray("authors"));
                                    if (authorText.isEmpty()) {
                                        authorText = parseAuthorString(bObj, null);
                                    }

                                    String coverUrl = "";
                                    JSONObject coverObj = bObj.optJSONObject("cover");
                                    if (coverObj != null) {
                                        coverUrl = optCleanString(coverObj, "url");
                                    }

                                    String rawAnn = bObj.optString("annotation", bObj.optString("editorAnnotation", ""));
                                    String cleanAnn = "";
                                    if (!rawAnn.isEmpty()) {
                                        cleanAnn = android.text.Html.fromHtml(rawAnn).toString().trim().replaceAll("\\s+", " ");
                                    }

                                    Book book = new Book();
                                    book.setEntryType("book");
                                    book.setUuid(uuid);
                                    book.setTitle(title);
                                    book.setAuthor(authorText);
                                    extractSeriesAndAuthorMeta(item, bObj, book);
                                    book.setAnnotation(cleanAnn);
                                    book.setCoverUrl(coverUrl);
                                    book.setPercent(0.0);
                                    book.setCurrentChapterIndex(0);
                                    book.setCurrentParagraphIndex(0);
                                    book.setShelfType("search");
                                    books.add(book);
                                }
                            }
                        }
                        if (!extraEntities.isEmpty()) {
                            List<Book> combined = new ArrayList<>(extraEntities.size() + books.size());
                            combined.addAll(extraEntities);
                            combined.addAll(books);
                            books = combined;
                        }
                        postSuccess(callback, books);
                    } catch (Exception e) {
                        postError(callback, "Ошибка обработки результатов: " + e.getMessage());
                    } finally {
                        response.close();
                    }
                }
            });
        } catch (Exception e) {
            postError(callback, "Ошибка запроса поиска: " + e.getMessage());
        }
    }

    /**
     * Добавление книги в личную библиотеку пользователя (на полку «Читаю»).
     */
    public void addBookToLibrary(final String bookUuid, final ApiCallback<Boolean> callback) {
        updateBookShelfState(bookUuid, null, "reading", callback);
    }

    private static final class CardMutationOutcome {
        boolean anyHttpSuccess;
        boolean stateConfirmed;
        boolean authExpired;
        String finalBody = "";
        String finalCardId = "";
        int lastHttpCode;
    }

    /**
     * Обновляет существующую карточку через PUT -> PATCH -> (при явном отказе сервера сменить state) DELETE+POST+PUT.
     */
    private CardMutationOutcome executeCardMutationWithRecoverySync(
            String bookUuid,
            String initialCardId,
            String apiState,
            JSONObject lcPutBody,
            long epoch,
            boolean checkStateConfirmation,
            boolean retryPutOnIo) {
        CardMutationOutcome out = new CardMutationOutcome();
        out.finalCardId = initialCardId != null ? initialCardId : "";
        if (out.finalCardId.isEmpty() || out.finalCardId.equals(bookUuid)) {
            return out;
        }
        String cardEndpoint = BASE_URL + "/profile/library_cards/" + out.finalCardId;
        int maxPutAttempts = retryPutOnIo ? 2 : 1;
        for (int attempt = 0; attempt < maxPutAttempts; attempt++) {
            Response putResp = null;
            boolean retryableIo = false;
            try {
                Request putReq = createAuthRequestBuilder(cardEndpoint)
                        .put(RequestBody.create(JSON_MEDIA_TYPE, lcPutBody.toString()))
                        .build();
                putResp = httpClient.newCall(putReq).execute();
                if (!isEpochActive(epoch)) return out;
                out.lastHttpCode = putResp.code();
                if (out.lastHttpCode == 401) {
                    out.authExpired = true;
                    checkAuthExpired(401, null, epoch);
                    return out;
                }
                if (putResp.isSuccessful()) {
                    out.anyHttpSuccess = true;
                    out.finalBody = putResp.body() != null ? putResp.body().string() : "";
                    out.stateConfirmed = !checkStateConfirmation
                            || out.finalBody.trim().isEmpty()
                            || isCardStateMatchingResponse(out.finalBody, apiState);
                    Log.i(TAG, "cardMutation PUT " + apiState + " code=" + out.lastHttpCode + " confirmed=" + out.stateConfirmed);
                } else {
                    Log.w(TAG, "cardMutation PUT " + apiState + " HTTP " + out.lastHttpCode);
                    if (out.lastHttpCode == 404) {
                        return out;
                    }
                }
            } catch (IOException e) {
                Log.w(TAG, "cardMutation PUT io (attempt " + (attempt + 1) + "): " + e.getMessage());
                retryableIo = true;
            } catch (Exception e) {
                Log.w(TAG, "cardMutation PUT ex: " + e.getMessage());
            } finally {
                if (putResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(putResp);
            }
            if (!retryableIo || out.anyHttpSuccess || attempt + 1 >= maxPutAttempts) {
                break;
            }
            try { Thread.sleep(1500L); } catch (InterruptedException ignored) { break; }
        }

        if (!out.stateConfirmed && !out.authExpired) {
            Response patchResp = null;
            try {
                Request patchReq = createAuthRequestBuilder(cardEndpoint)
                        .patch(RequestBody.create(JSON_MEDIA_TYPE, lcPutBody.toString()))
                        .build();
                patchResp = httpClient.newCall(patchReq).execute();
                if (!isEpochActive(epoch)) return out;
                out.lastHttpCode = patchResp.code();
                if (out.lastHttpCode == 401) {
                    out.authExpired = true;
                    checkAuthExpired(401, null, epoch);
                    return out;
                }
                if (patchResp.isSuccessful()) {
                    out.anyHttpSuccess = true;
                    out.finalBody = patchResp.body() != null ? patchResp.body().string() : "";
                    out.stateConfirmed = !checkStateConfirmation
                            || out.finalBody.trim().isEmpty()
                            || isCardStateMatchingResponse(out.finalBody, apiState);
                    Log.i(TAG, "cardMutation PATCH " + apiState + " code=" + out.lastHttpCode + " confirmed=" + out.stateConfirmed);
                }
            } catch (Exception e) {
                Log.w(TAG, "cardMutation PATCH ex: " + e.getMessage());
            } finally {
                if (patchResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(patchResp);
            }
        }

        // Пересоздаём карточку только при явном подтверждённом отказе сервера сменить state,
        // никогда не удаляя существующую карточку при сетевом сбое или пустом HTTP 204
        if (!out.stateConfirmed && out.anyHttpSuccess && !out.authExpired) {
            Response delResp = null;
            try {
                Request delReq = createAuthRequestBuilder(cardEndpoint).delete().build();
                delResp = httpClient.newCall(delReq).execute();
            } catch (Exception e) {
                Log.w(TAG, "cardMutation DELETE ex: " + e.getMessage());
            } finally {
                if (delResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(delResp);
            }

            Response postResp = null;
            try {
                JSONObject postBody = new JSONObject();
                postBody.put("book_uuid", bookUuid);
                postBody.put("state", apiState);
                Request postReq = createAuthRequestBuilder(BASE_URL + "/profile/library_cards")
                        .post(RequestBody.create(JSON_MEDIA_TYPE, postBody.toString()))
                        .build();
                postResp = httpClient.newCall(postReq).execute();
                if (!isEpochActive(epoch)) return out;
                if (postResp.isSuccessful()) {
                    out.anyHttpSuccess = true;
                    String postRb = postResp.body() != null ? postResp.body().string() : "";
                    out.finalBody = postRb;
                    if (!checkStateConfirmation || isCardStateMatchingResponse(postRb, apiState)) {
                        out.stateConfirmed = true;
                    } else if (!postRb.isEmpty()) {
                        String newCid = extractLibraryCardId(new JSONObject(postRb), new JSONObject(postRb).optJSONObject("book"), bookUuid);
                        if (!newCid.isEmpty() && !newCid.equals(bookUuid)) {
                            out.finalCardId = newCid;
                            Response applyPut = null;
                            try {
                                Request applyReq = createAuthRequestBuilder(BASE_URL + "/profile/library_cards/" + newCid)
                                        .put(RequestBody.create(JSON_MEDIA_TYPE, lcPutBody.toString()))
                                        .build();
                                applyPut = httpClient.newCall(applyReq).execute();
                                if (applyPut.isSuccessful()) {
                                    String applyRb = applyPut.body() != null ? applyPut.body().string() : "";
                                    if (!applyRb.trim().isEmpty()) {
                                        out.finalBody = applyRb;
                                    }
                                    if (!checkStateConfirmation || applyRb.trim().isEmpty() || isCardStateMatchingResponse(applyRb, apiState)) {
                                        out.stateConfirmed = true;
                                    }
                                }
                            } finally {
                                if (applyPut != null) com.onyx.yandexbooks.core.util.IoQuietly.close(applyPut);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "cardMutation recreate ex: " + e.getMessage());
            } finally {
                if (postResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(postResp);
            }
        }
        return out;
    }

    /**
     * Перемещение книги на заданную полку («reading», «to_read»/«pending», «finished»).
     */
    public void updateBookShelfState(final String bookUuid, final String shelfState, final ApiCallback<Boolean> callback) {
        updateBookShelfState(bookUuid, null, shelfState, callback);
    }

    public void updateBookShelfState(final String bookUuid, final String cardIdHint, final String shelfState, final ApiCallback<Boolean> callback) {
        final String apiState;
        if ("done".equalsIgnoreCase(shelfState) || "finished".equalsIgnoreCase(shelfState) || "read".equalsIgnoreCase(shelfState) || "completed".equalsIgnoreCase(shelfState)) {
            apiState = "finished";
        } else if ("reading".equalsIgnoreCase(shelfState)) {
            apiState = "reading";
        } else {
            apiState = "pending";
        }

        final long requestEpoch = currentAuthEpoch();
        if (!com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().tryExecuteNetwork(new Runnable() {
            @Override
            public void run() {
                if (!isEpochActive(requestEpoch)) {
                    postError(callback, "auth_epoch_changed");
                    return;
                }
                try {
                    String resolvedCardId = (cardIdHint != null && !cardIdHint.isEmpty() && !cardIdHint.equals(bookUuid))
                            ? cardIdHint : findLibraryCardUuidForBookSync(bookUuid);
                    Log.i(TAG, "updateBookShelfState start book=" + bookUuid + " target=" + apiState + " resolved=" + resolvedCardId);

                    JSONObject lcPutBody = buildLcPutPayload(
                            apiState,
                            "finished".equals(apiState) ? 100.0 : ("pending".equals(apiState) ? 0.0 : -1.0),
                            null,
                            System.currentTimeMillis()
                    );

                    boolean stateConfirmed = false;
                    boolean anyHttpSuccess = false;

                    if (resolvedCardId != null && !resolvedCardId.isEmpty() && !resolvedCardId.equals(bookUuid)) {
                        CardMutationOutcome outcome = executeCardMutationWithRecoverySync(
                                bookUuid, resolvedCardId, apiState, lcPutBody, requestEpoch, true, true);
                        if (outcome.authExpired) {
                            postErrorIfEpoch(callback, "HTTP 401", requestEpoch);
                            return;
                        }
                        stateConfirmed = outcome.stateConfirmed;
                        anyHttpSuccess = outcome.anyHttpSuccess;
                    } else {
                        // Карточки еще не было или ее UUID не был найден заранее — вызываем POST /profile/library_cards
                        Response postResp = null;
                        String postBodyStr = "";
                        try {
                            JSONObject postJson = new JSONObject();
                            postJson.put("book_uuid", bookUuid);
                            postJson.put("state", apiState);
                            Request postReq = createAuthRequestBuilder(BASE_URL + "/profile/library_cards")
                                    .post(RequestBody.create(JSON_MEDIA_TYPE, postJson.toString()))
                                    .build();
                            postResp = httpClient.newCall(postReq).execute();
                            if (postResp.isSuccessful()) {
                                anyHttpSuccess = true;
                                postBodyStr = postResp.body() != null ? postResp.body().string() : "";
                                if (isCardStateMatchingResponse(postBodyStr, apiState)) {
                                    stateConfirmed = true;
                                }
                                Log.i(TAG, "updateBookShelfState POST " + apiState + " code=" + postResp.code() + " confirmed=" + stateConfirmed);
                            } else {
                                Log.w(TAG, "updateBookShelfState POST " + apiState + " HTTP " + postResp.code());
                            }
                        } catch (Exception ignored) {
                        } finally {
                            if (postResp != null) {
                                com.onyx.yandexbooks.core.util.IoQuietly.close(postResp);
                            }
                        }

                        // Резервный минимальный POST {"book_uuid":...} на случай, если сервер отклонил поле state при создании
                        if (!anyHttpSuccess) {
                            Response minPostResp = null;
                            try {
                                JSONObject minJson = new JSONObject();
                                minJson.put("book_uuid", bookUuid);
                                Request minReq = createAuthRequestBuilder(BASE_URL + "/profile/library_cards")
                                        .post(RequestBody.create(JSON_MEDIA_TYPE, minJson.toString()))
                                        .build();
                                minPostResp = httpClient.newCall(minReq).execute();
                                if (minPostResp.isSuccessful()) {
                                    anyHttpSuccess = true;
                                    postBodyStr = minPostResp.body() != null ? minPostResp.body().string() : "";
                                    if (isCardStateMatchingResponse(postBodyStr, apiState)) {
                                        stateConfirmed = true;
                                    }
                                }
                            } catch (Exception e) {
                                Log.w(TAG, "updateBookShelfState PUT ex: " + e.getMessage());
                            } finally {
                                if (minPostResp != null) {
                                    com.onyx.yandexbooks.core.util.IoQuietly.close(minPostResp);
                                }
                            }
                        }

                        // POST /profile/library_cards в Bookmate v5 всегда создаёт карточку со state="pending":
                        // сразу доводим её до целевого статуса одним PUT {"lc":{"state":...}}
                        if (!stateConfirmed && !postBodyStr.isEmpty()) {
                            try {
                                JSONObject rj = new JSONObject(postBodyStr);
                                String existingCardId = extractLibraryCardId(rj, rj.optJSONObject("book"), bookUuid);
                                if (!existingCardId.isEmpty() && !existingCardId.equals(bookUuid)) {
                                    Response applyPut = null;
                                    try {
                                        Request applyReq = createAuthRequestBuilder(BASE_URL + "/profile/library_cards/" + existingCardId)
                                                .put(RequestBody.create(JSON_MEDIA_TYPE, lcPutBody.toString()))
                                                .build();
                                        applyPut = httpClient.newCall(applyReq).execute();
                                        if (applyPut.isSuccessful()) {
                                            String applyRb = applyPut.body() != null ? applyPut.body().string() : "";
                                            if (applyRb.trim().isEmpty() || isCardStateMatchingResponse(applyRb, apiState)) {
                                                anyHttpSuccess = true;
                                                stateConfirmed = true;
                                            }
                                        }
                                    } finally {
                                        if (applyPut != null) com.onyx.yandexbooks.core.util.IoQuietly.close(applyPut);
                                    }
                                }
                            } catch (Exception ignored) {}
                        }
                    }

                    if (stateConfirmed || anyHttpSuccess) {
                        postSuccessIfEpoch(callback, true, requestEpoch);
                    } else {
                        final String targetPathId = (resolvedCardId != null && !resolvedCardId.isEmpty()) ? resolvedCardId : bookUuid;
                        updateBookShelfFallbackPut(targetPathId, bookUuid, apiState, callback);
                    }
                } catch (RuntimeException e) {
                    updateBookShelfFallbackPost(bookUuid, apiState, callback);
                }
            }
        })) {
            postError(callback, "Очередь сетевых запросов переполнена");
        }
    }

    private void updateBookShelfFallbackPut(final String targetPathId, final String bookUuid, final String apiState, final ApiCallback<Boolean> callback) {
        String endpoint = BASE_URL + "/profile/library_cards/" + targetPathId;
        try {
            JSONObject bodyJson = buildLcPutPayload(apiState, "finished".equals(apiState) ? 100.0 : 0.0, null, System.currentTimeMillis());
            RequestBody body = RequestBody.create(JSON_MEDIA_TYPE, bodyJson.toString());
            Request request = createAuthRequestBuilder(endpoint).put(body).build();

            httpClient.newCall(request).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    updateBookShelfFallbackPost(bookUuid, apiState, callback);
                }

                @Override
                public void onResponse(Call call, Response response) {
                    try {
                        if (response.isSuccessful()) {
                            postSuccess(callback, true);
                        } else {
                            updateBookShelfFallbackPost(bookUuid, apiState, callback);
                        }
                    } finally {
                        response.close();
                    }
                }
            });
        } catch (RuntimeException e) {
            updateBookShelfFallbackPost(bookUuid, apiState, callback);
        }
    }

    private void updateBookShelfFallbackPost(final String bookUuid, final String apiState, final ApiCallback<Boolean> callback) {
        String endpoint = BASE_URL + "/profile/library_cards";
        try {
            JSONObject bodyJson = new JSONObject();
            bodyJson.put("book_uuid", bookUuid);
            bodyJson.put("state", apiState);
            RequestBody body = RequestBody.create(JSON_MEDIA_TYPE, bodyJson.toString());
            Request request = createAuthRequestBuilder(endpoint).post(body).build();

            httpClient.newCall(request).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    postError(callback, "Ошибка сети: " + e.getMessage());
                }

                @Override
                public void onResponse(Call call, Response response) {
                    try {
                        if (response.isSuccessful() || response.code() == 409) {
                            postSuccess(callback, true);
                        } else {
                            postError(callback, "Ошибка сервера при смене полки: HTTP " + response.code());
                        }
                    } finally {
                        response.close();
                    }
                }
            });
        } catch (Exception e) {
            postError(callback, e.getMessage());
        }
    }

    /**
     * Удаление книги из личной библиотеки («Убрать с полки»).
     */
    public void removeBookFromLibrary(final String bookUuid, final ApiCallback<Boolean> callback) {
        removeBookFromLibrary(bookUuid, null, false, callback);
    }

    public void removeBookFromLibrary(final String bookUuid, final String cardIdHint, final ApiCallback<Boolean> callback) {
        removeBookFromLibrary(bookUuid, cardIdHint, false, callback);
    }

    public void removeBookFromLibrary(final String bookUuid, final String cardIdHint, final boolean isUserBook, final ApiCallback<Boolean> callback) {
        if (isUserBook) {
            com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
                @Override
                public void run() {
                    String resolvedUploadUuid = null;
                    try {
                        resolvedUploadUuid = findUploadUuidForBookSync(bookUuid);
                    } catch (Exception ignored) {}
                    deleteUserUploadedBook(bookUuid, cardIdHint, resolvedUploadUuid, 0, callback);
                }
            });
            return;
        }
        if (cardIdHint != null && !cardIdHint.isEmpty() && !cardIdHint.equals(bookUuid)) {
            executeDeleteLibraryCard(cardIdHint, cardIdHint, bookUuid, callback);
            return;
        }

        // Запрашиваем карточку книги для точного определения cardUuid (с фильтрацией по book.uuid!)
        final long requestEpoch = currentAuthEpoch();
        if (!com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().tryExecuteNetwork(new Runnable() {
            @Override
            public void run() {
                if (!isEpochActive(requestEpoch)) {
                    postError(callback, "auth_epoch_changed");
                    return;
                }
                try {
                    String resolvedCardUuid = findLibraryCardUuidForBookSync(bookUuid);
                    if (resolvedCardUuid != null && !resolvedCardUuid.isEmpty()) {
                        executeDeleteLibraryCard(resolvedCardUuid, resolvedCardUuid, bookUuid, callback);
                    } else {
                        executeDeleteLibraryCard(bookUuid, null, bookUuid, callback);
                    }
                } catch (Exception e) {
                    executeDeleteLibraryCard(bookUuid, null, bookUuid, callback);
                }
            }
        })) {
            postError(callback, "Очередь сетевых запросов переполнена");
        }
    }

    private String findUploadUuidForBookSync(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return null;
        for (int page = 1; page <= 10; page++) {
            Response resp = null;
            try {
                Request req = createAuthRequestBuilder(BASE_URL + "/profile/uploads?per_page=50&page=" + page)
                        .get()
                        .build();
                resp = httpClient.newCall(req).execute();
                if (!resp.isSuccessful() || resp.body() == null) break;
                JSONObject json = new JSONObject(resp.body().string());
                JSONArray uploads = json.optJSONArray("uploads");
                if (uploads == null || uploads.length() == 0) break;
                for (int i = 0; i < uploads.length(); i++) {
                    JSONObject item = uploads.optJSONObject(i);
                    if (item == null || (item.has("book") && item.isNull("book"))) continue;
                    JSONObject bObj = item.optJSONObject("book");
                    if (bObj != null && bookUuid.equals(bObj.optString("uuid", ""))) {
                        String upId = item.optString("uuid", "");
                        if (!upId.isEmpty() && !"null".equalsIgnoreCase(upId)) {
                            return upId;
                        }
                    }
                }
            } catch (Exception ignored) {
                break;
            } finally {
                if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
            }
        }
        return null;
    }

    private void deleteUserUploadedBook(final String bookUuid, final String cardIdHint, final String uploadIdHint, final int step, final ApiCallback<Boolean> callback) {
        java.util.LinkedHashSet<String> urls = new java.util.LinkedHashSet<>();
        if (uploadIdHint != null && !uploadIdHint.isEmpty()) {
            urls.add(BASE_URL + "/profile/uploads/" + uploadIdHint);
        }
        urls.add(BASE_URL + "/profile/uploads/" + bookUuid);
        if (cardIdHint != null && !cardIdHint.isEmpty() && !cardIdHint.equals(bookUuid)) {
            urls.add(BASE_URL + "/profile/uploads/" + cardIdHint);
        }
        urls.add(BASE_URL + "/uploads/" + bookUuid);
        urls.add(BASE_URL + "/profile/books/" + bookUuid);
        java.util.List<String> list = new java.util.ArrayList<>(urls);
        if (step >= list.size()) {
            removeBookFromLibrary(bookUuid, cardIdHint, false, callback);
            return;
        }
        final String targetUrl = list.get(step);
        Request req = createAuthRequestBuilder(targetUrl).delete().build();
        fastFallbackHttpClient.newCall(req).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                Log.w(TAG, "deleteUserUploadedBook FAIL " + targetUrl + ": " + e.getMessage());
                deleteUserUploadedBook(bookUuid, cardIdHint, uploadIdHint, step + 1, callback);
            }

            @Override
            public void onResponse(Call call, Response response) {
                boolean deleted = response.isSuccessful();
                int code = response.code();
                response.close();
                Log.i(TAG, "deleteUserUploadedBook DELETE " + targetUrl + " code=" + code);
                if (deleted) {
                    if (!targetUrl.contains("/profile/books/")) {
                        deleteCompanionLibraryCardBestEffort(bookUuid, cardIdHint);
                    }
                    postSuccess(callback, true);
                } else {
                    deleteUserUploadedBook(bookUuid, cardIdHint, uploadIdHint, step + 1, callback);
                }
            }
        });
    }

    /**
     * После удаления файла из /profile/uploads дочищаем связанную карточку библиотеки
     * (/profile/library_cards/{id}), чтобы книга исчезла и из раздела «Добавленные» в Яндекс.Книгах.
     */
    private void deleteCompanionLibraryCardBestEffort(String bookUuid, String cardIdHint) {
        java.util.LinkedHashSet<String> cardIds = new java.util.LinkedHashSet<>();
        if (cardIdHint != null && !cardIdHint.isEmpty() && !cardIdHint.equals(bookUuid)) {
            cardIds.add(cardIdHint);
        }
        String resolved = findLibraryCardUuidForBookSync(bookUuid);
        if (resolved != null && !resolved.isEmpty()) {
            cardIds.add(resolved);
        }
        for (String cardId : cardIds) {
            Response cardResp = null;
            try {
                Request cardReq = createAuthRequestBuilder(BASE_URL + "/profile/library_cards/" + cardId)
                        .delete()
                        .build();
                cardResp = httpClient.newCall(cardReq).execute();
                Log.i(TAG, "deleteCompanionLibraryCardBestEffort DELETE " + cardId + " code=" + cardResp.code());
            } catch (Exception e) {
                Log.w(TAG, "deleteCompanionLibraryCardBestEffort skip " + cardId + ": " + e.getMessage());
            } finally {
                if (cardResp != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(cardResp);
                }
            }
        }
    }

    private void executeDeleteLibraryCard(final String cardId, final String cardUuid, final String bookUuid, final ApiCallback<Boolean> callback) {
        final String preferredCardId = (cardUuid != null && !cardUuid.isEmpty()) ? cardUuid : cardId;
        final String targetPathId = (preferredCardId != null && !preferredCardId.isEmpty()) ? preferredCardId : bookUuid;
        String endpoint = BASE_URL + "/profile/library_cards/" + targetPathId;
        Request request = createAuthRequestBuilder(endpoint).delete().build();

        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                removeBookFallbackNone(targetPathId, cardUuid, bookUuid, callback);
            }

            @Override
            public void onResponse(Call call, Response response) {
                try {
                    if (response.isSuccessful() || (response.code() == 404 && !targetPathId.equals(bookUuid))) {
                        postSuccess(callback, true);
                    } else {
                        removeBookFallbackNone(targetPathId, cardUuid, bookUuid, callback);
                    }
                } finally {
                    response.close();
                }
            }
        });
    }

    private void removeBookFallbackNone(final String targetPathId, final String cardUuid, final String bookUuid, final ApiCallback<Boolean> callback) {
        final long requestEpoch = currentAuthEpoch();
        // Fallback 1: DELETE по cardUuid если он отличается
        if (cardUuid != null && !cardUuid.isEmpty() && !cardUuid.equals(targetPathId)) {
            String uuidEndpoint = BASE_URL + "/profile/library_cards/" + cardUuid;
            Request uuidRequest = createAuthRequestBuilder(uuidEndpoint).delete().build();
            httpClient.newCall(uuidRequest).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    removeBookFallbackPatchNone(targetPathId, bookUuid, callback);
                }

                @Override
                public void onResponse(Call call, Response response) {
                    try {
                        if (response.code() == 401) { checkAuthExpired(401, null, requestEpoch); }
                    if (response.isSuccessful() || response.code() == 404) {
                            postSuccess(callback, true);
                        } else {
                            removeBookFallbackPatchNone(targetPathId, bookUuid, callback);
                        }
                    } finally {
                        response.close();
                    }
                }
            });
            return;
        }

        removeBookFallbackPatchNone(targetPathId, bookUuid, callback);
    }

    private void removeBookFallbackPatchNone(final String targetPathId, final String bookUuid, final ApiCallback<Boolean> callback) {
        final long requestEpoch = currentAuthEpoch();
        // Fallback 2: PATCH с состоянием "none" (открепление книги от полок пользователя в Bookmate)
        String endpoint = BASE_URL + "/profile/library_cards/" + targetPathId;
        try {
            JSONObject bodyJson = new JSONObject();
            bodyJson.put("book_uuid", bookUuid);
            bodyJson.put("state", "none");
            RequestBody body = RequestBody.create(JSON_MEDIA_TYPE, bodyJson.toString());
            Request request = createAuthRequestBuilder(endpoint).patch(body).build();

            httpClient.newCall(request).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    removeBookFallbackPostNone(bookUuid, callback);
                }

                @Override
                public void onResponse(Call call, Response response) {
                    try {
                        if (response.code() == 401) { checkAuthExpired(401, null, requestEpoch); }
                    if (response.isSuccessful() || response.code() == 404) {
                            postSuccess(callback, true);
                        } else {
                            removeBookFallbackPostNone(bookUuid, callback);
                        }
                    } finally {
                        response.close();
                    }
                }
            });
        } catch (Exception e) {
            removeBookFallbackPostNone(bookUuid, callback);
        }
    }

    private void removeBookFallbackPostNone(final String bookUuid, final ApiCallback<Boolean> callback) {
        // Fallback 3: POST /profile/library_cards со state: "none"
        String endpoint = BASE_URL + "/profile/library_cards";
        try {
            JSONObject bodyJson = new JSONObject();
            bodyJson.put("book_uuid", bookUuid);
            bodyJson.put("state", "none");
            RequestBody body = RequestBody.create(JSON_MEDIA_TYPE, bodyJson.toString());
            Request request = createAuthRequestBuilder(endpoint).post(body).build();

            httpClient.newCall(request).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    postError(callback, "Ошибка сети: " + e.getMessage());
                }

                @Override
                public void onResponse(Call call, Response response) {
                    try {
                        if (response.isSuccessful() || response.code() == 404 || response.code() == 409) {
                            postSuccess(callback, true);
                        } else {
                            postError(callback, "Ошибка сервера при удалении: HTTP " + response.code());
                        }
                    } finally {
                        response.close();
                    }
                }
            });
        } catch (Exception e) {
            postError(callback, e.getMessage());
        }
    }

    /**
     * Загружает логин/имя текущего авторизованного профиля для отображения в меню и фильтрации личных данных.
     */
    public void fetchCurrentUserLogin(final ApiCallback<String> callback) {
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                String login = ensureUserLoginSync();
                postSuccess(callback, login != null ? login : "");
            }
        });
    }

    /**
     * Загрузка ЛИЧНЫХ облачных цитат пользователя для конкретной книги (Модуль 13).
     * НИКОГДА не обращается к публичной ленте /books/{uuid}/quotes, чтобы исключить утечку чужих цитат!
     */
    public void getBookQuotes(final String bookUuid, final ApiCallback<List<Quote>> callback) {
        if (bookUuid == null || bookUuid.isEmpty()) {
            postSuccess(callback, new ArrayList<Quote>());
            return;
        }
        final long requestEpoch = currentAuthEpoch();
        if (!com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().tryExecuteNetwork(new Runnable() {
            @Override
            public void run() {
                if (!isEpochActive(requestEpoch)) {
                    postError(callback, "auth_epoch_changed");
                    return;
                }
                try {
                    if (!isEpochActive(requestEpoch)) return;
                    List<Quote> mine = new ArrayList<>();
                    java.util.Set<String> seen = new java.util.HashSet<>();

                    // 1. Приоритетно запрашиваем личные цитаты профиля (/profile/quotes)
                    boolean profileEndpointOk = fetchPersonalQuotesPagedSync(
                            BASE_URL + "/profile/quotes?book_uuid=" + bookUuid, bookUuid, mine, seen);

                    // 2. Fallback: эндпоинт личных цитат текущего пользователя (/users/{login}/quotes)
                    boolean usersEndpointOk = false;
                    if (!profileEndpointOk) {
                        String login = ensureUserLoginSync();
                        if (login != null && !login.isEmpty()) {
                            String encLogin = java.net.URLEncoder.encode(login, "UTF-8").replace("+", "%20");
                            usersEndpointOk = fetchPersonalQuotesPagedSync(
                                    BASE_URL + "/users/" + encLogin + "/quotes", bookUuid, mine, seen);
                        }
                    }

                    if (!profileEndpointOk && !usersEndpointOk) {
                        // Не затираем локально сохранённые облачные цитаты при сбое сети / API!
                        postErrorIfEpoch(callback, "Не удалось загрузить цитаты с сервера", requestEpoch);
                        return;
                    }
                    postSuccessIfEpoch(callback, mine, requestEpoch);
                } catch (Exception e) {
                    postErrorIfEpoch(callback, "Ошибка загрузки личных цитат: " + e.getMessage(), requestEpoch);
                }
            }
        })) {
            postErrorIfEpoch(callback, "Очередь сетевых запросов переполнена", requestEpoch);
        }
    }

    private boolean fetchPersonalQuotesPagedSync(String baseUrl, String targetBookUuid,
                                                 List<Quote> out, java.util.Set<String> seenKeys) {
        String myLogin = tokenStorage != null ? tokenStorage.getUserLogin() : "";
        boolean anyOk = false;
        for (int page = 1; page <= 10; page++) {
            String sep = baseUrl.contains("?") ? "&" : "?";
            String url = baseUrl + sep + "per_page=100&page=" + page;
            Response resp = null;
            try {
                Request req = createAuthRequestBuilder(url).get().build();
                resp = httpClient.newCall(req).execute();
                if (resp.code() == 401) {
                    checkAuthExpired(401, null, currentAuthEpoch());
                    return anyOk;
                }
                        if (resp.code() == 401) {
                            checkAuthExpired(401, null, currentAuthEpoch());
                            return anyOk;
                        }
                        if (!resp.isSuccessful()) {
                            return anyOk;
                        }
                anyOk = true;
                String body = resp.body() != null ? resp.body().string() : "";
                List<Quote> parsed = parseQuotesJson(body, targetBookUuid, myLogin, true);
                JSONObject json = body.trim().isEmpty() ? null : new JSONObject(body);
                JSONArray rawArr = json != null ? (json.optJSONArray("quotes") != null ? json.optJSONArray("quotes") : json.optJSONArray("items")) : null;
                int rawLen = rawArr != null ? rawArr.length() : 0;
                for (Quote q : parsed) {
                    String key = (q.quoteUuid != null && !q.quoteUuid.isEmpty())
                            ? q.quoteUuid
                            : (q.chapterIndex + "|" + q.text);
                    if (seenKeys.add(key)) {
                        out.add(q);
                    }
                }
                if (rawLen < 20) {
                    break;
                }
            } catch (Exception e) {
                return anyOk;
            } finally {
                if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
            }
        }
        return anyOk;
    }

    public List<Quote> parseQuotesJson(String body, String bookUuid) throws org.json.JSONException {
        return parseQuotesJson(body, bookUuid, null, false);
    }

    public List<Quote> parseQuotesJson(String body, String bookUuid, String expectedUserLogin, boolean filterByBookAndOwner) throws org.json.JSONException {
        List<Quote> result = new ArrayList<>();
        if (body == null || body.trim().isEmpty()) return result;
        JSONObject json = new JSONObject(body);
        JSONArray arr = json.optJSONArray("quotes");
        if (arr == null) arr = json.optJSONArray("items");
        if (arr == null) return result;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;

            if (filterByBookAndOwner) {
                // Строгая фильтрация чужих цитат: отсекаем любые записи других пользователей
                if (obj.has("is_mine") && !obj.optBoolean("is_mine", true)) continue;
                if (obj.has("mine") && !obj.optBoolean("mine", true)) continue;
                JSONObject uObj = obj.optJSONObject("user");
                if (uObj != null && expectedUserLogin != null && !expectedUserLogin.isEmpty()) {
                    String qLogin = uObj.optString("login", uObj.optString("username", ""));
                    if (!qLogin.isEmpty() && !expectedUserLogin.equalsIgnoreCase(qLogin)) {
                        continue;
                    }
                }

                // Фильтрация по целевой книге (т.к. /profile/quotes возвращает цитаты всех книг профиля).
                // ВАЖНО: в реальном Bookmate API v5 item_uuid — это внутренний ID сущности, НЕ равный book.uuid!
                // Поэтому всегда сначала проверяем book.uuid и book_uuid, и только при их отсутствии — item_uuid.
                String itemBookUuid = "";
                JSONObject bObj = obj.optJSONObject("book");
                if (bObj != null) {
                    itemBookUuid = bObj.optString("uuid", "");
                }
                if (itemBookUuid.isEmpty()) {
                    itemBookUuid = obj.optString("book_uuid", "");
                }
                if (itemBookUuid.isEmpty()) {
                    itemBookUuid = obj.optString("item_uuid", "");
                }
                if (bookUuid != null && !bookUuid.isEmpty() && !itemBookUuid.isEmpty() && !bookUuid.equals(itemBookUuid)) {
                    continue;
                }
            }

            String text = obj.optString("content", obj.optString("text", ""));
            if (text == null || text.trim().isEmpty() || "null".equals(text)) continue;
            Quote q = new Quote();
            q.bookUuid = bookUuid;
            String rawQUuid = obj.optString("uuid", obj.optString("id", ""));
            q.quoteUuid = (rawQUuid != null && !"null".equalsIgnoreCase(rawQUuid)) ? rawQUuid : "";
            q.text = text.trim();
            String note = obj.optString("note", obj.optString("comment", ""));
            q.note = (note != null && !"null".equalsIgnoreCase(note)) ? note : "";
            String rawCfi = obj.optString("cfi", "");
            q.cfi = (rawCfi != null && !"null".equalsIgnoreCase(rawCfi)) ? rawCfi : "";
            CfiPosition pos = parseCfiPosition(q.cfi);
            q.chapterIndex = (pos != null && pos.chapterIndex >= 0) ? pos.chapterIndex : 0;
            q.startOffset = Math.max(0, obj.optInt("start_offset", 0));
            q.endOffset = Math.max(q.startOffset, obj.optInt("end_offset", q.startOffset + q.text.length()));
            long ts = obj.optLong("created_at", 0L);
            if (ts <= 0L) ts = parseIsoTimestamp(obj.optString("created_at", null));
            if (ts > 0L && ts < 1000000000000L) ts = ts * 1000L;
            q.createdAt = ts > 0 ? ts : System.currentTimeMillis();
            q.synced = true;
            result.add(q);
        }
        return result;
    }

    /**
     * Отправка новой цитаты в облако Яндекса (Модуль 13).
     */
    public void createBookQuote(final Quote quote, final ApiCallback<String> callback) {
        if (quote == null || quote.bookUuid == null || quote.bookUuid.isEmpty()) {
            postError(callback, "Empty quote");
            return;
        }
        final long requestEpoch = currentAuthEpoch();
        try {
            JSONObject quoteObj = new JSONObject();
            quoteObj.put("content", quote.text != null ? quote.text : "");
            if (quote.cfi != null && !quote.cfi.isEmpty()) {
                quoteObj.put("cfi", stripEpubCfiWrapper(quote.cfi));
            }
            if (quote.note != null && !quote.note.trim().isEmpty()) {
                quoteObj.put("comment", quote.note.trim());
            }
            if (quote.percent > 0.0 && quote.percent <= 100.0) {
                quoteObj.put("percent", Math.round(quote.percent * 100.0) / 100.0);
            }
            JSONObject payload = new JSONObject();
            payload.put("quote", quoteObj);
            RequestBody reqBody = RequestBody.create(MediaType.parse("application/json; charset=utf-8"), payload.toString());
            Request req = createAuthRequestBuilder(BASE_URL + "/books/" + quote.bookUuid + "/quotes")
                    .post(reqBody)
                    .build();
            httpClient.newCall(req).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    postErrorIfEpoch(callback, e.getMessage(), requestEpoch);
                }

                @Override
                public void onResponse(Call call, Response response) throws IOException {
                    try {
                        if (!isEpochActive(requestEpoch)) return;
                        if (response.code() == 401) { checkAuthExpired(401, null, requestEpoch); }
                        if (!response.isSuccessful()) {
                            postErrorIfEpoch(callback, "HTTP " + response.code(), requestEpoch);
                            return;
                        }
                        String respStr = response.body() != null ? response.body().string() : "";
                        String qUuid = "";
                        if (!respStr.isEmpty()) {
                            JSONObject root = new JSONObject(respStr);
                            JSONObject qObj = root.optJSONObject("quote");
                            if (qObj != null) {
                                qUuid = qObj.optString("uuid", qObj.optString("id", ""));
                            } else {
                                qUuid = root.optString("uuid", root.optString("id", ""));
                            }
                            if ("null".equalsIgnoreCase(qUuid)) {
                                qUuid = "";
                            }
                        }
                        postSuccessIfEpoch(callback, qUuid, requestEpoch);
                    } catch (Exception e) {
                        postErrorIfEpoch(callback, e.getMessage(), requestEpoch);
                    } finally {
                        response.close();
                    }
                }
            });
        } catch (Exception e) {
            postErrorIfEpoch(callback, e.getMessage(), requestEpoch);
        }
    }

    /**
     * Удаление цитаты из облака Яндекса.
     */
    public void deleteBookQuote(final String quoteUuid, final ApiCallback<Boolean> callback) {
        if (quoteUuid == null || quoteUuid.isEmpty()) {
            postSuccess(callback, true);
            return;
        }
        final long requestEpoch = currentAuthEpoch();
        Request req = createAuthRequestBuilder(BASE_URL + "/quotes/" + quoteUuid)
                .delete()
                .build();
        httpClient.newCall(req).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                postErrorIfEpoch(callback, e.getMessage(), requestEpoch);
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                try {
                    if (!isEpochActive(requestEpoch)) return;
                    if (response.code() == 401) { checkAuthExpired(401, null, requestEpoch); }
                    if (response.isSuccessful() || response.code() == 404) {
                        postSuccessIfEpoch(callback, true, requestEpoch);
                    } else {
                        postErrorIfEpoch(callback, "HTTP " + response.code(), requestEpoch);
                    }
                } finally {
                    response.close();
                }
            }
        });
    }

    private static String joinGraphqlPersonNames(JSONArray authorsArr) {
        if (authorsArr == null || authorsArr.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int a = 0; a < authorsArr.length(); a++) {
            JSONObject aObj = authorsArr.optJSONObject(a);
            if (aObj == null) continue;
            String aName = aObj.optString("name", "").trim();
            if (!aName.isEmpty()) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(aName);
            }
        }
        return sb.toString();
    }

    public static class BookshelfInfo {
        public String uuid;
        public String title;
        public String kind; // "own" | "followed"
        public int booksCount;
        public String creatorName;
        public boolean following;
        public boolean editable;
    }

    public static class SeriesDetails {
        public String uuid;
        public String title;
        public String authors;
        public String description;
        public int partsCount;
        public boolean following;
        public String nextBookUuid;
        public List<Book> parts = new ArrayList<>();

        public String toItemsJson() {
            JSONArray arr = new JSONArray();
            for (Book b : parts) {
                if (b == null || b.getUuid() == null) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("uuid", b.getUuid());
                    o.put("title", b.getTitle() != null ? b.getTitle() : "");
                    o.put("author", b.getAuthor() != null ? b.getAuthor() : "");
                    o.put("cover_url", b.getCoverUrl() != null ? b.getCoverUrl() : "");
                    o.put("annotation", b.getAnnotation() != null ? b.getAnnotation() : "");
                    o.put("series_order", b.getSeriesOrder());
                    o.put("series_order_label", b.getSeriesOrderLabel() != null ? b.getSeriesOrderLabel() : "");
                    o.put("author_uuids", b.getAuthorUuids() != null ? b.getAuthorUuids() : "");
                    arr.put(o);
                } catch (Exception ignored) {}
            }
            return arr.toString();
        }

        public static List<Book> parseItemsJson(String json, String seriesUuid, String seriesTitle, int totalParts) {
            List<Book> out = new ArrayList<>();
            if (json == null || json.trim().isEmpty()) return out;
            try {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String u = o.optString("uuid", "").trim();
                    if (u.isEmpty()) continue;
                    Book b = new Book();
                    b.setUuid(u);
                    b.setTitle(o.optString("title", "Без названия"));
                    b.setAuthor(o.optString("author", ""));
                    b.setCoverUrl(o.optString("cover_url", ""));
                    b.setAnnotation(o.optString("annotation", ""));
                    b.setSeriesUuid(seriesUuid);
                    b.setSeriesTitle(seriesTitle);
                    b.setSeriesOrder(o.optInt("series_order", i + 1));
                    b.setSeriesOrderLabel(o.optString("series_order_label", String.valueOf(i + 1)));
                    b.setSeriesTotal(totalParts > 0 ? totalParts : arr.length());
                    b.setAuthorUuids(o.optString("author_uuids", ""));
                    b.setShelfType("series");
                    out.add(b);
                }
            } catch (Exception ignored) {}
            return out;
        }
    }

    public static @org.jspecify.annotations.Nullable BookshelfInfo parseBookshelfObject(JSONObject o, String defaultKind) {
        if (o == null) return null;
        String uuid = o.optString("uuid", "").trim();
        if (uuid.isEmpty() || "null".equalsIgnoreCase(uuid)) return null;
        BookshelfInfo info = new BookshelfInfo();
        info.uuid = uuid;
        info.title = o.optString("title", "Полка").trim();
        info.following = o.optBoolean("following", false);
        info.editable = o.optBoolean("editable", "own".equals(defaultKind));
        info.kind = info.editable ? "own" : defaultKind;
        int bc = o.optInt("books_count", 0);
        int pc = o.optInt("posts_count", 0);
        info.booksCount = Math.max(bc, pc);
        JSONObject creator = o.optJSONObject("creator");
        info.creatorName = creator != null ? creator.optString("name", creator.optString("login", "")) : "";
        return info;
    }

    private static SeriesDetails parseSeriesObject(JSONObject s) {
        if (s == null) return null;
        String uuid = s.optString("uuid", "").trim();
        if (uuid.isEmpty() || "null".equalsIgnoreCase(uuid)) return null;
        JSONArray kinds = s.optJSONArray("kinds");
        if (kinds != null && kinds.length() > 0) {
            boolean hasText = false;
            for (int i = 0; i < kinds.length(); i++) {
                String k = kinds.optString(i, "").trim().toLowerCase(Locale.US);
                if ("books".equals(k) || "book".equals(k) || "text".equals(k) || "texts".equals(k)) {
                    hasText = true;
                    break;
                }
            }
            if (!hasText) return null;
        }
        SeriesDetails d = new SeriesDetails();
        d.uuid = uuid;
        d.title = s.optString("title", s.optString("name", "Серия")).trim();
        d.description = s.optString("description", "").trim();
        d.partsCount = s.optInt("parts_count", 0);
        d.following = s.optBoolean("following", false);
        JSONArray authorsArr = s.optJSONArray("authors");
        d.authors = joinGraphqlPersonNames(authorsArr);
        JSONObject up = s.optJSONObject("user_progress");
        if (up != null) {
            JSONObject np = up.optJSONObject("next_part");
            JSONObject res = np != null ? np.optJSONObject("resource") : null;
            if (res != null) {
                d.nextBookUuid = res.optString("uuid", "");
            }
        }
        return d;
    }

    /**
     * Загрузка личных полок пользователя («Мои полки», REST GET /profile/bookshelves).
     */
    public List<BookshelfInfo> fetchUserBookshelvesSync() {
        final long requestEpoch = currentAuthEpoch();
        List<BookshelfInfo> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        boolean anyOk = false;
        boolean hadError = false;
        for (int page = 1; page <= 50; page++) {
            if (!isEpochActive(requestEpoch)) return null;
            String url = BASE_URL + "/profile/bookshelves?per_page=50&page=" + page;
            Response resp = null;
            try {
                resp = httpClient.newCall(createAuthRequestBuilder(url).get().build()).execute();
                int code = resp.code();
                if (code == 401) { checkAuthExpired(401, null, requestEpoch); return null; }
                if (!resp.isSuccessful()) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "fetchUserBookshelvesSync /profile p=" + page + " http=" + code);
                    hadError = true;
                    break;
                }
                anyOk = true;
                String body = resp.body() != null ? resp.body().string() : "";
                JSONObject json = new JSONObject(body);
                JSONArray arr = json.optJSONArray("bookshelves");
                com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "fetchUserBookshelvesSync /profile p=" + page + " arrLen=" + (arr != null ? arr.length() : -1));
                if (arr == null || arr.length() == 0) break;
                int rawAdded = 0;
                for (int i = 0; i < arr.length(); i++) {
                    BookshelfInfo info = parseBookshelfObject(arr.optJSONObject(i), "own");
                    if (info != null && seen.add(info.uuid)) {
                        info.kind = "own";
                        out.add(info);
                        rawAdded++;
                    }
                }
                if (rawAdded == 0 || arr.length() < 20) break;
            } catch (Exception e) {
                return null;
            } finally {
                if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
            }
        }
        if (hadError) return null;
        // Дополнительно сверяем /users/{login}/bookshelves (часть полок профиля отдаётся там)
        String login = ensureUserLoginSync();
        if (login != null && !login.isEmpty() && isEpochActive(requestEpoch)) {
            String encLogin;
            try {
                encLogin = java.net.URLEncoder.encode(login, "UTF-8").replace("+", "%20");
            } catch (Exception e) {
                encLogin = login;
            }
            for (int page = 1; page <= 25; page++) {
                if (!isEpochActive(requestEpoch)) return null;
                String url = BASE_URL + "/users/" + encLogin + "/bookshelves?per_page=50&page=" + page;
                Response resp = null;
                try {
                    resp = httpClient.newCall(createAuthRequestBuilder(url).get().build()).execute();
                    int uCode = resp.code();
                    if (uCode == 401) { checkAuthExpired(401, null, requestEpoch); return null; }
                    if (!resp.isSuccessful()) {
                        com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "fetchUserBookshelvesSync /users p=" + page + " http=" + uCode);
                        if (page > 1) return null;
                        break;
                    }
                    anyOk = true;
                    String body = resp.body() != null ? resp.body().string() : "";
                    JSONArray arr = new JSONObject(body).optJSONArray("bookshelves");
                    com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "fetchUserBookshelvesSync /users p=" + page + " arrLen=" + (arr != null ? arr.length() : -1));
                    if (arr == null || arr.length() == 0) break;
                    int rawAdded = 0;
                    for (int i = 0; i < arr.length(); i++) {
                        BookshelfInfo info = parseBookshelfObject(arr.optJSONObject(i), "own");
                        if (info != null && seen.add(info.uuid)) {
                            info.kind = "own";
                            out.add(info);
                            rawAdded++;
                        }
                    }
                    if (rawAdded == 0 || arr.length() < 20) break;
                } catch (Exception ignored) {
                    if (page > 1) return null;
                    break;
                } finally {
                    if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                }
            }
        }
        return (anyOk && isEpochActive(requestEpoch)) ? out : null;
    }

    public void getUserBookshelves(final ApiCallback<List<BookshelfInfo>> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                List<BookshelfInfo> res = fetchUserBookshelvesSync();
                if (res == null) {
                    postErrorIfEpoch(callback, "Сервер полок недоступен", requestEpoch);
                } else {
                    postSuccessIfEpoch(callback, res, requestEpoch);
                }
            }
        });
    }

    public List<BookshelfInfo> fetchFollowedBookshelvesSync() {
        long requestEpoch = currentAuthEpoch();
        String login = ensureUserLoginSync();
        if (login == null || login.isEmpty()) return null;
        String encLogin;
        try {
            encLogin = java.net.URLEncoder.encode(login, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            encLogin = login;
        }
        List<BookshelfInfo> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        boolean anyOk = false;
        for (int page = 1; page <= 50; page++) {
            if (!isEpochActive(requestEpoch)) return null;
            String url = BASE_URL + "/users/" + encLogin + "/bookshelves/following?per_page=50&page=" + page;
            Response resp = null;
            try {
                resp = httpClient.newCall(createAuthRequestBuilder(url).get().build()).execute();
                int code = resp.code();
                if (code == 401) { checkAuthExpired(401, null, requestEpoch); return null; }
                if (!resp.isSuccessful()) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "fetchUserBookshelvesSync /profile p=" + page + " http=" + code);
                    return null;
                }
                anyOk = true;
                String body = resp.body() != null ? resp.body().string() : "";
                JSONObject json = new JSONObject(body);
                JSONArray arr = json.optJSONArray("bookshelves");
                com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "fetchUserBookshelvesSync /profile p=" + page + " arrLen=" + (arr != null ? arr.length() : -1));
                if (arr == null || arr.length() == 0) break;
                int rawAdded = 0;
                for (int i = 0; i < arr.length(); i++) {
                    BookshelfInfo info = parseBookshelfObject(arr.optJSONObject(i), "followed");
                    if (info != null && seen.add(info.uuid)) {
                        info.kind = "followed";
                        out.add(info);
                        rawAdded++;
                    }
                }
                if (rawAdded == 0 || arr.length() < 20) break;
            } catch (Exception e) {
                return null;
            } finally {
                if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
            }
        }
        return (anyOk && isEpochActive(requestEpoch)) ? out : null;
    }

    public void getFollowedBookshelves(final ApiCallback<List<BookshelfInfo>> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                List<BookshelfInfo> res = fetchFollowedBookshelvesSync();
                if (res == null) {
                    postErrorIfEpoch(callback, "Раздел «Слежу за полками» недоступен", requestEpoch);
                } else {
                    postSuccessIfEpoch(callback, res, requestEpoch);
                }
            }
        });
    }

    /**
     * Загрузка всех текстовых книг конкретной пользовательской или отслеживаемой полки.
     */
    public void getBookshelfBooks(final String shelfUuid, final ApiCallback<List<Book>> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                if (shelfUuid == null || shelfUuid.trim().isEmpty()) {
                    postErrorIfEpoch(callback, "Не указан UUID полки", requestEpoch);
                    return;
                }
                List<Book> out = new ArrayList<>();
                java.util.Set<String> seen = new java.util.HashSet<>();
                java.util.Set<String> seenRawIds = new java.util.HashSet<>();
                boolean anyOk = false;
                for (int page = 1; page <= 100; page++) {
                    if (!isEpochActive(requestEpoch)) return;
                    Response resp = null;
                    try {
                        String url = BASE_URL + "/bookshelves/" + shelfUuid + "/books?per_page=50&page=" + page;
                        resp = httpClient.newCall(createAuthRequestBuilder(url).get().build()).execute();
                        int bCode = resp.code();
                        if (bCode == 401) { checkAuthExpired(401, null, requestEpoch); break; }
                        if (!resp.isSuccessful()) {
                            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "getBookshelfBooks /books p=" + page + " http=" + bCode);
                            break;
                        }
                        anyOk = true;
                        String body = resp.body() != null ? resp.body().string() : "";
                        JSONArray arr = new JSONObject(body).optJSONArray("books");
                        if (arr == null || arr.length() == 0) break;
                        int freshRaw = 0;
                        int skippedFilter = 0;
                        int skippedParse = 0;
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject bObj = arr.optJSONObject(i);
                            if (bObj == null) continue;
                            String rawId = bObj.optString("uuid", "").trim();
                            if (!rawId.isEmpty() && seenRawIds.add(rawId)) {
                                freshRaw++;
                            }
                            if (isNonTextOrAudioBookCard(bObj, bObj, false)) {
                                skippedFilter++;
                                continue;
                            }
                            JSONObject wrap = new JSONObject();
                            wrap.put("book", bObj);
                            Book b = parseBookFromCard(wrap);
                            if (b != null && b.getUuid() != null && seen.add(b.getUuid())) {
                                out.add(b);
                            } else if (b == null) {
                                skippedParse++;
                            }
                        }
                        com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "getBookshelfBooks /books p=" + page
                                + " arr=" + arr.length() + " freshRaw=" + freshRaw
                                + " skipFilter=" + skippedFilter + " skipParse=" + skippedParse + " out=" + out.size());
                        if (freshRaw == 0 || arr.length() < 20) break;
                    } catch (Exception e) {
                        if (!anyOk) {
                            postErrorIfEpoch(callback, "Ошибка загрузки книг полки: " + e.getMessage(), requestEpoch);
                            return;
                        }
                        break;
                    } finally {
                        if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                    }
                }
                // Добираем записи из /bookshelves/{uuid}/posts (если на полке есть текстовые сериалы или посты, отсутствующие в /books)
                java.util.Set<String> seenPostIds = new java.util.HashSet<>();
                for (int page = 1; page <= 60; page++) {
                    if (!isEpochActive(requestEpoch)) return;
                    Response resp = null;
                    try {
                        String url = BASE_URL + "/bookshelves/" + shelfUuid + "/posts?per_page=50&page=" + page;
                        resp = httpClient.newCall(createAuthRequestBuilder(url).get().build()).execute();
                        int pCode = resp.code();
                        if (pCode == 401) { checkAuthExpired(401, null, requestEpoch); break; }
                        if (!resp.isSuccessful()) {
                            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "getBookshelfBooks /posts p=" + page + " http=" + pCode);
                            break;
                        }
                        anyOk = true;
                        String body = resp.body() != null ? resp.body().string() : "";
                        JSONArray posts = new JSONObject(body).optJSONArray("posts");
                        if (posts == null || posts.length() == 0) break;
                        int freshPosts = 0;
                        int postSkipRType = 0;
                        int postSkipFilter = 0;
                        int postAudioLinked = 0;
                        int postAudioOnly = 0;
                        int audioLookups = 0;
                        StringBuilder skippedTypes = new StringBuilder();
                        for (int i = 0; i < posts.length(); i++) {
                            JSONObject p = posts.optJSONObject(i);
                            if (p == null) continue;
                            String pId = optCleanString(p, "uuid");
                            if (pId.isEmpty()) pId = optCleanString(p, "id");
                            if (!pId.isEmpty() && seenPostIds.add(pId)) {
                                freshPosts++;
                            }
                            String rType = optCleanString(p, "resource_type").toLowerCase(Locale.US);
                            boolean isAudioPost = "audiobook".equals(rType) || "audio_book".equals(rType) || "audio".equals(rType);
                            if (!isAudioPost && !rType.isEmpty() && !"book".equals(rType) && !"text_book".equals(rType)
                                    && !"textbook".equals(rType) && !"text_serial".equals(rType) && !"serial".equals(rType)) {
                                postSkipRType++;
                                if (skippedTypes.length() < 80) {
                                    if (skippedTypes.length() > 0) skippedTypes.append(',');
                                    skippedTypes.append(rType);
                                }
                                continue;
                            }
                            JSONObject res = p.optJSONObject("resource");
                            if (res == null) res = p.optJSONObject("book");
                            if (res == null) res = p.optJSONObject("audiobook");
                            if (res == null) continue;
                            if (isAudioPost || (res.optBoolean("can_be_listened", false) && !res.optBoolean("can_be_read", false))) {
                                if (audioLookups >= 40) continue;
                                String abUuid = optCleanString(res, "uuid");
                                if (abUuid.isEmpty()) continue;
                                audioLookups++;
                                List<String> linked = fetchLinkedTextBookUuidsForAudiobookSync(abUuid, res);
                                if (linked.isEmpty()) {
                                    postAudioOnly++;
                                } else {
                                    for (int li = 0; li < linked.size(); li++) {
                                        String textUuid = linked.get(li);
                                        if (textUuid == null || textUuid.isEmpty() || seen.contains(textUuid)) continue;
                                        BookLookupResult lr = fetchBookDetailsForRecoverySync(textUuid);
                                        if (lr.book != null && lr.book.getUuid() != null && seen.add(lr.book.getUuid())) {
                                            out.add(lr.book);
                                            postAudioLinked++;
                                        }
                                    }
                                }
                                continue;
                            }
                            if (isNonTextOrAudioBookCard(res, res, false)) {
                                postSkipFilter++;
                                continue;
                            }
                            JSONObject wrap = new JSONObject();
                            wrap.put("book", res);
                            Book b = parseBookFromCard(wrap);
                            if (b != null && b.getUuid() != null && seen.add(b.getUuid())) {
                                out.add(b);
                            }
                        }
                        com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "getBookshelfBooks /posts p=" + page
                                + " posts=" + posts.length() + " fresh=" + freshPosts
                                + " audioLinked=" + postAudioLinked + " audioOnly=" + postAudioOnly
                                + " skipRT=" + postSkipRType + "(" + skippedTypes.toString() + ")"
                                + " skipFilt=" + postSkipFilter + " out=" + out.size());
                        if (freshPosts == 0 || posts.length() < 20) break;
                    } catch (Exception ignored) {
                        break;
                    } finally {
                        if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                    }
                }
                if (!anyOk) {
                    postErrorIfEpoch(callback, "Полка недоступна", requestEpoch);
                } else {
                    postSuccessIfEpoch(callback, out, requestEpoch);
                }
            }
        });
    }

    /**
     * Создание пользовательской полки (REST POST /bookshelves).
     */
    public void createBookshelf(final String title, final ApiCallback<BookshelfInfo> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                Response resp = null;
                try {
                    JSONObject inner = new JSONObject();
                    inner.put("title", title != null ? title.trim() : "Новая полка");
                    JSONObject bodyObj = new JSONObject();
                    bodyObj.put("bookshelf", inner);
                    Request req = createAuthRequestBuilder(BASE_URL + "/bookshelves")
                            .post(RequestBody.create(JSON_MEDIA_TYPE, bodyObj.toString()))
                            .build();
                    resp = httpClient.newCall(req).execute();
                    if (resp.code() == 401) { checkAuthExpired(401, null, requestEpoch); }
                    if (!resp.isSuccessful()) {
                        postErrorIfEpoch(callback, "HTTP " + resp.code(), requestEpoch);
                        return;
                    }
                    String bodyStr = resp.body() != null ? resp.body().string() : "";
                    JSONObject json = new JSONObject(bodyStr);
                    BookshelfInfo info = parseBookshelfObject(json.optJSONObject("bookshelf"), "own");
                    postSuccessIfEpoch(callback, info, requestEpoch);
                } catch (Exception e) {
                    postErrorIfEpoch(callback, e.getMessage(), requestEpoch);
                } finally {
                    if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                }
            }
        });
    }

    /**
     * Удаление пользовательской полки (REST DELETE /bookshelves/{uuid}).
     */
    public void deleteBookshelf(final String shelfUuid, final ApiCallback<Boolean> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                Response resp = null;
                try {
                    Request req = createAuthRequestBuilder(BASE_URL + "/bookshelves/" + shelfUuid).delete().build();
                    resp = httpClient.newCall(req).execute();
                    if (resp.code() == 401) { checkAuthExpired(401, null, requestEpoch); }
                    if (resp.isSuccessful() || resp.code() == 404) {
                        postSuccessIfEpoch(callback, true, requestEpoch);
                    } else {
                        postErrorIfEpoch(callback, "HTTP " + resp.code(), requestEpoch);
                    }
                } catch (Exception e) {
                    postErrorIfEpoch(callback, e.getMessage(), requestEpoch);
                } finally {
                    if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                }
            }
        });
    }

    /**
     * Добавление книги на пользовательскую полку (REST POST /bookshelves/{uuid}/posts).
     */
    public void addBookToBookshelf(final String shelfUuid, final String bookUuid, final ApiCallback<Boolean> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                Response resp = null;
                try {
                    JSONObject post = new JSONObject();
                    post.put("book_uuid", bookUuid);
                    JSONObject bodyObj = new JSONObject();
                    bodyObj.put("post", post);
                    Request req = createAuthRequestBuilder(BASE_URL + "/bookshelves/" + shelfUuid + "/posts")
                            .post(RequestBody.create(JSON_MEDIA_TYPE, bodyObj.toString()))
                            .build();
                    resp = httpClient.newCall(req).execute();
                    if (resp.code() == 401) { checkAuthExpired(401, null, requestEpoch); }
                    if (resp.isSuccessful()) {
                        postSuccessIfEpoch(callback, true, requestEpoch);
                    } else {
                        postErrorIfEpoch(callback, "HTTP " + resp.code(), requestEpoch);
                    }
                } catch (Exception e) {
                    postErrorIfEpoch(callback, e.getMessage(), requestEpoch);
                } finally {
                    if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                }
            }
        });
    }

    /**
     * Удаление книги с пользовательской полки (поиск post_uuid через /posts + DELETE /posts/{post_uuid}).
     */
    public void removeBookFromBookshelf(final String shelfUuid, final String bookUuid, final ApiCallback<Boolean> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                if (shelfUuid == null || shelfUuid.trim().isEmpty() || bookUuid == null || bookUuid.trim().isEmpty()) {
                    postErrorIfEpoch(callback, "Не указаны UUID полки или книги", requestEpoch);
                    return;
                }
                final String targetBook = bookUuid.trim();
                String postUuid = null;
                java.util.Set<String> seenPosts = new java.util.HashSet<>();
                for (int page = 1; page <= 15 && postUuid == null; page++) {
                    if (!isEpochActive(requestEpoch)) return;
                    Response listResp = null;
                    try {
                        Request req = createAuthRequestBuilder(BASE_URL + "/bookshelves/" + shelfUuid.trim() + "/posts?per_page=50&page=" + page).get().build();
                        listResp = httpClient.newCall(req).execute();
                        if (listResp.code() == 401) {
                            checkAuthExpired(401, null, requestEpoch);
                            postErrorIfEpoch(callback, "HTTP 401", requestEpoch);
                            return;
                        }
                        if (!listResp.isSuccessful()) break;
                        String body = listResp.body() != null ? listResp.body().string() : "";
                        JSONArray posts = new JSONObject(body).optJSONArray("posts");
                        if (posts == null || posts.length() == 0) break;
                        int newlySeen = 0;
                        for (int i = 0; i < posts.length(); i++) {
                            JSONObject p = posts.optJSONObject(i);
                            if (p == null) continue;
                            String candidatePostUuid = optCleanString(p, "uuid");
                            if (candidatePostUuid.isEmpty()) candidatePostUuid = optCleanString(p, "id");
                            if (!candidatePostUuid.isEmpty() && seenPosts.add(candidatePostUuid)) {
                                newlySeen++;
                            }
                            JSONObject res = p.optJSONObject("resource");
                            JSONObject bk = p.optJSONObject("book");
                            JSONObject ab = p.optJSONObject("audiobook");
                            if (ab == null) ab = p.optJSONObject("audio_book");
                            String resUuid = optCleanString(p, "resource_uuid");
                            boolean matched = (res != null && targetBook.equals(optCleanString(res, "uuid")))
                                    || (bk != null && targetBook.equals(optCleanString(bk, "uuid")))
                                    || targetBook.equals(resUuid)
                                    || jsonArrayContainsUuid(p.optJSONArray("linked_book_uuids"), targetBook)
                                    || (res != null && jsonArrayContainsUuid(res.optJSONArray("linked_book_uuids"), targetBook))
                                    || (ab != null && jsonArrayContainsUuid(ab.optJSONArray("linked_book_uuids"), targetBook));
                            if (matched) {
                                if (!candidatePostUuid.isEmpty()) {
                                    postUuid = candidatePostUuid;
                                    break;
                                }
                            }
                        }
                        if (newlySeen == 0) break;
                    } catch (Exception ignored) {
                        break;
                    } finally {
                        if (listResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(listResp);
                    }
                }
                if (postUuid == null || postUuid.isEmpty() || "null".equalsIgnoreCase(postUuid)) {
                    postErrorIfEpoch(callback, "Книга на полке не найдена", requestEpoch);
                    return;
                }
                Response delResp = null;
                try {
                    // Официальный контракт v6.89: DELETE api/v5/posts/{post_uuid}
                    Request req = createAuthRequestBuilder(BASE_URL + "/posts/" + postUuid).delete().build();
                    delResp = httpClient.newCall(req).execute();
                    if (delResp.code() == 401) {
                        checkAuthExpired(401, null, requestEpoch);
                        postErrorIfEpoch(callback, "HTTP 401", requestEpoch);
                        return;
                    }
                    if (delResp.isSuccessful() || delResp.code() == 404) {
                        postSuccessIfEpoch(callback, true, requestEpoch);
                    } else {
                        postErrorIfEpoch(callback, "HTTP " + delResp.code(), requestEpoch);
                    }
                } catch (Exception e) {
                    postErrorIfEpoch(callback, e.getMessage(), requestEpoch);
                } finally {
                    if (delResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(delResp);
                }
            }
        });
    }

    /**
     * Переименование пользовательской полки (REST PUT /bookshelves/{uuid}).
     */
    public void renameBookshelf(final String shelfUuid, final String newTitle, final ApiCallback<Boolean> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                Response resp = null;
                try {
                    String safeTitle = newTitle != null ? newTitle.trim() : "";
                    if (shelfUuid == null || shelfUuid.trim().isEmpty() || safeTitle.isEmpty()) {
                        postErrorIfEpoch(callback, "Некорректное название полки", requestEpoch);
                        return;
                    }
                    JSONObject inner = new JSONObject();
                    inner.put("title", safeTitle);
                    JSONObject bodyObj = new JSONObject();
                    bodyObj.put("bookshelf", inner);
                    Request req = createAuthRequestBuilder(BASE_URL + "/bookshelves/" + shelfUuid.trim() + "?complete_topics=true")
                            .put(RequestBody.create(JSON_MEDIA_TYPE, bodyObj.toString()))
                            .build();
                    resp = httpClient.newCall(req).execute();
                    if (resp.isSuccessful()) {
                        postSuccessIfEpoch(callback, true, requestEpoch);
                    } else {
                        checkAuthExpired(resp.code(), null, requestEpoch);
                        postErrorIfEpoch(callback, "HTTP " + resp.code(), requestEpoch);
                    }
                } catch (Exception e) {
                    postErrorIfEpoch(callback, e.getMessage(), requestEpoch);
                } finally {
                    if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                }
            }
        });
    }

    /**
     * Подписка или отписка на полку другого пользователя (POST/DELETE /bookshelves/{uuid}/followers).
     */
    public void setBookshelfFollowing(final String shelfUuid, final boolean follow, final ApiCallback<Boolean> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                Response resp = null;
                try {
                    Request.Builder rb = createAuthRequestBuilder(BASE_URL + "/bookshelves/" + shelfUuid + "/followers");
                    Request req = follow ? rb.post(RequestBody.create(JSON_MEDIA_TYPE, "")).build() : rb.delete().build();
                    resp = httpClient.newCall(req).execute();
                    if (resp.code() == 401) { checkAuthExpired(401, null, requestEpoch); }
                    if (resp.isSuccessful()) {
                        postSuccessIfEpoch(callback, true, requestEpoch);
                    } else {
                        postErrorIfEpoch(callback, "HTTP " + resp.code(), requestEpoch);
                    }
                } catch (Exception e) {
                    postErrorIfEpoch(callback, e.getMessage(), requestEpoch);
                } finally {
                    if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                }
            }
        });
    }

    /**
     * Загрузка всех книг серии/автора или пользовательской полки (REST GET /books/{uuid} + /series/{uuid}/parts).
     */
    private static class BookLookupResult {
        int httpCode;
        Book book;
    }

    private List<String> fetchLinkedTextBookUuidsForAudiobookSync(String abUuid, @org.jspecify.annotations.Nullable JSONObject inlineObj) {
        List<String> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        if (inlineObj != null) {
            for (String key : new String[]{"linked_book_uuids", "linked_textbook_uuids"}) {
                JSONArray arr = inlineObj.optJSONArray(key);
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        String u = arr.optString(i, "").trim();
                        if (!u.isEmpty() && !"null".equalsIgnoreCase(u) && seen.add(u)) {
                            out.add(u);
                        }
                    }
                }
            }
            if (!out.isEmpty()) return out;
        }
        if (abUuid == null || abUuid.trim().isEmpty()) return out;
        long epoch = currentAuthEpoch();
        Response resp = null;
        try {
            Request req = createAuthRequestBuilder(BASE_URL + "/audiobooks/" + abUuid.trim()).get().build();
            resp = httpClient.newCall(req).execute();
            if (resp.code() == 401) {
                checkAuthExpired(401, null, epoch);
                return out;
            }
            if (!resp.isSuccessful() || resp.body() == null) return out;
            JSONObject root = new JSONObject(resp.body().string());
            JSONObject ab = root.optJSONObject("audiobook");
            if (ab == null) ab = root;
            for (String key : new String[]{"linked_book_uuids", "linked_textbook_uuids"}) {
                JSONArray arr = ab.optJSONArray(key);
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        String u = arr.optString(i, "").trim();
                        if (!u.isEmpty() && !"null".equalsIgnoreCase(u) && seen.add(u)) {
                            out.add(u);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
        }
        return out;
    }

    private BookLookupResult fetchBookDetailsForRecoverySync(String bookUuid) {
        BookLookupResult res = new BookLookupResult();
        if (bookUuid == null || bookUuid.trim().isEmpty()) return res;
        long epoch = currentAuthEpoch();
        Response resp = null;
        try {
            Request req = createAuthRequestBuilder(BASE_URL + "/books/" + bookUuid.trim()).get().build();
            resp = httpClient.newCall(req).execute();
            res.httpCode = resp.code();
            if (res.httpCode == 401) {
                checkAuthExpired(401, null, epoch);
                return res;
            }
            if (!resp.isSuccessful() || resp.body() == null) return res;
            JSONObject root = new JSONObject(resp.body().string());
            JSONObject bObj = root.optJSONObject("book");
            if (bObj == null) bObj = root;
            Book parsed = parseBookFromCard(root);
            if (parsed == null) {
                parsed = new Book();
                parsed.setUuid(bookUuid.trim());
                extractSeriesAndAuthorMeta(root, bObj, parsed);
                String cid = extractLibraryCardId(root, bObj, bookUuid.trim());
                if (!cid.isEmpty()) parsed.setLibraryCardId(cid);
            }
            res.book = parsed;
            return res;
        } catch (Exception ignored) {
            return res;
        } finally {
            if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
        }
    }

    public Book getBookSeriesInfoSync(String bookUuid) {
        return fetchBookDetailsForRecoverySync(bookUuid).book;
    }

    public void getBookSeriesInfo(final String bookUuid, final ApiCallback<Book> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                Book b = getBookSeriesInfoSync(bookUuid);
                if (b != null) {
                    postSuccessIfEpoch(callback, b, requestEpoch);
                } else {
                    postErrorIfEpoch(callback, "Метаданные книги не найдены", requestEpoch);
                }
            }
        });
    }

    /**
     * Загрузка информации о серии и всех её текстовых томов строго по порядку (GET /series/{uuid} + /parts).
     */
    public void getSeriesFull(final String seriesUuid, final ApiCallback<SeriesDetails> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                if (seriesUuid == null || seriesUuid.trim().isEmpty()) {
                    postErrorIfEpoch(callback, "Не указан UUID серии", requestEpoch);
                    return;
                }
                SeriesDetails details = null;
                Response infoResp = null;
                try {
                    Request infoReq = createAuthRequestBuilder(BASE_URL + "/series/" + seriesUuid).get().build();
                    infoResp = httpClient.newCall(infoReq).execute();
                    if (infoResp.code() == 401) {
                        checkAuthExpired(401, null, requestEpoch);
                    } else if (infoResp.isSuccessful() && infoResp.body() != null) {
                        JSONObject json = new JSONObject(infoResp.body().string());
                        details = parseSeriesObject(json.optJSONObject("series"));
                    }
                } catch (Exception ignored) {
                } finally {
                    if (infoResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(infoResp);
                }
                if (details == null) {
                    details = new SeriesDetails();
                    details.uuid = seriesUuid;
                    details.title = "Серия";
                }

                java.util.Set<String> seenBookUuids = new java.util.HashSet<>();
                boolean partsWorked = fetchSeriesPartsGraphQlSync(seriesUuid, details, seenBookUuids);
                if (!partsWorked) {
                    for (int page = 1; page <= 20; page++) {
                        if (!isEpochActive(requestEpoch)) return;
                        Response partsResp = null;
                        try {
                            String url = BASE_URL + "/series/" + seriesUuid + "/parts?from=0&order=asc&per_page=50&page=" + page;
                            Request req = createAuthRequestBuilder(url).get().build();
                            partsResp = httpClient.newCall(req).execute();
                            if (partsResp.code() == 401) { checkAuthExpired(401, null, requestEpoch); break; }
                            if (!partsResp.isSuccessful()) break;
                            partsWorked = true;
                            String body = partsResp.body() != null ? partsResp.body().string() : "";
                            JSONArray partsArr = new JSONObject(body).optJSONArray("parts");
                            if (partsArr == null || partsArr.length() == 0) break;
                            int addedOnPage = 0;
                            for (int i = 0; i < partsArr.length(); i++) {
                                JSONObject partObj = partsArr.optJSONObject(i);
                                if (partObj == null) continue;
                                String resType = partObj.optString("resource_type", "").toLowerCase(Locale.US);
                                if ("audiobook".equals(resType) || "podcast".equals(resType) || "comicbook".equals(resType)) {
                                    continue;
                                }
                                JSONObject res = partObj.optJSONObject("resource");
                                if (res == null) continue;
                                if (isNonTextOrAudioBookCard(partObj, res, false)) continue;
                                Book parsed = parseBookFromCard(res);
                                if (parsed == null) {
                                    JSONObject wrapper = new JSONObject();
                                    wrapper.put("book", res);
                                    parsed = parseBookFromCard(wrapper);
                                }
                                if (parsed == null || parsed.getUuid() == null || !seenBookUuids.add(parsed.getUuid())) {
                                    continue;
                                }
                                int pos = partObj.optInt("position", details.parts.size());
                                String posLabel = partObj.optString("position_label", "").trim();
                                int order = pos >= 0 ? (pos + 1) : (details.parts.size() + 1);
                                parsed.setSeriesUuid(seriesUuid);
                                parsed.setSeriesTitle(details.title);
                                parsed.setSeriesOrder(order);
                                parsed.setSeriesOrderLabel(!posLabel.isEmpty() ? posLabel : String.valueOf(order));
                                if (details.partsCount > 0) {
                                    parsed.setSeriesTotal(details.partsCount);
                                }
                                details.parts.add(parsed);
                                addedOnPage++;
                            }
                            if (addedOnPage == 0) break;
                        } catch (Exception e) {
                            if (!partsWorked) {
                                postErrorIfEpoch(callback, "Ошибка загрузки томов серии: " + e.getMessage(), requestEpoch);
                                return;
                            }
                            break;
                        } finally {
                            if (partsResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(partsResp);
                        }
                    }
                }
                if (details.parts.isEmpty() && !partsWorked) {
                    postErrorIfEpoch(callback, "Серия недоступна или не содержит текстовых книг", requestEpoch);
                    return;
                }
                java.util.Collections.sort(details.parts, new java.util.Comparator<Book>() {
                    @Override
                    public int compare(Book a, Book b) {
                        return a.getSeriesOrder() - b.getSeriesOrder();
                    }
                });
                if (details.nextBookUuid != null && !details.nextBookUuid.isEmpty()
                        && !seenBookUuids.contains(details.nextBookUuid)) {
                    details.nextBookUuid = null;
                }
                if (details.partsCount <= 0) {
                    details.partsCount = details.parts.size();
                }
                postSuccessIfEpoch(callback, details, requestEpoch);
            }
        });
    }

    /**
     * Список отслеживаемых пользователем серий (GET /users/{login}/series/following).
     */
    public List<SeriesDetails> fetchFollowedSeriesSync() {
        long requestEpoch = currentAuthEpoch();
        String login = ensureUserLoginSync();
        if (login == null || login.isEmpty()) return null;
        String encLogin;
        try {
            encLogin = java.net.URLEncoder.encode(login, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            encLogin = login;
        }
        List<SeriesDetails> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        java.util.Set<String> seenRaw = new java.util.HashSet<>();
        boolean anyOk = false;
        for (int page = 1; page <= 15; page++) {
            if (!isEpochActive(requestEpoch)) return null;
            Response resp = null;
            try {
                String url = BASE_URL + "/users/" + encLogin + "/series/following?per_page=50&page=" + page;
                resp = httpClient.newCall(createAuthRequestBuilder(url).get().build()).execute();
                if (resp.code() == 401) { checkAuthExpired(401, null, requestEpoch); return null; }
                if (!resp.isSuccessful()) return null;
                anyOk = true;
                String body = resp.body() != null ? resp.body().string() : "";
                JSONArray arr = new JSONObject(body).optJSONArray("series");
                if (arr == null || arr.length() == 0) break;
                int rawAdded = 0;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject sObj = arr.optJSONObject(i);
                    String rawUuid = sObj != null ? sObj.optString("uuid", "").trim() : "";
                    if (!rawUuid.isEmpty() && seenRaw.add(rawUuid)) rawAdded++;
                    SeriesDetails sd = parseSeriesObject(sObj);
                    if (sd != null && seen.add(sd.uuid)) {
                        sd.following = true;
                        out.add(sd);
                    }
                }
                if (rawAdded == 0) break;
            } catch (Exception e) {
                return null;
            } finally {
                if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
            }
        }
        return (anyOk && isEpochActive(requestEpoch)) ? out : null;
    }

    public void getFollowedSeries(final ApiCallback<List<SeriesDetails>> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                List<SeriesDetails> res = fetchFollowedSeriesSync();
                if (res == null) {
                    postErrorIfEpoch(callback, "Отслеживаемые серии недоступны", requestEpoch);
                } else {
                    postSuccessIfEpoch(callback, res, requestEpoch);
                }
            }
        });
    }

    /**
     * Подписка/отписка на серию (POST / DELETE /series/{uuid}/followers).
     */
    public void setSeriesFollowing(final String seriesUuid, final boolean follow, final ApiCallback<Boolean> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                Response resp = null;
                try {
                    Request.Builder rb = createAuthRequestBuilder(BASE_URL + "/series/" + seriesUuid + "/followers");
                    Request req = follow ? rb.post(RequestBody.create(JSON_MEDIA_TYPE, "")).build() : rb.delete().build();
                    resp = httpClient.newCall(req).execute();
                    if (resp.code() == 401) { checkAuthExpired(401, null, requestEpoch); }
                    if (resp.isSuccessful()) {
                        postSuccessIfEpoch(callback, true, requestEpoch);
                    } else {
                        postErrorIfEpoch(callback, "HTTP " + resp.code(), requestEpoch);
                    }
                } catch (Exception e) {
                    postErrorIfEpoch(callback, e.getMessage(), requestEpoch);
                } finally {
                    if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                }
            }
        });
    }

    /**
     * Все текстовые книги автора (GET /authors/{authorUuid}/books?role=author).
     */
    public void getAuthorBooks(final String authorUuid, final ApiCallback<List<Book>> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                if (authorUuid == null || authorUuid.trim().isEmpty()) {
                    postErrorIfEpoch(callback, "Не указан идентификатор автора", requestEpoch);
                    return;
                }
                List<Book> out = new ArrayList<>();
                java.util.Set<String> seen = new java.util.HashSet<>();
                boolean anyOk = false;
                for (int page = 1; page <= 15; page++) {
                    if (!isEpochActive(requestEpoch)) return;
                    Response resp = null;
                    try {
                        String url = BASE_URL + "/authors/" + authorUuid.trim() + "/books?role=author&per_page=30&page=" + page;
                        resp = httpClient.newCall(createAuthRequestBuilder(url).get().build()).execute();
                        if (resp.code() == 401) { checkAuthExpired(401, null, requestEpoch); break; }
                        if (!resp.isSuccessful()) break;
                        anyOk = true;
                        String body = resp.body() != null ? resp.body().string() : "";
                        JSONArray arr = new JSONObject(body).optJSONArray("books");
                        if (arr == null || arr.length() == 0) break;
                        int added = 0;
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject bObj = arr.optJSONObject(i);
                            if (bObj == null) continue;
                            if (isNonTextOrAudioBookCard(bObj, bObj, false)) continue;
                            JSONObject wrap = new JSONObject();
                            wrap.put("book", bObj);
                            Book b = parseBookFromCard(wrap);
                            if (b != null && b.getUuid() != null && seen.add(b.getUuid())) {
                                out.add(b);
                                added++;
                            }
                        }
                        if (added == 0 && arr.length() < 30) break;
                    } catch (Exception e) {
                        if (!anyOk) {
                            postErrorIfEpoch(callback, "Ошибка загрузки книг автора: " + e.getMessage(), requestEpoch);
                            return;
                        }
                        break;
                    } finally {
                        if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                    }
                }
                if (!anyOk) {
                    postErrorIfEpoch(callback, "Книги автора недоступны", requestEpoch);
                } else {
                    postSuccessIfEpoch(callback, out, requestEpoch);
                }
            }
        });
    }

    // =========================================================================
    // V2.1.0: REST Delta-Sync, GraphQL V3 Progress, SeriesParts, Authors
    // =========================================================================

    private static String optCleanString(JSONObject obj, String key) {
        if (obj == null || key == null || obj.isNull(key)) return "";
        String v = obj.optString(key, "").trim();
        return "null".equalsIgnoreCase(v) ? "" : v;
    }

    private static double normalizeGraphQlProgressPercent(double pVal, boolean finished) {
        if (Double.isNaN(pVal) || pVal <= 0.0) return finished ? 100.0 : 0.0;
        if (pVal < 1.0 || (pVal == 1.0 && finished)) {
            pVal *= 100.0;
        }
        return Math.max(0.0, Math.min(100.0, pVal));
    }

    public static class SyncStateResult {
        public boolean success;
        public long changesCount;
        public long fullSyncBefore;
        public long currentTime;
    }

    public static class GqlBatchResult {
        public int httpCode;
        public boolean confirmed;
        public boolean isNetworkError;
        public boolean isServerOrGqlError;
        public boolean isClientRejected;
        public boolean tokenExpired;
    }

    public static class AuthorDetails {
        public String uuid;
        public String name;
        public String about;
        public String avatarUrl;
        public int worksCount;
        public boolean subscribed;
        public List<SeriesDetails> seriesList = new ArrayList<>();
        public List<Book> books = new ArrayList<>();
    }

    public SyncStateResult fetchSyncStateSync() {
        SyncStateResult res = new SyncStateResult();
        long epoch = currentAuthEpoch();
        Response resp = null;
        try {
            Request req = createAuthRequestBuilder(BASE_URL + "/profile/sync_state").get().build();
            resp = httpClient.newCall(req).execute();
            int code = resp.code();
            if (code == 401) {
                checkAuthExpired(code, null, epoch);
                return res;
            }
            if (resp.isSuccessful() && resp.body() != null) {
                JSONObject root = new JSONObject(resp.body().string());
                JSONObject st = root.optJSONObject("sync_state");
                if (st == null) st = root;
                res.changesCount = st.optLong("changes_count", 0L);
                res.fullSyncBefore = st.optLong("full_sync_before", 0L);
                res.currentTime = st.optLong("current_time", 0L);
                res.success = true;
            }
        } catch (Exception ignored) {
        } finally {
            if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
        }
        return res;
    }

    /**
     * Дельта-синхронизация library_cards (full_sync или incremental_sync) с потоковым JsonReader и применением конфликтов.
     */
    public boolean fetchLibraryCardsDeltaSync(boolean fullSync, long startChangesCount, com.onyx.yandexbooks.core.sync.SyncLibraryStore db) {
        return fetchLibraryCardsDeltaSync(fullSync, startChangesCount, db, null, null);
    }

    public boolean fetchLibraryCardsDeltaSync(
            boolean fullSync,
            long startChangesCount,
            com.onyx.yandexbooks.core.sync.SyncLibraryStore db,
            java.util.concurrent.atomic.AtomicInteger appliedCountOut,
            List<String> removedCacheBookUuidsOut) {
        return fetchLibraryCardsDeltaSync(fullSync, startChangesCount, db, appliedCountOut, removedCacheBookUuidsOut, true);
    }

    public boolean fetchLibraryCardsDeltaSync(
            boolean fullSync,
            long startChangesCount,
            com.onyx.yandexbooks.core.sync.SyncLibraryStore db,
            java.util.concurrent.atomic.AtomicInteger appliedCountOut,
            List<String> removedCacheBookUuidsOut,
            boolean reconcileWithFullSources) {
        if (db == null) return false;
        long epoch = currentAuthEpoch();
        long cursor = Math.max(0L, startChangesCount);
        long maxSeenChanges = cursor;
        String opPath = fullSync ? "/library_cards/full_sync" : "/library_cards/incremental_sync";
        boolean completedCleanly = false;
        java.util.Set<String> activeSnapshotUuids = fullSync ? new java.util.HashSet<String>() : null;
        int appliedCount = 0;
        for (int iter = 0; iter < LIBRARY_MAX_PAGES; iter++) {
            if (!isEpochActive(epoch)) return false;
            Response resp = null;
            try {
                String url = BASE_URL + opPath + "?changes_count=" + cursor;
                Request req = createAuthRequestBuilder(url).get().build();
                resp = httpClient.newCall(req).execute();
                if (!isEpochActive(epoch)) return false;
                int code = resp.code();
                if (code == 401) {
                    checkAuthExpired(code, null, epoch);
                    return false;
                }
                if (!resp.isSuccessful() || resp.body() == null) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "delta " + opPath + " cursor=" + cursor + " http=" + code);
                    if (!fullSync) return false;
                    completedCleanly = false;
                    break;
                }
                Reader bodyReader = new BufferedReader(new InputStreamReader(resp.body().byteStream(), "UTF-8"), 8192);
                JsonReader jr = new JsonReader(bodyReader);
                long maxPageChanges = cursor;
                int rawItems = 0;
                int removedItems = 0;
                int parsedItems = 0;
                int skippedItems = 0;
                try {
                    jr.setLenient(true);
                    if (jr.peek() == JsonToken.BEGIN_OBJECT) {
                        jr.beginObject();
                        while (jr.hasNext()) {
                            String topKey = jr.nextName();
                            if (("library_cards".equals(topKey) || "items".equals(topKey)) && jr.peek() == JsonToken.BEGIN_ARRAY) {
                                jr.beginArray();
                                while (jr.hasNext()) {
                                    if (jr.peek() == JsonToken.BEGIN_OBJECT) {
                                        rawItems++;
                                        JSONObject card = readPrunedJsonObject(jr, 1);
                                        long cc = card.optLong("changes_count", 0L);
                                        if (cc > maxPageChanges) maxPageChanges = cc;
                                        if (cc > maxSeenChanges) maxSeenChanges = cc;
                                        boolean removed = "removed".equalsIgnoreCase(optCleanString(card, "state"))
                                                || card.optBoolean("removed", false);
                                        if (removed) {
                                            String bu = optCleanString(card, "book_uuid");
                                            if (bu.isEmpty() && card.optJSONObject("book") != null) {
                                                bu = optCleanString(card.optJSONObject("book"), "uuid");
                                            }
                                            if (bu.isEmpty() && card.optJSONObject("text_book") != null) {
                                                bu = optCleanString(card.optJSONObject("text_book"), "uuid");
                                            }
                                            if (!bu.isEmpty()) {
                                                removedItems++;
                                                Book rem = new Book();
                                                rem.setUuid(bu);
                                                rem.setRemoved(true);
                                                rem.setShelfType("removed");
                                                rem.setChangesCount(cc);
                                                if (db.applyRemoteLibraryCardWithConflictRulesTracked(rem, true)) {
                                                    appliedCount++;
                                                    if (removedCacheBookUuidsOut != null) {
                                                        removedCacheBookUuidsOut.add(bu);
                                                    }
                                                }
                                            }
                                        } else {
                                            Book parsed = parseBookFromCard(card);
                                            if (parsed != null && parsed.getUuid() != null) {
                                                parsedItems++;
                                                if (activeSnapshotUuids != null) {
                                                    activeSnapshotUuids.add(parsed.getUuid());
                                                }
                                                if (cc > 0L) parsed.setChangesCount(cc);
                                                if (db.applyRemoteLibraryCardWithConflictRulesTracked(parsed, false)) {
                                                    appliedCount++;
                                                }
                                            } else {
                                                skippedItems++;
                                            }
                                        }
                                    } else {
                                        jr.skipValue();
                                    }
                                }
                                jr.endArray();
                            } else {
                                jr.skipValue();
                            }
                        }
                        jr.endObject();
                    }
                } finally {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(jr);
                }
                com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "delta " + opPath + " iter=" + iter
                        + " raw=" + rawItems + " parsed=" + parsedItems
                        + " rem=" + removedItems + " skip=" + skippedItems + " nextCur=" + maxPageChanges);
                if (rawItems == 0 || maxPageChanges <= cursor) {
                    completedCleanly = true;
                    break;
                }
                cursor = maxPageChanges;
            } catch (Throwable t) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Library delta sync failed: " + t.getMessage());
                return false;
            } finally {
                if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
            }
        }
        boolean restCompletedCleanly = completedCleanly && isEpochActive(epoch);
        if (restCompletedCleanly && maxSeenChanges > startChangesCount) {
            db.updateMaxLibraryChangesCount(maxSeenChanges);
        }
        // При полной синхронизации добираем любые карточки из GraphQL UserLibraryCards (в т.ч. TextSerial и книги витрины смартфона)
        // и /profile/library_cards до prune, чтобы ни одна книга с полки смартфона не пропала.
        boolean reconcileCleanly = !fullSync || !reconcileWithFullSources;
        if (fullSync && reconcileWithFullSources && isEpochActive(epoch)) {
            boolean[] reconcileOkOut = new boolean[]{false};
            int extraApplied = reconcileLibraryFromProfileAndGraphQlSync(db, activeSnapshotUuids, reconcileOkOut);
            reconcileCleanly = reconcileOkOut[0];
            if (extraApplied > 0) {
                appliedCount += extraApplied;
            }
        }
        if (restCompletedCleanly && reconcileCleanly && fullSync && isEpochActive(epoch)
                && activeSnapshotUuids != null && !activeSnapshotUuids.isEmpty()) {
            List<String> pruned = db.pruneCatalogBooksAbsentFromSnapshot(activeSnapshotUuids);
            if (pruned != null && !pruned.isEmpty()) {
                appliedCount += pruned.size();
                if (removedCacheBookUuidsOut != null) {
                    removedCacheBookUuidsOut.addAll(pruned);
                }
            }
        }
        boolean finalOk = restCompletedCleanly && reconcileCleanly;
        com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG,
                "LibraryDelta(" + (fullSync ? "FULL" : "INC") + ") ok=" + finalOk
                        + " restOk=" + restCompletedCleanly + " recOk=" + reconcileCleanly
                        + " applied=" + appliedCount
                        + (activeSnapshotUuids != null ? (" snapshot=" + activeSnapshotUuids.size()) : ""));
        if (appliedCountOut != null) {
            appliedCountOut.set(appliedCount);
        }
        return finalOk;
    }

    /**
     * Нормализует статус аудиокарточки официального API (/audio_cards) в локальную полку.
     * В официальном AudioCardModel активное прослушивание имеет значение "listening".
     */
    public static String mapAudioCardStateToShelf(@org.jspecify.annotations.Nullable String stateRaw) {
        if (stateRaw == null) return "to_read";
        String s = stateRaw.trim().toLowerCase(Locale.US);
        if ("listening".equals(s) || "reading".equals(s) || "in_progress".equals(s)) {
            return "reading";
        }
        if ("finished".equals(s) || "read".equals(s) || "completed".equals(s) || "done".equals(s)) {
            return "done";
        }
        return "to_read";
    }

    /**
     * Извлекает процент прослушивания из JSON-объекта аудиокарточки (int 0..100 или ratio 0..1).
     */
    public static double extractAudioCardProgressPercent(
            @org.jspecify.annotations.Nullable JSONObject ac, String mappedShelf) {
        if (ac == null || !ac.has("progress") || ac.isNull("progress")) {
            return "done".equals(mappedShelf) ? 100.0 : 0.0;
        }
        double raw = ac.optDouble("progress", -1.0);
        if (Double.isNaN(raw) || raw <= 0.0) {
            return "done".equals(mappedShelf) ? 100.0 : 0.0;
        }
        if (raw < 1.0) return raw * 100.0;
        if (raw == 1.0) return "done".equals(mappedShelf) ? 100.0 : 1.0;
        return Math.min(100.0, raw);
    }

    /**
     * Определяет итоговую полку текстовой книги с учётом статуса связанной аудиокниги.
     * Никогда не понижает активные текстовые статусы ("reading"/"done") и не трогает pending/removed/user_books.
     */
    public static String resolveShelfWithLinkedAudio(
            @org.jspecify.annotations.Nullable Book existingText,
            boolean hasOwnTextCard,
            @org.jspecify.annotations.Nullable String audioMappedShelf,
            double audioPct,
            long audioTsMs) {
        String safeAudioShelf = (audioMappedShelf != null && !audioMappedShelf.isEmpty()) ? audioMappedShelf : "to_read";
        if (existingText == null) return safeAudioShelf;
        String curShelf = existingText.getShelfType() != null ? existingText.getShelfType() : "to_read";
        if ("pending".equals(existingText.getLocalStatus()) || "removed".equals(curShelf) || "user_books".equals(curShelf)) {
            return curShelf;
        }
        if (!hasOwnTextCard) {
            return safeAudioShelf;
        }
        if ("reading".equals(curShelf) || "done".equals(curShelf)) {
            return curShelf;
        }
        if ("reading".equals(safeAudioShelf)
                && (existingText.getPercent() <= 0.01
                    || (audioTsMs > 0L && audioTsMs > existingText.getUpdatedAtMs()))) {
            return "reading";
        }
        return curShelf;
    }

    private static Book copyBookForDeltaUpdate(Book existing) {
        Book copy = new Book(
                existing.getUuid(),
                existing.getTitle(),
                existing.getAuthor(),
                existing.getCoverUrl());
        copy.setAnnotation(existing.getAnnotation());
        copy.setLocalCoverPath(existing.getLocalCoverPath());
        copy.setPercent(existing.getPercent());
        copy.setTotalChapters(existing.getTotalChapters());
        copy.setCurrentChapterIndex(existing.getCurrentChapterIndex());
        copy.setCurrentParagraphIndex(existing.getCurrentParagraphIndex());
        copy.setShelfType(existing.getShelfType());
        copy.setDownloaded(existing.isDownloaded());
        copy.setLastReadTimestamp(existing.getLastReadTimestamp());
        copy.setLibraryCardId(existing.getLibraryCardId());
        copy.setDocumentUuid(existing.getDocumentUuid());
        copy.setCfi(existing.getCfi());
        copy.setLinkedAudioUuid(existing.getLinkedAudioUuid());
        copy.setAudioPercent(existing.getAudioPercent());
        copy.setAudioUpdatedAt(existing.getAudioUpdatedAt());
        copy.setFileUrl(existing.getFileUrl());
        copy.setUserBook(existing.isUserBook());
        copy.setSeriesUuid(existing.getSeriesUuid());
        copy.setSeriesTitle(existing.getSeriesTitle());
        copy.setSeriesOrder(existing.getSeriesOrder());
        copy.setSeriesOrderLabel(existing.getSeriesOrderLabel());
        copy.setSeriesTotal(existing.getSeriesTotal());
        copy.setAuthorUuids(existing.getAuthorUuids());
        copy.setChangesCount(existing.getChangesCount());
        copy.setUpdatedAtMs(existing.getUpdatedAtMs());
        copy.setAddedAtMs(existing.getAddedAtMs());
        return copy;
    }

    /**
     * Применяет статус связанной аудиокниги к текстовым изданиям (linked_book_uuids) в хранилище.
     * Возвращает количество обновлённых записей, или -1 если достигнут лимит detailFetchLimit.
     */
    private int applyLinkedAudioBookToTextStoreSync(
            com.onyx.yandexbooks.core.sync.SyncLibraryStore db,
            String abUuid,
            @org.jspecify.annotations.Nullable JSONObject abInlineObj,
            String audioMappedShelf,
            double audioPct,
            long audioTsMs,
            java.util.@org.jspecify.annotations.Nullable Set<String> snapshotUuidsOut,
            int[] detailFetchCountInOut,
            int detailFetchLimit,
            java.util.concurrent.atomic.@org.jspecify.annotations.Nullable AtomicInteger linkedAddedOut) {
        if (detailFetchCountInOut[0] >= detailFetchLimit) return -1;
        detailFetchCountInOut[0]++;
        List<String> linked = fetchLinkedTextBookUuidsForAudiobookSync(abUuid, abInlineObj);
        if (linked.isEmpty()) return 0;
        int applied = 0;
        for (int li = 0; li < linked.size(); li++) {
            String textUuid = linked.get(li);
            if (textUuid == null || textUuid.isEmpty()) continue;
            if (snapshotUuidsOut != null) snapshotUuidsOut.add(textUuid);
            Book existingText = db.getBookByUuid(textUuid);
            if (existingText != null) {
                boolean hasOwnTextCard = existingText.getLibraryCardId() != null
                        && !existingText.getLibraryCardId().isEmpty()
                        && !existingText.getLibraryCardId().equals(textUuid);
                String resolvedShelf = resolveShelfWithLinkedAudio(
                        existingText, hasOwnTextCard, audioMappedShelf, audioPct, audioTsMs);
                boolean shelfChanged = !resolvedShelf.equals(existingText.getShelfType());
                boolean audioMetaChanged = !abUuid.equals(existingText.getLinkedAudioUuid())
                        || audioTsMs > existingText.getAudioUpdatedAt()
                        || (audioPct > existingText.getAudioPercent() && audioTsMs >= existingText.getAudioUpdatedAt());
                if (shelfChanged || audioMetaChanged) {
                    Book deltaCopy = copyBookForDeltaUpdate(existingText);
                    deltaCopy.setShelfType(resolvedShelf);
                    if (!hasOwnTextCard && "done".equals(resolvedShelf) && deltaCopy.getPercent() < 100.0) {
                        deltaCopy.setPercent(100.0);
                    }
                    deltaCopy.setLinkedAudioUuid(abUuid);
                    if (audioPct > 0.0 || audioTsMs >= existingText.getAudioUpdatedAt()) {
                        deltaCopy.setAudioPercent(Math.max(audioPct,
                                audioTsMs > existingText.getAudioUpdatedAt() ? audioPct : existingText.getAudioPercent()));
                    }
                    long effAudioTs = Math.max(audioTsMs, existingText.getAudioUpdatedAt());
                    if (effAudioTs > 0L) deltaCopy.setAudioUpdatedAt(effAudioTs);
                    if (shelfChanged) {
                        long effUpd = Math.max(audioTsMs, existingText.getUpdatedAtMs());
                        if (effUpd > 0L) deltaCopy.setUpdatedAtMs(effUpd);
                        long effLastRead = Math.max(audioTsMs, existingText.getLastReadTimestamp());
                        if (effLastRead > 0L) deltaCopy.setLastReadTimestamp(effLastRead);
                    }
                    if (db.applyRemoteLibraryCardWithConflictRulesTracked(deltaCopy, false)) {
                        applied++;
                        if (shelfChanged && linkedAddedOut != null) {
                            linkedAddedOut.incrementAndGet();
                        }
                    }
                }
                continue;
            }
            if (detailFetchCountInOut[0] >= detailFetchLimit) return -1;
            detailFetchCountInOut[0]++;
            BookLookupResult lr = fetchBookDetailsForRecoverySync(textUuid);
            Book tb = lr.book;
            if (tb == null || tb.getUuid() == null || tb.getUuid().isEmpty()) continue;
            boolean hasOwnTextCard = tb.getLibraryCardId() != null
                    && !tb.getLibraryCardId().isEmpty()
                    && !tb.getLibraryCardId().equals(tb.getUuid());
            String resolvedShelf = resolveShelfWithLinkedAudio(tb, hasOwnTextCard, audioMappedShelf, audioPct, audioTsMs);
            tb.setShelfType(resolvedShelf);
            if (!hasOwnTextCard && "done".equals(resolvedShelf) && tb.getPercent() < 100.0) {
                tb.setPercent(100.0);
            }
            tb.setLinkedAudioUuid(abUuid);
            if (audioPct > 0.0) tb.setAudioPercent(audioPct);
            if (audioTsMs > 0L) {
                tb.setAudioUpdatedAt(audioTsMs);
                if (audioTsMs > tb.getUpdatedAtMs()) tb.setUpdatedAtMs(audioTsMs);
                if (audioTsMs > tb.getLastReadTimestamp()) tb.setLastReadTimestamp(audioTsMs);
            }
            if (snapshotUuidsOut != null) snapshotUuidsOut.add(tb.getUuid());
            if (db.applyRemoteLibraryCardWithConflictRulesTracked(tb, false)) {
                applied++;
                if (linkedAddedOut != null) linkedAddedOut.incrementAndGet();
            }
        }
        return applied;
    }

    /**
     * Дельта/полная сверка /audio_cards -> подтягивает связанные текстовые издания (linked_book_uuids)
     * при появлении новых аудиокарточек со смартфона даже без ручного FULL sync.
     */
    public int syncAudioCardsDeltaSync(
            com.onyx.yandexbooks.core.sync.SyncLibraryStore db,
            java.util.@org.jspecify.annotations.Nullable Set<String> snapshotUuidsOut,
            java.util.@org.jspecify.annotations.Nullable Set<String> checkedAudioUuidsOut,
            boolean forceFull) {
        if (db == null) return 0;
        long epoch = currentAuthEpoch();
        long savedCursor = 0L;
        if (!forceFull) {
            try {
                savedCursor = Long.parseLong(db.getSyncMeta("audio_max_changes_count", "0"));
            } catch (Throwable ignored) {
                savedCursor = 0L;
            }
        }
        boolean useFull = forceFull || savedCursor <= 0L;
        long audioCursor = useFull ? 0L : savedCursor;
        long maxAudioSeen = audioCursor;
        int audioRawTotal = 0;
        java.util.concurrent.atomic.AtomicInteger audioLinkedAdded = new java.util.concurrent.atomic.AtomicInteger(0);
        int audioOnlyCount = 0;
        int applied = 0;
        int[] detailFetchCount = new int[]{0};
        final int detailFetchLimit = 60;
        java.util.Set<String> localChecked = checkedAudioUuidsOut != null
                ? checkedAudioUuidsOut : new java.util.HashSet<String>();
        String path = useFull ? "/audio_cards/full_sync?changes_count=" : "/audio_cards/incremental_sync?changes_count=";
        for (int iter = 0; iter < 30; iter++) {
            if (!isEpochActive(epoch) || detailFetchCount[0] >= detailFetchLimit) break;
            Response aResp = null;
            try {
                aResp = httpClient.newCall(createAuthRequestBuilder(BASE_URL + path + audioCursor).get().build()).execute();
                if (aResp.code() == 401) { checkAuthExpired(401, null, epoch); break; }
                if (!aResp.isSuccessful() || aResp.body() == null) break;
                JSONObject aRoot = new JSONObject(aResp.body().string());
                JSONArray aArr = aRoot.optJSONArray("audio_cards");
                if (aArr == null || aArr.length() == 0) break;
                long maxAudioChanges = audioCursor;
                boolean hitAudioDetailCap = false;
                for (int i = 0; i < aArr.length(); i++) {
                    JSONObject ac = aArr.optJSONObject(i);
                    if (ac == null) continue;
                    audioRawTotal++;
                    long cc = ac.optLong("changes_count", 0L);
                    String stateRaw = optCleanString(ac, "state").toLowerCase(Locale.US);
                    if ("removed".equals(stateRaw) || ac.optBoolean("removed", false)) {
                        if (cc > maxAudioChanges) maxAudioChanges = cc;
                        if (cc > maxAudioSeen) maxAudioSeen = cc;
                        continue;
                    }
                    JSONObject abObj = ac.optJSONObject("audiobook");
                    if (abObj == null) abObj = ac.optJSONObject("audio_book");
                    String abUuid = optCleanString(ac, "audiobook_uuid");
                    if (abUuid.isEmpty() && abObj != null) abUuid = optCleanString(abObj, "uuid");
                    if (abUuid.isEmpty() || !localChecked.add(abUuid)) {
                        if (cc > maxAudioChanges) maxAudioChanges = cc;
                        if (cc > maxAudioSeen) maxAudioSeen = cc;
                        continue;
                    }
                    String mappedShelf = mapAudioCardStateToShelf(stateRaw);
                    double audioPct = extractAudioCardProgressPercent(ac, mappedShelf);
                    long accessedSec = ac.optLong("accessed_at", ac.optLong("updated_at", 0L));
                    long cardTsMs = accessedSec > 10_000_000_000L ? accessedSec : accessedSec * 1000L;
                    int resCount = applyLinkedAudioBookToTextStoreSync(
                            db, abUuid, abObj, mappedShelf, audioPct, cardTsMs,
                            snapshotUuidsOut, detailFetchCount, detailFetchLimit, audioLinkedAdded);
                    if (resCount < 0) {
                        hitAudioDetailCap = true;
                        break;
                    }
                    if (resCount == 0) {
                        audioOnlyCount++;
                    } else {
                        applied += resCount;
                    }
                    if (cc > maxAudioChanges) maxAudioChanges = cc;
                    if (cc > maxAudioSeen) maxAudioSeen = cc;
                }
                if (hitAudioDetailCap || maxAudioChanges <= audioCursor) break;
                audioCursor = maxAudioChanges;
            } catch (Throwable ignored) {
                break;
            } finally {
                if (aResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(aResp);
            }
        }
        if (maxAudioSeen > savedCursor && maxAudioSeen > 0L) {
            db.setSyncMeta("audio_max_changes_count", String.valueOf(maxAudioSeen));
        }
        if (audioRawTotal > 0 || useFull) {
            com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "reconcile /audio_cards raw=" + audioRawTotal
                    + " linkedAdded=" + audioLinkedAdded.get() + " audioOnly=" + audioOnlyCount);
        }
        return applied;
    }

    /** Возвращает последнюю полученную сигнатуру счётчиков /profile/counters (или пустую строку). */
    public String getLastCountersSignature() {
        return lastCountersSignature;
    }

    /**
     * Загружает /profile/counters и возвращает компактную сигнатуру счётчиков для детекта удалений при равном changes_count.
     */
    public @org.jspecify.annotations.Nullable String fetchLibraryCountersSignatureSync() {
        long epoch = currentAuthEpoch();
        Response cntResp = null;
        try {
            cntResp = httpClient.newCall(createAuthRequestBuilder(BASE_URL + "/profile/counters").get().build()).execute();
            int code = cntResp.code();
            if (code == 401) {
                checkAuthExpired(401, null, epoch);
                return null;
            }
            if (cntResp.isSuccessful() && cntResp.body() != null) {
                JSONObject cj = new JSONObject(cntResp.body().string());
                JSONObject c = cj.optJSONObject("counters");
                if (c == null) c = cj;
                int total = c.optInt("total", -1);
                int reading = c.optInt("reading", -1);
                int later = c.optInt("read_later", -1);
                int finished = c.optInt("finished", -1);
                int added = c.optInt("added", -1);
                int shelves = c.optInt("bookshelves", -1);
                int folShelves = c.optInt("following_bookshelves", -1);
                int folSeries = c.optInt("following_series", -1);
                int uploaded = c.optInt("uploaded", -1);
                com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "counters total=" + total
                        + " reading=" + reading
                        + " later=" + later
                        + " finished=" + finished
                        + " added=" + added
                        + " shelves=" + shelves
                        + " folShelves=" + folShelves
                        + " folSeries=" + folSeries
                        + " uploaded=" + uploaded);
                if (total >= 0 || added >= 0) {
                    String sig = total + "|" + reading + "|" + later + "|" + finished + "|" + added
                            + "|" + shelves + "|" + folShelves + "|" + folSeries + "|" + uploaded;
                    lastCountersSignature = sig;
                    return sig;
                }
                return "";
            } else {
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "counters http=" + code);
            }
        } catch (Throwable ignored) {
        } finally {
            if (cntResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(cntResp);
        }
        return null;
    }

    private boolean reconcileUserLibraryByStateSync(
            com.onyx.yandexbooks.core.sync.SyncLibraryStore db,
            String login,
            String state,
            java.util.Set<String> snapshotUuidsOut,
            java.util.Set<String> checkedAudioUuids,
            int[] detailFetchCountInOut,
            int detailFetchLimit,
            java.util.concurrent.atomic.AtomicInteger appliedOut) {
        if (login == null || login.trim().isEmpty()) return false;
        long epoch = currentAuthEpoch();
        boolean isOpenedState = "OPENED".equalsIgnoreCase(state);
        String cursor = "";
        for (int pass = 0; pass < 40; pass++) {
            if (!isEpochActive(epoch)) return false;
            try {
                JSONObject reqBody = GraphQLQueries.buildUserLibraryBody(login, cursor, state, 50);
                String respStr = executeGraphQLWithFallbackSync(reqBody);
                if (respStr == null || !respStr.trim().startsWith("{")) return false;
                if (containsGraphQlTokenExpired(respStr)) {
                    checkAuthExpired(401, respStr, epoch);
                    return false;
                }
                JSONObject root = new JSONObject(respStr.trim());
                JSONArray errs = root.optJSONArray("errors");
                if (errs != null && errs.length() > 0) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "reconcile UserLibrary(" + state + ") GQL errs=" + errs.toString());
                    return false;
                }
                JSONObject data = root.optJSONObject("data");
                JSONObject user = data != null ? data.optJSONObject("user") : null;
                JSONObject lib = user != null ? user.optJSONObject("library") : null;
                JSONObject booksObj = lib != null ? lib.optJSONObject("books") : null;
                if (booksObj == null) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "reconcile UserLibrary(" + state + ") booksObj=null");
                    return false;
                }
                JSONArray pageArr = booksObj.optJSONArray("page");
                com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "reconcile UserLibrary(" + state + ") pass=" + pass
                        + " pageLen=" + (pageArr != null ? pageArr.length() : -1));
                if (pageArr == null || pageArr.length() == 0) {
                    return true;
                }
                for (int i = 0; i < pageArr.length(); i++) {
                    JSONObject item = pageArr.optJSONObject(i);
                    if (item == null) continue;
                    String tn = item.optString("__typename", "");
                    if ("TextBook".equals(tn) || "TextSerial".equals(tn)) {
                        Book parsed = parseGraphQlTextBookSnippet(item);
                        if (parsed == null || parsed.getUuid() == null || parsed.getUuid().isEmpty()) continue;
                        if (snapshotUuidsOut != null) snapshotUuidsOut.add(parsed.getUuid());
                        Book existing = db.getBookByUuid(parsed.getUuid());
                        if (existing != null) {
                            String curShelf = existing.getShelfType() != null ? existing.getShelfType() : "to_read";
                            if ("pending".equals(existing.getLocalStatus()) || "removed".equals(curShelf) || existing.isUserBook()) {
                                continue;
                            }
                            String targetShelf = curShelf;
                            if ("done".equals(parsed.getShelfType()) && !"done".equals(curShelf)) {
                                targetShelf = "done";
                            } else if (isOpenedState && "to_read".equals(curShelf)) {
                                targetShelf = "reading";
                            } else if ("reading".equals(parsed.getShelfType()) && "to_read".equals(curShelf)) {
                                targetShelf = "reading";
                            }
                            boolean shelfChanged = !targetShelf.equals(curShelf);
                            boolean pctHigher = parsed.getPercent() > existing.getPercent() + 0.01;
                            if (shelfChanged || pctHigher) {
                                Book deltaCopy = copyBookForDeltaUpdate(existing);
                                deltaCopy.setShelfType(targetShelf);
                                if ("done".equals(targetShelf)) {
                                    deltaCopy.setPercent(100.0);
                                } else if (pctHigher) {
                                    deltaCopy.setPercent(parsed.getPercent());
                                }
                                if (db.applyRemoteLibraryCardWithConflictRulesTracked(deltaCopy, false)) {
                                    appliedOut.incrementAndGet();
                                }
                            }
                        } else {
                            if (isOpenedState && !"done".equals(parsed.getShelfType())) {
                                parsed.setShelfType("reading");
                            } else if ("series".equals(parsed.getShelfType())) {
                                parsed.setShelfType("to_read");
                            }
                            Book target = parsed;
                            if (detailFetchCountInOut[0] < detailFetchLimit) {
                                detailFetchCountInOut[0]++;
                                BookLookupResult lr = fetchBookDetailsForRecoverySync(parsed.getUuid());
                                if (lr.book != null && lr.book.getUuid() != null && !lr.book.getUuid().isEmpty()) {
                                    target = lr.book;
                                    boolean hasCard = target.getLibraryCardId() != null
                                            && !target.getLibraryCardId().isEmpty()
                                            && !target.getLibraryCardId().equals(target.getUuid());
                                    if ("done".equals(parsed.getShelfType())) {
                                        target.setShelfType("done");
                                        target.setPercent(100.0);
                                    } else if (isOpenedState && "to_read".equals(target.getShelfType())) {
                                        target.setShelfType("reading");
                                    } else if (!hasCard && "reading".equals(parsed.getShelfType())) {
                                        target.setShelfType("reading");
                                    }
                                    if (parsed.getPercent() > target.getPercent()) {
                                        target.setPercent(parsed.getPercent());
                                    }
                                }
                            }
                            if (db.applyRemoteLibraryCardWithConflictRulesTracked(target, false)) {
                                appliedOut.incrementAndGet();
                            }
                        }
                    } else if ("AudioBook".equals(tn)) {
                        JSONObject bObj = item.optJSONObject("book");
                        String abUuid = bObj != null ? optCleanString(bObj, "uuid") : "";
                        if (!abUuid.isEmpty() && checkedAudioUuids.add(abUuid)) {
                            JSONObject pr = item.optJSONObject("progress");
                            boolean fin = pr != null && pr.optBoolean("finished", false);
                            double audioPct = normalizeGraphQlProgressPercent(
                                    pr != null ? pr.optDouble("progress", 0.0) : 0.0, fin);
                            String audioShelf = fin ? "done" : ((isOpenedState || audioPct > 0.01) ? "reading" : "to_read");
                            int resCount = applyLinkedAudioBookToTextStoreSync(
                                    db, abUuid, null, audioShelf, audioPct, 0L,
                                    snapshotUuidsOut, detailFetchCountInOut, detailFetchLimit, null);
                            if (resCount > 0) {
                                appliedOut.addAndGet(resCount);
                            }
                        }
                    }
                }
                String nextCursor = optCleanString(booksObj, "cursor");
                if (nextCursor.isEmpty() || nextCursor.equals(cursor)) {
                    return true;
                }
                cursor = nextCursor;
            } catch (Throwable ignored) {
                return false;
            }
        }
        return true;
    }

    /**
     * Дополнительная сверка библиотеки через REST /profile/library_cards, /audio_cards,
     * GraphQL UserLibraryCards (или fallback UserLibrary OPENED+ALL) и GetContentsFromTimestamp(1970).
     */
    private int reconcileLibraryFromProfileAndGraphQlSync(
            com.onyx.yandexbooks.core.sync.SyncLibraryStore db,
            java.util.Set<String> snapshotUuidsOut,
            boolean @org.jspecify.annotations.Nullable [] cleanOut) {
        if (db == null) {
            if (cleanOut != null && cleanOut.length > 0) cleanOut[0] = false;
            return 0;
        }
        long epoch = currentAuthEpoch();
        java.util.concurrent.atomic.AtomicInteger appliedCounter = new java.util.concurrent.atomic.AtomicInteger(0);
        boolean restCardsComplete = false;
        boolean gqlCardsComplete = false;
        // 0. Сверяем счётчики профиля /profile/counters (без ПДн — только числа)
        fetchLibraryCountersSignatureSync();

        // 1. REST GET /profile/library_cards?per_page=50&page=...
        java.util.Set<String> seenRestRaw = new java.util.HashSet<>();
        java.util.Set<String> seenRestBook = new java.util.HashSet<>();
        for (int page = 1; page <= LIBRARY_MAX_PAGES; page++) {
            if (!isEpochActive(epoch)) break;
            Response resp = null;
            try {
                String url = BASE_URL + "/profile/library_cards?per_page=50&page=" + page;
                Request req = createAuthRequestBuilder(url).get().build();
                resp = httpClient.newCall(req).execute();
                int pLibCode = resp.code();
                if (pLibCode == 401) { checkAuthExpired(401, null, epoch); break; }
                if (!resp.isSuccessful() || resp.body() == null) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "reconcile /profile/library_cards p=" + page + " http=" + pLibCode);
                    break;
                }
                List<Book> pageBooks = new ArrayList<>();
                Reader br = new BufferedReader(new InputStreamReader(resp.body().byteStream(), "UTF-8"), 8192);
                int[] stats = streamLibraryPageInto(br, pageBooks, seenRestBook, seenRestRaw);
                com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "reconcile /profile/library_cards p=" + page
                        + " raw=" + stats[0] + " parsed=" + pageBooks.size());
                for (int i = 0; i < pageBooks.size(); i++) {
                    Book b = pageBooks.get(i);
                    if (b == null || b.getUuid() == null || b.getUuid().isEmpty()) continue;
                    if (snapshotUuidsOut != null) snapshotUuidsOut.add(b.getUuid());
                    if (db.applyRemoteLibraryCardWithConflictRulesTracked(b, false)) {
                        appliedCounter.incrementAndGet();
                    }
                }
                if (stats[0] == 0 || (stats[1] == 0 && stats[3] == 0)) {
                    restCardsComplete = true;
                    break;
                }
            } catch (Throwable ignored) {
                break;
            } finally {
                if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
            }
        }

        // 2. REST /audio_cards -> сначала забираем авторитетные state="listening"/accessed_at/progress и заполняем checkedAudioUuids
        java.util.Set<String> checkedAudioUuids = new java.util.HashSet<>();
        int[] detailFetchCount = new int[]{0};
        final int detailFetchLimit = 80;
        appliedCounter.addAndGet(syncAudioCardsDeltaSync(db, snapshotUuidsOut, checkedAudioUuids, true));

        // 3. GraphQL UserLibraryCards (TextBook + TextSerial + AudioBook с витрины «Мои книги»)
        String cursor = "";
        int gqlV2CardsSeen = 0;
        for (int pass = 0; pass < 60; pass++) {
            if (!isEpochActive(epoch)) break;
            try {
                JSONObject reqBody = GraphQLQueries.buildUserLibraryCardsBody(cursor, null, "UPDATED_AT", 50);
                String respStr = executeGraphQLWithFallbackSync(reqBody);
                if (respStr == null || !respStr.trim().startsWith("{")) break;
                if (containsGraphQlTokenExpired(respStr)) {
                    checkAuthExpired(401, respStr, epoch);
                    break;
                }
                JSONObject root = new JSONObject(respStr.trim());
                JSONArray errs = root.optJSONArray("errors");
                if (errs != null && errs.length() > 0) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "reconcile UserLibraryCards GQL errs=" + errs.toString());
                    break;
                }
                JSONObject data = root.optJSONObject("data");
                JSONObject user = data != null ? data.optJSONObject("user") : null;
                JSONObject lib = user != null ? user.optJSONObject("library") : null;
                JSONObject cardsObj = lib != null ? lib.optJSONObject("libraryCards") : null;
                if (cardsObj == null) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "reconcile UserLibraryCards cardsObj=null");
                    break;
                }
                JSONArray pageArr = cardsObj.optJSONArray("page");
                com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "reconcile UserLibraryCards pass=" + pass
                        + " count=" + cardsObj.optInt("count", -1)
                        + " pageLen=" + (pageArr != null ? pageArr.length() : -1));
                if (pageArr == null || pageArr.length() == 0) {
                    gqlCardsComplete = true;
                    break;
                }
                for (int i = 0; i < pageArr.length(); i++) {
                    JSONObject card = pageArr.optJSONObject(i);
                    if (card == null) continue;
                    gqlV2CardsSeen++;
                    String cardUuid = optCleanString(card, "uuid");
                    String status = optCleanString(card, "status").toUpperCase(Locale.US);
                    boolean isFinished = card.optBoolean("isFinished", false);
                    double cardPct = normalizeGraphQlProgressPercent(card.optDouble("progress", 0.0), isFinished);
                    long updatedMs = ServerTimeClock.parseIso8601ToEpochMs(optCleanString(card, "updatedAt"));
                    JSONArray items = card.optJSONArray("items");
                    if (items == null) continue;
                    for (int j = 0; j < items.length(); j++) {
                        JSONObject item = items.optJSONObject(j);
                        if (item == null) continue;
                        String tn = item.optString("__typename", "");
                        if ("AudioBook".equals(tn)) {
                            JSONObject bObj = item.optJSONObject("book");
                            String abUuid = bObj != null ? optCleanString(bObj, "uuid") : "";
                            if (!abUuid.isEmpty() && checkedAudioUuids.add(abUuid)) {
                                String audioShelf = (isFinished || "FINISHED".equals(status)) ? "done"
                                        : ("IN_PROGRESS".equals(status) ? "reading" : "to_read");
                                int resCount = applyLinkedAudioBookToTextStoreSync(
                                        db, abUuid, null, audioShelf, cardPct, updatedMs,
                                        snapshotUuidsOut, detailFetchCount, detailFetchLimit, null);
                                if (resCount > 0) appliedCounter.addAndGet(resCount);
                            }
                            continue;
                        }
                        if (!"TextBook".equals(tn) && !"TextSerial".equals(tn)) continue;
                        Book parsed = parseGraphQlTextBookSnippet(item);
                        if (parsed == null || parsed.getUuid() == null || parsed.getUuid().isEmpty()) continue;
                        if (!cardUuid.isEmpty()) parsed.setLibraryCardId(cardUuid);
                        if (updatedMs > 0L) parsed.setUpdatedAtMs(updatedMs);
                        if ("FINISHED".equals(status) || isFinished) {
                            parsed.setShelfType("done");
                            parsed.setPercent(100.0);
                        } else if ("IN_PROGRESS".equals(status)) {
                            parsed.setShelfType("reading");
                            if (cardPct > parsed.getPercent()) parsed.setPercent(cardPct);
                        } else if ("PENDING".equals(status)) {
                            parsed.setShelfType("to_read");
                        }
                        if (snapshotUuidsOut != null) snapshotUuidsOut.add(parsed.getUuid());
                        if (db.applyRemoteLibraryCardWithConflictRulesTracked(parsed, false)) {
                            appliedCounter.incrementAndGet();
                        }
                    }
                }
                String nextCursor = optCleanString(cardsObj, "cursor");
                if (nextCursor.isEmpty() || nextCursor.equals(cursor)) {
                    gqlCardsComplete = true;
                    break;
                }
                cursor = nextCursor;
            } catch (Throwable ignored) {
                break;
            }
        }

        // 3b. Рабочий fallback UserLibrary(OPENED, ALL), если сервер вернул пустой UserLibraryCards
        if (gqlV2CardsSeen == 0 && isEpochActive(epoch)) {
            String login = fetchProfileAndLoginSync(false);
            if (login == null || login.trim().isEmpty()) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "reconcile UserLibrary skipped: login unavailable");
                gqlCardsComplete = false;
            } else {
                boolean openedOk = reconcileUserLibraryByStateSync(
                        db, login, "OPENED", snapshotUuidsOut, checkedAudioUuids,
                        detailFetchCount, detailFetchLimit, appliedCounter);
                boolean allOk = reconcileUserLibraryByStateSync(
                        db, login, "ALL", snapshotUuidsOut, checkedAudioUuids,
                        detailFetchCount, detailFetchLimit, appliedCounter);
                gqlCardsComplete = openedOk && allOk;
            }
        }

        // 4. GraphQL GetContentsFromTimestamp(1970): добираем книги с progress.inLibrary=true, отсутствующие в REST
        String cftCursor = "";
        int cftAdded = 0;
        for (int pass = 0; pass < 30; pass++) {
            if (!isEpochActive(epoch) || detailFetchCount[0] >= detailFetchLimit) break;
            try {
                JSONObject cftReq = GraphQLQueries.buildGetContentsFromTimestampBody(cftCursor, "1970-01-01T00:00:00.000Z");
                String cftStr = executeGraphQLWithFallbackSync(cftReq);
                if (cftStr == null || !cftStr.trim().startsWith("{")) break;
                if (containsGraphQlTokenExpired(cftStr)) {
                    checkAuthExpired(401, cftStr, epoch);
                    break;
                }
                JSONObject cj = new JSONObject(cftStr.trim());
                JSONObject data = cj.optJSONObject("data");
                JSONObject cft = data != null ? data.optJSONObject("contentsFromTimestamp") : null;
                JSONArray cpage = cft != null ? cft.optJSONArray("page") : null;
                if (cpage == null || cpage.length() == 0) break;
                for (int i = 0; i < cpage.length(); i++) {
                    JSONObject it = cpage.optJSONObject(i);
                    if (it == null) continue;
                    JSONObject pr = it.optJSONObject("progress");
                    if (pr == null || !pr.optBoolean("inLibrary", false)) continue;
                    String tn = it.optString("__typename", "");
                    JSONObject bObj = it.optJSONObject("book");
                    String u = bObj != null ? optCleanString(bObj, "uuid") : "";
                    if (u.isEmpty()) continue;
                    if ("TextBook".equals(tn) || "TextSerial".equals(tn)) {
                        if (snapshotUuidsOut != null && snapshotUuidsOut.contains(u)) continue;
                        if (detailFetchCount[0] >= detailFetchLimit) break;
                        detailFetchCount[0]++;
                        BookLookupResult lr = fetchBookDetailsForRecoverySync(u);
                        Book tb = lr.book;
                        if (tb == null || tb.getUuid() == null || tb.getUuid().isEmpty()) continue;
                        JSONObject doc = "TextSerial".equals(tn)
                                ? (it.optJSONObject("currentEpisode") != null ? it.optJSONObject("currentEpisode").optJSONObject("document") : it.optJSONObject("document"))
                                : it.optJSONObject("document");
                        JSONObject curPos = doc != null ? doc.optJSONObject("currentPosition") : null;
                        long readAtMs = curPos != null ? ServerTimeClock.parseIso8601ToEpochMs(optCleanString(curPos, "readAt")) : 0L;
                        if (readAtMs > tb.getUpdatedAtMs()) tb.setUpdatedAtMs(readAtMs);
                        if (readAtMs > tb.getLastReadTimestamp()) tb.setLastReadTimestamp(readAtMs);
                        if (tb.getLibraryCardId() == null || tb.getLibraryCardId().isEmpty()) {
                            boolean fin = pr.optBoolean("finished", false);
                            double pct = normalizeGraphQlProgressPercent(pr.optDouble("progress", 0.0), fin);
                            if (fin) {
                                tb.setShelfType("done");
                                tb.setPercent(100.0);
                            } else if (pct > 0.0) {
                                tb.setShelfType("reading");
                                if (pct > tb.getPercent()) tb.setPercent(pct);
                            }
                        }
                        if (snapshotUuidsOut != null) snapshotUuidsOut.add(tb.getUuid());
                        if (db.applyRemoteLibraryCardWithConflictRulesTracked(tb, false)) {
                            appliedCounter.incrementAndGet();
                            cftAdded++;
                        }
                    } else if ("AudioBook".equals(tn) && checkedAudioUuids.add(u) && detailFetchCount[0] < detailFetchLimit) {
                        boolean fin = pr.optBoolean("finished", false);
                        double audioPct = normalizeGraphQlProgressPercent(pr.optDouble("progress", 0.0), fin);
                        JSONObject doc = it.optJSONObject("document");
                        JSONObject curPos = doc != null ? doc.optJSONObject("currentPosition") : null;
                        long listenedAtMs = curPos != null ? ServerTimeClock.parseIso8601ToEpochMs(optCleanString(curPos, "listenedAt")) : 0L;
                        String audioShelf = fin ? "done" : (audioPct > 0.01 ? "reading" : "to_read");
                        int resCount = applyLinkedAudioBookToTextStoreSync(
                                db, u, null, audioShelf, audioPct, listenedAtMs,
                                snapshotUuidsOut, detailFetchCount, detailFetchLimit, null);
                        if (resCount > 0) {
                            appliedCounter.addAndGet(resCount);
                            cftAdded += resCount;
                        }
                    }
                }
                String nextC = optCleanString(cft, "cursor");
                if (nextC.isEmpty() || nextC.equals(cftCursor)) break;
                cftCursor = nextC;
            } catch (Throwable ignored) {
                break;
            }
        }
        com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "reconcile CFT1970 added=" + cftAdded);
        if (cleanOut != null && cleanOut.length > 0) {
            cleanOut[0] = restCardsComplete && gqlCardsComplete && isEpochActive(epoch);
        }
        return appliedCounter.get();
    }

    /**
     * Отправка одной локальной pending-карточки по правилам v6.89:
     * DELETE (+404=успех) -> POST (+422 самолечение через GET /books/{uuid}) -> PUT + 3-way merge.
     */
    public boolean pushLibraryCardMutationSync(Book oldLocal, com.onyx.yandexbooks.core.sync.SyncLibraryStore db) {
        if (oldLocal == null || oldLocal.getUuid() == null || db == null) return false;
        long epoch = currentAuthEpoch();
        String bookUuid = oldLocal.getUuid();
        if ("removed".equals(oldLocal.getShelfType())) {
            String delCardId = oldLocal.getLibraryCardId();
            if ((delCardId == null || delCardId.isEmpty() || delCardId.equals(bookUuid)) && oldLocal.getChangesCount() > 0L) {
                BookLookupResult lookup = fetchBookDetailsForRecoverySync(bookUuid);
                if (lookup.book != null && lookup.book.getLibraryCardId() != null && !lookup.book.getLibraryCardId().isEmpty()) {
                    delCardId = lookup.book.getLibraryCardId();
                } else {
                    String foundCardId = findLibraryCardUuidForBookSync(bookUuid);
                    if (foundCardId != null && !foundCardId.isEmpty()) {
                        delCardId = foundCardId;
                    }
                }
            }
            if (delCardId == null || delCardId.isEmpty() || delCardId.equals(bookUuid)) {
                db.deleteBookIfStillRemoved(bookUuid);
                return true;
            }
            Response delResp = null;
            try {
                Request delReq = createAuthRequestBuilder(BASE_URL + "/profile/library_cards/" + delCardId)
                        .delete().build();
                delResp = httpClient.newCall(delReq).execute();
                if (!isEpochActive(epoch)) return false;
                int code = delResp.code();
                if (code == 401) { checkAuthExpired(code, null, epoch); return false; }
                if (delResp.isSuccessful() || code == 404) {
                    db.deleteBookIfStillRemoved(bookUuid);
                    return true;
                }
                return false;
            } catch (Exception e) {
                return false;
            } finally {
                if (delResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(delResp);
            }
        }

        String apiState = "reading";
        if ("done".equals(oldLocal.getShelfType())) apiState = "finished";
        else if ("to_read".equals(oldLocal.getShelfType())) apiState = "pending";
        else if ("user_books".equals(oldLocal.getShelfType()) && oldLocal.getPercent() <= 0.01) apiState = "pending";

        String cardId = oldLocal.getLibraryCardId();
        boolean isCreate = (cardId == null || cardId.isEmpty() || cardId.equals(bookUuid));
        com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG,
                "pushCard start book=" + bookUuid + " target=" + apiState + " card=" + (isCreate ? "<create>" : cardId));
        if (isCreate) {
            Response postResp = null;
            try {
                JSONObject postBody = new JSONObject();
                postBody.put("book_uuid", bookUuid);
                postBody.put("state", apiState);
                JSONObject lcObj = new JSONObject();
                lcObj.put("state", apiState);
                double initPct = "finished".equals(apiState) ? 100.0 : ("pending".equals(apiState) ? 0.0 : oldLocal.getPercent());
                lcObj.put("progress", Math.round(initPct * 100.0) / 10000.0);
                postBody.put("lc", lcObj);
                Request req = createAuthRequestBuilder(BASE_URL + "/profile/library_cards")
                        .post(RequestBody.create(JSON_MEDIA_TYPE, postBody.toString())).build();
                postResp = httpClient.newCall(req).execute();
                if (!isEpochActive(epoch)) return false;
                int code = postResp.code();
                if (code == 401) { checkAuthExpired(code, null, epoch); return false; }
                String body = postResp.body() != null ? postResp.body().string() : "";
                if (postResp.isSuccessful()) {
                    Book remoteCard = parseServerCardResponse(body, bookUuid);
                    String newCardId = (remoteCard != null) ? remoteCard.getLibraryCardId() : "";
                    if ((newCardId == null || newCardId.isEmpty() || newCardId.equals(bookUuid))
                            && !"pending".equals(apiState)) {
                        newCardId = findLibraryCardUuidForBookSync(bookUuid);
                    }
                    boolean stateMatched = (remoteCard != null)
                            && (oldLocal.getShelfType() == null || oldLocal.getShelfType().equals(remoteCard.getShelfType())
                                || "user_books".equals(oldLocal.getShelfType()))
                            && (body.trim().isEmpty() || isCardStateMatchingResponse(body, apiState));
                    boolean needsPutUpdate = !stateMatched
                            && newCardId != null && !newCardId.isEmpty() && !newCardId.equals(bookUuid);
                    if (needsPutUpdate) {
                        oldLocal.setLibraryCardId(newCardId);
                        db.updateBookCardId(bookUuid, newCardId);
                        cardId = newCardId;
                        isCreate = false;
                    } else if (stateMatched || body.trim().isEmpty()) {
                        db.applyPushResponseWith3WayMerge(oldLocal, remoteCard);
                        com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "pushCard POST ok book=" + bookUuid + " target=" + apiState);
                        return true;
                    } else {
                        com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "pushCard POST unconfirmed book=" + bookUuid + " target=" + apiState);
                        return false;
                    }
                } else if (code == 422) {
                    BookLookupResult lookup = fetchBookDetailsForRecoverySync(bookUuid);
                    if (lookup.httpCode == 404) {
                        db.deleteBookSafely(bookUuid);
                        return true;
                    }
                    String recoveredCardId = (lookup.book != null) ? lookup.book.getLibraryCardId() : null;
                    if (recoveredCardId == null || recoveredCardId.isEmpty()) {
                        recoveredCardId = findLibraryCardUuidForBookSync(bookUuid);
                    }
                    if (recoveredCardId != null && !recoveredCardId.isEmpty()) {
                        oldLocal.setLibraryCardId(recoveredCardId);
                        db.updateBookCardId(bookUuid, recoveredCardId);
                        cardId = recoveredCardId;
                        isCreate = false;
                    } else {
                        com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "pushCard POST 422 unrecovered book=" + bookUuid);
                        return false;
                    }
                } else {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "pushCard POST HTTP " + code + " book=" + bookUuid);
                    return false;
                }
            } catch (Exception e) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "pushCard POST ex book=" + bookUuid + ": " + e.getMessage());
                return false;
            } finally {
                if (postResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(postResp);
            }
        }

        if (!isCreate && cardId != null && !cardId.isEmpty()) {
            double pctParam = "finished".equals(apiState) ? 100.0 : ("pending".equals(apiState) ? 0.0 : oldLocal.getPercent());
            String cfiParam = ("finished".equals(apiState) || "pending".equals(apiState)) ? null : oldLocal.getCfi();
            JSONObject putBody = buildLcPutPayload(apiState, pctParam, cfiParam, ServerTimeClock.getInstance().calibratedNowMs());
            for (int attempt = 0; attempt < 2; attempt++) {
                CardMutationOutcome outcome = executeCardMutationWithRecoverySync(
                        bookUuid, cardId, apiState, putBody, epoch, true, false);
                if (outcome.authExpired || !isEpochActive(epoch)) {
                    return false;
                }
                if (outcome.lastHttpCode == 404 && !outcome.anyHttpSuccess) {
                    BookLookupResult lookup = fetchBookDetailsForRecoverySync(bookUuid);
                    if (lookup.httpCode == 404 || (lookup.httpCode == 200 && (lookup.book == null
                            || lookup.book.getLibraryCardId() == null || lookup.book.getLibraryCardId().isEmpty()))) {
                        db.deleteBookSafely(bookUuid);
                        return true;
                    }
                    if (lookup.httpCode == 200 && lookup.book != null
                            && !cardId.equals(lookup.book.getLibraryCardId()) && attempt == 0) {
                        cardId = lookup.book.getLibraryCardId();
                        oldLocal.setLibraryCardId(cardId);
                        db.updateBookCardId(bookUuid, cardId);
                        continue;
                    }
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "pushCard 404 book=" + bookUuid);
                    return false;
                }
                if (outcome.stateConfirmed) {
                    if (outcome.finalCardId != null && !outcome.finalCardId.isEmpty() && !outcome.finalCardId.equals(cardId)) {
                        oldLocal.setLibraryCardId(outcome.finalCardId);
                        db.updateBookCardId(bookUuid, outcome.finalCardId);
                    }
                    Book remoteCard = parseServerCardResponse(outcome.finalBody, bookUuid);
                    db.applyPushResponseWith3WayMerge(oldLocal, remoteCard);
                    com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG,
                            "pushCard ok book=" + bookUuid + " target=" + apiState + " code=" + outcome.lastHttpCode);
                    return true;
                }
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG,
                        "pushCard failed book=" + bookUuid + " target=" + apiState
                                + " code=" + outcome.lastHttpCode + " httpOk=" + outcome.anyHttpSuccess);
                return false;
            }
        }
        return false;
    }

    private Book parseServerCardResponse(String body, String fallbackBookUuid) {
        try {
            if (body == null || body.trim().isEmpty()) return null;
            JSONObject json = new JSONObject(body.trim());
            JSONObject lc = json.optJSONObject("library_card");
            if (lc == null) lc = json;
            Book parsed = parseBookFromCard(lc);
            if (parsed == null) {
                parsed = new Book();
                parsed.setUuid(fallbackBookUuid);
                String cid = extractLibraryCardId(lc, lc.optJSONObject("book"), fallbackBookUuid);
                if (!cid.isEmpty()) parsed.setLibraryCardId(cid);
                long cc = lc.optLong("changes_count", 0L);
                if (cc > 0L) parsed.setChangesCount(cc);
                long upd = extractFieldTimestampMs(lc, "updated_at");
                if (upd > 0L) parsed.setUpdatedAtMs(upd);
            }
            return parsed;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Отправка пачки записей из books_reading (до 100 шт.) через whitelisted GraphQL ProgressUpdated.
     */
    public GqlBatchResult executeProgressUpdatedBatchSync(List<DatabaseHelper.ReadingOutboxRow> batch) {
        GqlBatchResult res = new GqlBatchResult();
        if (batch == null || batch.isEmpty()) {
            res.confirmed = true;
            return res;
        }
        long epoch = currentAuthEpoch();
        DatabaseHelper appDb = null;
        try {
            YandexBooksApp app = YandexBooksApp.getInstance();
            if (app != null) appDb = DatabaseHelper.getInstance(app);
        } catch (Throwable ignored) {}
        try {
            JSONArray progArr = new JSONArray();
            java.util.Map<String, String> resolvedDocCache = new java.util.HashMap<>();
            for (int i = 0; i < batch.size(); i++) {
                if (!isEpochActive(epoch)) return res;
                DatabaseHelper.ReadingOutboxRow row = batch.get(i);
                if (row == null || row.bookUuid == null || row.bookUuid.isEmpty()) continue;
                String docUuid = row.documentUuid;
                if (docUuid == null || docUuid.isEmpty() || docUuid.equals(row.bookUuid)) {
                    if (resolvedDocCache.containsKey(row.bookUuid)) {
                        docUuid = resolvedDocCache.get(row.bookUuid);
                    } else {
                        String fetchedDoc = fetchDocumentUuidSync(row.bookUuid);
                        if (fetchedDoc != null && !fetchedDoc.isEmpty() && !fetchedDoc.equals(row.bookUuid)) {
                            docUuid = fetchedDoc;
                            row.documentUuid = fetchedDoc;
                            if (appDb != null) appDb.updateBookDocumentUuid(row.bookUuid, fetchedDoc);
                        } else {
                            docUuid = "";
                        }
                        resolvedDocCache.put(row.bookUuid, docUuid);
                    }
                }
                JSONObject item = new JSONObject();
                item.put("uuid", row.bookUuid);
                if (docUuid != null && !docUuid.isEmpty() && !docUuid.equals(row.bookUuid)) {
                    item.put("documentUuid", docUuid);
                } else {
                    item.put("documentUuid", "");
                }
                JSONObject cfiObj = new JSONObject();
                String cleanStart = stripEpubCfiWrapper(row.cfiStart);
                String cleanEnd = stripEpubCfiWrapper(row.cfiEnd);
                if (cleanEnd == null || cleanEnd.isEmpty()) cleanEnd = cleanStart;
                cfiObj.put("start", cleanStart);
                cfiObj.put("end", cleanEnd);
                item.put("cfi", cfiObj);
                item.put("consumptionType", (row.consumptionType != null && !row.consumptionType.isEmpty()) ? row.consumptionType : "CONSUMPTION");
                String tzId = (row.timezoneId != null && !row.timezoneId.isEmpty()) ? row.timezoneId : TimeZone.getDefault().getID();
                item.put("readAt", ServerTimeClock.formatIso8601WithOffset(row.readAtMs, TimeZone.getTimeZone(tzId)));
                item.put("timezoneId", tzId);
                item.put("timespent", Math.max(0L, Math.min(row.timespentMs, 1_800_000L)));
                if (row.sessionId != null && !row.sessionId.isEmpty()) {
                    item.put("sessionId", row.sessionId);
                }
                progArr.put(item);
            }
            if (progArr.length() == 0) {
                res.confirmed = true;
                return res;
            }
            JSONObject gqlBody = GraphQLQueries.buildProgressUpdatedBody(progArr);
            String payloadJson = gqlBody.toString();
            String[] endpoints = new String[]{PRIMARY_GRAPHQL_URL, GRAPHQL_URL};
            boolean sawNetworkError = false;
            boolean sawServerError = false;
            boolean sawClientRejected = false;
            for (int epIdx = 0; epIdx < endpoints.length; epIdx++) {
                Response resp = null;
                try {
                    Request req = createGraphQLRequestBuilder(endpoints[epIdx])
                            .post(RequestBody.create(JSON_MEDIA_TYPE, payloadJson)).build();
                    resp = httpClient.newCall(req).execute();
                    res.httpCode = resp.code();
                    if (res.httpCode == 401) {
                        res.tokenExpired = true;
                        res.isNetworkError = false;
                        res.isServerOrGqlError = false;
                        res.isClientRejected = false;
                        checkAuthExpired(res.httpCode, null, epoch);
                        return res;
                    }
                    String bodyStr = resp.body() != null ? resp.body().string() : "";
                    if (containsGraphQlTokenExpired(bodyStr)) {
                        res.tokenExpired = true;
                        res.isNetworkError = false;
                        res.isServerOrGqlError = false;
                        res.isClientRejected = false;
                        checkAuthExpired(res.httpCode, bodyStr, epoch);
                        return res;
                    }
                    if (res.httpCode >= 500 && res.httpCode < 600) {
                        sawServerError = true;
                        continue;
                    }
                    if (res.httpCode >= 400 && res.httpCode < 500) {
                        if (res.httpCode == 403 || res.httpCode == 429 || res.httpCode == 408 || res.httpCode == 404) {
                            sawServerError = true;
                            continue;
                        }
                        if (epIdx == 0) {
                            // 400/422 на основном GraphQL-шлюзе — клиентский отказ формата, не уходим на fallback books.yandex.ru
                            res.isClientRejected = true;
                            return res;
                        }
                        if (!sawNetworkError) {
                            sawClientRejected = true;
                        } else {
                            sawServerError = true;
                        }
                        continue;
                    }
                    String trimmed = bodyStr != null ? bodyStr.trim() : "";
                    if (resp.isSuccessful() && trimmed.startsWith("{")) {
                        JSONObject rj = new JSONObject(trimmed);
                        JSONArray errs = rj.optJSONArray("errors");
                        if (errs != null && errs.length() > 0) {
                            if (isGraphQlClientValidationError(errs)) {
                                res.isClientRejected = true;
                                return res;
                            }
                            sawServerError = true;
                            continue;
                        }
                        JSONObject data = rj.optJSONObject("data");
                        if (data != null && data.has("progressUpdated")) {
                            if (data.isNull("progressUpdated")) {
                                res.confirmed = true;
                                return res;
                            }
                            JSONObject pu = data.optJSONObject("progressUpdated");
                            if (pu != null && (!pu.has("value") || pu.isNull("value") || pu.optBoolean("value", false))) {
                                res.confirmed = true;
                                return res;
                            }
                        }
                    }
                    if (!(epIdx > 0 && sawNetworkError && trimmed.startsWith("<"))) {
                        sawServerError = true;
                    }
                } catch (IOException ioe) {
                    sawNetworkError = true;
                } catch (Exception e) {
                    sawServerError = true;
                } finally {
                    if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
                }
            }
            if (sawNetworkError && !sawServerError && !sawClientRejected) {
                res.isNetworkError = true;
            } else if (sawClientRejected && !sawServerError) {
                res.isClientRejected = true;
            } else if (sawServerError) {
                res.isServerOrGqlError = true;
            } else if (sawNetworkError) {
                res.isNetworkError = true;
            } else {
                res.isServerOrGqlError = true;
            }
            return res;
        } catch (Exception e) {
            res.isServerOrGqlError = true;
            return res;
        }
    }

    /**
     * Загрузка всех обновлённых позиций чтения с сервера через GetContentsFromTimestamp (курсор Start -> End).
     */
    public boolean pullContentsFromTimestampSync(com.onyx.yandexbooks.core.sync.SyncLibraryStore db) {
        return pullContentsFromTimestampSync(db, null);
    }

    public boolean pullContentsFromTimestampSync(com.onyx.yandexbooks.core.sync.SyncLibraryStore db, java.util.concurrent.atomic.AtomicInteger appliedCountOut) {
        if (db == null) return false;
        long epoch = currentAuthEpoch();
        String fromTs = db.getSyncMeta("gql_last_v3_progress_ts", "1970-01-01T00:00:00.000Z");
        String cursor = "";
        String lastServerTs = null;
        boolean reachedEnd = false;
        int applied = 0;
        for (int pageIdx = 0; pageIdx < 100; pageIdx++) {
            if (!isEpochActive(epoch)) return false;
            try {
                JSONObject body = GraphQLQueries.buildGetContentsFromTimestampBody(cursor, fromTs);
                String respStr = executeGraphQLWithFallbackSync(body);
                if (respStr == null || respStr.trim().isEmpty()) return false;
                JSONObject root = new JSONObject(respStr.trim());
                if (containsGraphQlTokenExpired(respStr)) return false;
                JSONArray errs = root.optJSONArray("errors");
                if (errs != null && errs.length() > 0) return false;
                JSONObject data = root.optJSONObject("data");
                JSONObject cft = data != null ? data.optJSONObject("contentsFromTimestamp") : null;
                if (cft == null) return false;
                String serverTs = optCleanString(cft, "lastSyncServerTimestamp");
                if (!serverTs.isEmpty()) {
                    lastServerTs = serverTs;
                }
                JSONArray pageArr = cft.optJSONArray("page");
                if (pageArr != null) {
                    for (int i = 0; i < pageArr.length(); i++) {
                        JSONObject item = pageArr.optJSONObject(i);
                        if (item == null) continue;
                        String tn = item.optString("__typename", "");
                        if (!"TextBook".equals(tn) && !"TextSerial".equals(tn)) continue;
                        JSONObject bk = item.optJSONObject("book");
                        if (bk == null) continue;
                        String bu = optCleanString(bk, "uuid");
                        if (bu.isEmpty()) continue;
                        JSONObject doc = null;
                        if ("TextSerial".equals(tn)) {
                            JSONObject ep = item.optJSONObject("currentEpisode");
                            doc = (ep != null) ? ep.optJSONObject("document") : item.optJSONObject("document");
                        } else {
                            doc = item.optJSONObject("document");
                        }
                        String docUuid = doc != null ? optCleanString(doc, "uuid") : "";
                        JSONObject curPos = doc != null ? doc.optJSONObject("currentPosition") : null;
                        JSONObject cfiObj = curPos != null ? curPos.optJSONObject("cfi") : null;
                        String cfiStart = cfiObj != null ? optCleanString(cfiObj, "start") : "";
                        String cfiEnd = cfiObj != null ? optCleanString(cfiObj, "end") : "";
                        long readAtMs = curPos != null ? ServerTimeClock.parseIso8601ToEpochMs(optCleanString(curPos, "readAt")) : 0L;
                        JSONObject prog = item.optJSONObject("progress");
                        double pValRaw = prog != null ? prog.optDouble("progress", 0.0) : 0.0;
                        boolean inLib = prog != null && prog.optBoolean("inLibrary", false);
                        boolean finished = prog != null && prog.optBoolean("finished", false);
                        double pPct = normalizeGraphQlProgressPercent(pValRaw, finished);
                        if (!cfiStart.isEmpty() || pPct > 0.0 || finished) {
                            if (db.applyRemoteProgressV3(bu, docUuid, cfiStart, cfiEnd, pPct, readAtMs, "REMOTE_GQL", inLib, finished)) {
                                applied++;
                            }
                        }
                    }
                }
                String nextCursor = optCleanString(cft, "cursor");
                if (nextCursor.isEmpty() || nextCursor.equals(cursor) || pageArr == null || pageArr.length() == 0) {
                    reachedEnd = true;
                    break;
                }
                cursor = nextCursor;
            } catch (Exception e) {
                return false;
            }
        }
        if (!reachedEnd || !isEpochActive(epoch)) {
            return false;
        }
        if (lastServerTs != null && !lastServerTs.isEmpty()) {
            db.setSyncMeta("gql_last_v3_progress_ts", lastServerTs);
        }
        if (appliedCountOut != null) {
            appliedCountOut.set(applied);
        }
        return true;
    }

    /**
     * Точечная сверка текущей позиции одной книги с жёстким таймаутом 3 секунды (TextBookCurrentProgress).
     */
    public ReadingProgress fetchBookCurrentProgressQuickSync(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return null;
        long epoch = currentAuthEpoch();
        Response resp = null;
        try {
            JSONObject body = GraphQLQueries.buildTextBookCurrentProgressBody(bookUuid);
            Request req = createGraphQLRequestBuilder(PRIMARY_GRAPHQL_URL)
                    .tag("qp:" + bookUuid)
                    .post(RequestBody.create(JSON_MEDIA_TYPE, body.toString())).build();
            resp = quickProgressHttpClient.newCall(req).execute();
            if (!isEpochActive(epoch)) return null;
            int code = resp.code();
            if (code == 401) { checkAuthExpired(code, null, epoch); return null; }
            if (!resp.isSuccessful() || resp.body() == null) return null;
            String respStr = resp.body().string();
            if (!isEpochActive(epoch)) return null;
            if (containsGraphQlTokenExpired(respStr)) { checkAuthExpired(code, respStr, epoch); return null; }
            JSONObject root = new JSONObject(respStr.trim());
            JSONObject data = root.optJSONObject("data");
            JSONObject tb = data != null ? data.optJSONObject("textBook") : null;
            if (tb == null) return null;
            JSONObject doc = tb.optJSONObject("document");
            String docUuid = doc != null ? optCleanString(doc, "uuid") : "";
            JSONObject curPos = doc != null ? doc.optJSONObject("currentPosition") : null;
            JSONObject cfiObj = curPos != null ? curPos.optJSONObject("cfi") : null;
            String cfiStart = cfiObj != null ? optCleanString(cfiObj, "start") : "";
            long readAtMs = curPos != null ? ServerTimeClock.parseIso8601ToEpochMs(optCleanString(curPos, "readAt")) : 0L;
            JSONObject prog = tb.optJSONObject("progress");
            double pValRaw = prog != null ? prog.optDouble("progress", 0.0) : 0.0;
            boolean finished = prog != null && prog.optBoolean("finished", false);
            double pVal = normalizeGraphQlProgressPercent(pValRaw, finished);
            CfiPosition parsedPos = parseCfiPosition(cfiStart);
            ReadingProgress rp = new ReadingProgress(bookUuid, pVal, parsedPos.chapterIndex, parsedPos.paragraphIndex, 0, readAtMs);
            rp.setCfi(cfiStart);
            rp.setDocumentUuid(docUuid);
            rp.setSyncedWithServer(true);
            return rp;
        } catch (Exception ignored) {
            return null;
        } finally {
            if (resp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(resp);
        }
    }

    private boolean fetchSeriesPartsGraphQlSync(String seriesUuid, SeriesDetails details, java.util.Set<String> seenBookUuids) {
        if (seriesUuid == null || details == null) return false;
        long epoch = currentAuthEpoch();
        String cursor = "";
        int startIdx = details.parts.size();
        List<Book> addedParts = new ArrayList<>();
        List<Integer> rawPositions = new ArrayList<>();
        boolean hasZeroRawPosition = false;
        boolean reachedEnd = false;
        for (int pageIdx = 0; pageIdx < 20; pageIdx++) {
            if (!isEpochActive(epoch)) break;
            try {
                JSONObject reqBody = GraphQLQueries.buildSeriesPartsBody(seriesUuid, cursor, 50);
                String respStr = executeGraphQLWithFallbackSync(reqBody);
                if (respStr == null || respStr.trim().isEmpty()) break;
                JSONObject root = new JSONObject(respStr.trim());
                JSONArray errs = root.optJSONArray("errors");
                if (errs != null && errs.length() > 0) break;
                JSONObject data = root.optJSONObject("data");
                JSONObject series = data != null ? data.optJSONObject("series") : null;
                JSONObject items = series != null ? series.optJSONObject("items") : null;
                JSONArray pageArr = items != null ? items.optJSONArray("page") : null;
                if (pageArr == null) break;
                for (int i = 0; i < pageArr.length(); i++) {
                    JSONObject entry = pageArr.optJSONObject(i);
                    if (entry == null) continue;
                    int rawPos = entry.has("position") && !entry.isNull("position") ? entry.optInt("position", -1) : -1;
                    if (rawPos == 0) hasZeroRawPosition = true;
                    JSONObject item = entry.optJSONObject("item");
                    String tn = item != null ? item.optString("__typename", "") : "";
                    if (!"TextBook".equals(tn) && !"TextSerial".equals(tn)) continue;
                    Book parsed = parseGraphQlTextBookSnippet(item);
                    if (parsed == null || parsed.getUuid() == null || !seenBookUuids.add(parsed.getUuid())) continue;
                    parsed.setSeriesUuid(seriesUuid);
                    parsed.setSeriesTitle(details.title);
                    if (details.partsCount > 0) parsed.setSeriesTotal(details.partsCount);
                    addedParts.add(parsed);
                    rawPositions.add(rawPos);
                }
                String nextCursor = optCleanString(items, "cursor");
                if (nextCursor.isEmpty() || nextCursor.equals(cursor) || pageArr.length() == 0) {
                    reachedEnd = true;
                    break;
                }
                cursor = nextCursor;
            } catch (Exception ignored) {
                break;
            }
        }
        if (!reachedEnd || addedParts.isEmpty()) {
            for (Book b : addedParts) {
                seenBookUuids.remove(b.getUuid());
            }
            while (details.parts.size() > startIdx) {
                details.parts.remove(details.parts.size() - 1);
            }
            return false;
        }
        boolean zeroBased = hasZeroRawPosition || rawPositions.contains(0);
        for (int i = 0; i < addedParts.size(); i++) {
            Book b = addedParts.get(i);
            int p = rawPositions.get(i);
            int order = (p >= 0) ? (zeroBased ? (p + 1) : (p == 0 ? (i + 1) : p)) : (i + 1);
            b.setSeriesOrder(order);
            b.setSeriesOrderLabel(String.valueOf(order));
            details.parts.add(b);
        }
        return true;
    }

    private Book parseGraphQlTextBookSnippet(JSONObject item) {
        if (item == null) return null;
        JSONObject bk = item.optJSONObject("book");
        if (bk == null) return null;
        String uuid = bk.optString("uuid", "").trim();
        if (uuid.isEmpty()) return null;
        Book b = new Book();
        b.setUuid(uuid);
        b.setTitle(bk.optString("name", "Без названия"));
        JSONObject cover = bk.optJSONObject("cover");
        if (cover != null) {
            String cu = cover.optString("url", "");
            if (!cu.isEmpty() && !"null".equalsIgnoreCase(cu)) b.setCoverUrl(cu);
        }
        JSONArray authorsArr = bk.optJSONArray("authors");
        b.setAuthor(joinGraphqlPersonNames(authorsArr));
        if (authorsArr != null && authorsArr.length() > 0) {
            StringBuilder au = new StringBuilder();
            for (int i = 0; i < authorsArr.length(); i++) {
                JSONObject a = authorsArr.optJSONObject(i);
                String aid = a != null ? a.optString("uuid", "").trim() : "";
                if (!aid.isEmpty()) {
                    if (au.length() > 0) au.append(',');
                    au.append(aid);
                }
            }
            b.setAuthorUuids(au.toString());
        }
        JSONObject prog = item.optJSONObject("progress");
        if (prog != null) {
            boolean finished = prog.optBoolean("finished", false);
            boolean inLib = prog.optBoolean("inLibrary", false);
            double pct = normalizeGraphQlProgressPercent(prog.optDouble("progress", 0.0), finished);
            b.setPercent(pct);
            if (finished) {
                b.setShelfType("done");
                b.setPercent(100.0);
            } else if (pct > 0.01) {
                b.setShelfType("reading");
            } else if (inLib) {
                b.setShelfType("to_read");
            } else {
                b.setShelfType("series");
            }
        } else {
            b.setShelfType("series");
        }
        return b;
    }

    public List<DatabaseHelper.AuthorInfo> fetchFollowedAuthorsSync() {
        long epoch = currentAuthEpoch();
        List<DatabaseHelper.AuthorInfo> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        String cursor = "";
        boolean reachedEnd = false;
        for (int p = 0; p < 20; p++) {
            if (!isEpochActive(epoch)) return null;
            try {
                JSONObject body = GraphQLQueries.buildProfileSubscriptionsBody(cursor, 30);
                String respStr = executeGraphQLWithFallbackSync(body);
                if (respStr == null || respStr.trim().isEmpty()) return null;
                JSONObject root = new JSONObject(respStr.trim());
                JSONArray errs = root.optJSONArray("errors");
                if (errs != null && errs.length() > 0) return null;
                JSONObject data = root.optJSONObject("data");
                JSONObject profile = data != null ? data.optJSONObject("profile") : null;
                JSONObject subs = profile != null ? profile.optJSONObject("subscriptions") : null;
                if (subs == null) return null;
                JSONArray page = subs.optJSONArray("page");
                if (page != null) {
                    for (int i = 0; i < page.length(); i++) {
                        JSONObject person = page.optJSONObject(i);
                        if (person == null) continue;
                        String pu = optCleanString(person, "uuid");
                        if (pu.isEmpty() || !seen.add(pu)) continue;
                        DatabaseHelper.AuthorInfo ai = new DatabaseHelper.AuthorInfo();
                        ai.uuid = pu;
                        String pName = optCleanString(person, "name");
                        ai.name = pName.isEmpty() ? "Автор" : pName;
                        ai.worksCount = person.optInt("worksCount", 0);
                        JSONObject av = person.optJSONObject("avatar");
                        ai.avatarUrl = av != null ? optCleanString(av, "url") : "";
                        JSONArray rolesArr = person.optJSONArray("roles");
                        if (rolesArr != null && rolesArr.length() > 0) {
                            StringBuilder rb = new StringBuilder();
                            for (int r = 0; r < rolesArr.length(); r++) {
                                String role = rolesArr.optString(r, "").trim();
                                if (role.isEmpty() || "null".equalsIgnoreCase(role)) continue;
                                if (rb.length() > 0) rb.append(", ");
                                rb.append(role);
                            }
                            ai.roles = rb.toString();
                        }
                        JSONObject subObj = person.optJSONObject("subscription");
                        ai.muted = subObj != null && subObj.optBoolean("muted", false);
                        ai.updatedAtMs = System.currentTimeMillis();
                        out.add(ai);
                    }
                }
                String nextCursor = optCleanString(subs, "cursor");
                if (nextCursor.isEmpty() || nextCursor.equals(cursor) || page == null || page.length() == 0) {
                    reachedEnd = true;
                    break;
                }
                cursor = nextCursor;
            } catch (Exception ignored) {
                return null;
            }
        }
        return reachedEnd ? out : null;
    }

    public void getFollowedAuthors(final ApiCallback<List<DatabaseHelper.AuthorInfo>> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                List<DatabaseHelper.AuthorInfo> list = fetchFollowedAuthorsSync();
                if (!isEpochActive(requestEpoch)) return;
                if (list != null) {
                    postSuccessIfEpoch(callback, list, requestEpoch);
                } else {
                    postErrorIfEpoch(callback, "Не удалось загрузить подписки на авторов", requestEpoch);
                }
            }
        });
    }

    public void getAuthorDetails(final String authorUuid, final ApiCallback<AuthorDetails> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                if (authorUuid == null || authorUuid.trim().isEmpty()) {
                    postErrorIfEpoch(callback, "Не указан UUID автора", requestEpoch);
                    return;
                }
                AuthorDetails details = new AuthorDetails();
                details.uuid = authorUuid.trim();
                details.name = "Автор";
                boolean anyOk = false;
                java.util.Set<String> seenBooks = new java.util.HashSet<>();

                // 1. GraphQL PersonV2 с пагинацией по books.cursor
                String booksCursor = "";
                for (int pageIdx = 0; pageIdx < 10; pageIdx++) {
                    if (!isEpochActive(requestEpoch)) return;
                    try {
                        JSONObject reqBody = GraphQLQueries.buildPersonV2Body(details.uuid, booksCursor, 30);
                        String respStr = executeGraphQLWithFallbackSync(reqBody);
                        if (respStr == null || !respStr.trim().startsWith("{")) break;
                        JSONObject root = new JSONObject(respStr.trim());
                        JSONObject data = root.optJSONObject("data");
                        JSONObject person = data != null ? data.optJSONObject("person") : null;
                        if (person == null) break;
                        anyOk = true;
                        if (pageIdx == 0) {
                            String pName = optCleanString(person, "name");
                            if (!pName.isEmpty()) details.name = pName;
                            details.about = optCleanString(person, "about");
                            details.worksCount = person.optInt("worksCount", 0);
                            JSONObject av = person.optJSONObject("avatar");
                            if (av != null) details.avatarUrl = optCleanString(av, "url");
                            details.subscribed = (person.optJSONObject("subscription") != null);
                        }
                        JSONObject rels = person.optJSONObject("relations");
                        JSONObject authRel = rels != null ? rels.optJSONObject("author") : null;
                        JSONObject bConn = authRel != null ? authRel.optJSONObject("books") : null;
                        JSONArray pageArr = bConn != null ? bConn.optJSONArray("page") : null;
                        if (pageArr == null || pageArr.length() == 0) break;
                        int addedOnPage = 0;
                        for (int i = 0; i < pageArr.length(); i++) {
                            JSONObject it = pageArr.optJSONObject(i);
                            String tn = it != null ? it.optString("__typename", "") : "";
                            if (!"TextBook".equals(tn) && !"TextSerial".equals(tn)) continue;
                            Book bk = parseGraphQlTextBookSnippet(it);
                            if (bk != null && seenBooks.add(bk.getUuid())) {
                                bk.setShelfType("author");
                                details.books.add(bk);
                                addedOnPage++;
                            }
                        }
                        String nextCursor = optCleanString(bConn, "cursor");
                        if (nextCursor.isEmpty() || nextCursor.equals(booksCursor)) break;
                        booksCursor = nextCursor;
                    } catch (Exception ignored) {
                        break;
                    }
                }

                // 2. Серии автора (REST GET /authors/{uuid}/series?role=author)
                Response serResp = null;
                try {
                    String sUrl = BASE_URL + "/authors/" + details.uuid + "/series?role=author&page=1&per_page=30";
                    serResp = httpClient.newCall(createAuthRequestBuilder(sUrl).get().build()).execute();
                    if (serResp.code() == 401) {
                        checkAuthExpired(401, null, requestEpoch);
                    } else if (serResp.isSuccessful() && serResp.body() != null) {
                        JSONArray sArr = new JSONObject(serResp.body().string()).optJSONArray("series");
                        if (sArr != null) {
                            for (int i = 0; i < sArr.length(); i++) {
                                SeriesDetails sd = parseSeriesObject(sArr.optJSONObject(i));
                                if (sd != null) details.seriesList.add(sd);
                            }
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (serResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(serResp);
                }

                // 3. Fallback на REST /authors/{uuid}/grouped_works если GraphQL книг не вернул
                if (details.books.isEmpty()) {
                    Response gwResp = null;
                    try {
                        String gwUrl = BASE_URL + "/authors/" + details.uuid + "/grouped_works?per_page=30";
                        gwResp = httpClient.newCall(createAuthRequestBuilder(gwUrl).get().build()).execute();
                        if (gwResp.code() == 401) {
                            checkAuthExpired(401, null, requestEpoch);
                        } else if (gwResp.isSuccessful() && gwResp.body() != null) {
                            anyOk = true;
                            JSONArray arr = new JSONObject(gwResp.body().string()).optJSONArray("grouped_works");
                            if (arr != null) {
                                for (int i = 0; i < arr.length(); i++) {
                                    JSONObject gw = arr.optJSONObject(i);
                                    if (gw == null) continue;
                                    if (isNonTextOrAudioBookCard(gw, gw, false)) continue;
                                    JSONObject bkObj = gw.optJSONObject("text_book");
                                    if (bkObj == null) bkObj = gw.optJSONObject("book");
                                    if (bkObj == null) continue;
                                    JSONObject wrap = new JSONObject();
                                    wrap.put("book", bkObj);
                                    Book b = parseBookFromCard(wrap);
                                    if (b != null && seenBooks.add(b.getUuid())) {
                                        b.setShelfType("author");
                                        details.books.add(b);
                                    }
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (gwResp != null) com.onyx.yandexbooks.core.util.IoQuietly.close(gwResp);
                    }
                }

                if (!isEpochActive(requestEpoch)) return;
                if (!anyOk && details.books.isEmpty() && details.seriesList.isEmpty()) {
                    postErrorIfEpoch(callback, "Карточка автора недоступна", requestEpoch);
                } else {
                    postSuccessIfEpoch(callback, details, requestEpoch);
                }
            }
        });
    }

    public void setSourceSubscription(final String source, final String uuid, final boolean subscribe, final ApiCallback<Boolean> callback) {
        final long requestEpoch = currentAuthEpoch();
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().network().execute(new Runnable() {
            @Override
            public void run() {
                if (source == null || source.trim().isEmpty() || uuid == null || uuid.trim().isEmpty()) {
                    postErrorIfEpoch(callback, "Не указан объект подписки", requestEpoch);
                    return;
                }
                try {
                    JSONObject body = GraphQLQueries.buildSourceSubscriptionBody(subscribe, source.trim(), uuid.trim());
                    String respStr = executeGraphQLWithFallbackSync(body);
                    if (!isEpochActive(requestEpoch)) return;
                    if (respStr != null && respStr.trim().startsWith("{")) {
                        JSONObject root = new JSONObject(respStr.trim());
                        JSONArray errs = root.optJSONArray("errors");
                        JSONObject data = root.optJSONObject("data");
                        if ((errs == null || errs.length() == 0) && data != null) {
                            boolean ok = subscribe
                                    ? (data.optJSONObject("subscribe") != null)
                                    : (data.optJSONObject("unsubscribe") != null && data.optJSONObject("unsubscribe").optBoolean("value", false));
                            if (ok) {
                                postSuccessIfEpoch(callback, true, requestEpoch);
                                return;
                            }
                        }
                    }
                    postErrorIfEpoch(callback, "Не удалось обновить подписку", requestEpoch);
                } catch (Exception e) {
                    postErrorIfEpoch(callback, e.getMessage(), requestEpoch);
                }
            }
        });
    }

    private <T> void postSuccess(final ApiCallback<T> callback, final T result) {
        if (callback == null) {
            return;
        }
        postToMainThread(new Runnable() {
            @Override
            public void run() {
                try {
                    callback.onSuccess(result);
                } catch (Throwable t) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "Unhandled exception in ApiCallback.onSuccess", t);
                }
            }
        });
    }

    private <T> void postError(final ApiCallback<T> callback, final String message) {
        if (callback == null) {
            return;
        }
        postToMainThread(new Runnable() {
            @Override
            public void run() {
                try {
                    callback.onError(message);
                } catch (Throwable t) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "Unhandled exception in ApiCallback.onError", t);
                }
            }
        });
    }

    private static boolean jsonArrayContainsUuid(@org.jspecify.annotations.Nullable JSONArray arr, String targetUuid) {
        if (arr == null || targetUuid == null || targetUuid.isEmpty()) return false;
        for (int i = 0; i < arr.length(); i++) {
            String val = arr.optString(i, "").trim();
            if (targetUuid.equals(val)) return true;
        }
        return false;
    }

    private static boolean isGraphQlClientValidationError(@org.jspecify.annotations.Nullable JSONArray errs) {
        if (errs == null || errs.length() == 0) return false;
        for (int i = 0; i < errs.length(); i++) {
            JSONObject e = errs.optJSONObject(i);
            if (e == null) continue;
            JSONObject ext = e.optJSONObject("extensions");
            String code = ext != null ? ext.optString("code", "").toUpperCase(Locale.US) : "";
            String msg = e.optString("message", "").toUpperCase(Locale.US);
            if (code.contains("INTERNAL") || code.contains("RATE_LIMIT") || code.contains("TIMEOUT")
                    || code.contains("UNAVAILABLE") || msg.contains("INTERNAL") || msg.contains("TIMEOUT")) {
                return false;
            }
            if (code.contains("BAD_USER_INPUT") || code.contains("VALIDATION")
                    || code.contains("GRAPHQL_VALIDATION") || code.contains("INVALID")
                    || msg.contains("VALIDATION") || msg.contains("INVALID CFI")
                    || msg.contains("BAD_USER_INPUT") || msg.contains("NOT FOUND")) {
                return true;
            }
        }
        return false;
    }
}
