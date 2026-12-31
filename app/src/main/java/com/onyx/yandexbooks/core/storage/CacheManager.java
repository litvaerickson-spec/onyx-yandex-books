package com.onyx.yandexbooks.core.storage;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.AsyncTask;
import android.os.Environment;
import android.util.Log;
import android.util.LruCache;

import com.onyx.yandexbooks.core.api.YandexBooksApiClient;
import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.api.models.Chapter;
import com.onyx.yandexbooks.core.epub.EpubParser;
import com.onyx.yandexbooks.core.ui.EinkDitherer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Менеджер кэширования и загрузки книг в формате EPUB.
 * Скачивает EPUB из Яндекс Книг, парсит главы для встроенного Canvas-ридера
 * и сохраняет файл в каталог /sdcard/Books/YandexBooks/ для внешней библиотеки Onyx.
 */
public class CacheManager {

    private static final String TAG = "CacheManager";
    private final Context context;
    private final File booksDir;
    private final AppSettings appSettings;
    private final YandexBooksApiClient apiClient;
    private final DatabaseHelper dbHelper;
    private final LruCache<String, Bitmap> imageCache;
    private final java.util.concurrent.ConcurrentHashMap<String, int[]> imageDimCache = sharedImageDimCache;
    private static LruCache<String, Bitmap> sharedImageCache;
    private static final Object imageCacheLock = new Object();
    private static final java.util.concurrent.ConcurrentHashMap<String, int[]> sharedImageDimCache = new java.util.concurrent.ConcurrentHashMap<>();
    // Общие на процесс пулы и синхронизаторы подготовки книг: исключают гонки между MainActivity, ReaderActivity и recreate()
    private static final java.util.concurrent.ExecutorService bookPrepExecutor = com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().epubPrep();
    private static final java.util.concurrent.ExecutorService backgroundMaintExecutor = com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io();
    static {
        EpubParser.setWorkerThreadFactory(
                com.onyx.yandexbooks.core.concurrency.AppExecutors.namedDaemonFactory("ybooks-epub-par", -4));
    }
    private static final class InFlightPrepEntry {
        final List<BookReadyCallback> waiters = new ArrayList<>();
        boolean completed = false;
        List<Chapter> resultChapters = null;
        String errorMessage = null;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, InFlightPrepEntry> inFlightPrep = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, List<PrepStageListener>> inFlightStageListeners = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicBoolean> prepCancelFlags = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> prepGenerations = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Object> bookFileLocks = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> bookDeleteEpochs = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> bgUpgradeInFlight = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> extrasInFlight = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> tocRefreshInFlight = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, ExtrasReadyListener> extrasListeners = new java.util.concurrent.ConcurrentHashMap<>();
    private static final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());

