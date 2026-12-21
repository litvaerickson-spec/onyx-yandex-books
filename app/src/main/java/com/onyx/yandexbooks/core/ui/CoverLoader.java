package com.onyx.yandexbooks.core.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.LruCache;
import android.widget.ImageView;

import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.network.HttpClientFactory;
import com.onyx.yandexbooks.core.storage.AppSettings;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Асинхронный загрузчик обложек с кэшем в памяти и на диске.
 * При отсутствии изображения генерирует контрастную обложку для E-Ink экрана.
 */
public class CoverLoader {

    private static CoverLoader instance;
    private static final java.util.concurrent.atomic.AtomicLong cacheEpoch = new java.util.concurrent.atomic.AtomicLong(0L);

    private final Context appContext;
    private final AppSettings appSettings;
    private final LruCache<String, Bitmap> memoryCache;
    private final LruCache<String, Bitmap> placeholderCache;
    private final File diskCacheDir;
    private final File libraryCoversDir;
    private final OkHttpClient httpClient;
    private final ExecutorService executor;
    private final Handler mainHandler;
    private final AtomicBoolean prefetchRunning = new AtomicBoolean(false);
    private final AtomicBoolean prefetchRescan = new AtomicBoolean(false);
    private volatile @org.jspecify.annotations.Nullable List<Book> pendingPrefetchBooks = null;
    private static final class InFlightCoverTask {
        final java.util.List<WeakReference<ImageView>> waiters = new java.util.ArrayList<WeakReference<ImageView>>();
        volatile @org.jspecify.annotations.Nullable String urlHint;
        InFlightCoverTask(WeakReference<ImageView> initialTarget, @org.jspecify.annotations.Nullable String urlHint) {
            this.waiters.add(initialTarget);
            this.urlHint = urlHint;
        }
    }

    private final java.util.concurrent.ConcurrentHashMap<String, InFlightCoverTask> inFlightTargets =
            new java.util.concurrent.ConcurrentHashMap<String, InFlightCoverTask>();
    private final java.util.concurrent.ConcurrentHashMap<String, Object> bookLocks =
            new java.util.concurrent.ConcurrentHashMap<String, Object>();

    public static synchronized CoverLoader getInstance(Context context) {
        if (instance == null) {
            instance = new CoverLoader(context.getApplicationContext());
        }
        return instance;
    }

    private static class BitmapLruCache extends LruCache<String, Bitmap> {
        BitmapLruCache(int maxSize) {
            super(maxSize);
        }

        @Override
        protected int sizeOf(String key, Bitmap bitmap) {
            return bitmap.getByteCount() / 1024;
        }
    }

    private CoverLoader(Context context) {
        this.appContext = context.getApplicationContext();
        this.appSettings = new AppSettings(this.appContext);
        // Кэш в памяти на ~30 обложек (около 4-6 МБ)
        int maxMemory = (int) (Runtime.getRuntime().maxMemory() / 1024);
        int cacheSize = Math.max(1024, maxMemory / 8);
        memoryCache = new BitmapLruCache(cacheSize);
        placeholderCache = new BitmapLruCache(1024);

        diskCacheDir = new File(context.getCacheDir(), "book_covers");
        if (!diskCacheDir.exists()) {
            diskCacheDir.mkdirs();
        }
        libraryCoversDir = new File(this.appContext.getFilesDir(), "library_covers");
        if (!libraryCoversDir.exists()) {
            libraryCoversDir.mkdirs();
        }

        httpClient = HttpClientFactory.getClient();
        executor = com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().covers();
        mainHandler = new Handler(Looper.getMainLooper());
    }

    public void clearMemoryCache() {
        try {
            memoryCache.evictAll();
            placeholderCache.evictAll();
        } catch (Throwable ignored) {}
    }

    /**
     * Очищает ТОЛЬКО оперативный кэш Bitmap (RAM) при нехватке памяти системы (onTrimMemory / onLowMemory),
     * не удаляя постоянные файлы обложек с диска (library_covers / cached_books / book_covers).
     */
    public static void clearMemoryCacheIfInitialized() {
        CoverLoader loader = instance;
        if (loader != null) {
            loader.clearMemoryCache();
        }
    }

    private Object getBookLock(String bookUuid) {
        Object lock = bookLocks.get(bookUuid);
        if (lock == null) {
            Object fresh = new Object();
            Object prev = bookLocks.putIfAbsent(bookUuid, fresh);
            lock = (prev != null) ? prev : fresh;
        }
        return lock;
    }

