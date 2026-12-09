package com.onyx.yandexbooks.core.sync;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Handler;
import android.os.Looper;

import com.onyx.yandexbooks.core.api.YandexBooksApiClient;
import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.auth.TokenStorage;
import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Центральный оркестратор синхронизации (аналог SyncOrchestrator + SyncTrigger + WorkManager для API 17+).
 * Последовательно исполняет три режима: FULL, FLUSH_UPDATES (1000 мс дебаунс) и SEND_DIRTY_OBJECTS (0 мс).
 */
public class SyncOrchestrator {

    private static final String TAG = "SyncOrchestrator";
    public static final long FLUSH_DEBOUNCE_MS = 1000L;

    public interface SyncObserver {
        void onSyncCompleted(String mode, boolean libraryChanged, boolean progressChanged);
    }

    private static SyncOrchestrator instance;

    public static synchronized SyncOrchestrator getInstance(Context context) {
        if (instance == null) {
            instance = new SyncOrchestrator(context.getApplicationContext());
        }
        return instance;
    }

    private final Context appContext;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final AtomicBoolean pendingFull = new AtomicBoolean(false);
    private final AtomicBoolean pendingFlush = new AtomicBoolean(false);
    private final AtomicBoolean pendingDirty = new AtomicBoolean(false);
    private final AtomicBoolean workerScheduled = new AtomicBoolean(false);
    private final AtomicBoolean connectivityRegistered = new AtomicBoolean(false);
    private volatile boolean wasConnectedBefore = false;

    private final java.util.concurrent.CopyOnWriteArrayList<SyncObserver> observers =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    private final Runnable flushDebounceRunnable = new Runnable() {
        @Override
        public void run() {
            pendingFlush.set(true);
            scheduleWorker();
        }
    };

    private SyncOrchestrator(Context context) {
        this.appContext = context;
        this.wasConnectedBefore = isNetworkConnected(context);
    }

    public void addObserver(SyncObserver observer) {
        if (observer != null && !observers.contains(observer)) {
            observers.add(observer);
        }
    }

    public void removeObserver(SyncObserver observer) {
        if (observer != null) observers.remove(observer);
    }