    private android.os.PowerManager.WakeLock acquirePrepWakeLock() {
        try {
            Object svc = context.getSystemService(Context.POWER_SERVICE);
            if (svc instanceof android.os.PowerManager) {
                android.os.PowerManager pm = (android.os.PowerManager) svc;
                android.os.PowerManager.WakeLock wl = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "ybooks:book_prep");
                wl.setReferenceCounted(false);
                wl.acquire(60000L);
                return wl;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void releasePrepWakeLock(android.os.PowerManager.WakeLock wl) {
        if (wl == null) return;
        try {
            if (wl.isHeld()) {
                wl.release();
            }
        } catch (Throwable ignored) {}
    }

    private static boolean isMainThread() {
        try {
            android.os.Looper my = android.os.Looper.myLooper();
            android.os.Looper main = android.os.Looper.getMainLooper();
            return my != null && my == main;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public interface ExtrasReadyListener {
        void onExtrasReady(Map<String, String> footnotes, Map<String, String> epubFonts);
    }

    public interface DownloadProgressCallback {
        void onProgress(int downloadedCount, int totalCount);
        void onComplete();
        void onError(String message);
    }

    public interface BookReadyCallback {
        void onReady(List<Chapter> chapters);
        void onError(String message);
    }

    public interface PrepStageListener {
        void onStageChanged(String stageMessage);
    }

    private static class ImageBitmapCache extends LruCache<String, Bitmap> {
        ImageBitmapCache(int maxSize) {
            super(maxSize);
        }

        @Override
        protected int sizeOf(String key, Bitmap bitmap) {
            return bitmap.getByteCount() / 1024;
        }
    }

    public CacheManager(Context context, YandexBooksApiClient apiClient) {
        this.context = context.getApplicationContext();
        this.appSettings = new AppSettings(this.context);
        this.booksDir = new File(this.context.getFilesDir(), "cached_books");
        if (!booksDir.exists() && !booksDir.mkdirs()) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Internal cached_books mkdirs failed");
        }
        this.apiClient = apiClient;
        this.dbHelper = DatabaseHelper.getInstance(this.context);

        // Выделяем общий на процесс кэш картинок (до 4 МБ на слабых Dalvik 48-64 МБ устройствах, до 6 МБ на крупных)
        synchronized (imageCacheLock) {
            if (sharedImageCache == null) {
                int maxMemoryKb = (int) (Runtime.getRuntime().maxMemory() / 1024);
                int maxCapKb = (maxMemoryKb <= 65536) ? 4096 : 6144;
                int cacheSize = Math.max(1536, Math.min(maxCapKb, maxMemoryKb / 10));
                sharedImageCache = new ImageBitmapCache(cacheSize);
            }
        }
        this.imageCache = sharedImageCache;
    }

    public static void trimMemoryCaches(boolean aggressive) {
        synchronized (imageCacheLock) {
            if (sharedImageCache != null) {
                try {
                    if (aggressive) {
                        sharedImageCache.evictAll();
                    } else if (android.os.Build.VERSION.SDK_INT >= 17) {
                        sharedImageCache.trimToSize(Math.max(512, sharedImageCache.maxSize() / 3));
                    }
                } catch (Throwable ignored) {}
            }
        }
        if (aggressive) {
            sharedImageDimCache.clear();
        }
    }

    private File resolveBookDir(String bookUuid, boolean createIfMissing) {
        String safe = (bookUuid != null) ? bookUuid.replaceAll("[^A-Za-z0-9._-]", "_") : "unknown";
        File activeRoot = StorageVolumeHelper.resolveActiveBooksRoot(context, appSettings);
        File activeDir = new File(activeRoot, safe);
        if (StorageVolumeHelper.hasDownloadedContentInDir(activeDir)) {
            return activeDir;
        }
        // Если книга уже скачана на другом носителе (например, до переключения SD <-> внутренняя память), читаем её оттуда
        List<File> allRoots = StorageVolumeHelper.getAllBookRoots(context);
        for (int i = 0; i < allRoots.size(); i++) {
            File root = allRoots.get(i);
            File candidate = new File(root, safe);
            if (StorageVolumeHelper.hasDownloadedContentInDir(candidate)) {
                return candidate;
            }
        }
        if (createIfMissing && !activeDir.exists() && !activeDir.mkdirs()) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "resolveBookDir mkdirs failed: " + activeDir.getAbsolutePath());
        }
        return activeDir;
    }

    public File getActiveBooksRoot() {
        return StorageVolumeHelper.resolveActiveBooksRoot(context, appSettings);
    }

    public File getInternalBooksRoot() {
        return booksDir;
    }

    public File getEpubFile(String bookUuid) {
        return new File(resolveBookDir(bookUuid, false), "book.epub");
    }

    public File getChapterFile(String bookUuid, String chapterId) {
        String cleanId = chapterId != null ? chapterId.trim() : "0";
        if (cleanId.startsWith("ch_")) {
            cleanId = cleanId.substring(3);
        }
        return new File(resolveBookDir(bookUuid, false), "ch_" + cleanId + ".txt");
    }

    public File getTocFile(String bookUuid) {
        return new File(resolveBookDir(bookUuid, false), "toc.json");
    }

    public File getFootnotesFile(String bookUuid) {
        return new File(resolveBookDir(bookUuid, false), "footnotes.json");
    }

    public File getEpubFontsDir(String bookUuid) {
        return new File(resolveBookDir(bookUuid, false), "epub_fonts");
    }

    private File getBookFile(String bookUuid, String fileName) {
        return new File(resolveBookDir(bookUuid, false), fileName);
    }

    private void writeTextFile(File file, String text) {
        if (file == null || text == null) return;
        if (!AtomicFileCompat.writeUtf8(file, text, false)) {
            Log.e(TAG, "Error writing file " + file.getName());
        }
    }

    private String readTextFile(File file) {
        if (file == null || !file.exists() || file.length() == 0) return null;
        FileInputStream fis = null;
        BufferedReader reader = null;
        try {
            fis = new FileInputStream(file);
            reader = new BufferedReader(new InputStreamReader(fis, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (reader != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(reader);
            }
            if (fis != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(fis);
            }
        }
    }

    public boolean isFormattedCacheCurrent(String bookUuid) {
        if (bookUuid == null) return true;
        File flag = getBookFile(bookUuid, "format_v210.flag");
        return flag.exists() && flag.length() > 0;
    }

    public void markFormattedCacheCurrent(String bookUuid) {
        if (bookUuid == null) return;
        writeTextFile(getBookFile(bookUuid, "format_v210.flag"), "v2.0.10");
    }

    public boolean isTocCacheCurrent(String bookUuid) {
        if (bookUuid == null) return true;
        File flag = getBookFile(bookUuid, "toc_v211.flag");
        return flag.exists() && flag.length() > 0;
    }

    public void markTocCacheCurrent(String bookUuid) {
        if (bookUuid == null) return;
        writeTextFile(getBookFile(bookUuid, "toc_v211.flag"), "v2.1.1");
    }

    public void saveBookEpubFonts(String bookUuid, Map<String, String> fonts) {
        if (bookUuid == null || fonts == null) return;
        try {
            JSONObject obj = new JSONObject();
            for (Map.Entry<String, String> e : fonts.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    obj.put(e.getKey(), e.getValue());
                }
            }
            writeTextFile(getBookFile(bookUuid, "epub_fonts.json"), obj.toString());
        } catch (Exception e) {
            Log.e(TAG, "Error saving epub fonts map", e);
        }
    }

    public Map<String, String> loadBookEpubFonts(String bookUuid) {
        Map<String, String> map = new HashMap<>();
        if (bookUuid == null) return map;
        File metaFile = getBookFile(bookUuid, "epub_fonts.json");
        String raw = readTextFile(metaFile);
        if ((raw == null || raw.isEmpty())) {
            File epub = getEpubFile(bookUuid);
            if (epub != null && epub.exists() && epub.length() > 0) {
                java.util.zip.ZipFile zip = null;
                try {
                    zip = EpubParser.openZipFileSafe(epub);
                    map = com.onyx.yandexbooks.core.epub.EpubFormatting.extractEpubFonts(zip, getEpubFontsDir(bookUuid));
                    saveBookEpubFonts(bookUuid, map);
                } catch (Throwable ignored) {
                } finally {
                    if (zip != null) {
                        com.onyx.yandexbooks.core.util.IoQuietly.close(zip);
                    }
                }
            }
            return map;
        }
        try {
            JSONObject obj = new JSONObject(raw);
            Iterator<?> keys = obj.keys();
            while (keys.hasNext()) {
                String k = String.valueOf(keys.next());
                String v = obj.optString(k, "");
                if (!k.isEmpty() && !v.isEmpty() && new File(v).exists()) {
                    map.put(k, v);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error loading epub fonts map", e);
        }
        return map;
    }

    public void savePageCountsCache(String bookUuid, String sig, int[] counts) {
        if (bookUuid == null || sig == null || counts == null) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("sig", sig);
            JSONArray arr = new JSONArray();
            for (int c : counts) {
                arr.put(c);
            }
            obj.put("counts", arr);
            writeTextFile(getBookFile(bookUuid, "page_counts.json"), obj.toString());
        } catch (Exception e) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "savePageCountsCache failed: " + e.getMessage());
        }
    }

    public int[] loadPageCountsCache(String bookUuid, String expectedSig, int expectedLen) {
        if (bookUuid == null || expectedSig == null || expectedLen <= 0) return null;
        String raw = readTextFile(getBookFile(bookUuid, "page_counts.json"));
        if (raw == null || raw.isEmpty()) return null;
        try {
            JSONObject obj = new JSONObject(raw);
            if (!expectedSig.equals(obj.optString("sig", ""))) return null;
            JSONArray arr = obj.optJSONArray("counts");
            if (arr == null || arr.length() != expectedLen) return null;
            int[] out = new int[expectedLen];
            for (int i = 0; i < expectedLen; i++) {
                int c = arr.optInt(i, 0);
                if (c <= 0) return null;
                out[i] = c;
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    public void invalidatePageCountsCache(String bookUuid) {
        if (bookUuid == null) return;
        File f = getBookFile(bookUuid, "page_counts.json");
        if (f.exists()) {
            f.delete();
        }
    }

    public void saveFootnotes(String bookUuid, Map<String, String> footnotes) {
        if (bookUuid == null || footnotes == null) return;
        File fnFile = getFootnotesFile(bookUuid);
        try {
            JSONObject obj = new JSONObject();
            for (Map.Entry<String, String> e : footnotes.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    obj.put(e.getKey(), e.getValue());
                }
            }
            if (!AtomicFileCompat.writeUtf8(fnFile, obj.toString(), false)) {
                Log.e(TAG, "Error saving footnotes atomically");
            }
        } catch (Exception e) {
            Log.e(TAG, "Error saving footnotes", e);
        }
    }

    public Map<String, String> loadFootnotes(String bookUuid) {
        Map<String, String> map = new HashMap<>();
        if (bookUuid == null) return map;
        File fnFile = getFootnotesFile(bookUuid);
        if (!fnFile.exists() || fnFile.length() == 0) {
            return map;
        }
        FileInputStream fis = null;
        BufferedReader reader = null;
        boolean corruptJson = false;
        try {
            fis = new FileInputStream(fnFile);
            reader = new BufferedReader(new InputStreamReader(fis, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            JSONObject obj = new JSONObject(sb.toString());
            Iterator<?> keys = obj.keys();
            while (keys.hasNext()) {
                String k = String.valueOf(keys.next());
                String v = obj.optString(k, "");
                if (!k.isEmpty() && !v.isEmpty()) {
                    map.put(k, v);
                }
            }
        } catch (org.json.JSONException je) {
            Log.e(TAG, "Corrupt footnotes.json, removing cache file", je);
            corruptJson = true;
        } catch (Exception e) {
            Log.e(TAG, "Error loading footnotes", e);
        } finally {
            if (reader != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(reader);
            }
            if (fis != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(fis);
            }
        }
        if (corruptJson) {
            com.onyx.yandexbooks.core.util.IoQuietly.delete(fnFile);
        }
        return map;
    }

    public void setExtrasReadyListener(String bookUuid, ExtrasReadyListener listener) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        if (listener == null) {
            extrasListeners.remove(bookUuid);
        } else {
            extrasListeners.put(bookUuid, listener);
        }
    }

    /**
     * Синхронное (для фонового потока) доизвлечение сносок для книг, скачанных до v1.6.7-beta
     * или открытых сразу после быстрой Фазы 1 разбора.
     */
    public Map<String, String> ensureFootnotesExtractedSync(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) {
            return new HashMap<>();
        }
        File fnFile = getFootnotesFile(bookUuid);
        if (fnFile.exists() && fnFile.length() > 0) {
            return loadFootnotes(bookUuid);
        }
        // Если Фаза 2 уже запущена для этой книги — не блокируемся и не дублируем парсинг; сноски придут в ExtrasReadyListener
        if (Boolean.TRUE.equals(extrasInFlight.get(bookUuid))) {
            return new HashMap<>();
        }
        synchronized (getBookLock(bookUuid)) {
            fnFile = getFootnotesFile(bookUuid);
            if (fnFile.exists() && fnFile.length() > 0) {
                return loadFootnotes(bookUuid);
            }
            if (Boolean.TRUE.equals(extrasInFlight.get(bookUuid))) {
                return new HashMap<>();
            }
            Map<String, String> map = new HashMap<>();
            File epub = getEpubFile(bookUuid);
            if (epub != null && epub.exists() && epub.length() > 0) {
                try {
                    Map<String, String> extracted = EpubParser.extractFootnotesOnlyFromEpub(epub, null);
                    if (extracted != null) {
                        saveFootnotes(bookUuid, extracted);
                        return extracted;
                    }
                } catch (Throwable ignored) {}
            }
            saveFootnotes(bookUuid, map);
            return map;
        }
    }

    public void saveTocTree(String bookUuid, List<EpubParser.TocNode> tocTree) {
        if (tocTree == null) return;
        synchronized (getBookLock(bookUuid != null ? bookUuid : "_null_")) {
            try {
                JSONArray arr = new JSONArray();
                for (EpubParser.TocNode node : tocTree) {
                    arr.put(tocNodeToJson(node));
                }
                if (!AtomicFileCompat.writeUtf8(getTocFile(bookUuid), arr.toString(), false)) {
                    Log.e(TAG, "Error saving TOC tree atomically");
                } else {
                    markTocCacheCurrent(bookUuid);
                }
            } catch (Exception e) {
                Log.e(TAG, "Error saving TOC tree", e);
            }
        }
    }

    public List<EpubParser.TocNode> loadTocTree(String bookUuid) {
        synchronized (getBookLock(bookUuid != null ? bookUuid : "_null_")) {
            File file = getTocFile(bookUuid);
            if (!file.exists()) return null;
            if (!isTocCacheCurrent(bookUuid)) {
                if (isMainThread()) {
                    if (bookUuid != null && tocRefreshInFlight.putIfAbsent(bookUuid, Boolean.TRUE) == null) {
                        final String refreshUuid = bookUuid;
                        backgroundMaintExecutor.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    File epubBg = getEpubFile(refreshUuid);
                                    if (epubBg != null && epubBg.exists() && epubBg.length() > 500 && EpubParser.isSupportedBookFile(epubBg)) {
                                        List<Chapter> cachedChapters = dbHelper.getChapters(refreshUuid);
                                        EpubParser.ParseResult parsed = EpubParser.parseEpubFull(epubBg, null, null, false);
                                        if (parsed != null && parsed.tocTree != null && !parsed.tocTree.isEmpty()
                                                && parsed.chapters != null && cachedChapters != null
                                                && parsed.chapters.size() == cachedChapters.size()) {
                                            saveTocTree(refreshUuid, parsed.tocTree);
                                        }
                                    }
                                } catch (Throwable t) {
                                    Log.w(TAG, "Async TOC offset auto-refresh skipped: " + t.getMessage());
                                } finally {
                                    tocRefreshInFlight.remove(refreshUuid);
                                }
                            }
                        });
                    }
                } else {
                    File epub = getEpubFile(bookUuid);
                    if (epub != null && epub.exists() && epub.length() > 500 && EpubParser.isSupportedBookFile(epub)) {
                        try {
                            List<Chapter> cachedChapters = dbHelper.getChapters(bookUuid);
                            EpubParser.ParseResult parsed = EpubParser.parseEpubFull(epub, null, null, false);
                            if (parsed != null && parsed.tocTree != null && !parsed.tocTree.isEmpty()
                                    && parsed.chapters != null && cachedChapters != null
                                    && parsed.chapters.size() == cachedChapters.size()) {
                                saveTocTree(bookUuid, parsed.tocTree);
                                return parsed.tocTree;
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "TOC offset auto-refresh skipped: " + t.getMessage());
                        }
                    }
                }
            }
            FileInputStream fis = null;
            BufferedReader reader = null;
            try {
                fis = new FileInputStream(file);
                reader = new BufferedReader(new InputStreamReader(fis, "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
                JSONArray arr = new JSONArray(sb.toString());
                List<EpubParser.TocNode> list = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj != null) {
                        list.add(tocNodeFromJson(obj));
                    }
                }
                return list;
            } catch (Exception e) {
                Log.e(TAG, "Error loading TOC tree", e);
                return null;
            } finally {
                if (reader != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(reader);
                }
                if (fis != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(fis);
                }
            }
        }
    }

    private JSONObject tocNodeToJson(EpubParser.TocNode node) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("id", node.id != null ? node.id : "");
            obj.put("title", node.title != null ? node.title : "");
            obj.put("rawHref", node.rawHref != null ? node.rawHref : "");
            obj.put("fileHref", node.fileHref != null ? node.fileHref : "");
            obj.put("anchor", node.anchor != null ? node.anchor : "");
            obj.put("level", node.level);
            obj.put("spineIndex", node.spineIndex);
            obj.put("charOffset", node.charOffset);
            obj.put("pageNumber", node.pageNumber);
            obj.put("hasChildren", node.hasChildren);
            if (node.children != null && !node.children.isEmpty()) {
                JSONArray arr = new JSONArray();
                for (EpubParser.TocNode child : node.children) {
                    arr.put(tocNodeToJson(child));
                }
                obj.put("children", arr);
            }
        } catch (Exception e) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "tocNodeToJson failed: " + e.getMessage());
        }
        return obj;
    }

    private EpubParser.TocNode tocNodeFromJson(JSONObject obj) {
        EpubParser.TocNode node = new EpubParser.TocNode();
        node.id = obj.optString("id", "");
        node.title = obj.optString("title", "");
        node.rawHref = obj.optString("rawHref", "");
        node.fileHref = obj.optString("fileHref", "");
        node.anchor = obj.optString("anchor", null);
        if ("".equals(node.anchor) || "null".equals(node.anchor)) node.anchor = null;
        node.level = obj.optInt("level", 0);
        node.spineIndex = obj.optInt("spineIndex", 0);
        node.charOffset = obj.optInt("charOffset", 0);
        node.pageNumber = obj.optInt("pageNumber", 1);
        node.hasChildren = obj.optBoolean("hasChildren", false);
        node.isExpanded = (node.level == 0);
        JSONArray arr = obj.optJSONArray("children");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject cObj = arr.optJSONObject(i);
                if (cObj != null) {
                    node.children.add(tocNodeFromJson(cObj));
                }
            }
            if (!node.children.isEmpty()) {
                node.hasChildren = true;
            }
        }
        return node;
    }

    public long getChapterLength(String bookUuid, String chapterId) {
        File f = getChapterFile(bookUuid, chapterId);
        if (f != null && f.exists()) {
            return f.length();
        }
        return 0;
    }

    private long getDeleteEpoch(String bookUuid) {
        if (bookUuid == null) return 0L;
        java.util.concurrent.atomic.AtomicLong counter = bookDeleteEpochs.get(bookUuid);
        return counter != null ? counter.get() : 0L;
    }

    private long bumpDeleteEpoch(String bookUuid) {
        if (bookUuid == null) return 0L;
        java.util.concurrent.atomic.AtomicLong fresh = new java.util.concurrent.atomic.AtomicLong(0L);
        java.util.concurrent.atomic.AtomicLong existing = bookDeleteEpochs.putIfAbsent(bookUuid, fresh);
        return (existing != null ? existing : fresh).incrementAndGet();
    }

    private java.util.concurrent.atomic.AtomicBoolean createFreshCancelFlag(String bookUuid) {
        java.util.concurrent.atomic.AtomicBoolean flag = new java.util.concurrent.atomic.AtomicBoolean(false);
        if (bookUuid != null) {
            java.util.concurrent.atomic.AtomicBoolean old = prepCancelFlags.put(bookUuid, flag);
            if (old != null) {
                old.set(true);
            }
        }
        return flag;
    }

    public boolean isBookDownloaded(String bookUuid) {
        if (bookUuid == null || bookUuid.trim().isEmpty()) return false;
        File epub = getEpubFile(bookUuid);
        return epub != null && epub.exists() && epub.length() > 500;
    }

    /**
     * Проверяет, что файл книги скачан и валидные главы уже извлечены в БД (мгновенное открытие без ожидания).
     * Устаревший флаг формата (например format_v205 -> format_v210) НЕ блокирует открытие:
     * переразбор выполняется тихо в фоне после открытия ReaderActivity.
     */
    public boolean isBookReadyForInstantOpen(String bookUuid) {
        if (!isBookDownloaded(bookUuid)) {
            return false;
        }
        List<Chapter> chs = dbHelper.getChapters(bookUuid);
        return chs != null && !chs.isEmpty() && isChapterCacheValid(bookUuid, chs);
    }

    private Object getBookLock(String bookUuid) {
        String key = bookUuid != null ? bookUuid : "";
        Object created = new Object();
        Object existing = bookFileLocks.putIfAbsent(key, created);
        return existing != null ? existing : created;
    }

    private long nextPrepGeneration(String bookUuid) {
        String key = bookUuid != null ? bookUuid : "";
        java.util.concurrent.atomic.AtomicLong created = new java.util.concurrent.atomic.AtomicLong(0L);
        java.util.concurrent.atomic.AtomicLong existing = prepGenerations.putIfAbsent(key, created);
        return (existing != null ? existing : created).incrementAndGet();
    }

    private long getPrepGeneration(String bookUuid) {
        if (bookUuid == null) return 0L;
        java.util.concurrent.atomic.AtomicLong counter = prepGenerations.get(bookUuid);
        return counter != null ? counter.get() : 0L;
    }

    private boolean isPrepActive(String bookUuid, long myGen, long startEpoch,
                                 java.util.concurrent.atomic.AtomicBoolean cancelFlag) {
        if (cancelFlag != null && cancelFlag.get()) return false;
        if (getDeleteEpoch(bookUuid) != startEpoch) return false;
        return getPrepGeneration(bookUuid) == myGen;
    }

    /**
     * Отменяет активную загрузку, кооперативно прерывает фоновый парсинг EPUB/FB2
     * и снимает ожидание подготовки для bookUuid, чтобы пул потоков не забивался отменёнными задачами.
     */
    public void cancelBookPrep(String bookUuid) {
        if (bookUuid == null || bookUuid.trim().isEmpty()) return;
        nextPrepGeneration(bookUuid);
        extrasInFlight.remove(bookUuid);
        java.util.concurrent.atomic.AtomicBoolean flag = prepCancelFlags.remove(bookUuid);
        if (flag != null) {
            flag.set(true);
        }
        if (apiClient != null) {
            apiClient.cancelBookDownloads(bookUuid);
        }
        notifyInFlightError(bookUuid, null, "Загрузка отменена");
    }

    public static void cancelAllForLogout(Context ctx) {
        for (String uuid : new ArrayList<>(bookDeleteEpochs.keySet())) {
            java.util.concurrent.atomic.AtomicLong epoch = bookDeleteEpochs.get(uuid);
            if (epoch != null) epoch.incrementAndGet();
        }
        for (String uuid : new ArrayList<>(prepGenerations.keySet())) {
            java.util.concurrent.atomic.AtomicLong gen = prepGenerations.get(uuid);
            if (gen != null) gen.incrementAndGet();
        }
        for (String uuid : new ArrayList<>(prepCancelFlags.keySet())) {
            java.util.concurrent.atomic.AtomicBoolean f = prepCancelFlags.remove(uuid);
            if (f != null) f.set(true);
        }
        inFlightPrep.clear();
        inFlightStageListeners.clear();
        bgUpgradeInFlight.clear();
        extrasListeners.clear();
        sharedImageDimCache.clear();
        synchronized (imageCacheLock) {
            if (sharedImageCache != null) {
                try { sharedImageCache.evictAll(); } catch (Throwable ignored) {}
            }
        }
    }

    private void notifyInFlightStage(final String bookUuid, final String stageMessage) {
        if (bookUuid == null || stageMessage == null) return;
        final List<PrepStageListener> listeners = inFlightStageListeners.get(bookUuid);
        if (listeners == null) return;
        final List<PrepStageListener> snapshot;
        synchronized (listeners) {
            snapshot = new ArrayList<>(listeners);
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                for (PrepStageListener l : snapshot) {
                    if (l != null) {
                        try { l.onStageChanged(stageMessage); } catch (Throwable ignored) {}
                    }
                }
            }
        });
    }

    public boolean isChapterCached(String bookUuid, String chapterId) {
        File file = getChapterFile(bookUuid, chapterId);
        return file.exists() && file.length() > 0;
    }

    /**
     * Проверка валидности кэшированных глав.
     * Если большинство глав пусты (< 50 байт текста) или общий объем подозрительно мал,
     * возвращает false для запуска автоматического самовосстановления из book.epub.
     */
    public boolean isChapterCacheValid(String bookUuid, List<Chapter> chapters) {
        if (chapters == null || chapters.isEmpty()) return false;
        int n = chapters.size();
        // Защита от сдвинутых глав: индексы обязаны начинаться с 0 и идти непрерывно до n - 1
        if (chapters.get(0).getChapterIndex() != 0 || chapters.get(n - 1).getChapterIndex() != n - 1) {
            return false;
        }
        if (n <= 600) {
            for (int i = 0; i < n; i++) {
                if (chapters.get(i).getChapterIndex() != i) {
                    return false;
                }
            }
        }
        // Быстрая выборка для больших книг (5 stat-вызовов вместо сотен на UI-потоке)
        if (n > 8) {
            int[] sampleIdx = new int[]{0, n / 4, n / 2, (3 * n) / 4, n - 1};
            int validSamples = 0;
            long sampleBytes = 0;
            for (int idx : sampleIdx) {
                long len = getChapterLength(bookUuid, chapters.get(idx).getId());
                if (len > 50) {
                    validSamples++;
                    sampleBytes += len;
                }
            }
            if (validSamples >= 2 && sampleBytes >= 500) {
                return true;
            }
        }
        long totalBytes = 0;
        int nonZeroChapters = 0;
        for (int i = 0; i < n; i++) {
            Chapter ch = chapters.get(i);
            long len = getChapterLength(bookUuid, ch.getId());
            if (len > 50) {
                nonZeroChapters++;
                totalBytes += len;
            }
        }
        if (n > 3 && (nonZeroChapters < n / 3 || totalBytes < 5000)) {
            return false;
        }
        return true;
    }

    public void saveChapter(String bookUuid, String chapterId, String content) {
        try {
            File file = getChapterFile(bookUuid, chapterId);
            if (!AtomicFileCompat.writeUtf8(file, content != null ? content : "", false)) {
                Log.e(TAG, "Error saving chapter atomically: " + chapterId);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error saving chapter " + chapterId, e);
        }
    }

    public String loadChapter(String bookUuid, String chapterId) {
        if (bookUuid == null || bookUuid.trim().isEmpty()) {
            return "";
        }
        File file = getChapterFile(bookUuid, chapterId);
        if (!file.exists()) {
            // Проверяем альтернативные форматы имен файлов из кэша
            File bDir = resolveBookDir(bookUuid, false);
            String rawId = chapterId != null ? chapterId.trim() : "0";
            File f1 = new File(bDir, rawId + ".txt");
            File f2 = new File(bDir, "ch_" + rawId + ".txt");
            File f3 = new File(bDir, "ch_ch_" + rawId + ".txt");
            if (f1.exists()) file = f1;
            else if (f2.exists()) file = f2;
            else if (f3.exists()) file = f3;
        }

        if (!file.exists()) {
            // Файла нет на диске: однократно извлекаем из book.epub
            String onTheFly = extractChapterOnTheFly(bookUuid, chapterId);
            if (onTheFly != null) {
                return onTheFly;
            }
            return "";
        }

        FileInputStream fis = null;
        try {
            long fileLen = file.length();
            if (fileLen <= 0) return "";
            fis = new FileInputStream(file);
            if (fileLen <= 4 * 1024 * 1024) {
                byte[] buf = new byte[(int) fileLen];
                int offset = 0;
                int read;
                while (offset < buf.length && (read = fis.read(buf, offset, buf.length - offset)) > 0) {
                    offset += read;
                }
                return new String(buf, 0, offset, "UTF-8");
            }
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int nRead;
            while ((nRead = fis.read(chunk)) > 0) {
                baos.write(chunk, 0, nRead);
            }
            return new String(baos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            Log.e(TAG, "Error reading chapter " + chapterId, e);
            return "";
        } finally {
            if (fis != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(fis);
            }
        }
    }

    public String extractChapterOnTheFly(String bookUuid, String chapterId) {
        if (bookUuid == null || bookUuid.trim().isEmpty()) return null;
        synchronized (getBookLock(bookUuid)) {
            long startEpoch = getDeleteEpoch(bookUuid);
            try {
                File epub = getEpubFile(bookUuid);
                if (!epub.exists() || epub.length() == 0) return null;

                int chIndex = -1;
                String cleanId = chapterId != null ? chapterId.trim() : "0";
                if (cleanId.startsWith("ch_")) cleanId = cleanId.substring(3);
                try {
                    chIndex = Integer.parseInt(cleanId);
                } catch (Exception ignored) {}

                EpubParser.ParseResult parsed = EpubParser.parseEpubFull(epub, null, null, false);
                if (getDeleteEpoch(bookUuid) != startEpoch) return null;
                if (parsed == null || parsed.chapters == null || parsed.chapters.isEmpty()) return null;

                EpubParser.ChapterData targetCd = null;
                if (chIndex >= 0 && chIndex < parsed.chapters.size()) {
                    targetCd = parsed.chapters.get(chIndex);
                } else {
                    for (EpubParser.ChapterData cd : parsed.chapters) {
                        if (cd.id != null && (cd.id.equals(chapterId) || cd.id.equals("ch_" + cleanId) || cd.id.equals(cleanId))) {
                            targetCd = cd;
                            break;
                        }
                    }
                }

                if (targetCd != null && getDeleteEpoch(bookUuid) == startEpoch) {
                    String text = targetCd.textContent != null ? targetCd.textContent : "";
                    saveChapter(bookUuid, cleanId, text);
                    return text;
                }
            } catch (Throwable t) {
                Log.e(TAG, "Failed on-the-fly chapter extraction for " + chapterId, t);
            }
            return null;
        }
    }

    /**
     * Полностью удаляет книгу из памяти устройства:
     * 1) отменяет активные загрузки, парсинг и фоновый экспорт (bumpDeleteEpoch);
     * 2) удаляет внутреннюю папку cached_books/<uuid> (book.epub, главы, сноски, шрифты, флаги);
     * 3) удаляет все публичные копии в /sdcard/Books/YandexBooks/ (включая старые названия с тем же uuid8 и .tmp)
     *    и уведомляет системный MediaScanner Onyx;
     * 4) очищает кэши изображений в памяти и сбрасывает is_downloaded=0 + chapters в SQLite.
     */
    public void deleteBookCache(String bookUuid, String title) {
        if (bookUuid == null || bookUuid.trim().isEmpty()) return;
        bumpDeleteEpoch(bookUuid);
        cancelBookPrep(bookUuid);
        bgUpgradeInFlight.remove(bookUuid);
        extrasInFlight.remove(bookUuid);
        List<String> deletedPublicPaths = new ArrayList<>();
        synchronized (getBookLock(bookUuid)) {
            try {
                String safeDirName = bookUuid.replaceAll("[^A-Za-z0-9._-]", "_");
                for (File root : StorageVolumeHelper.getAllBookRoots(context)) {
                    File bDir = new File(root, safeDirName);
                    if (bDir.exists()) {
                        deleteDirRecursive(bDir);
                    }
                }

                File pubSuffixed = getPublicEpubFile(bookUuid, title);
                deletePublicFileAndTmp(pubSuffixed, deletedPublicPaths);

                File pubLegacy = getPublicEpubFile(title);
                deletePublicFileAndTmp(pubLegacy, deletedPublicPaths);

                // Дополнительно вычищаем любые копии этой книги по суффиксу _<uuid8>.epub (если название книги менялось)
                String safeUuid = bookUuid.trim().replaceAll("[^A-Za-z0-9_-]", "");
                if (safeUuid.length() > 8) {
                    safeUuid = safeUuid.substring(0, 8);
                }
                if (safeUuid.length() >= 6) {
                    File extStorage = Environment.getExternalStorageDirectory();
                    if (extStorage != null) {
                        File yandexBooksDir = new File(extStorage, "Books/YandexBooks");
                        File[] pubFiles = yandexBooksDir.listFiles();
                        if (pubFiles != null) {
                            String suffixEpub = "_" + safeUuid + ".epub";
                            String suffixTmp = "_" + safeUuid + ".epub.tmp";
                            for (File pf : pubFiles) {
                                if (pf != null && pf.isFile()) {
                                    String nm = pf.getName();
                                    if (nm.endsWith(suffixEpub) || nm.endsWith(suffixTmp)) {
                                        String p = pf.getAbsolutePath();
                                        if (pf.delete()) {
                                            deletedPublicPaths.add(p);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Очищаем кэши изображений и размеров картинок для этой книги
                String prefix = bookUuid + ":";
                for (String k : new ArrayList<>(imageDimCache.keySet())) {
                    if (k != null && k.startsWith(prefix)) {
                        imageDimCache.remove(k);
                    }
                }
                if (imageCache != null) {
                    imageCache.evictAll();
                }

                // Уведомляем системный MediaScanner, чтобы Onyx убрал удалённый EPUB из системной библиотеки
                if (!deletedPublicPaths.isEmpty()) {
                    try {
                        android.media.MediaScannerConnection.scanFile(
                                context,
                                deletedPublicPaths.toArray(new String[0]),
                                null,
                                null
                        );
                    } catch (Throwable ignored) {}
                }
            } catch (Exception e) {
                Log.e(TAG, "Error deleting book cache", e);
            } finally {
                try {
                    dbHelper.clearBookDownloadedState(bookUuid);
                } catch (Throwable t) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "clearBookDownloadedState failed: " + t.getMessage());
                }
            }
        }
    }

    private void deletePublicFileAndTmp(File f, List<String> deletedPaths) {
        if (f == null) return;
        try {
            if (f.exists()) {
                String p = f.getAbsolutePath();
                if (f.delete() && deletedPaths != null) {
                    deletedPaths.add(p);
                }
            }
            File tmp = new File(f.getAbsolutePath() + ".tmp");
            com.onyx.yandexbooks.core.util.IoQuietly.delete(tmp);
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "deletePublicFileAndTmp failed: " + t.getMessage());
        }
    }

    private void deleteDirRecursive(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) deleteDirRecursive(f);
                else f.delete();
            }
        }
        dir.delete();
    }

    private List<Chapter> saveParsedBookChapters(String bookUuid, EpubParser.ParseResult parsed) {
        return saveParsedBookChapters(bookUuid, parsed, null, -1L, -1L, true);
    }

    private List<Chapter> saveParsedBookChapters(
            String bookUuid,
            EpubParser.ParseResult parsed,
            java.util.concurrent.atomic.AtomicBoolean cancelFlag,
            long expectedGen,
            long startEpoch,
            boolean saveExtras) {
        synchronized (getBookLock(bookUuid)) {
            if (cancelFlag != null && cancelFlag.get()) return null;
            if (expectedGen > 0L && getPrepGeneration(bookUuid) != expectedGen) return null;
            if (startEpoch >= 0L && getDeleteEpoch(bookUuid) != startEpoch) return null;

            List<Chapter> chapters = new ArrayList<>();
            for (int i = 0; i < parsed.chapters.size(); i++) {
                if (cancelFlag != null && cancelFlag.get()) return null;
                if (expectedGen > 0L && getPrepGeneration(bookUuid) != expectedGen) return null;
                if (startEpoch >= 0L && getDeleteEpoch(bookUuid) != startEpoch) return null;
                EpubParser.ChapterData cd = parsed.chapters.get(i);
                String chId = String.valueOf(i);
                saveChapter(bookUuid, chId, cd.textContent);

                Chapter ch = new Chapter();
                ch.setId(chId);
                ch.setBookUuid(bookUuid);
                ch.setChapterIndex(i);
                ch.setTitle(cd.title);
                ch.setOriginalOpfSpineIndex(cd.originalOpfSpineIndex);
                ch.setOpfItemId(cd.opfItemId);
                ch.setCharCount(com.onyx.yandexbooks.core.epub.EpubFormatting.countPlainChars(cd.textContent));
                chapters.add(ch);
            }

            if (cancelFlag != null && cancelFlag.get()) return null;
            if (expectedGen > 0L && getPrepGeneration(bookUuid) != expectedGen) return null;
            if (startEpoch >= 0L && getDeleteEpoch(bookUuid) != startEpoch) return null;
            persistFb2Images(bookUuid, parsed);
            saveTocTree(bookUuid, parsed.tocTree);
            if (saveExtras) {
                saveFootnotes(bookUuid, parsed.footnotes);
                saveBookEpubFonts(bookUuid, parsed.epubFonts);
            }
            invalidatePageCountsCache(bookUuid);
            markFormattedCacheCurrent(bookUuid);
            dbHelper.saveChapters(bookUuid, chapters);
            dbHelper.updateBookDownloaded(bookUuid, true);
            return chapters;
        }
    }

    private void scheduleBackgroundExtrasExtraction(
            final String bookUuid,
            final File epubFile,
            final List<EpubParser.ChapterData> parsedChapters,
            final long startEpoch,
            final long myGen,
            final java.util.concurrent.atomic.AtomicBoolean cancelFlag) {
        if (bookUuid == null || epubFile == null || parsedChapters == null || parsedChapters.isEmpty()) return;
        final List<EpubParser.ChapterData> lightChapters = new ArrayList<>(parsedChapters.size());
        for (EpubParser.ChapterData cd : parsedChapters) {
            if (cd == null) continue;
            EpubParser.ChapterData stub = new EpubParser.ChapterData();
            stub.id = cd.id;
            stub.fileHref = cd.fileHref;
            stub.rawHtmlStartOffset = cd.rawHtmlStartOffset;
            stub.rawHtmlEndOffset = cd.rawHtmlEndOffset;
            lightChapters.add(stub);
        }
        extrasInFlight.put(bookUuid, Boolean.TRUE);
        try {
            backgroundMaintExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag) || !epubFile.exists()) {
                            return;
                        }
                        final Map<String, String> notes = new HashMap<>();
                        final Map<String, String> fonts = new HashMap<>();
                        EpubParser.extractExtrasFromEpubFile(
                                epubFile, lightChapters, getEpubFontsDir(bookUuid), notes, fonts, cancelFlag);
                        if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                            return;
                        }
                        synchronized (getBookLock(bookUuid)) {
                            if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag) || !epubFile.exists()) {
                                return;
                            }
                            saveFootnotes(bookUuid, notes);
                            if (!fonts.isEmpty()) {
                                saveBookEpubFonts(bookUuid, fonts);
                            }
                        }
                        final ExtrasReadyListener listener = extrasListeners.get(bookUuid);
                        if (listener != null) {
                            mainHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        listener.onExtrasReady(notes, fonts);
                                    } catch (Throwable ignored) {}
                                }
                            });
                        }
                    } finally {
                        extrasInFlight.remove(bookUuid);
                    }
                }
            });
        } catch (Throwable execErr) {
            extrasInFlight.remove(bookUuid);
        }
    }

    /**
     * Прямая синхронная загрузка книги (EPUB) и извлечение глав в текущем фоновом потоке.
     */
    public YandexBooksApiClient.DownloadResult downloadBookSync(final String bookUuid, final String bookTitle) {
        final File epubFile = getEpubFile(bookUuid);
        final long startEpoch = getDeleteEpoch(bookUuid);
        final long myGen = nextPrepGeneration(bookUuid);
        final java.util.concurrent.atomic.AtomicBoolean cancelFlag = createFreshCancelFlag(bookUuid);
        Book bookMeta = dbHelper.getBookByUuid(bookUuid);
        String directFileUrl = bookMeta != null ? bookMeta.getFileUrl() : null;
        File tempEpub = new File(resolveBookDir(bookUuid, true), "book." + myGen + ".epub.tmp");

        YandexBooksApiClient.DownloadResult dlResult = apiClient.downloadBookEpubSync(bookUuid, directFileUrl, tempEpub);
        if (!dlResult.success || !tempEpub.exists() || tempEpub.length() < 500) {
            try { if (tempEpub.exists()) tempEpub.delete(); } catch (Throwable ignored) {}
            return dlResult;
        }
        if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
            com.onyx.yandexbooks.core.util.IoQuietly.delete(tempEpub);
            return YandexBooksApiClient.DownloadResult.error("Загрузка отменена");
        }
        synchronized (getBookLock(bookUuid)) {
            if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                com.onyx.yandexbooks.core.util.IoQuietly.delete(tempEpub);
                return YandexBooksApiClient.DownloadResult.error("Загрузка отменена");
            }
            if (epubFile.exists()) epubFile.delete();
            if (!tempEpub.renameTo(epubFile)) {
                com.onyx.yandexbooks.core.util.IoQuietly.delete(tempEpub);
                return YandexBooksApiClient.DownloadResult.error("Не удалось сохранить файл книги");
            }
        }

        try {
            EpubParser.ParseResult parsed = EpubParser.parseEpubFull(epubFile, getEpubFontsDir(bookUuid), cancelFlag, true);
            if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                return YandexBooksApiClient.DownloadResult.error("Загрузка отменена");
            }
            if (parsed == null || parsed.chapters.isEmpty()) {
                synchronized (getBookLock(bookUuid)) {
                    if (isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                        com.onyx.yandexbooks.core.util.IoQuietly.delete(epubFile);
                        dbHelper.updateBookDownloaded(bookUuid, false);
                    }
                }
                return YandexBooksApiClient.DownloadResult.error("Не удалось извлечь главы из книги");
            }

            List<Chapter> saved = saveParsedBookChapters(bookUuid, parsed, cancelFlag, myGen, startEpoch, true);
            if (saved == null || saved.isEmpty()) {
                return YandexBooksApiClient.DownloadResult.error("Загрузка отменена");
            }
            exportToPublicBooksDir(epubFile, bookUuid, bookTitle);

            return YandexBooksApiClient.DownloadResult.ok(epubFile);
        } catch (Throwable e) {
            Log.e(TAG, "Error in sync EPUB processing for " + bookUuid, e);
            synchronized (getBookLock(bookUuid)) {
                if (isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                    com.onyx.yandexbooks.core.util.IoQuietly.delete(epubFile);
                    dbHelper.updateBookDownloaded(bookUuid, false);
                }
            }
            return YandexBooksApiClient.DownloadResult.error("Ошибка парсинга: " + e.getMessage());
        }
    }

    /**
     * Загрузка книги (EPUB) и извлечение глав.
     * Парсинг выполняется на выделенном пуле bookPrepExecutor (без конкуренции с загрузкой обложек),
     * а экспорт копии в /sdcard/Books/YandexBooks/ выполняется асинхронно после открытия книги.
     */
    public void downloadBookAsync(final String bookUuid, final String bookTitle, final DownloadProgressCallback callback) {
        final File targetBookDir = resolveBookDir(bookUuid, true);
        final File epubFile = new File(targetBookDir, "book.epub");
        final long startEpoch = getDeleteEpoch(bookUuid);
        final long myGen = nextPrepGeneration(bookUuid);
        final java.util.concurrent.atomic.AtomicBoolean cancelFlag = createFreshCancelFlag(bookUuid);
        Book bookMeta = dbHelper.getBookByUuid(bookUuid);
        String directFileUrl = bookMeta != null ? bookMeta.getFileUrl() : null;
        boolean isUserBook = bookMeta != null && (bookMeta.isUserBook() || "user_books".equals(bookMeta.getShelfType()));
        final File genTempFile = new File(targetBookDir, "book." + myGen + ".epub.tmp");

        notifyInFlightStage(bookUuid, "Скачивание файла книги...");
        apiClient.downloadBookEpub(bookUuid, directFileUrl, isUserBook, genTempFile, new YandexBooksApiClient.ApiCallback<File>() {
            @Override
            public void onSuccess(final File tempDownloadedFile) {
                final File downloadedFile;
                synchronized (getBookLock(bookUuid)) {
                    if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                        com.onyx.yandexbooks.core.util.IoQuietly.delete(tempDownloadedFile);
                        downloadedFile = null;
                    } else {
                        if (epubFile.exists()) epubFile.delete();
                        if (tempDownloadedFile.renameTo(epubFile) && epubFile.exists()) {
                            downloadedFile = epubFile;
                        } else {
                            com.onyx.yandexbooks.core.util.IoQuietly.delete(tempDownloadedFile);
                            downloadedFile = null;
                        }
                    }
                }
                if (downloadedFile == null) {
                    if (callback != null) {
                        callback.onError("Загрузка отменена");
                    }
                    return;
                }
                notifyInFlightStage(bookUuid, "Разбор глав и оглавления...");
                bookPrepExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                            mainHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (callback != null) callback.onError("Загрузка отменена");
                                }
                            });
                            return;
                        }
                        List<Chapter> parsedChapters = null;
                        EpubParser.ParseResult parsedRef = null;
                        final String[] parseErrorMsg = new String[]{null};
                        long t0 = System.currentTimeMillis();
                        android.os.PowerManager.WakeLock prepWakeLock = acquirePrepWakeLock();
                        try {
                            // Фаза 1: быстрый разбор глав и оглавления без блокирующих сносок/шрифтов
                            EpubParser.ParseResult parsed = EpubParser.parseEpubFull(downloadedFile, null, cancelFlag, false);
                            if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                                mainHandler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (callback != null) callback.onError("Загрузка отменена");
                                    }
                                });
                                return;
                            }
                            if (parsed == null || parsed.chapters.isEmpty() || parsed.drmProtected) {
                                long fLen = downloadedFile.exists() ? downloadedFile.length() : 0L;
                                if (parsed != null && (parsed.drmProtected || parsed.errorDetail != null)) {
                                    parseErrorMsg[0] = (parsed.errorDetail != null && !parsed.errorDetail.trim().isEmpty())
                                            ? parsed.errorDetail.trim()
                                            : "Книга защищена DRM и не может быть открыта.";
                                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Book blocked/invalid: " + parseErrorMsg[0]);
                                } else {
                                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Parsed 0 chapters from downloaded book (" + fLen + " B)");
                                }
                                synchronized (getBookLock(bookUuid)) {
                                    if (isPrepActive(bookUuid, myGen, startEpoch, cancelFlag) && downloadedFile.exists()) {
                                        com.onyx.yandexbooks.core.util.IoQuietly.delete(downloadedFile);
                                        dbHelper.updateBookDownloaded(bookUuid, false);
                                    }
                                }
                            } else {
                                long tSave0 = System.currentTimeMillis();
                                parsedChapters = saveParsedBookChapters(bookUuid, parsed, cancelFlag, myGen, startEpoch, false);
                                parsedRef = parsed;
                                if (parsedChapters != null && !parsedChapters.isEmpty()) {
                                    long nowMs = System.currentTimeMillis();
                                    long saveMs = nowMs - tSave0;
                                    long totalMs = nowMs - t0;
                                    long parseMs = Math.max(0L, totalMs - saveMs);
                                    com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "Book parsed OK: chapters=" + parsedChapters.size()
                                            + ", parseMs=" + parseMs + ", saveMs=" + saveMs + ", ms=" + totalMs);
                                }
                            }
                        } catch (Throwable e) {
                            Log.e(TAG, "Error parsing downloaded EPUB", e);
                            com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "Error parsing downloaded book", e);
                            synchronized (getBookLock(bookUuid)) {
                                if (isPrepActive(bookUuid, myGen, startEpoch, cancelFlag) && downloadedFile.exists()) {
                                    com.onyx.yandexbooks.core.util.IoQuietly.delete(downloadedFile);
                                    dbHelper.updateBookDownloaded(bookUuid, false);
                                }
                            }
                        } finally {
                            releasePrepWakeLock(prepWakeLock);
                        }

                        final List<Chapter> finalChapters = parsedChapters;
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                                    if (callback != null) callback.onError("Загрузка отменена");
                                    return;
                                }
                                if (finalChapters != null && !finalChapters.isEmpty()) {
                                    if (callback != null) {
                                        callback.onProgress(finalChapters.size(), finalChapters.size());
                                        callback.onComplete();
                                    }
                                } else {
                                    if (callback != null) {
                                        callback.onError(parseErrorMsg[0] != null
                                                ? parseErrorMsg[0]
                                                : "Не удалось извлечь текст из книги");
                                    }
                                }
                            }
                        });

                        // Фаза 2 (фоновая): сноски, встроенные шрифты, сохранение обложки для офлайна и экспорт в /sdcard/Books/YandexBooks/
                        if (finalChapters != null && !finalChapters.isEmpty() && isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                            scheduleBackgroundExtrasExtraction(bookUuid, downloadedFile, parsedRef.chapters, startEpoch, myGen, cancelFlag);
                            backgroundMaintExecutor.execute(new Runnable() {
                                @Override
                                public void run() {
                                    if (getDeleteEpoch(bookUuid) == startEpoch && downloadedFile.exists()) {
                                        Book meta = dbHelper.getBookByUuid(bookUuid);
                                        com.onyx.yandexbooks.core.ui.CoverLoader.getInstance(context)
                                                .ensurePersistentCoverForDownloadedBook(
                                                        bookUuid,
                                                        meta != null ? meta.getCoverUrl() : null);
                                        exportToPublicBooksDir(downloadedFile, bookUuid, bookTitle);
                                    }
                                }
                            });
                        }
                    }
                });
            }

            @Override
            public void onError(String errorMessage) {
                if (callback != null) {
                    callback.onError(errorMessage);
                }
            }
        });
    }

    private void notifyInFlightReady(
            final String bookUuid,
            final InFlightPrepEntry expectedEntry,
            final List<Chapter> chapters) {
        final InFlightPrepEntry entry;
        if (expectedEntry != null) {
            inFlightPrep.remove(bookUuid, expectedEntry);
            entry = expectedEntry;
        } else {
            entry = inFlightPrep.remove(bookUuid);
        }
        inFlightStageListeners.remove(bookUuid);
        if (entry == null) return;
        final List<BookReadyCallback> copy;
        synchronized (entry) {
            if (entry.completed) return;
            entry.completed = true;
            entry.resultChapters = chapters;
            copy = new ArrayList<>(entry.waiters);
            entry.waiters.clear();
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                for (BookReadyCallback cb : copy) {
                    if (cb != null) {
                        try {
                            cb.onReady(chapters);
                        } catch (Throwable t) {
                            Log.e(TAG, "Unhandled error in BookReadyCallback.onReady", t);
                            com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "BookReadyCallback.onReady error", t);
                        }
                    }
                }
            }
        });
    }

    private void notifyInFlightError(
            final String bookUuid,
            final InFlightPrepEntry expectedEntry,
            final String message) {
        final InFlightPrepEntry entry;
        if (expectedEntry != null) {
            inFlightPrep.remove(bookUuid, expectedEntry);
            entry = expectedEntry;
        } else {
            entry = inFlightPrep.remove(bookUuid);
        }
        inFlightStageListeners.remove(bookUuid);
        if (entry == null) return;
        final List<BookReadyCallback> copy;
        synchronized (entry) {
            if (entry.completed) return;
            entry.completed = true;
            entry.errorMessage = message;
            copy = new ArrayList<>(entry.waiters);
            entry.waiters.clear();
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                for (BookReadyCallback cb : copy) {
                    if (cb != null) {
                        try {
                            cb.onError(message);
                        } catch (Throwable t) {
                            Log.e(TAG, "Unhandled error in BookReadyCallback.onError", t);
                            com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "BookReadyCallback.onError error", t);
                        }
                    }
                }
            }
        });
    }

    private void attachWaiterOrDeliverCompleted(final InFlightPrepEntry entry, final BookReadyCallback callback) {
        if (entry == null || callback == null) return;
        final boolean alreadyCompleted;
        final List<Chapter> completedChapters;
        final String completedError;
        synchronized (entry) {
            if (!entry.completed) {
                entry.waiters.add(callback);
                return;
            }
            alreadyCompleted = true;
            completedChapters = entry.resultChapters;
            completedError = entry.errorMessage;
        }
        if (alreadyCompleted) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (completedChapters != null) {
                        callback.onReady(completedChapters);
                    } else {
                        callback.onError(completedError != null ? completedError : "Ошибка подготовки книги");
                    }
                }
            });
        }
    }

    /**
     * Обеспечивает готовность книги к чтению (берет из локального кэша или скачивает).
     * Дедуплицирует параллельные запросы на подготовку одной и той же книги.
     */
    public void ensureBookReady(final String bookUuid, final String bookTitle, final BookReadyCallback callback) {
        ensureBookReady(bookUuid, bookTitle, callback, null);
    }

    public void ensureBookReady(final String bookUuid, final String bookTitle, final BookReadyCallback callback,
                                final PrepStageListener stageListener) {
        final File epub = getEpubFile(bookUuid);
        List<Chapter> chapters = dbHelper.getChapters(bookUuid);

        if (isBookDownloaded(bookUuid) && chapters != null && !chapters.isEmpty()
                && isChapterCacheValid(bookUuid, chapters)) {
            if (callback != null) {
                callback.onReady(chapters);
            }
            return;
        }

        // Дедупликация параллельных запусков для одного bookUuid (например, после «Отмена» и повторного нажатия)
        final InFlightPrepEntry newEntry = new InFlightPrepEntry();
        if (callback != null) newEntry.waiters.add(callback);
        InFlightPrepEntry existingEntry = inFlightPrep.putIfAbsent(bookUuid, newEntry);
        if (stageListener != null) {
            List<PrepStageListener> newStageList = new ArrayList<>();
            newStageList.add(stageListener);
            List<PrepStageListener> existingStageList = inFlightStageListeners.putIfAbsent(bookUuid, newStageList);
            if (existingStageList != null) {
                synchronized (existingStageList) {
                    existingStageList.add(stageListener);
                }
            }
        }
        if (existingEntry != null) {
            attachWaiterOrDeliverCompleted(existingEntry, callback);
            return;
        }

        BookReadyCallback sharedCallback = new BookReadyCallback() {
            @Override
            public void onReady(List<Chapter> chs) {
                notifyInFlightReady(bookUuid, newEntry, chs);
            }

            @Override
            public void onError(String message) {
                notifyInFlightError(bookUuid, newEntry, message);
            }
        };

        // Если EPUB/FB2 файл уже на устройстве, но список глав отсутствует или повреждён
        // (устаревший формат не блокирует вход — обновление выполняется в фоне внутри ReaderActivity):
        if (epub.exists() && epub.length() > 500 && EpubParser.isSupportedBookFile(epub)
                && (chapters == null || chapters.isEmpty() || !isChapterCacheValid(bookUuid, chapters))) {
            com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "ensureBookReady: reparse existing (" + epub.length() + " B)");
            reparseAndSaveBookInternal(bookUuid, bookTitle, sharedCallback);
            return;
        }
        if (epub.exists() && !EpubParser.isSupportedBookFile(epub)) {
            synchronized (getBookLock(bookUuid)) {
                com.onyx.yandexbooks.core.util.IoQuietly.delete(epub);
                dbHelper.updateBookDownloaded(bookUuid, false);
            }
        }

        // Скачиваем книгу
        com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "ensureBookReady: download");
        downloadBookAsync(bookUuid, bookTitle, new DownloadProgressCallback() {
            @Override
            public void onProgress(int downloadedCount, int totalCount) {}

            @Override
            public void onComplete() {
                List<Chapter> chs = dbHelper.getChapters(bookUuid);
                if (chs != null && !chs.isEmpty()) {
                    notifyInFlightReady(bookUuid, newEntry, chs);
                } else {
                    notifyInFlightError(bookUuid, newEntry, "Книга загружена, но главы не найдены");
                }
            }

            @Override
            public void onError(String message) {
                notifyInFlightError(bookUuid, newEntry, message);
            }
        });
    }

    /**
     * Принудительно парсит существующий локальный EPUB/FB2 файл и обновляет список глав в базе данных.
     * Дедуплицируется через inFlightPrep, чтобы два экрана не парсили один и тот же файл одновременно.
     */
    public void reparseAndSaveBook(final String bookUuid, final String bookTitle, final BookReadyCallback callback) {
        final InFlightPrepEntry newEntry = new InFlightPrepEntry();
        if (callback != null) newEntry.waiters.add(callback);
        InFlightPrepEntry existingEntry = inFlightPrep.putIfAbsent(bookUuid, newEntry);
        if (existingEntry != null) {
            attachWaiterOrDeliverCompleted(existingEntry, callback);
            return;
        }
        BookReadyCallback sharedCallback = new BookReadyCallback() {
            @Override
            public void onReady(List<Chapter> chs) {
                notifyInFlightReady(bookUuid, newEntry, chs);
            }

            @Override
            public void onError(String message) {
                notifyInFlightError(bookUuid, newEntry, message);
            }
        };
        reparseAndSaveBookInternal(bookUuid, bookTitle, sharedCallback);
    }

    /**
     * Тихое фоновое обновление устаревшего кэша (например format_v205 -> format_v210)
     * на выделенном низкоприоритетном исполнителе, не блокирующем открытие книг.
     */
    public void reparseInBackgroundIfStale(final String bookUuid, final String bookTitle, final BookReadyCallback onUpgraded) {
        if (bookUuid == null || bookUuid.trim().isEmpty() || isFormattedCacheCurrent(bookUuid)) {
            return;
        }
        final File epub = getEpubFile(bookUuid);
        if (epub == null || !epub.exists() || epub.length() <= 500) {
            return;
        }
        if (bgUpgradeInFlight.putIfAbsent(bookUuid, Boolean.TRUE) != null) {
            return;
        }
        final long startEpoch = getDeleteEpoch(bookUuid);
        backgroundMaintExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (isFormattedCacheCurrent(bookUuid) || getDeleteEpoch(bookUuid) != startEpoch || !epub.exists()) {
                        return;
                    }
                    if (!EpubParser.isSupportedBookFile(epub)) {
                        return;
                    }
                    long t0 = System.currentTimeMillis();
                    EpubParser.ParseResult parsed = EpubParser.parseEpubFull(epub, getEpubFontsDir(bookUuid));
                    if (getDeleteEpoch(bookUuid) != startEpoch || !epub.exists()) {
                        return;
                    }
                    if (parsed != null && parsed.chapters != null && !parsed.chapters.isEmpty()) {
                        final List<Chapter> upgraded = saveParsedBookChapters(bookUuid, parsed, null, -1L, startEpoch, true);
                        if (upgraded == null || upgraded.isEmpty()) {
                            return;
                        }
                        com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "Bg format upgrade OK: chapters=" + upgraded.size()
                                + ", ms=" + (System.currentTimeMillis() - t0));
                        if (onUpgraded != null) {
                            mainHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    try { onUpgraded.onReady(upgraded); } catch (Throwable ignored) {}
                                }
                            });
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Background format upgrade skipped for " + bookUuid, t);
                } finally {
                    bgUpgradeInFlight.remove(bookUuid);
                }
            }
        });
    }

    private void reparseAndSaveBookInternal(final String bookUuid, final String bookTitle, final BookReadyCallback callback) {
        final File epub = getEpubFile(bookUuid);
        final long startEpoch = getDeleteEpoch(bookUuid);
        final long myGen = nextPrepGeneration(bookUuid);
        final java.util.concurrent.atomic.AtomicBoolean cancelFlag = createFreshCancelFlag(bookUuid);
        if (epub != null && epub.exists() && epub.length() > 500 && EpubParser.isSupportedBookFile(epub)) {
            notifyInFlightStage(bookUuid, "Разбор глав и оглавления...");
            bookPrepExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (callback != null) callback.onError("Загрузка отменена");
                            }
                        });
                        return;
                    }
                    List<Chapter> parsedChapters = null;
                    EpubParser.ParseResult parsedRef = null;
                    final String[] parseErrorMsg = new String[]{null};
                    final boolean[] parseDrmBlocked = new boolean[]{false};
                    long t0 = System.currentTimeMillis();
                    android.os.PowerManager.WakeLock prepWakeLock = acquirePrepWakeLock();
                    try {
                        // Фаза 1: быстрый разбор глав и оглавления без блокирующих сносок/шрифтов
                        EpubParser.ParseResult parsed = EpubParser.parseEpubFull(epub, null, cancelFlag, false);
                        if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                            mainHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (callback != null) callback.onError("Загрузка отменена");
                                }
                            });
                            return;
                        }
                        if (parsed == null || parsed.chapters.isEmpty() || parsed.drmProtected) {
                            if (parsed != null && (parsed.drmProtected || parsed.errorDetail != null)) {
                                parseDrmBlocked[0] = parsed.drmProtected;
                                parseErrorMsg[0] = (parsed.errorDetail != null && !parsed.errorDetail.trim().isEmpty())
                                        ? parsed.errorDetail.trim()
                                        : "Книга защищена DRM и не может быть открыта.";
                                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Reparse blocked/invalid: " + parseErrorMsg[0]);
                            } else {
                                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Reparse produced 0 chapters (" + (epub.exists() ? epub.length() : 0L) + " B)");
                            }
                            synchronized (getBookLock(bookUuid)) {
                                if (isPrepActive(bookUuid, myGen, startEpoch, cancelFlag) && epub.exists()) {
                                    com.onyx.yandexbooks.core.util.IoQuietly.delete(epub);
                                    dbHelper.updateBookDownloaded(bookUuid, false);
                                }
                            }
                        } else {
                            long tSave0 = System.currentTimeMillis();
                            parsedChapters = saveParsedBookChapters(bookUuid, parsed, cancelFlag, myGen, startEpoch, false);
                            parsedRef = parsed;
                            if (parsedChapters != null && !parsedChapters.isEmpty()) {
                                long nowMs = System.currentTimeMillis();
                                long saveMs = nowMs - tSave0;
                                long totalMs = nowMs - t0;
                                long parseMs = Math.max(0L, totalMs - saveMs);
                                com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "Reparse OK: chapters=" + parsedChapters.size()
                                        + ", parseMs=" + parseMs + ", saveMs=" + saveMs + ", ms=" + totalMs);
                            }
                        }
                    } catch (Throwable e) {
                        Log.e(TAG, "Error reparsing EPUB", e);
                        com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "Error reparsing book", e);
                        synchronized (getBookLock(bookUuid)) {
                            if (isPrepActive(bookUuid, myGen, startEpoch, cancelFlag) && epub.exists()) {
                                com.onyx.yandexbooks.core.util.IoQuietly.delete(epub);
                                dbHelper.updateBookDownloaded(bookUuid, false);
                            }
                        }
                    } finally {
                        releasePrepWakeLock(prepWakeLock);
                    }

                    final List<Chapter> res = parsedChapters;
                    final EpubParser.ParseResult finalParsedRef = parsedRef;
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isPrepActive(bookUuid, myGen, startEpoch, cancelFlag)) {
                                if (callback != null) callback.onError("Загрузка отменена");
                                return;
                            }
                            if (res != null && !res.isEmpty()) {
                                if (callback != null) callback.onReady(res);
                                if (finalParsedRef != null && finalParsedRef.chapters != null) {
                                    scheduleBackgroundExtrasExtraction(bookUuid, epub, finalParsedRef.chapters, startEpoch, myGen, cancelFlag);
                                }
                            } else if (parseDrmBlocked[0] || parseErrorMsg[0] != null) {
                                if (callback != null) {
                                    callback.onError(parseErrorMsg[0] != null
                                            ? parseErrorMsg[0]
                                            : "Книга защищена DRM и не может быть открыта.");
                                }
                            } else {
                                // Если повторный парсинг не удался, скачиваем заново
                                downloadBookAsync(bookUuid, bookTitle, new DownloadProgressCallback() {
                                    @Override
                                    public void onProgress(int downloadedCount, int totalCount) {}
                                    @Override
                                    public void onComplete() {
                                        List<Chapter> chs = dbHelper.getChapters(bookUuid);
                                        if (chs != null && !chs.isEmpty()) {
                                            if (callback != null) callback.onReady(chs);
                                        } else {
                                            if (callback != null) callback.onError("Книга загружена, но главы не найдены");
                                        }
                                    }
                                    @Override
                                    public void onError(String message) {
                                        if (callback != null) callback.onError(message);
                                    }
                                });
                            }
                        }
                    });
                }
            });
        } else {
            downloadBookAsync(bookUuid, bookTitle, new DownloadProgressCallback() {
                @Override
                public void onProgress(int downloadedCount, int totalCount) {}
                @Override
                public void onComplete() {
                    List<Chapter> chs = dbHelper.getChapters(bookUuid);
                    if (chs != null && !chs.isEmpty()) {
                        if (callback != null) callback.onReady(chs);
                    } else {
                        if (callback != null) callback.onError("Книга загружена, но главы не найдены");
                    }
                }
                @Override
                public void onError(String message) {
                    if (callback != null) callback.onError(message);
                }
            });
        }
    }

    public File getPublicEpubFile(String title) {
        return getPublicEpubFile(null, title);
    }

    public File getPublicEpubFile(String bookUuid, String title) {
        File extStorage = Environment.getExternalStorageDirectory();
        if (extStorage != null) {
            File yandexBooksDir = new File(extStorage, "Books/YandexBooks");
            String cleanName = (title != null ? title : "book").replaceAll("[\\\\/:*?\"<>|]", "_");
            if (cleanName.length() > 60) {
                cleanName = cleanName.substring(0, 60);
            }
            String suffix = "";
            if (bookUuid != null && !bookUuid.trim().isEmpty()) {
                String safeUuid = bookUuid.trim().replaceAll("[^A-Za-z0-9_-]", "");
                if (safeUuid.length() > 8) {
                    safeUuid = safeUuid.substring(0, 8);
                }
                if (!safeUuid.isEmpty()) {
                    suffix = "_" + safeUuid;
                }
            }
            return new File(yandexBooksDir, cleanName + suffix + ".epub");
        }
        return null;
    }

    public File ensurePublicEpubFile(String bookUuid, String bookTitle) {
        File publicFile = getPublicEpubFile(bookUuid, bookTitle);
        if (publicFile != null && publicFile.exists() && publicFile.length() > 500) {
            return publicFile;
        }
        File privateEpub = getEpubFile(bookUuid);
        if (privateEpub.exists() && privateEpub.length() > 500) {
            return exportToPublicBooksDir(privateEpub, bookUuid, bookTitle);
        }
        return null;
    }

    public File exportToPublicBooksDir(File sourceEpub, String title) {
        return exportToPublicBooksDir(sourceEpub, null, title);
    }

    public File exportToPublicBooksDir(File sourceEpub, String bookUuid, String title) {
        if (sourceEpub == null || !sourceEpub.exists()) return null;
        final long startEpoch = bookUuid != null ? getDeleteEpoch(bookUuid) : 0L;
        Object lockObj = bookUuid != null ? getBookLock(bookUuid) : this;
        try {
            File extStorage = Environment.getExternalStorageDirectory();
            File yandexBooksDir = extStorage != null ? new File(extStorage, "Books/YandexBooks") : null;
            if (yandexBooksDir != null && (yandexBooksDir.exists() || yandexBooksDir.mkdirs())) {
                File destFile = getPublicEpubFile(bookUuid, title);
                if (destFile == null) {
                    return null;
                }
                boolean exportedOk = false;
                synchronized (lockObj) {
                    if (bookUuid != null && getDeleteEpoch(bookUuid) != startEpoch) {
                        return null;
                    }
                    File tmpFile = new File(destFile.getAbsolutePath() + ".tmp." + Thread.currentThread().getId());
                    copyFile(sourceEpub, tmpFile);
                    if (tmpFile.exists() && tmpFile.length() > 500) {
                        if (destFile.exists()) destFile.delete();
                        exportedOk = tmpFile.renameTo(destFile) && destFile.exists();
                    }
                    if (!exportedOk && tmpFile.exists()) {
                        tmpFile.delete();
                    }
                }
                if (!exportedOk) {
                    return null;
                }
                Log.d(TAG, "Exported EPUB to: " + destFile.getAbsolutePath());

                // Регистрация в системном медиа-сканере Onyx для появления в Библиотеке
                android.media.MediaScannerConnection.scanFile(
                        context,
                        new String[]{ destFile.getAbsolutePath() },
                        new String[]{ "application/epub+zip" },
                        null
                );

                return destFile;
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to export EPUB to public Books directory", e);
        }
        return null;
    }

    public static final String[] ALREADER_PACKAGES = new String[]{
            "com.neverland.alreader",
            "com.neverland.alreaderx",
            "com.neverland.alreaderxpro",
            "com.neverland.alreader.onyx",
            "ru.alreader"
    };

    public static final String[] NEOREADER_PACKAGES = new String[]{
            "com.onyx.kreader",
            "com.onyx.reader",
            "cn.onyxsdk.neoreader"
    };

    private static void disableFileUriExposureIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            try {
                java.lang.reflect.Method m = android.os.StrictMode.class.getMethod("disableDeathOnFileUriExposure");
                m.invoke(null);
            } catch (Throwable ignored) {
                try {
                    android.os.StrictMode.setVmPolicy(new android.os.StrictMode.VmPolicy.Builder().build());
                } catch (Throwable ignored2) {}
            }
        }
    }

    public static String findInstalledPackage(Context context, String[] candidates) {
        if (context == null || candidates == null) return null;
        android.content.pm.PackageManager pm = context.getPackageManager();
        for (String pkg : candidates) {
            try {
                pm.getPackageInfo(pkg, 0);
                return pkg;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static String findMatchingEpubHandler(Context context, android.content.Intent intent, String[] keywords) {
        if (context == null || intent == null || keywords == null) return null;
        try {
            android.content.pm.PackageManager pm = context.getPackageManager();
            java.util.List<android.content.pm.ResolveInfo> handlers = pm.queryIntentActivities(intent, 0);
            if (handlers != null) {
                for (android.content.pm.ResolveInfo ri : handlers) {
                    if (ri.activityInfo == null || ri.activityInfo.packageName == null) continue;
                    String pkg = ri.activityInfo.packageName.toLowerCase();
                    for (String kw : keywords) {
                        if (pkg.contains(kw)) {
                            return ri.activityInfo.packageName;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static boolean openInSystemReader(android.app.Activity activity, File epubFile) {
        return openInSystemReader(activity, epubFile, 0.0, 0, null);
    }

    public static boolean openInSystemReader(android.app.Activity activity, File epubFile, double percent, int chapterIndex) {
        String mode = null;
        if (activity != null) {
            mode = new AppSettings(activity).getReaderMode();
        }
        return openInSystemReader(activity, epubFile, percent, chapterIndex, mode);
    }

    private static android.content.Intent buildEpubViewIntent(android.net.Uri uri, double percent, int chapterIndex) {
        android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/epub+zip");
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (percent > 0.0) {
            intent.putExtra("percent", (float) percent);
            intent.putExtra("position", (int) Math.round(percent * 100.0));
            intent.putExtra("progress", (float) (percent / 100.0));
            intent.putExtra("chapter", Math.max(0, chapterIndex));
            intent.putExtra("chapter_index", Math.max(0, chapterIndex));
            intent.putExtra("org.geometerplus.zlibrary.ui.android.action.VIEW", uri);
        }
        return intent;
    }

    private static boolean tryLaunchWithIntent(android.app.Activity activity, android.content.Intent intent,
                                               android.net.Uri uri, double percent, String targetReaderMode) {
        if (activity == null || intent == null) return false;

        // 0. Если явно запрошен системный выбор приложения (Chooser)
        if (AppSettings.READER_MODE_CHOOSER.equalsIgnoreCase(targetReaderMode)) {
            try {
                android.content.Intent chooser = android.content.Intent.createChooser(intent, "Выберите приложение для чтения:");
                chooser.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                chooser.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                activity.startActivity(chooser);
                return true;
            } catch (Exception e) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Chooser reader launch failed: " + e.getMessage());
            }
        }

        // 0.1. Если явно выбран AlReader или NeoReader — проверяем установленные пакеты и перечень обработчиков EPUB
        if (AppSettings.READER_MODE_ALREADER.equalsIgnoreCase(targetReaderMode)) {
            String alPkg = findInstalledPackage(activity, ALREADER_PACKAGES);
            if (alPkg == null) {
                alPkg = findMatchingEpubHandler(activity, intent, new String[]{"alreader", "neverland"});
            }
            if (alPkg != null) {
                try {
                    if ("content".equalsIgnoreCase(uri.getScheme())) {
                        activity.grantUriPermission(alPkg, uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    }
                    android.content.Intent direct = new android.content.Intent(intent);
                    direct.setPackage(alPkg);
                    activity.startActivity(direct);
                    return true;
                } catch (Exception e) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "AlReader launch failed: " + e.getMessage());
                }
            }
            try {
                android.content.Intent chooser = android.content.Intent.createChooser(intent, "AlReader не найден — выберите ридер:");
                chooser.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                chooser.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                activity.startActivity(chooser);
                return true;
            } catch (Exception e) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "AlReader chooser launch failed: " + e.getMessage());
            }
        } else if (AppSettings.READER_MODE_NEOREADER.equalsIgnoreCase(targetReaderMode)) {
            String neoPkg = findInstalledPackage(activity, NEOREADER_PACKAGES);
            if (neoPkg == null) {
                neoPkg = findMatchingEpubHandler(activity, intent, new String[]{"kreader", "neoreader", "onyx.reader"});
            }
            if (neoPkg != null) {
                try {
                    if ("content".equalsIgnoreCase(uri.getScheme())) {
                        activity.grantUriPermission(neoPkg, uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    }
                    android.content.Intent direct = new android.content.Intent(intent);
                    direct.setPackage(neoPkg);
                    activity.startActivity(direct);
                    return true;
                } catch (Exception e) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "NeoReader launch failed: " + e.getMessage());
                }
            }
        }

        // 1. Прямой запуск системного обработчика (ловим также FileUriExposedException и SecurityException)
        try {
            activity.startActivity(intent);
            return true;
        } catch (Exception e) {
            try {
                android.content.Intent chooser = android.content.Intent.createChooser(intent, "Выберите приложение для чтения:");
                chooser.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                chooser.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                activity.startActivity(chooser);
                return true;
            } catch (Exception ex) {
                try {
                    android.content.Intent fallback = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                    fallback.setDataAndType(uri, "*/*");
                    fallback.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    fallback.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    if (percent > 0.0) {
                        fallback.putExtra("percent", (float) percent);
                        fallback.putExtra("progress", (float) (percent / 100.0));
                    }
                    activity.startActivity(fallback);
                    return true;
                } catch (Exception e2) {
                    Log.e(TAG, "Intent launch failed for URI " + uri, e2);
                    return false;
                }
            }
        }
    }

    public static boolean openInSystemReader(android.app.Activity activity, File epubFile, double percent, int chapterIndex, String targetReaderMode) {
        if (activity == null || epubFile == null || !epubFile.exists()) {
            return false;
        }
        boolean isAppPrivate = epubFile.getAbsolutePath().startsWith(activity.getFilesDir().getAbsolutePath());
        if (!isAppPrivate) {
            disableFileUriExposureIfNeeded();
            android.net.Uri fileUri = android.net.Uri.fromFile(epubFile);
            if (tryLaunchWithIntent(activity, buildEpubViewIntent(fileUri, percent, chapterIndex), fileUri, percent, targetReaderMode)) {
                return true;
            }
        }
        // ContentProvider URI (безопасно для Android 7–14 без FileUriExposedException и для внутреннего кэша)
        android.net.Uri contentUri = com.onyx.yandexbooks.core.update.LocalFileProvider.getUriForFile(epubFile);
        return tryLaunchWithIntent(activity, buildEpubViewIntent(contentUri, percent, chapterIndex), contentUri, percent, targetReaderMode);
    }

    /**
     * Быстрый замер габаритов изображений (PNG/JPG/GIF/WEBP) внутри EPUB без декодирования пикселей.
     * Используется пагинатором для отличия декоративных виньеток заголовков от полностраничных иллюстраций.
     */
    public void warmupImageDimensionsFromEpub(String bookUuid) {
        if (bookUuid == null || bookUuid.trim().isEmpty()) return;
        File fb2Dir = new File(resolveBookDir(bookUuid, false), "fb2_images");
        if (fb2Dir.exists() && fb2Dir.isDirectory()) {
            File[] fb2Files = fb2Dir.listFiles();
            if (fb2Files != null) {
                BitmapFactory.Options fb2Opts = new BitmapFactory.Options();
                for (File f : fb2Files) {
                    if (f == null || !f.isFile() || f.length() == 0) continue;
                    fb2Opts.inJustDecodeBounds = true;
                    fb2Opts.outWidth = 0;
                    fb2Opts.outHeight = 0;
                    BitmapFactory.decodeFile(f.getAbsolutePath(), fb2Opts);
                    if (fb2Opts.outWidth > 0 && fb2Opts.outHeight > 0) {
                        int[] dims = new int[]{fb2Opts.outWidth, fb2Opts.outHeight};
                        imageDimCache.put(bookUuid + ":fb2_bin:" + f.getName(), dims);
                        imageDimCache.put(bookUuid + ":__file__:" + f.getName().toLowerCase(java.util.Locale.US), dims);
                    }
                }
            }
        }
        File epubFile = getEpubFile(bookUuid);
        if (!epubFile.exists() || epubFile.length() == 0) return;
        ZipFile zip = null;
        try {
            zip = EpubParser.openZipFileSafe(epubFile);
            com.onyx.yandexbooks.core.epub.ArchiveSafetyGuard.validateZipArchive(zip);
            Enumeration<? extends ZipEntry> en = zip.entries();
            BitmapFactory.Options opts = new BitmapFactory.Options();
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                String name = ze.getName();
                if (name == null) continue;
                String lower = name.toLowerCase(java.util.Locale.US);
                if (!lower.endsWith(".png") && !lower.endsWith(".jpg") && !lower.endsWith(".jpeg")
                        && !lower.endsWith(".gif") && !lower.endsWith(".webp")) {
                    continue;
                }
                String key = bookUuid + ":" + name.trim();
                if (imageDimCache.containsKey(key)) continue;
                opts.inJustDecodeBounds = true;
                opts.outWidth = 0;
                opts.outHeight = 0;
                InputStream is = null;
                try {
                    is = zip.getInputStream(ze);
                    BitmapFactory.decodeStream(is, null, opts);
                    if (opts.outWidth > 0 && opts.outHeight > 0) {
                        int[] dims = new int[]{opts.outWidth, opts.outHeight};
                        imageDimCache.put(key, dims);
                        imageDimCache.put(bookUuid + ":__file__:" + (lower.contains("/") ? lower.substring(lower.lastIndexOf('/') + 1) : lower), dims);
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (is != null) {
                        com.onyx.yandexbooks.core.util.IoQuietly.close(is);
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (zip != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(zip);
            }
        }
    }

    public int[] getImageDimensionsFromEpub(String bookUuid, String zipPath) {
        if (bookUuid == null || zipPath == null || zipPath.trim().isEmpty()) return null;
        String cleanPath = zipPath.trim();
        String key = bookUuid + ":" + cleanPath;
        int[] cached = imageDimCache.get(key);
        if (cached != null) {
            return (cached[0] > 0 && cached[1] > 0) ? cached : null;
        }
        String lower = cleanPath.toLowerCase(java.util.Locale.US);
        String fileKey = bookUuid + ":__file__:" + (lower.contains("/") ? lower.substring(lower.lastIndexOf('/') + 1) : lower);
        cached = imageDimCache.get(fileKey);
        if (cached != null && cached[0] > 0 && cached[1] > 0) {
            imageDimCache.put(key, cached);
            return cached;
        }

        File fb2Img = cleanPath.startsWith("fb2_bin:") ? resolveFb2BinaryFile(bookUuid, cleanPath) : null;
        if (fb2Img != null) {
            BitmapFactory.Options fb2Opts = new BitmapFactory.Options();
            fb2Opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(fb2Img.getAbsolutePath(), fb2Opts);
            if (fb2Opts.outWidth > 0 && fb2Opts.outHeight > 0) {
                int[] dims = new int[]{fb2Opts.outWidth, fb2Opts.outHeight};
                imageDimCache.put(key, dims);
                imageDimCache.put(fileKey, dims);
                return dims;
            }
            imageDimCache.put(key, new int[]{-1, -1});
            return null;
        }

        File epubFile = getEpubFile(bookUuid);
        if (!epubFile.exists() || epubFile.length() == 0) {
            return null;
        }
        ZipFile zip = null;
        try {
            zip = EpubParser.openZipFileSafe(epubFile);
            ZipEntry entry = zip.getEntry(cleanPath);
            if (entry == null) {
                String targetFileName = lower.contains("/") ? lower.substring(lower.lastIndexOf('/') + 1) : lower;
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry ze = en.nextElement();
                    String name = ze.getName().toLowerCase(java.util.Locale.US);
                    if (name.equals(lower) || name.endsWith("/" + lower) || name.endsWith("/" + targetFileName)) {
                        entry = ze;
                        break;
                    }
                }
            }
            if (entry == null) {
                imageDimCache.put(key, new int[]{-1, -1});
                return null;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            InputStream is = null;
            try {
                is = zip.getInputStream(entry);
                BitmapFactory.decodeStream(is, null, opts);
            } finally {
                if (is != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(is);
                }
            }
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                int[] dims = new int[]{opts.outWidth, opts.outHeight};
                imageDimCache.put(key, dims);
                imageDimCache.put(fileKey, dims);
                return dims;
            }
            imageDimCache.put(key, new int[]{-1, -1});
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (zip != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(zip);
            }
        }
    }

    private static final int MAX_CACHED_IMAGE_SIDE_PX = 1600;

    private File resolveCompressedImageCacheFile(String bookUuid, String imagePath) {
        File dir = new File(resolveBookDir(bookUuid, false), "img_cache");
        String safeHash = Integer.toHexString(imagePath != null ? imagePath.hashCode() : 0) + "_" + Math.abs(imagePath != null ? imagePath.length() : 0);
        String lower = imagePath != null ? imagePath.toLowerCase(java.util.Locale.US) : "";
        String ext = lower.endsWith(".png") ? ".png" : ".jpg";
        return new File(dir, "img_" + safeHash + ext);
    }

    private void saveDownscaledImageCache(File dest, Bitmap bmp, boolean preferPng) {
        if (dest == null || bmp == null || bmp.isRecycled()) return;
        FileOutputStream fos = null;
        File tmp = null;
        try {
            File parent = dest.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) return;
            tmp = new File(parent, dest.getName() + ".tmp");
            fos = new FileOutputStream(tmp);
            bmp.compress(preferPng ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, 82, fos);
            fos.flush();
            com.onyx.yandexbooks.core.util.IoQuietly.close(fos);
            fos = null;
            if (dest.exists() && !dest.delete()) {
                com.onyx.yandexbooks.core.util.IoQuietly.delete(tmp);
                return;
            }
            if (!tmp.renameTo(dest)) {
                com.onyx.yandexbooks.core.util.IoQuietly.delete(tmp);
            }
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "saveDownscaledImageCache failed: " + t.getMessage());
            if (tmp != null) com.onyx.yandexbooks.core.util.IoQuietly.delete(tmp);
        } finally {
            if (fos != null) com.onyx.yandexbooks.core.util.IoQuietly.close(fos);
        }
    }

    /**
     * Загружает ограниченную по размеру (<= maxSidePx) копию изображения для полноэкранного просмотрщика.
     * Не помещает крупный Bitmap в общий LruCache, чтобы просмотрщик мог безопасно вызвать recycle().
     */
    public Bitmap loadImageForViewer(String bookUuid, String zipPath, int maxSidePx) {
        if (bookUuid == null || zipPath == null || zipPath.trim().isEmpty()) return null;
        String trimmed = zipPath.trim();
        if ("__COVER__".equals(trimmed)) {
            return loadCoverForViewer(bookUuid, maxSidePx);
        }
        int cap = Math.max(400, Math.min(MAX_CACHED_IMAGE_SIDE_PX, maxSidePx));
        File cachedDownscaled = resolveCompressedImageCacheFile(bookUuid, trimmed);
        if (cachedDownscaled.exists() && cachedDownscaled.length() > 0L) {
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                Bitmap b = BitmapFactory.decodeFile(cachedDownscaled.getAbsolutePath(), o);
                if (b != null) return b;
            } catch (OutOfMemoryError oom) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "loadImageForViewer cached OOM: " + oom.getMessage());
            }
        }
        Bitmap res = loadImageFromEpubInternal(bookUuid, trimmed, cap, cap, false);
        if (res == null && trimmed.toLowerCase(java.util.Locale.US).contains("cover")) {
            return loadCoverForViewer(bookUuid, maxSidePx);
        }
        return res;
    }

    /**
     * Загружает отдельную некэшируемую копию обложки (<= maxSidePx) для полноэкранного просмотрщика.
     * Никогда не читает и не пишет imageCache, чтобы просмотрщик мог безопасно вызвать recycle().
     */
    public Bitmap loadCoverForViewer(String bookUuid, int maxSidePx) {
        if (bookUuid == null || bookUuid.trim().isEmpty()) return null;
        int cap = Math.max(400, Math.min(MAX_CACHED_IMAGE_SIDE_PX, maxSidePx));
        String safeUuid = bookUuid.replaceAll("[^A-Za-z0-9._-]", "_");
        File[] candidates = new File[]{
                resolvePersistentCoverFile(context, bookUuid),
                new File(context.getFilesDir(), "library_covers/" + safeUuid + ".jpg"),
                new File(context.getCacheDir(), "book_covers/" + safeUuid + ".jpg"),
                new File(context.getCacheDir(), "covers/" + safeUuid + ".jpg")
        };
        for (File diskCover : candidates) {
            if (diskCover == null || !diskCover.exists() || diskCover.length() <= 0L) continue;
            try {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(diskCover.getAbsolutePath(), opts);
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    opts.inSampleSize = calculateInSampleSize(opts, cap, cap);
                    opts.inJustDecodeBounds = false;
                    opts.inPreferredConfig = Bitmap.Config.RGB_565;
                    Bitmap bmp = BitmapFactory.decodeFile(diskCover.getAbsolutePath(), opts);
                    if (bmp != null) return bmp;
                }
            } catch (OutOfMemoryError oom) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "loadCoverForViewer OOM: " + oom.getMessage());
            } catch (Throwable t) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "loadCoverForViewer disk decode failed: " + t.getMessage());
            }
        }

        String fb2CoverRef = AtomicFileCompat.readUtf8(getBookFile(bookUuid, "fb2_cover.txt"), 1024);
        if (fb2CoverRef != null && fb2CoverRef.trim().startsWith("fb2_bin:")) {
            Bitmap fb2Bmp = loadImageForViewer(bookUuid, fb2CoverRef.trim(), cap);
            if (fb2Bmp != null) return fb2Bmp;
        }

        File epubFile = getEpubFile(bookUuid);
        if (epubFile.exists() && epubFile.length() > 0L) {
            ZipFile zip = null;
            try {
                zip = EpubParser.openZipFileSafe(epubFile);
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry ze = en.nextElement();
                    String name = ze.getName().toLowerCase(java.util.Locale.US);
                    if ((name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png")) && name.contains("cover")) {
                        Bitmap bmp = loadImageFromEpubInternal(bookUuid, ze.getName(), cap, cap, false);
                        if (bmp != null) return bmp;
                    }
                }
            } catch (Throwable t) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "loadCoverForViewer EPUB decode failed: " + t.getMessage());
            } finally {
                if (zip != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(zip);
                }
            }
        }
        return null;
    }

    public Bitmap loadImageFromEpub(String bookUuid, String zipPath, int reqWidth, int reqHeight) {
        return loadImageFromEpubInternal(bookUuid, zipPath, reqWidth, reqHeight, true);
    }

    private Bitmap loadImageFromEpubInternal(String bookUuid, String zipPath, int reqWidth, int reqHeight, boolean useMemCache) {
        if (bookUuid == null || zipPath == null || zipPath.trim().isEmpty()) return null;
        String key = bookUuid + ":" + zipPath.trim();
        if (useMemCache) {
            Bitmap cached = imageCache.get(key);
            if (cached != null && !cached.isRecycled()) {
                return cached;
            }
        }

        File compressedFile = resolveCompressedImageCacheFile(bookUuid, zipPath.trim());
        if (compressedFile.exists() && compressedFile.length() > 0L) {
            try {
                BitmapFactory.Options co = new BitmapFactory.Options();
                co.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(compressedFile.getAbsolutePath(), co);
                if (co.outWidth > 0 && co.outHeight > 0) {
                    int safeReqW = Math.min(MAX_CACHED_IMAGE_SIDE_PX, Math.max(100, reqWidth));
                    int safeReqH = Math.min(MAX_CACHED_IMAGE_SIDE_PX, Math.max(100, reqHeight));
                    co.inSampleSize = calculateInSampleSize(co, safeReqW, safeReqH);
                    co.inJustDecodeBounds = false;
                    co.inPreferredConfig = Bitmap.Config.RGB_565;
                    Bitmap cb = BitmapFactory.decodeFile(compressedFile.getAbsolutePath(), co);
                    if (cb != null) {
                        if (useMemCache && (cb.getByteCount() / 1024) <= Math.max(256, imageCache.maxSize() / 2)) {
                            imageCache.put(key, cb);
                        }
                        return cb;
                    }
                }
            } catch (Throwable t) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Compressed image cache decode failed: " + t.getMessage());
            }
        }

        if (zipPath.trim().startsWith("fb2_bin:")) {
            File fb2Img = resolveFb2BinaryFile(bookUuid, zipPath.trim());
            if (fb2Img == null || !fb2Img.exists() || fb2Img.length() == 0) {
                return null;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(fb2Img.getAbsolutePath(), opts);
            if (opts.outWidth <= 0 || opts.outHeight <= 0) {
                return null;
            }
            boolean oversized = opts.outWidth > MAX_CACHED_IMAGE_SIDE_PX || opts.outHeight > MAX_CACHED_IMAGE_SIDE_PX;
            int safeReqW = Math.min(MAX_CACHED_IMAGE_SIDE_PX, Math.max(100, reqWidth));
            int safeReqH = Math.min(MAX_CACHED_IMAGE_SIDE_PX, Math.max(100, reqHeight));
            opts.inSampleSize = calculateInSampleSize(opts, safeReqW, safeReqH);
            opts.inJustDecodeBounds = false;
            opts.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap bmp;
            try {
                bmp = BitmapFactory.decodeFile(fb2Img.getAbsolutePath(), opts);
            } catch (OutOfMemoryError oom) {
                opts.inSampleSize = Math.max(4, opts.inSampleSize * 2);
                bmp = BitmapFactory.decodeFile(fb2Img.getAbsolutePath(), opts);
            }
            if (bmp != null && oversized) {
                saveDownscaledImageCache(compressedFile, bmp, false);
            }
            if (useMemCache && bmp != null && (bmp.getByteCount() / 1024) <= Math.max(256, imageCache.maxSize() / 2)) {
                imageCache.put(key, bmp);
            }
            return bmp;
        }

        File epubFile = getEpubFile(bookUuid);
        if (!epubFile.exists() || epubFile.length() == 0) {
            return null;
        }

        ZipFile zip = null;
        try {
            zip = EpubParser.openZipFileSafe(epubFile);
            com.onyx.yandexbooks.core.epub.ArchiveSafetyGuard.validateZipArchive(zip);
            ZipEntry entry = zip.getEntry(zipPath.trim());
            if (entry == null) {
                String cleanTarget = zipPath.trim().toLowerCase();
                String targetFileName = cleanTarget.contains("/") ? cleanTarget.substring(cleanTarget.lastIndexOf('/') + 1) : cleanTarget;
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry ze = en.nextElement();
                    String name = ze.getName().toLowerCase();
                    if (name.equals(cleanTarget) || name.endsWith("/" + cleanTarget) || name.endsWith("/" + targetFileName)) {
                        entry = ze;
                        break;
                    }
                }
            }

            if (entry == null || !com.onyx.yandexbooks.core.epub.ArchiveSafetyGuard.isEntrySafeForSizeAndRatio(
                    entry, com.onyx.yandexbooks.core.epub.ArchiveSafetyGuard.MAX_IMAGE_ENTRY_BYTES)) {
                return null;
            }

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            InputStream is = null;
            try {
                is = zip.getInputStream(entry);
                BitmapFactory.decodeStream(is, null, opts);
            } finally {
                if (is != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(is);
                }
            }
            if (opts.outWidth <= 0 || opts.outHeight <= 0) {
                return null;
            }
            boolean oversized = opts.outWidth > MAX_CACHED_IMAGE_SIDE_PX || opts.outHeight > MAX_CACHED_IMAGE_SIDE_PX;

            int safeReqW = Math.min(MAX_CACHED_IMAGE_SIDE_PX, Math.max(100, reqWidth));
            int safeReqH = Math.min(MAX_CACHED_IMAGE_SIDE_PX, Math.max(100, reqHeight));
            opts.inSampleSize = calculateInSampleSize(opts, safeReqW, safeReqH);
            opts.inJustDecodeBounds = false;
            opts.inPreferredConfig = Bitmap.Config.RGB_565;

            Bitmap bmp;
            InputStream is2 = null;
            try {
                is2 = zip.getInputStream(entry);
                bmp = BitmapFactory.decodeStream(is2, null, opts);
            } catch (OutOfMemoryError oom) {
                opts.inSampleSize = Math.max(4, opts.inSampleSize * 2);
                if (is2 != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(is2);
                }
                is2 = zip.getInputStream(entry);
                bmp = BitmapFactory.decodeStream(is2, null, opts);
            } finally {
                if (is2 != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(is2);
                }
            }

            if (bmp != null && oversized) {
                boolean isPng = zipPath.trim().toLowerCase(java.util.Locale.US).endsWith(".png");
                saveDownscaledImageCache(compressedFile, bmp, isPng);
            }
            if (useMemCache && bmp != null && (bmp.getByteCount() / 1024) <= Math.max(256, imageCache.maxSize() / 2)) {
                imageCache.put(key, bmp);
            }
            return bmp;
        } catch (Throwable t) {
            Log.w(TAG, "Error loading image from epub: " + zipPath, t);
            return null;
        } finally {
            if (zip != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(zip);
            }
        }
    }

    /** Возвращает постоянную папку книги (проверяет все носители, включая microSD, затем активный корень). */
    public static File resolveBookStorageDir(Context context, String bookUuid) {
        String safe = (bookUuid != null) ? bookUuid.replaceAll("[^A-Za-z0-9._-]", "_") : "unknown";
        if (context == null) {
            return new File("cached_books", safe);
        }
        List<File> allRoots = StorageVolumeHelper.getAllBookRoots(context);
        for (int i = 0; i < allRoots.size(); i++) {
            File candidate = new File(allRoots.get(i), safe);
            if (StorageVolumeHelper.hasDownloadedContentInDir(candidate)) {
                return candidate;
            }
        }
        return new File(StorageVolumeHelper.resolveActiveBooksRoot(context, new AppSettings(context)), safe);
    }

    /** Возвращает путь постоянной обложки для скачанной книги (filesDir/cached_books/<uuid>/cover.jpg). */
    public static File resolvePersistentCoverFile(Context context, String bookUuid) {
        return new File(resolveBookStorageDir(context, bookUuid), "cover.jpg");
    }

    /**
     * Извлекает встроенную обложку из скачанного FB2/EPUB в файл destFile (без использования общего imageCache).
     */
    public static boolean extractEmbeddedCoverToFile(Context context, String bookUuid, File destFile) {
        if (context == null || bookUuid == null || bookUuid.isEmpty() || destFile == null) {
            return false;
        }
        File bookDir = resolveBookStorageDir(context, bookUuid);
        if (!bookDir.exists() || !bookDir.isDirectory()) {
            return false;
        }
        String fb2CoverRef = AtomicFileCompat.readUtf8(new File(bookDir, "fb2_cover.txt"), 1024);
        if (fb2CoverRef != null && fb2CoverRef.trim().startsWith("fb2_bin:")) {
            File fb2Img = resolveFb2BinaryFileInDir(bookDir, fb2CoverRef.trim());
            if (fb2Img != null && fb2Img.exists() && fb2Img.length() > 0 && isValidImageFile(fb2Img)) {
                return com.onyx.yandexbooks.core.ui.CoverLoader.copyFileAtomic(fb2Img, destFile);
            }
        }
        File epubFile = new File(bookDir, "book.epub");
        if (!epubFile.exists() || epubFile.length() == 0) {
            return false;
        }
        String epubCoverHint = AtomicFileCompat.readUtf8(new File(bookDir, "epub_cover.txt"), 1024);
        ZipFile zip = null;
        try {
            zip = EpubParser.openZipFileSafe(epubFile);
            com.onyx.yandexbooks.core.epub.ArchiveSafetyGuard.validateZipArchive(zip);
            ZipEntry entry = null;
            if (epubCoverHint != null && !epubCoverHint.trim().isEmpty()) {
                entry = findZipEntryCaseInsensitive(zip, epubCoverHint.trim());
            }
            if (entry == null) {
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry ze = en.nextElement();
                    String name = ze.getName().toLowerCase(java.util.Locale.US);
                    if ((name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png"))
                            && name.contains("cover")) {
                        entry = ze;
                        break;
                    }
                }
            }
            if (entry == null || !com.onyx.yandexbooks.core.epub.ArchiveSafetyGuard.isEntrySafeForSizeAndRatio(
                    entry, com.onyx.yandexbooks.core.epub.ArchiveSafetyGuard.MAX_IMAGE_ENTRY_BYTES)) {
                return false;
            }
            File parent = destFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return false;
            }
            File tmp = new File(parent, destFile.getName() + ".tmp." + Thread.currentThread().getId());
            InputStream zin = null;
            FileOutputStream zout = null;
            try {
                zin = zip.getInputStream(entry);
                zout = new FileOutputStream(tmp);
                byte[] buf = new byte[8192];
                int n;
                while ((n = zin.read(buf)) > 0) {
                    zout.write(buf, 0, n);
                }
                zout.flush();
                zout.close();
                zout = null;
                if (isValidImageFile(tmp)) {
                    if (destFile.exists() && !destFile.delete()) {
                        com.onyx.yandexbooks.core.util.IoQuietly.delete(tmp);
                        return false;
                    }
                    if (tmp.renameTo(destFile)) {
                        return true;
                    }
                }
            } finally {
                if (zout != null) com.onyx.yandexbooks.core.util.IoQuietly.close(zout);
                if (zin != null) com.onyx.yandexbooks.core.util.IoQuietly.close(zin);
                if (tmp.exists()) com.onyx.yandexbooks.core.util.IoQuietly.delete(tmp);
            }
        } catch (Throwable ignored) {
        } finally {
            if (zip != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(zip);
            }
        }
        return false;
    }

    private static ZipEntry findZipEntryCaseInsensitive(ZipFile zip, String zipPath) {
        ZipEntry direct = zip.getEntry(zipPath);
        if (direct != null) return direct;
        String cleanTarget = zipPath.toLowerCase(java.util.Locale.US);
        String targetFileName = cleanTarget.contains("/") ? cleanTarget.substring(cleanTarget.lastIndexOf('/') + 1) : cleanTarget;
        Enumeration<? extends ZipEntry> en = zip.entries();
        while (en.hasMoreElements()) {
            ZipEntry ze = en.nextElement();
            String name = ze.getName().toLowerCase(java.util.Locale.US);
            if (name.equals(cleanTarget) || name.endsWith("/" + cleanTarget) || name.endsWith("/" + targetFileName)) {
                return ze;
            }
        }
        return null;
    }

    private static boolean isValidImageFile(File imgFile) {
        if (imgFile == null || !imgFile.exists() || imgFile.length() == 0) return false;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(imgFile.getAbsolutePath(), opts);
            return opts.outWidth > 0 && opts.outHeight > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public Bitmap getCoverBitmap(String bookUuid, int reqWidth, int reqHeight) {
        if (bookUuid == null) return null;
        String key = bookUuid + ":__cover__";
        Bitmap cached = imageCache.get(key);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }

        // 1. Проверяем постоянную обложку в папке книги (filesDir), общий офлайн-кэш библиотеки (library_covers) и временный кэш (book_covers/ в cacheDir)
        String safeUuid = bookUuid.replaceAll("[^A-Za-z0-9._-]", "_");
        File diskCover = resolvePersistentCoverFile(context, bookUuid);
        if (!diskCover.exists() || diskCover.length() == 0) {
            diskCover = new File(context.getFilesDir(), "library_covers/" + safeUuid + ".jpg");
        }
        if (!diskCover.exists() || diskCover.length() == 0) {
            diskCover = new File(context.getCacheDir(), "book_covers/" + safeUuid + ".jpg");
        }
        if (!diskCover.exists()) {
            diskCover = new File(context.getCacheDir(), "covers/" + safeUuid + ".jpg");
        }
        if (diskCover.exists() && diskCover.length() > 0) {
            try {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(diskCover.getAbsolutePath(), opts);
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    int safeReqW = Math.min(1024, Math.max(100, reqWidth));
                    int safeReqH = Math.min(1024, Math.max(100, reqHeight));
                    opts.inSampleSize = calculateInSampleSize(opts, safeReqW, safeReqH);
                    opts.inJustDecodeBounds = false;
                    opts.inPreferredConfig = Bitmap.Config.RGB_565;
                    Bitmap bmp = BitmapFactory.decodeFile(diskCover.getAbsolutePath(), opts);
                    if (bmp != null) {
                        if (new AppSettings(context).isDitherCoversEnabled()) {
                            bmp = EinkDitherer.applyFloydSteinbergDither(bmp);
                        }
                        if ((bmp.getByteCount() / 1024) <= Math.max(256, imageCache.maxSize() / 2)) {
                            imageCache.put(key, bmp);
                        }
                        return bmp;
                    }
                }
            } catch (Throwable ignored) {}
        }

        // 1.5 Проверяем обложку FB2 из сохранённых <binary>
        String fb2CoverRef = AtomicFileCompat.readUtf8(getBookFile(bookUuid, "fb2_cover.txt"), 1024);
        if (fb2CoverRef != null && fb2CoverRef.trim().startsWith("fb2_bin:")) {
            Bitmap bmp = loadImageFromEpub(bookUuid, fb2CoverRef.trim(), reqWidth, reqHeight);
            if (bmp != null) {
                if (new AppSettings(context).isDitherCoversEnabled()) {
                    bmp = EinkDitherer.applyFloydSteinbergDither(bmp);
                }
                if ((bmp.getByteCount() / 1024) <= Math.max(256, imageCache.maxSize() / 2)) {
                    imageCache.put(key, bmp);
                }
                return bmp;
            }
        }

        // 2. Проверяем наличие обложки в самом EPUB файле
        File epubFile = getEpubFile(bookUuid);
        if (epubFile.exists() && epubFile.length() > 0) {
            ZipFile zip = null;
            try {
                zip = EpubParser.openZipFileSafe(epubFile);
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry ze = en.nextElement();
                    String name = ze.getName().toLowerCase();
                    if ((name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png")) && name.contains("cover")) {
                        Bitmap bmp = loadImageFromEpub(bookUuid, ze.getName(), reqWidth, reqHeight);
                        if (bmp != null) {
                            if (new AppSettings(context).isDitherCoversEnabled()) {
                                bmp = EinkDitherer.applyFloydSteinbergDither(bmp);
                            }
                            if ((bmp.getByteCount() / 1024) <= Math.max(256, imageCache.maxSize() / 2)) {
                                imageCache.put(key, bmp);
                            }
                            return bmp;
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (zip != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(zip);
                }
            }
        }

        return null;
    }

    private static int calculateInSampleSize(BitmapFactory.Options options, int reqWidth, int reqHeight) {
        final int height = options.outHeight;
        final int width = options.outWidth;
        final int safeW = Math.max(64, reqWidth);
        final int safeH = Math.max(64, reqHeight);
        int inSampleSize = 1;

        if (height > safeH || width > safeW) {
            final int halfHeight = height / 2;
            final int halfWidth = width / 2;
            while ((halfHeight / inSampleSize) >= safeH && (halfWidth / inSampleSize) >= safeW) {
                inSampleSize *= 2;
            }
        }
        // Защита от панорам/экстремальных соотношений сторон (4000x150 и т.п.) на 48 МБ Dalvik
        long maxPixels = Math.max(256L * 256L, (long) safeW * safeH * 2L);
        while (inSampleSize < 64 && ((long) (width / inSampleSize) * (height / inSampleSize)) > maxPixels) {
            inSampleSize *= 2;
        }
        return inSampleSize;
    }

    private void persistFb2Images(String bookUuid, EpubParser.ParseResult parsed) {
        if (bookUuid == null || parsed == null) return;
        File coverMeta = getBookFile(bookUuid, "fb2_cover.txt");
        File epubCoverMeta = getBookFile(bookUuid, "epub_cover.txt");
        if (parsed.coverImagePath != null && parsed.coverImagePath.startsWith("fb2_bin:")) {
            AtomicFileCompat.writeUtf8(coverMeta, parsed.coverImagePath, false);
            if (epubCoverMeta.exists()) AtomicFileCompat.deleteWithBackup(epubCoverMeta);
        } else {
            if (coverMeta.exists()) AtomicFileCompat.deleteWithBackup(coverMeta);
            if (parsed.coverImagePath != null && !parsed.coverImagePath.trim().isEmpty()) {
                AtomicFileCompat.writeUtf8(epubCoverMeta, parsed.coverImagePath.trim(), false);
            } else if (epubCoverMeta.exists()) {
                AtomicFileCompat.deleteWithBackup(epubCoverMeta);
            }
        }
        if (parsed.fb2Binaries == null || parsed.fb2Binaries.isEmpty()) return;
        File fb2Dir = new File(resolveBookDir(bookUuid, false), "fb2_images");
        for (Map.Entry<String, byte[]> entry : parsed.fb2Binaries.entrySet()) {
            String rawId = entry.getKey();
            byte[] data = entry.getValue();
            if (rawId == null || rawId.trim().isEmpty() || data == null || data.length == 0) continue;
            File out = new File(fb2Dir, sanitizeFb2BinaryName(rawId.trim()));
            AtomicFileCompat.writeBytes(out, data, false);
        }
    }

    private File resolveFb2BinaryFile(String bookUuid, String fb2BinRef) {
        if (bookUuid == null) return null;
        return resolveFb2BinaryFileInDir(resolveBookDir(bookUuid, false), fb2BinRef);
    }

    private static File resolveFb2BinaryFileInDir(File bookDir, String fb2BinRef) {
        if (bookDir == null || fb2BinRef == null || !fb2BinRef.startsWith("fb2_bin:")) return null;
        String id = fb2BinRef.substring("fb2_bin:".length()).trim();
        if (id.isEmpty()) return null;
        File fb2Dir = new File(bookDir, "fb2_images");
        if (!fb2Dir.exists() || !fb2Dir.isDirectory()) return null;
        String safe = sanitizeFb2BinaryName(id);
        File direct = new File(fb2Dir, safe);
        if (direct.exists() && direct.length() > 0) return direct;
        File[] files = fb2Dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f != null && f.isFile() && f.length() > 0 && f.getName().equalsIgnoreCase(safe)) {
                    return f;
                }
            }
        }
        return null;
    }

    private static String sanitizeFb2BinaryName(String id) {
        String safe = id.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty() || ".".equals(safe) || "..".equals(safe)) {
            return "bin_" + Integer.toHexString(id.hashCode());
        }
        return safe;
    }

    private void copyFile(File src, File dst) throws Exception {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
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
    }
}