    private Bitmap getOrCreatePlaceholder(String title) {
        String key = (title != null && !title.trim().isEmpty()) ? title.trim() : "__default__";
        Bitmap cached = placeholderCache.get(key);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }
        Bitmap created = createTypographyCover(title);
        if (created != null && !created.isRecycled()) {
            placeholderCache.put(key, created);
        }
        return created;
    }

    public static void clearAllCaches(Context ctx) {
        if (ctx == null) return;
        try {
            cacheEpoch.incrementAndGet();
            CoverLoader loader = instance;
            if (loader != null) {
                loader.clearMemoryCache();
                loader.pendingPrefetchBooks = null;
                loader.prefetchRescan.set(false);
            }
            final Context appCtx = ctx.getApplicationContext();
            final long wipeEpoch = cacheEpoch.get();
            com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (cacheEpoch.get() != wipeEpoch) return;
                        deleteAllFilesInDir(new File(appCtx.getCacheDir(), "book_covers"));
                        deleteAllFilesInDir(new File(appCtx.getFilesDir(), "library_covers"));
                    } catch (Throwable t) {
                        com.onyx.yandexbooks.core.diag.DiagLogger.w("CoverLoader", "Failed cleaning disk cover cache: " + t.getMessage());
                    }
                }
            });
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("CoverLoader", "Failed clearing cover caches: " + t.getMessage());
        }
    }

    private static void deleteAllFilesInDir(File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f != null && f.isFile()) {
                com.onyx.yandexbooks.core.util.IoQuietly.delete(f);
            }
        }
    }

    private static String safeCoverFileName(String bookUuid) {
        return bookUuid.replaceAll("[^A-Za-z0-9._-]", "_") + ".jpg";
    }

    public File resolvePersistentLibraryCoverFile(String bookUuid) {
        return new File(libraryCoversDir, safeCoverFileName(bookUuid));
    }

    public void deletePersistentLibraryCover(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        File libFile = resolvePersistentLibraryCoverFile(bookUuid);
        if (libFile.exists()) {
            com.onyx.yandexbooks.core.util.IoQuietly.delete(libFile);
        }
    }

    private static @org.jspecify.annotations.Nullable String normalizeCoverUrl(@org.jspecify.annotations.Nullable String rawUrl) {
        if (rawUrl == null) return null;
        String trimmed = rawUrl.trim();
        if (trimmed.isEmpty() || "null".equalsIgnoreCase(trimmed)) return null;
        if (trimmed.startsWith("//")) return "https:" + trimmed;
        if (trimmed.startsWith("/")) return "https://books.yandex.ru" + trimmed;
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed;
        return null;
    }

    /**
     * Фоновая предзагрузка обложек всех книг библиотеки (включая нескачанные) в постоянное хранилище
     * {@code filesDir/library_covers}, чтобы при переходе в офлайн все страницы «Все книги» открывались с обложками.
     */
    public void prefetchLibraryCovers(final @org.jspecify.annotations.Nullable List<Book> books) {
        if (books == null || books.isEmpty()) return;
        if (!com.onyx.yandexbooks.core.sync.SyncOrchestrator.isNetworkConnected(appContext)) return;
        final long startEpoch = cacheEpoch.get();
        pendingPrefetchBooks = new java.util.ArrayList<Book>(books);
        prefetchRescan.set(true);
        if (!prefetchRunning.compareAndSet(false, true)) {
            return;
        }
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    while (prefetchRescan.getAndSet(false)) {
                        if (cacheEpoch.get() != startEpoch) break;
                        List<Book> batch = pendingPrefetchBooks;
                        if (batch == null || batch.isEmpty()) continue;
                        if (!com.onyx.yandexbooks.core.sync.SyncOrchestrator.isNetworkConnected(appContext)) break;
                        int limit = Math.min(batch.size(), 2000);
                        for (int i = 0; i < limit; i++) {
                            if (cacheEpoch.get() != startEpoch) break;
                            if (!com.onyx.yandexbooks.core.sync.SyncOrchestrator.isNetworkConnected(appContext)) break;
                            Book b = batch.get(i);
                            if (b == null) continue;
                            String uuid = b.getUuid();
                            String normUrl = normalizeCoverUrl(b.getCoverUrl());
                            if (uuid == null || uuid.isEmpty() || normUrl == null) continue;
                            synchronized (getBookLock(uuid)) {
                                if (cacheEpoch.get() != startEpoch) break;
                                File persistentFile = com.onyx.yandexbooks.core.storage.CacheManager
                                        .resolvePersistentCoverFile(appContext, uuid);
                                if (persistentFile.exists() && persistentFile.length() > 0) continue;
                                File libFile = resolvePersistentLibraryCoverFile(uuid);
                                if (libFile.exists() && libFile.length() > 0) continue;
                                File diskFile = new File(diskCacheDir, safeCoverFileName(uuid));
                                if (diskFile.exists() && diskFile.length() > 0 && copyFileAtomic(diskFile, libFile)) {
                                    continue;
                                }
                                downloadCoverBytesValidated(normUrl, libFile);
                            }
                        }
                    }
                } catch (Throwable t) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w("CoverLoader", "prefetchLibraryCovers warning: " + t.getMessage());
                } finally {
                    prefetchRunning.set(false);
                    if (prefetchRescan.get()
                            && cacheEpoch.get() == startEpoch
                            && pendingPrefetchBooks != null
                            && com.onyx.yandexbooks.core.sync.SyncOrchestrator.isNetworkConnected(appContext)) {
                        prefetchLibraryCovers(pendingPrefetchBooks);
                    }
                }
            }
        });
    }

    /**
     * Атомарно копирует файл обложки src -> dst (через временный файл в целевой папке).
     */
    public static boolean copyFileAtomic(File src, File dst) {
        if (src == null || dst == null || !src.exists() || src.length() == 0) return false;
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false;
        File tmp = new File(parent, dst.getName() + ".tmp." + Thread.currentThread().getId());
        java.io.FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new java.io.FileInputStream(src);
            out = new FileOutputStream(tmp);
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
            out.flush();
            out.close();
            out = null;
            if (dst.exists() && !dst.delete()) {
                return false;
            }
            return tmp.renameTo(dst);
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (out != null) com.onyx.yandexbooks.core.util.IoQuietly.close(out);
            if (in != null) com.onyx.yandexbooks.core.util.IoQuietly.close(in);
            if (tmp.exists()) com.onyx.yandexbooks.core.util.IoQuietly.delete(tmp);
        }
    }

    /**
     * Сохраняет постоянную копию обложки в папке скачанной книги (filesDir/cached_books/<uuid>/cover.jpg),
     * чтобы очистка системного cacheDir и офлайн-режим не оставляли книгу без обложки.
     */
    public void ensurePersistentCoverForDownloadedBook(String bookUuid, String coverUrl) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        synchronized (getBookLock(bookUuid)) {
            File persistentFile = com.onyx.yandexbooks.core.storage.CacheManager
                    .resolvePersistentCoverFile(appContext, bookUuid);
            File bookDir = persistentFile.getParentFile();
            if (bookDir == null || !bookDir.exists() || !bookDir.isDirectory()) {
                return;
            }
            if (persistentFile.exists() && persistentFile.length() > 0) {
                return;
            }
            File libFile = resolvePersistentLibraryCoverFile(bookUuid);
            if (libFile.exists() && libFile.length() > 0 && copyFileAtomic(libFile, persistentFile)) {
                return;
            }
            File diskFile = new File(diskCacheDir, safeCoverFileName(bookUuid));
            if (diskFile.exists() && diskFile.length() > 0 && copyFileAtomic(diskFile, persistentFile)) {
                return;
            }
            String normUrl = normalizeCoverUrl(coverUrl);
            if (normUrl != null && com.onyx.yandexbooks.core.sync.SyncOrchestrator.isNetworkConnected(appContext)) {
                if (downloadCoverBytesValidated(normUrl, libFile)) {
                    copyFileAtomic(libFile, persistentFile);
                    memoryCache.remove(bookUuid);
                    return;
                }
            }
            if (com.onyx.yandexbooks.core.storage.CacheManager.extractEmbeddedCoverToFile(
                    appContext, bookUuid, persistentFile)) {
                memoryCache.remove(bookUuid);
            }
        }
    }

    public void loadCover(final ImageView imageView, final String bookUuid, final String coverUrl, final String title) {
        if (imageView == null || bookUuid == null || bookUuid.isEmpty()) return;

        imageView.setTag(bookUuid);

        // 1. Проверка в памяти
        Bitmap cached = memoryCache.get(bookUuid);
        if (cached != null && !cached.isRecycled()) {
            imageView.setImageBitmap(cached);
            return;
        }

        // Показываем временную контрастную заглушку с названием книги (из общего LRU-кэша)
        Bitmap placeholder = getOrCreatePlaceholder(title);
        if (placeholder != null) {
            imageView.setImageBitmap(placeholder);
        }

        final WeakReference<ImageView> imageViewRef = new WeakReference<ImageView>(imageView);
        final String normalizedUrl = normalizeCoverUrl(coverUrl);

        final long reqEpoch = cacheEpoch.get();
        final InFlightCoverTask myTask;
        while (true) {
            InFlightCoverTask existing = inFlightTargets.get(bookUuid);
            if (existing != null) {
                synchronized (existing.waiters) {
                    if (inFlightTargets.get(bookUuid) == existing) {
                        existing.waiters.add(imageViewRef);
                        if (normalizedUrl != null && (existing.urlHint == null || existing.urlHint.isEmpty())) {
                            existing.urlHint = normalizedUrl;
                        }
                        return;
                    }
                }
                continue;
            }
            InFlightCoverTask fresh = new InFlightCoverTask(imageViewRef, normalizedUrl);
            if (inFlightTargets.putIfAbsent(bookUuid, fresh) == null) {
                myTask = fresh;
                break;
            }
        }

        // 2. Фоновая загрузка с диска или сети (дедуплицирована по bookUuid)
        executor.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap bitmap = null;
                boolean isRealCover = false;
                try {
                    synchronized (getBookLock(bookUuid)) {
                        if (cacheEpoch.get() != reqEpoch) {
                            return;
                        }
                        Bitmap memAgain = memoryCache.get(bookUuid);
                        if (memAgain != null && !memAgain.isRecycled()) {
                            bitmap = memAgain;
                            isRealCover = true;
                        } else {
                            // 1. Постоянная обложка скачанной книги (filesDir/cached_books/<uuid>/cover.jpg)
                            File persistentFile = com.onyx.yandexbooks.core.storage.CacheManager
                                    .resolvePersistentCoverFile(appContext, bookUuid);
                            File bookDir = persistentFile.getParentFile();
                            boolean bookCachedLocally = bookDir != null && bookDir.exists() && bookDir.isDirectory();
                            if (persistentFile.exists() && persistentFile.length() > 0) {
                                bitmap = decodeSampledBitmap(persistentFile.getAbsolutePath(), 140, 200);
                                if (bitmap == null && isCorruptImageFile(persistentFile)) {
                                    com.onyx.yandexbooks.core.util.IoQuietly.delete(persistentFile);
                                }
                            }

                            // 1.5 Постоянный офлайн-кэш обложек всей библиотеки (filesDir/library_covers/)
                            File libCoverFile = resolvePersistentLibraryCoverFile(bookUuid);
                            if (bitmap == null && libCoverFile.exists() && libCoverFile.length() > 0) {
                                bitmap = decodeSampledBitmap(libCoverFile.getAbsolutePath(), 140, 200);
                                if (bitmap == null && isCorruptImageFile(libCoverFile)) {
                                    com.onyx.yandexbooks.core.util.IoQuietly.delete(libCoverFile);
                                } else if (bitmap != null && bookCachedLocally && (!persistentFile.exists() || persistentFile.length() == 0)) {
                                    copyFileAtomic(libCoverFile, persistentFile);
                                }
                            }

                            // 2. Общий кэш обложек на диске (cacheDir/book_covers/)
                            File diskFile = new File(diskCacheDir, safeCoverFileName(bookUuid));
                            if (bitmap == null && diskFile.exists() && diskFile.length() > 0) {
                                bitmap = decodeSampledBitmap(diskFile.getAbsolutePath(), 140, 200);
                                if (bitmap == null && isCorruptImageFile(diskFile)) {
                                    com.onyx.yandexbooks.core.util.IoQuietly.delete(diskFile);
                                } else if (bitmap != null) {
                                    if (!libCoverFile.exists() || libCoverFile.length() == 0) {
                                        copyFileAtomic(diskFile, libCoverFile);
                                    }
                                    if (bookCachedLocally && (!persistentFile.exists() || persistentFile.length() == 0)) {
                                        copyFileAtomic(diskFile, persistentFile);
                                    }
                                }
                            }

                            // 3. Офлайн-извлечение из уже скачанного EPUB / FB2 (без ожидания сети)
                            boolean online = com.onyx.yandexbooks.core.sync.SyncOrchestrator.isNetworkConnected(appContext);
                            if (bitmap == null && bookCachedLocally && !online) {
                                if (com.onyx.yandexbooks.core.storage.CacheManager.extractEmbeddedCoverToFile(
                                        appContext, bookUuid, persistentFile)) {
                                    bitmap = decodeSampledBitmap(persistentFile.getAbsolutePath(), 140, 200);
                                }
                            }

                            // 4. Загрузка из сети (если есть сеть), при сбое — повторный фолбэк на локальный EPUB / FB2
                            String effectiveUrl = normalizeCoverUrl(myTask.urlHint != null ? myTask.urlHint : normalizedUrl);
                            if (bitmap == null && effectiveUrl != null && online && cacheEpoch.get() == reqEpoch) {
                                bitmap = downloadBitmap(effectiveUrl, libCoverFile);
                                if (bitmap != null && !bitmap.isRecycled()) {
                                    if (bookCachedLocally && cacheEpoch.get() == reqEpoch) {
                                        copyFileAtomic(libCoverFile, persistentFile);
                                    }
                                }
                            }
                            if (bitmap == null && bookCachedLocally && cacheEpoch.get() == reqEpoch) {
                                if (com.onyx.yandexbooks.core.storage.CacheManager.extractEmbeddedCoverToFile(
                                        appContext, bookUuid, persistentFile)) {
                                    bitmap = decodeSampledBitmap(persistentFile.getAbsolutePath(), 140, 200);
                                }
                            }

                            if (bitmap != null && !bitmap.isRecycled() && appSettings.isDitherCoversEnabled()) {
                                Bitmap dithered = EinkDitherer.applyFloydSteinbergDither(bitmap);
                                if (dithered != null && dithered != bitmap) {
                                    bitmap.recycle();
                                    bitmap = dithered;
                                }
                            }

                            isRealCover = (bitmap != null && !bitmap.isRecycled());
                            if (!isRealCover) {
                                bitmap = getOrCreatePlaceholder(title);
                            }

                            if (isRealCover && bitmap != null && !bitmap.isRecycled() && cacheEpoch.get() == reqEpoch) {
                                // Кэшируем в memoryCache ТОЛЬКО реальные обложки (заглушки хранятся в placeholderCache)
                                memoryCache.put(bookUuid, bitmap);
                            }
                        }
                    }
                } finally {
                    final java.util.List<WeakReference<ImageView>> targetsSnap =
                            drainCoverWaiters(inFlightTargets, bookUuid, myTask);
                    final Bitmap finalBmp = bitmap;
                    if (finalBmp != null && !finalBmp.isRecycled()) {
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (finalBmp.isRecycled()) return;
                                for (WeakReference<ImageView> ref : targetsSnap) {
                                    ImageView target = ref != null ? ref.get() : null;
                                    if (target != null && bookUuid.equals(target.getTag())) {
                                        target.setImageBitmap(finalBmp);
                                    }
                                }
                            }
                        });
                    }
                }
            }
        });
    }

    private static boolean isCorruptImageFile(File file) {
        if (file == null || !file.exists() || file.length() == 0) return true;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            return bounds.outWidth <= 0 || bounds.outHeight <= 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static java.util.List<WeakReference<ImageView>> drainCoverWaiters(
            java.util.concurrent.ConcurrentHashMap<String, InFlightCoverTask> map,
            String bookUuid,
            InFlightCoverTask task) {
        synchronized (task.waiters) {
            map.remove(bookUuid, task);
            java.util.List<WeakReference<ImageView>> copy = new java.util.ArrayList<WeakReference<ImageView>>(task.waiters);
            task.waiters.clear();
            return copy;
        }
    }

    private Bitmap downloadBitmap(String url, File destFile) {
        if (downloadCoverBytesValidated(url, destFile)) {
            return decodeSampledBitmap(destFile.getAbsolutePath(), 140, 200);
        }
        return null;
    }

    private boolean downloadCoverBytesValidated(String url, File destFile) {
        if (url == null || url.isEmpty() || destFile == null) return false;
        File parent = destFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false;
        Response response = null;
        InputStream in = null;
        FileOutputStream out = null;
        File tmpFile = new File(parent, destFile.getName() + ".tmp." + Thread.currentThread().getId());
        try {
            Request.Builder reqBuilder = new Request.Builder()
                    .url(url)
                    .header("User-Agent", "okhttp/3.12.13")
                    .header("Accept", "image/jpeg, image/png, image/webp, */*");
            if (com.onyx.yandexbooks.core.api.YandexBooksApiClient.isYandexOrBookmateHost(url)) {
                com.onyx.yandexbooks.core.auth.TokenStorage ts =
                        new com.onyx.yandexbooks.core.auth.TokenStorage(appContext);
                if (ts.isAuthorized()) {
                    String token = ts.getAccessToken();
                    if (token != null && !token.isEmpty()) {
                        reqBuilder.header("Auth-Token", token);
                        reqBuilder.header("Authorization", "OAuth " + token);
                    }
                }
            }
            Request request = reqBuilder.build();
            response = httpClient.newCall(request).execute();
            if (response.isSuccessful() && response.body() != null) {
                in = response.body().byteStream();
                out = new FileOutputStream(tmpFile);
                byte[] buffer = new byte[4096];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                out.flush();
                out.close();
                out = null;

                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(tmpFile.getAbsolutePath(), bounds);
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    if (destFile.exists()) {
                        destFile.delete();
                    }
                    return tmpFile.renameTo(destFile);
                } else {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w("CoverLoader",
                            "Invalid cover image bytes for " + destFile.getName() + " size=" + tmpFile.length());
                }
            } else {
                com.onyx.yandexbooks.core.diag.DiagLogger.w("CoverLoader",
                        "Cover HTTP " + response.code() + " for " + destFile.getName());
            }
        } catch (Exception e) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("CoverLoader",
                    "Cover download failed for " + destFile.getName() + ": " + e.getClass().getSimpleName() + " " + e.getMessage());
        } finally {
            if (out != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(out);
            }
            if (in != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(in);
            }
            if (response != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(response);
            }
            if (tmpFile.exists()) {
                com.onyx.yandexbooks.core.util.IoQuietly.delete(tmpFile);
            }
        }
        return false;
    }

    private Bitmap decodeSampledBitmap(String path, int reqWidth, int reqHeight) {
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, options);

            options.inSampleSize = calculateInSampleSize(options, reqWidth, reqHeight);
            options.inJustDecodeBounds = false;
            options.inPreferredConfig = Bitmap.Config.RGB_565; // Экономия памяти на Android 4.4
            return BitmapFactory.decodeFile(path, options);
        } catch (Throwable t) {
            return null;
        }
    }

    private int calculateInSampleSize(BitmapFactory.Options options, int reqWidth, int reqHeight) {
        final int height = options.outHeight;
        final int width = options.outWidth;
        int inSampleSize = 1;

        if (height > reqHeight || width > reqWidth) {
            final int halfHeight = height / 2;
            final int halfWidth = width / 2;
            while (((halfHeight / inSampleSize) >= reqHeight || (halfWidth / inSampleSize) >= reqWidth)
                    && (height / (inSampleSize * 2)) >= 48
                    && (width / (inSampleSize * 2)) >= 48) {
                inSampleSize *= 2;
            }
        }
        return inSampleSize;
    }

    /**
     * Создание контрастной типографической обложки для E-Ink Carta дисплея.
     */
    private Bitmap createTypographyCover(String title) {
        int width = 120;
        int height = 172;

        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
        Canvas canvas = new Canvas(bitmap);

        // Белый фон
        canvas.drawColor(Color.WHITE);

        // Черная внешняя рамка 2px
        Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        borderPaint.setColor(Color.BLACK);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(2f);
        canvas.drawRect(new RectF(2, 2, width - 2, height - 2), borderPaint);

        // Внутренняя декоративная рамка
        borderPaint.setStrokeWidth(1f);
        canvas.drawRect(new RectF(6, 6, width - 6, height - 6), borderPaint);

        // Текст названия
        TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(Color.BLACK);
        textPaint.setTextSize(13f);
        textPaint.setTypeface(Typeface.create(Typeface.SERIF, Typeface.BOLD));

        String displayTitle = (title != null && !title.trim().isEmpty()) ? title : "Книга";
        int textWidth = width - 20;

        StaticLayout layout = new StaticLayout(
                displayTitle,
                textPaint,
                textWidth,
                Layout.Alignment.ALIGN_CENTER,
                1.1f,
                0.0f,
                false
        );

        canvas.save();
        int textHeight = layout.getHeight();
        int yPos = Math.max(14, (height - textHeight) / 2);
        canvas.translate(10, yPos);
        layout.draw(canvas);
        canvas.restore();

        return bitmap;
    }
}