    public void registerConnectivityReceiver() {
        if (!connectivityRegistered.compareAndSet(false, true)) return;
        try {
            IntentFilter filter = new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION);
            appContext.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(final Context ctx, Intent intent) {
                    final boolean connected = isNetworkConnected(ctx);
                    final boolean wasConn = wasConnectedBefore;
                    wasConnectedBefore = connected;
                    if (!connected) {
                        return;
                    }
                    if (!wasConn || pendingFull.get() || pendingFlush.get() || pendingDirty.get()) {
                        executor.execute(new Runnable() {
                            @Override
                            public void run() {
                                if (!isNetworkConnected(ctx)) return;
                                DatabaseHelper db = DatabaseHelper.getInstance(ctx);
                                boolean hasWork = pendingFull.get() || pendingFlush.get() || pendingDirty.get()
                                        || !db.getPendingBooksForPush().isEmpty()
                                        || db.getReadingOutboxCount() > 0;
                                if (hasWork) {
                                    DiagLogger.i(TAG, "Network restored with pending items -> immediate FLUSH_UPDATES");
                                    mainHandler.removeCallbacks(flushDebounceRunnable);
                                    if (!pendingFull.get()) {
                                        pendingFlush.set(true);
                                    }
                                    scheduleWorker();
                                }
                            }
                        });
                    }
                }
            }, filter);
        } catch (Throwable ignored) {}
    }

    public void triggerDirtyPush(String reason) {
        DiagLogger.i(TAG, "triggerDirtyPush: " + reason);
        pendingDirty.set(true);
        scheduleWorker();
    }

    public void triggerFullSync(String reason) {
        DiagLogger.i(TAG, "triggerFullSync: " + reason);
        mainHandler.removeCallbacks(flushDebounceRunnable);
        pendingFull.set(true);
        scheduleWorker();
    }

    public void triggerFlushUpdates(String reason) {
        DiagLogger.i(TAG, "triggerFlushUpdates (1000ms debounce): " + reason);
        mainHandler.removeCallbacks(flushDebounceRunnable);
        mainHandler.postDelayed(flushDebounceRunnable, FLUSH_DEBOUNCE_MS);
    }

    public void resetForLogout() {
        mainHandler.removeCallbacks(flushDebounceRunnable);
        pendingFull.set(false);
        pendingFlush.set(false);
        pendingDirty.set(false);
    }

    private void scheduleWorker() {
        if (!workerScheduled.compareAndSet(false, true)) return;
        executor.execute(new Runnable() {
            @Override
            public void run() {
                boolean rescheduleAllowed = true;
                try {
                    rescheduleAllowed = drainPendingCycles();
                } finally {
                    workerScheduled.set(false);
                    if (rescheduleAllowed && (pendingFull.get() || pendingFlush.get() || pendingDirty.get())) {
                        scheduleWorker();
                    }
                }
            }
        });
    }

    private boolean drainPendingCycles() {
        while (pendingFull.get() || pendingFlush.get() || pendingDirty.get()) {
            if (!isNetworkConnected(appContext)) {
                wasConnectedBefore = false;
                return false;
            }
            TokenStorage ts = new TokenStorage(appContext);
            if (!ts.isAuthorized()) {
                return false;
            }
            boolean doFull = pendingFull.getAndSet(false);
            boolean doFlush = pendingFlush.getAndSet(false);
            boolean doDirty = pendingDirty.getAndSet(false);
            long startEpoch = TokenStorage.getCurrentAuthEpoch();
            YandexBooksApiClient api = new YandexBooksApiClient(ts);
            DatabaseHelper db = DatabaseHelper.getInstance(appContext);

            String mode = doFull ? "FULL" : (doFlush ? "FLUSH_UPDATES" : "SEND_DIRTY_OBJECTS");
            boolean libChanged = false;
            boolean progChanged = false;
            java.util.concurrent.atomic.AtomicInteger libAppliedCount = new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.concurrent.atomic.AtomicInteger progAppliedCount = new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.List<String> removedBookUuids = new java.util.ArrayList<>();

            try {
                if (doFull || doFlush) {
                    if (doFull && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                        api.refreshProfileSubscriptionSync();
                    }

                    // 1. REST Delta Pull (sync_state -> NOOP / incremental_sync / full_sync)
                    runRestDeltaPull(api, db, libAppliedCount, removedBookUuids);
                    if (libAppliedCount.get() > 0) {
                        libChanged = true;
                    }
                    if (!removedBookUuids.isEmpty() && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                        com.onyx.yandexbooks.core.storage.CacheManager cm =
                                new com.onyx.yandexbooks.core.storage.CacheManager(appContext, api);
                        for (int r = 0; r < removedBookUuids.size(); r++) {
                            cm.deleteBookCache(removedBookUuids.get(r), null);
                        }
                    }
                    if (TokenStorage.getCurrentAuthEpoch() != startEpoch) return false;

                    // 2. REST Push локальных pending-карточек (DELETE -> POST+422 -> PUT + 3-way merge)
                    if (runPendingCardsPush(api, db)) {
                        libChanged = true;
                    }
                    if (TokenStorage.getCurrentAuthEpoch() != startEpoch) return false;

                    // 3. Progress V3: PUSH строго до PULL
                    boolean outboxFlushed = ProgressOutboxController.getInstance().flushOutboxSync(db, api);
                    if (outboxFlushed && TokenStorage.getCurrentAuthEpoch() == startEpoch
                            && api.pullContentsFromTimestampSync(db, progAppliedCount)) {
                        if (progAppliedCount.get() > 0) {
                            progChanged = true;
                        }
                    }
                } else if (doDirty) {
                    // SEND_DIRTY_OBJECTS: только отправка локальных правок без pull
                    if (runPendingCardsPush(api, db)) {
                        libChanged = true;
                    }
                    ProgressOutboxController.getInstance().flushOutboxSync(db, api);
                }

                if (doFull && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                    syncBookshelvesAndAuthorsBlocking(api, db, startEpoch);
                }
            } catch (Throwable t) {
                DiagLogger.w(TAG, "Cycle error (" + mode + "): " + t.getMessage());
            }

            if (TokenStorage.getCurrentAuthEpoch() == startEpoch && (libChanged || progChanged || doFull)) {
                final String finalMode = mode;
                final boolean finalLib = libChanged;
                final boolean finalProg = progChanged;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        for (SyncObserver obs : observers) {
                            try { obs.onSyncCompleted(finalMode, finalLib, finalProg); } catch (Throwable ignored) {}
                        }
                    }
                });
            }
        }
        return true;
    }

    private boolean runRestDeltaPull(
            YandexBooksApiClient api,
            DatabaseHelper db,
            java.util.concurrent.atomic.AtomicInteger appliedOut,
            List<String> removedCacheUuidsOut) {
        YandexBooksApiClient.SyncStateResult st = api.fetchSyncStateSync();
        if (!st.success) return false;
        long lastSyncSec = 0L;
        try {
            lastSyncSec = Long.parseLong(db.getSyncMeta("rest_last_sync_time", "0"));
        } catch (Throwable ignored) {}
        long localMaxChanges = db.getMaxLibraryChangesCount();

        boolean pulled = false;
        if (lastSyncSec == 0L || lastSyncSec < st.fullSyncBefore) {
            if (api.fetchLibraryCardsDeltaSync(true, 0L, db, appliedOut, removedCacheUuidsOut)) {
                pulled = true;
                if (st.changesCount > 0L) db.updateMaxLibraryChangesCount(st.changesCount);
                if (st.currentTime > 0L) db.setSyncMeta("rest_last_sync_time", String.valueOf(st.currentTime));
            }
        } else if (localMaxChanges != st.changesCount) {
            if (api.fetchLibraryCardsDeltaSync(false, localMaxChanges, db, appliedOut, removedCacheUuidsOut)) {
                pulled = true;
                if (st.changesCount > localMaxChanges) db.updateMaxLibraryChangesCount(st.changesCount);
                if (st.currentTime > 0L) db.setSyncMeta("rest_last_sync_time", String.valueOf(st.currentTime));
            }
        } else {
            // NOOP: changes_count совпадает — пропускаем скачивание полностью
            if (st.currentTime > 0L) db.setSyncMeta("rest_last_sync_time", String.valueOf(st.currentTime));
        }
        return pulled;
    }

    private boolean runPendingCardsPush(YandexBooksApiClient api, DatabaseHelper db) {
        List<Book> pending = db.getPendingBooksForPush();
        if (pending == null || pending.isEmpty()) return false;
        boolean changed = false;
        for (int i = 0; i < pending.size(); i++) {
            if (api.pushLibraryCardMutationSync(pending.get(i), db)) {
                changed = true;
            }
        }
        return changed;
    }

    private void syncBookshelvesAndAuthorsBlocking(final YandexBooksApiClient api, final DatabaseHelper db, final long startEpoch) {
        try {
            List<DatabaseHelper.AuthorInfo> authors = api.fetchFollowedAuthorsSync();
            if (authors != null && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                db.replaceFollowedAuthors(authors);
            }
        } catch (Throwable ignored) {}

        try {
            List<YandexBooksApiClient.BookshelfInfo> own = api.fetchUserBookshelvesSync();
            if (own != null && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                db.saveBookshelvesByKind("own", own);
            }
        } catch (Throwable ignored) {}

        try {
            List<YandexBooksApiClient.BookshelfInfo> followed = api.fetchFollowedBookshelvesSync();
            if (followed != null && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                db.saveBookshelvesByKind("followed", followed);
            }
        } catch (Throwable ignored) {}

        try {
            List<YandexBooksApiClient.SeriesDetails> followedSeries = api.fetchFollowedSeriesSync();
            if (followedSeries != null && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                db.replaceFollowedSeries(followedSeries);
            }
        } catch (Throwable ignored) {}
    }

    public static boolean isNetworkConnected(Context ctx) {
        if (ctx == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                NetworkInfo ni = cm.getActiveNetworkInfo();
                return ni != null && ni.isConnected();
            }
        } catch (Throwable ignored) {}
        return true;
    }
}
