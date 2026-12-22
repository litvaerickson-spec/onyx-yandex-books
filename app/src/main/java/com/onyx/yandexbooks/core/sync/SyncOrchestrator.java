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
import com.onyx.yandexbooks.core.api.models.ReadingProgress;
import com.onyx.yandexbooks.core.auth.TokenStorage;
import com.onyx.yandexbooks.core.concurrency.AppExecutors;
import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;
import com.onyx.yandexbooks.core.util.IoQuietly;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Центральный оркестратор синхронизации (REST delta, Progress V3 Outbox, 3-way merge и отложенные мутации).
 * Последовательно исполняет три режима: FULL, FLUSH_UPDATES (1000 мс дебаунс) и SEND_DIRTY_OBJECTS (0 мс).
 */
public class SyncOrchestrator {

    private static final String TAG = "SyncOrchestrator";
    public static final long FLUSH_DEBOUNCE_MS = 1000L;

    public interface SyncObserver {
        void onSyncCompleted(String mode, boolean libraryChanged, boolean progressChanged);
    }

    public interface ConflictResolutionCallback {
        void onProgressUpdated(ReadingProgress progress);
        void onConflictDetected(ReadingProgress localProgress, ReadingProgress remoteProgress);
    }

    public interface SyncCompleteCallback {
        void onSyncFinished(int count);
    }

    private static @Nullable SyncOrchestrator instance;
    private static volatile TimeSource timeSource = TimeSource.SYSTEM;
    private static final ConcurrentHashMap<String, Long> RECENT_LOCAL_SAVES_ELAPSED =
            new ConcurrentHashMap<>();
    private static final AtomicInteger ACTIVE_CLOUD_SYNCS = new AtomicInteger(0);
    private static final ConcurrentLinkedQueue<Runnable> IDLE_WAITERS = new ConcurrentLinkedQueue<>();

    public static synchronized SyncOrchestrator getInstance(Context context) {
        if (instance == null) {
            instance = new SyncOrchestrator(context.getApplicationContext());
        }
        return instance;
    }

    public static void setTimeSourceForTest(@Nullable TimeSource customTimeSource) {
        timeSource = customTimeSource != null ? customTimeSource : TimeSource.SYSTEM;
    }

    public static void resetRecentSavesForLogout() {
        RECENT_LOCAL_SAVES_ELAPSED.clear();
        ACTIVE_CLOUD_SYNCS.set(0);
        IDLE_WAITERS.clear();
    }

    public static void markBookSavedRecently(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        RECENT_LOCAL_SAVES_ELAPSED.put(bookUuid, timeSource.elapsedRealtime());
    }

    public static boolean wasBookSavedRecently(String bookUuid, long windowMs) {
        if (bookUuid == null || bookUuid.isEmpty()) return false;
        Long ts = RECENT_LOCAL_SAVES_ELAPSED.get(bookUuid);
        if (ts == null) return false;
        return (timeSource.elapsedRealtime() - ts) <= windowMs;
    }

    private static void onCloudSyncStarted() {
        ACTIVE_CLOUD_SYNCS.incrementAndGet();
    }

    private static void onCloudSyncFinished() {
        int rem = ACTIVE_CLOUD_SYNCS.decrementAndGet();
        if (rem <= 0) {
            ACTIVE_CLOUD_SYNCS.compareAndSet(rem, 0);
            Runnable r;
            while ((r = IDLE_WAITERS.poll()) != null) {
                try {
                    r.run();
                } catch (Throwable t) {
                    DiagLogger.w(TAG, "Idle waiter callback failed: " + t.getMessage());
                }
            }
        }
    }

    public void runWhenIdle(final Runnable callback) {
        if (callback == null) return;
        if (ACTIVE_CLOUD_SYNCS.get() <= 0) {
            callback.run();
            return;
        }
        IDLE_WAITERS.offer(callback);
        if (ACTIVE_CLOUD_SYNCS.get() <= 0) {
            Runnable r = IDLE_WAITERS.poll();
            while (r != null) {
                try {
                    r.run();
                } catch (Throwable t) {
                    DiagLogger.w(TAG, "Idle waiter callback failed: " + t.getMessage());
                }
                r = IDLE_WAITERS.poll();
            }
        }
    }

    private final Context appContext;
    private final ExecutorService executor = AppExecutors.getInstance().sync();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public static final class SyncSummary {
        public final boolean success;
        public final boolean forcedFull;
        public final int localPushedCount;
        public final int cardsApplied;
        public final int progressApplied;
        public final int totalLibraryBooks;
        public final int readingCount;
        public final int toReadCount;
        public final int doneCount;
        public final int ownShelvesCount;
        public final int followedShelvesCount;
        public final int followedSeriesCount;
        public final int followedAuthorsCount;
        public final String errorMessage;

        public SyncSummary(boolean success, boolean forcedFull, int localPushedCount,
                           int cardsApplied, int progressApplied, int totalLibraryBooks,
                           int readingCount, int toReadCount, int doneCount,
                           int ownShelvesCount, int followedShelvesCount,
                           int followedSeriesCount, int followedAuthorsCount,
                           @Nullable String errorMessage) {
            this.success = success;
            this.forcedFull = forcedFull;
            this.localPushedCount = localPushedCount;
            this.cardsApplied = cardsApplied;
            this.progressApplied = progressApplied;
            this.totalLibraryBooks = totalLibraryBooks;
            this.readingCount = readingCount;
            this.toReadCount = toReadCount;
            this.doneCount = doneCount;
            this.ownShelvesCount = ownShelvesCount;
            this.followedShelvesCount = followedShelvesCount;
            this.followedSeriesCount = followedSeriesCount;
            this.followedAuthorsCount = followedAuthorsCount;
            this.errorMessage = errorMessage != null ? errorMessage : "";
        }
    }

    public interface ManualSyncListener {
        void onStageChanged(String stageMessage);
        void onCompleted(SyncSummary summary);
    }

    private final AtomicBoolean pendingFull = new AtomicBoolean(false);
    private final AtomicBoolean pendingForceFull = new AtomicBoolean(false);
    private final AtomicBoolean pendingFlush = new AtomicBoolean(false);
    private final AtomicBoolean pendingDirty = new AtomicBoolean(false);
    private final AtomicBoolean workerScheduled = new AtomicBoolean(false);
    private final AtomicBoolean connectivityRegistered = new AtomicBoolean(false);
    private volatile boolean wasConnectedBefore = false;
    private final java.util.concurrent.CopyOnWriteArrayList<ManualSyncListener> manualListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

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
                                if (!new TokenStorage(ctx).isAuthorized()) return;
                                if (!wasConn) {
                                    DiagLogger.i(TAG, "Network restored -> automatic FULL/delta sync + outbox flush");
                                    mainHandler.removeCallbacks(flushDebounceRunnable);
                                    pendingFull.set(true);
                                    scheduleWorker();
                                    return;
                                }
                                DatabaseHelper db = DatabaseHelper.getInstance(ctx);
                                boolean hasWork = pendingFull.get() || pendingFlush.get() || pendingDirty.get()
                                        || hasPendingOutboxWork(db);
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
                    } else {
                        executor.execute(new Runnable() {
                            @Override
                            public void run() {
                                if (!isNetworkConnected(ctx) || !new TokenStorage(ctx).isAuthorized()) return;
                                DatabaseHelper db = DatabaseHelper.getInstance(ctx);
                                if (hasPendingOutboxWork(db)) {
                                    DiagLogger.i(TAG, "Connectivity transition with pending items -> FLUSH_UPDATES");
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
        } catch (Throwable t) {
            DiagLogger.w(TAG, "Connectivity receiver registration failed: " + t.getMessage());
        }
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

    /**
     * Запускает принудительную полную синхронизацию (минуя NOOP по changes_count) с поэтапным отчётом для UI.
     */
    public void runInteractiveManualSync(final String reason, final @Nullable ManualSyncListener listener) {
        DiagLogger.i(TAG, "runInteractiveManualSync: " + reason);
        if (!isNetworkConnected(appContext)) {
            if (listener != null) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        listener.onCompleted(new SyncSummary(false, true, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                                "Нет подключения к интернету."));
                    }
                });
            }
            return;
        }
        TokenStorage ts = new TokenStorage(appContext);
        if (!ts.isAuthorized()) {
            if (listener != null) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        listener.onCompleted(new SyncSummary(false, true, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                                "Требуется авторизация в аккаунте Яндекс Книг."));
                    }
                });
            }
            return;
        }
        mainHandler.removeCallbacks(flushDebounceRunnable);
        pendingForceFull.set(true);
        pendingFull.set(true);
        if (listener != null) {
            manualListeners.add(listener);
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    listener.onStageChanged("Подготовка синхронизации...");
                }
            });
        }
        scheduleWorker();
    }

    private void notifyManualStage(final String msg) {
        if (manualListeners.isEmpty()) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                for (ManualSyncListener l : manualListeners) {
                    try {
                        l.onStageChanged(msg);
                    } catch (Throwable ignored) {}
                }
            }
        });
    }

    private void finishManualListeners(final SyncSummary summary) {
        if (manualListeners.isEmpty()) return;
        final List<ManualSyncListener> snapshot = new java.util.ArrayList<>(manualListeners);
        manualListeners.clear();
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                for (ManualSyncListener l : snapshot) {
                    try {
                        l.onCompleted(summary);
                    } catch (Throwable ignored) {}
                }
            }
        });
    }

    public void triggerFlushUpdates(String reason) {
        if (isNetworkConnected(appContext)) {
            DiagLogger.i(TAG, "triggerFlushUpdates (1000ms debounce): " + reason);
        }
        mainHandler.removeCallbacks(flushDebounceRunnable);
        mainHandler.postDelayed(flushDebounceRunnable, FLUSH_DEBOUNCE_MS);
    }

    public void resetForLogout() {
        mainHandler.removeCallbacks(flushDebounceRunnable);
        pendingFull.set(false);
        pendingForceFull.set(false);
        pendingFlush.set(false);
        pendingDirty.set(false);
        manualListeners.clear();
        resetRecentSavesForLogout();
    }

    public void saveAndSyncProgress(final ReadingProgress localProgress, boolean isOnline, final @Nullable ConflictResolutionCallback callback) {
        saveAndSyncProgress(localProgress, isOnline, callback, null);
    }

    public void saveAndSyncProgress(
            final @Nullable ReadingProgress localProgress,
            boolean isOnline,
            final @Nullable ConflictResolutionCallback callback,
            final YandexBooksApiClient.@Nullable ApiCallback<Boolean> resultCallback) {
        if (localProgress == null || localProgress.getBookUuid() == null) return;
        final DatabaseHelper dbHelper = DatabaseHelper.getInstance(appContext);
        try {
            if (localProgress.getLibraryCardId() == null || localProgress.getLibraryCardId().isEmpty()
                    || localProgress.getDocumentUuid() == null || localProgress.getDocumentUuid().isEmpty()) {
                Book b = dbHelper.getBookByUuid(localProgress.getBookUuid());
                if (b != null) {
                    if (b.getLibraryCardId() != null && !b.getLibraryCardId().isEmpty()) {
                        localProgress.setLibraryCardId(b.getLibraryCardId());
                    }
                    if (b.getDocumentUuid() != null && !b.getDocumentUuid().isEmpty()) {
                        localProgress.setDocumentUuid(b.getDocumentUuid());
                    }
                }
            }

            if (ProgressOutboxController.getInstance().isSavingGateLocked()) {
                if (resultCallback != null) resultCallback.onError("saving_gate_locked");
                return;
            }
            markBookSavedRecently(localProgress.getBookUuid());
            dbHelper.saveProgress(localProgress);

            if (!isOnline || !isNetworkConnected(appContext)) {
                dbHelper.enqueueOfflineProgress(localProgress);
                if (callback != null) {
                    callback.onProgressUpdated(localProgress);
                }
                if (resultCallback != null) {
                    resultCallback.onError("offline");
                }
                return;
            }

            final ReadingProgress snapshot = new ReadingProgress(
                    localProgress.getBookUuid(),
                    localProgress.getPercent(),
                    localProgress.getChapterIndex(),
                    localProgress.getParagraphIndex(),
                    localProgress.getPageIndex(),
                    localProgress.getTimestamp());
            snapshot.setLibraryCardId(localProgress.getLibraryCardId());
            snapshot.setDocumentUuid(localProgress.getDocumentUuid());
            snapshot.setCfi(localProgress.getCfi());
            snapshot.setLinkedAudioUuid(localProgress.getLinkedAudioUuid());
            snapshot.setAudioPercent(localProgress.getAudioPercent());
            snapshot.setAudioUpdatedAt(localProgress.getAudioUpdatedAt());
            snapshot.setTimespentMs(localProgress.getTimespentMs());
            snapshot.setSessionId(localProgress.getSessionId());

            final long authEpoch = TokenStorage.getCurrentAuthEpoch();
            YandexBooksApiClient apiClient = new YandexBooksApiClient(new TokenStorage(appContext));
            onCloudSyncStarted();
            boolean dispatched = false;
            try {
                apiClient.sendReadingProgress(snapshot, new YandexBooksApiClient.ApiCallback<Boolean>() {
                    @Override
                    public void onSuccess(Boolean result) {
                        try {
                            if (TokenStorage.getCurrentAuthEpoch() != authEpoch) {
                                return;
                            }
                            if (snapshot.getLibraryCardId() != null && !snapshot.getLibraryCardId().isEmpty()) {
                                dbHelper.updateBookCardId(snapshot.getBookUuid(), snapshot.getLibraryCardId());
                            }
                            if (snapshot.getDocumentUuid() != null && !snapshot.getDocumentUuid().isEmpty()) {
                                dbHelper.updateBookDocumentUuid(snapshot.getBookUuid(), snapshot.getDocumentUuid());
                            }
                            dbHelper.markProgressSynced(snapshot.getBookUuid(), snapshot.getTimestamp());
                            ReadingProgress latest = dbHelper.getProgress(snapshot.getBookUuid());
                            if (latest == null || latest.getTimestamp() <= snapshot.getTimestamp()) {
                                dbHelper.removeFromSyncQueue(snapshot.getBookUuid());
                            }
                            if (callback != null) {
                                callback.onProgressUpdated(snapshot);
                            }
                            if (resultCallback != null) {
                                resultCallback.onSuccess(true);
                            }
                        } finally {
                            onCloudSyncFinished();
                        }
                    }

                    @Override
                    public void onError(String errorMessage) {
                        try {
                            if (TokenStorage.getCurrentAuthEpoch() != authEpoch) {
                                return;
                            }
                            ReadingProgress latest = dbHelper.getProgress(snapshot.getBookUuid());
                            if (latest == null || latest.getTimestamp() <= snapshot.getTimestamp()) {
                                DiagLogger.w(TAG, "Send progress failed, queued: " + errorMessage);
                                dbHelper.enqueueOfflineProgress(snapshot);
                            }
                            if (resultCallback != null) {
                                resultCallback.onError(errorMessage);
                            }
                        } finally {
                            onCloudSyncFinished();
                        }
                    }
                });
                dispatched = true;
            } finally {
                if (!dispatched) {
                    onCloudSyncFinished();
                }
            }
        } catch (Throwable t) {
            DiagLogger.e(TAG, "saveAndSyncProgress error", t);
            if (resultCallback != null) {
                resultCallback.onError(t.getMessage());
            }
        }
    }

    public void evaluateProgressConflict(ReadingProgress local, @Nullable ReadingProgress remote, @Nullable ConflictResolutionCallback callback) {
        SyncEngineFSM.ProgressDecision decision = SyncEngineFSM.resolveProgressConflict(local, remote);
        if (remote == null || decision == SyncEngineFSM.ProgressDecision.NO_OP) {
            if (callback != null) callback.onProgressUpdated(local);
        } else if (decision == SyncEngineFSM.ProgressDecision.ACCEPT_REMOTE_PULL) {
            DatabaseHelper.getInstance(appContext).saveProgress(remote);
            if (callback != null) callback.onProgressUpdated(remote);
        } else if (decision == SyncEngineFSM.ProgressDecision.KEEP_LOCAL_PUSH) {
            saveAndSyncProgress(local, true, callback);
        } else {
            if (callback != null) callback.onConflictDetected(local, remote);
        }
    }

    private static boolean hasPendingOutboxWork(DatabaseHelper db) {
        if (db == null) return false;
        return !db.getPendingBooksForPush().isEmpty()
                || db.getReadingOutboxCount() > 0
                || !db.getPendingSyncQueue().isEmpty()
                || !db.getPendingShelfMoves().isEmpty()
                || !db.getBooksNeedingCloudReset().isEmpty();
    }

    public void flushOfflineQueue() {
        flushOfflineQueue(null);
    }

    public void flushOfflineQueue(final @Nullable SyncCompleteCallback onComplete) {
        if (!isNetworkConnected(appContext)) {
            if (onComplete != null) onComplete.onSyncFinished(0);
            return;
        }
        executor.execute(new Runnable() {
            @Override
            public void run() {
                flushOfflineQueueInternal(onComplete, true);
            }
        });
    }

    private int flushLegacyPendingQueuesBlocking(DatabaseHelper dbHelper) {
        if (dbHelper == null || !isNetworkConnected(appContext)) return 0;
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final AtomicInteger pushed = new AtomicInteger(0);
        flushOfflineQueueInternal(new SyncCompleteCallback() {
            @Override
            public void onSyncFinished(int syncedCount) {
                pushed.set(syncedCount);
                latch.countDown();
            }
        }, false);
        try {
            latch.await(20L, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        return pushed.get();
    }

    private void flushOfflineQueueInternal(final @Nullable SyncCompleteCallback onComplete, boolean flushV3Outbox) {
        if (!isNetworkConnected(appContext)) {
            if (onComplete != null) onComplete.onSyncFinished(0);
            return;
        }
        final DatabaseHelper dbHelper = DatabaseHelper.getInstance(appContext);
        final YandexBooksApiClient apiClient = new YandexBooksApiClient(new TokenStorage(appContext));
        java.util.Set<String> v3OutboxBooks = new java.util.HashSet<>();
        try {
            List<DatabaseHelper.ReadingOutboxRow> v3Rows = dbHelper.getReadingOutboxBatch(500);
            if (v3Rows != null) {
                for (DatabaseHelper.ReadingOutboxRow r : v3Rows) {
                    if (r.bookUuid != null) v3OutboxBooks.add(r.bookUuid);
                }
            }
        } catch (Throwable t) {
            DiagLogger.w(TAG, "Failed reading v3 outbox snapshot: " + t.getMessage());
        }
        if (flushV3Outbox && !v3OutboxBooks.isEmpty()) {
            triggerFlushUpdates("legacy_flush");
        }

        List<ReadingProgress> rawQueue = dbHelper.getUnsyncedProgressList();
        List<ReadingProgress> queue = new java.util.ArrayList<>();
        for (ReadingProgress rp : rawQueue) {
            if (rp != null && rp.getBookUuid() != null && !v3OutboxBooks.contains(rp.getBookUuid())) {
                queue.add(rp);
            }
        }
        List<Book> pendingResets = dbHelper.getBooksNeedingCloudReset();
        List<Book> rawShelfMoves = dbHelper.getPendingShelfMoves();
        List<Book> pendingShelfMoves = new java.util.ArrayList<>();
        for (Book mv : rawShelfMoves) {
            if (mv != null && mv.getUuid() != null) {
                Book curB = dbHelper.getBookByUuid(mv.getUuid());
                if (curB == null || !"pending".equals(curB.getLocalStatus())) {
                    pendingShelfMoves.add(mv);
                }
            }
        }
        if (queue.isEmpty() && pendingResets.isEmpty() && pendingShelfMoves.isEmpty()) {
            if (onComplete != null) onComplete.onSyncFinished(0);
            return;
        }

        final long authEpoch = TokenStorage.getCurrentAuthEpoch();
        final int total = queue.size() + pendingResets.size() + pendingShelfMoves.size();
        final AtomicInteger syncedCount = new AtomicInteger(0);
        final AtomicInteger processedCount = new AtomicInteger(0);
        final AtomicBoolean completedCallbackFired = new AtomicBoolean(false);
        final Runnable notifyDoneOnce = new Runnable() {
            @Override
            public void run() {
                if (onComplete != null && completedCallbackFired.compareAndSet(false, true)) {
                    onComplete.onSyncFinished(syncedCount.get());
                }
            }
        };

        for (final Book moveBook : pendingShelfMoves) {
            if (TokenStorage.getCurrentAuthEpoch() != authEpoch) {
                notifyDoneOnce.run();
                return;
            }
            onCloudSyncStarted();
            boolean dispatchedMove = false;
            try {
                apiClient.updateBookShelfState(moveBook.getUuid(), moveBook.getLibraryCardId(), moveBook.getShelfType(), new YandexBooksApiClient.ApiCallback<Boolean>() {
                    @Override
                    public void onSuccess(Boolean result) {
                        try {
                            if (TokenStorage.getCurrentAuthEpoch() == authEpoch) {
                                dbHelper.clearPendingShelfMoveIfMatches(moveBook.getUuid(), moveBook.getShelfType());
                                syncedCount.incrementAndGet();
                            }
                            if (processedCount.incrementAndGet() >= total) {
                                notifyDoneOnce.run();
                            }
                        } finally {
                            onCloudSyncFinished();
                        }
                    }

                    @Override
                    public void onError(String errorMessage) {
                        try {
                            if (processedCount.incrementAndGet() >= total) {
                                notifyDoneOnce.run();
                            }
                        } finally {
                            onCloudSyncFinished();
                        }
                    }
                });
                dispatchedMove = true;
            } finally {
                if (!dispatchedMove) {
                    onCloudSyncFinished();
                    if (processedCount.incrementAndGet() >= total) {
                        notifyDoneOnce.run();
                    }
                }
            }
        }
        for (final ReadingProgress p : queue) {
            if (TokenStorage.getCurrentAuthEpoch() != authEpoch) {
                notifyDoneOnce.run();
                return;
            }
            String desiredShelfForItem = null;
            try {
                Book b = dbHelper.getBookByUuid(p.getBookUuid());
                if (b != null) {
                    if ((p.getLibraryCardId() == null || p.getLibraryCardId().isEmpty())
                            && b.getLibraryCardId() != null && !b.getLibraryCardId().isEmpty()) {
                        p.setLibraryCardId(b.getLibraryCardId());
                    }
                    if ((p.getDocumentUuid() == null || p.getDocumentUuid().isEmpty())
                            && b.getDocumentUuid() != null && !b.getDocumentUuid().isEmpty()) {
                        p.setDocumentUuid(b.getDocumentUuid());
                    }
                    if ("done".equals(b.getShelfType())) {
                        desiredShelfForItem = "finished";
                    } else if ("to_read".equals(b.getShelfType())) {
                        desiredShelfForItem = "want_to_read";
                    }
                }
            } catch (Throwable t) {
                DiagLogger.w(TAG, "Book lookup failed for queue item: " + t.getMessage());
            }

            onCloudSyncStarted();
            boolean dispatchedProg = false;
            try {
                YandexBooksApiClient.ApiCallback<Boolean> progCb = new YandexBooksApiClient.ApiCallback<Boolean>() {
                    @Override
                    public void onSuccess(Boolean result) {
                        try {
                            if (TokenStorage.getCurrentAuthEpoch() != authEpoch) {
                                checkDone();
                                return;
                            }
                            if (p.getLibraryCardId() != null && !p.getLibraryCardId().isEmpty()) {
                                dbHelper.updateBookCardId(p.getBookUuid(), p.getLibraryCardId());
                            }
                            if (p.getDocumentUuid() != null && !p.getDocumentUuid().isEmpty()) {
                                dbHelper.updateBookDocumentUuid(p.getBookUuid(), p.getDocumentUuid());
                            }
                            dbHelper.markProgressSynced(p.getBookUuid(), p.getTimestamp());
                            ReadingProgress latest = dbHelper.getProgress(p.getBookUuid());
                            if (latest == null || latest.isSyncedWithServer() || latest.getTimestamp() <= p.getTimestamp()) {
                                dbHelper.removeFromSyncQueue(p.getBookUuid());
                            }
                            syncedCount.incrementAndGet();
                            checkDone();
                        } finally {
                            onCloudSyncFinished();
                        }
                    }

                    @Override
                    public void onError(String errorMessage) {
                        try {
                            DiagLogger.w(TAG, "Flush item failed: " + errorMessage);
                            checkDone();
                        } finally {
                            onCloudSyncFinished();
                        }
                    }

                    private void checkDone() {
                        if (processedCount.incrementAndGet() >= total) {
                            notifyDoneOnce.run();
                        }
                    }
                };
                if (flushV3Outbox) {
                    apiClient.sendReadingProgress(p, desiredShelfForItem, progCb);
                } else {
                    apiClient.sendReadingProgressOnSyncThread(p, desiredShelfForItem, progCb);
                }
                dispatchedProg = true;
            } finally {
                if (!dispatchedProg) {
                    onCloudSyncFinished();
                    if (processedCount.incrementAndGet() >= total) {
                        notifyDoneOnce.run();
                    }
                }
            }
        }

        for (final Book resetBook : pendingResets) {
            if (TokenStorage.getCurrentAuthEpoch() != authEpoch) {
                notifyDoneOnce.run();
                return;
            }
            long resetCalMs = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
            ReadingProgress zeroProg = new ReadingProgress(resetBook.getUuid(), 0.0, 0, 0, 0, resetCalMs);
            zeroProg.setLibraryCardId(resetBook.getLibraryCardId());
            zeroProg.setDocumentUuid(resetBook.getDocumentUuid());
            zeroProg.setCfi("epubcfi(/6/2!/4/2/1:0)");

            onCloudSyncStarted();
            boolean dispatchedReset = false;
            try {
                YandexBooksApiClient.ApiCallback<Boolean> resetCb = new YandexBooksApiClient.ApiCallback<Boolean>() {
                    @Override
                    public void onSuccess(Boolean result) {
                        try {
                            if (TokenStorage.getCurrentAuthEpoch() == authEpoch) {
                                dbHelper.markCloudResetSynced(resetBook.getUuid());
                                syncedCount.incrementAndGet();
                            }
                            if (processedCount.incrementAndGet() >= total) {
                                notifyDoneOnce.run();
                            }
                        } finally {
                            onCloudSyncFinished();
                        }
                    }

                    @Override
                    public void onError(String errorMessage) {
                        try {
                            if (processedCount.incrementAndGet() >= total) {
                                notifyDoneOnce.run();
                            }
                        } finally {
                            onCloudSyncFinished();
                        }
                    }
                };
                if (flushV3Outbox) {
                    apiClient.sendReadingProgress(zeroProg, "want_to_read", resetCb);
                } else {
                    apiClient.sendReadingProgressOnSyncThread(zeroProg, "want_to_read", resetCb);
                }
                dispatchedReset = true;
            } finally {
                if (!dispatchedReset) {
                    onCloudSyncFinished();
                    if (processedCount.incrementAndGet() >= total) {
                        notifyDoneOnce.run();
                    }
                }
            }
        }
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
                pendingForceFull.set(false);
                finishManualListeners(new SyncSummary(false, true, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                        "Потеряно подключение к интернету."));
                return false;
            }
            TokenStorage ts = new TokenStorage(appContext);
            if (!ts.isAuthorized()) {
                pendingForceFull.set(false);
                finishManualListeners(new SyncSummary(false, true, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                        "Сессия не авторизована."));
                return false;
            }
            boolean doForceFull = pendingForceFull.getAndSet(false);
            boolean doFull = pendingFull.getAndSet(false) || doForceFull;
            boolean doFlush = pendingFlush.getAndSet(false);
            boolean doDirty = pendingDirty.getAndSet(false);
            long startEpoch = TokenStorage.getCurrentAuthEpoch();
            YandexBooksApiClient api = new YandexBooksApiClient(ts);
            DatabaseHelper db = DatabaseHelper.getInstance(appContext);

            String mode = doFull ? "FULL" : (doFlush ? "FLUSH_UPDATES" : "SEND_DIRTY_OBJECTS");
            boolean libChanged = false;
            boolean progChanged = false;
            int localPushedCount = 0;
            String cycleError = null;
            java.util.concurrent.atomic.AtomicInteger libAppliedCount = new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.concurrent.atomic.AtomicInteger progAppliedCount = new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.List<String> removedBookUuids = new java.util.ArrayList<>();

            onCloudSyncStarted();
            try {
                if (doFull || doFlush) {
                    if (doFull && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                        api.refreshProfileSubscriptionSync();
                        api.fetchEngagementStatsSync(db);
                    }

                    // 1. PUSH строго ДО PULL: сначала телеметрия прогресса, затем финальные смены полок (done/to_read/removed),
                    //    а затем остаток legacy-очередей (sync_queue / pending_shelf_moves / reset overrides)
                    if (doForceFull) {
                        notifyManualStage("Отправка локальных изменений на сервер...");
                    }
                    boolean outboxFlushed = ProgressOutboxController.getInstance().flushOutboxSync(db, api);
                    if (runPendingCardsPush(api, db)) {
                        libChanged = true;
                        localPushedCount++;
                    }
                    int legacyFlushed = flushLegacyPendingQueuesBlocking(db);
                    if (legacyFlushed > 0) {
                        localPushedCount += legacyFlushed;
                        libChanged = true;
                    }
                    if (TokenStorage.getCurrentAuthEpoch() != startEpoch) {
                        finishManualListeners(new SyncSummary(false, doForceFull, localPushedCount,
                                libAppliedCount.get(), progAppliedCount.get(), 0, 0, 0, 0, 0, 0, 0, 0,
                                "Сессия устарела, войдите в аккаунт повторно."));
                        return pendingFull.get() || pendingFlush.get() || pendingDirty.get();
                    }

                    // 2. REST + GraphQL Pull карточек библиотеки (принудительный при ручной синхронизации)
                    if (doForceFull) {
                        notifyManualStage("Загрузка библиотеки (REST + GraphQL)...");
                    }
                    boolean restOk = runRestDeltaPull(api, db, libAppliedCount, removedBookUuids, doForceFull);
                    if (doForceFull && !restOk) {
                        cycleError = "Не удалось загрузить карточки библиотеки с сервера.";
                    }
                    if (libAppliedCount.get() > 0) {
                        libChanged = true;
                    }
                    if (!removedBookUuids.isEmpty() && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                        com.onyx.yandexbooks.core.storage.CacheManager cm =
                                new com.onyx.yandexbooks.core.storage.CacheManager(appContext, api);
                        com.onyx.yandexbooks.core.ui.CoverLoader coverLoader =
                                com.onyx.yandexbooks.core.ui.CoverLoader.getInstance(appContext);
                        for (int r = 0; r < removedBookUuids.size(); r++) {
                            String removedUuid = removedBookUuids.get(r);
                            cm.deleteBookCache(removedUuid, null);
                            coverLoader.deletePersistentLibraryCover(removedUuid);
                        }
                    }
                    if (TokenStorage.getCurrentAuthEpoch() != startEpoch) {
                        finishManualListeners(new SyncSummary(false, doForceFull, localPushedCount,
                                libAppliedCount.get(), progAppliedCount.get(), 0, 0, 0, 0, 0, 0, 0, 0,
                                "Сессия устарела, войдите в аккаунт повторно."));
                        return pendingFull.get() || pendingFlush.get() || pendingDirty.get();
                    }

                    // 3. Progress V3: PULL свежих позиций с сервера после успешного PUSH
                    if (doForceFull) {
                        notifyManualStage("Синхронизация позиций чтения...");
                    }
                    if (outboxFlushed && TokenStorage.getCurrentAuthEpoch() == startEpoch
                            && api.pullContentsFromTimestampSync(db, progAppliedCount)) {
                        if (progAppliedCount.get() > 0) {
                            progChanged = true;
                        }
                    }
                } else if (doDirty) {
                    // SEND_DIRTY_OBJECTS: сначала reading outbox, затем финальные полки и legacy-очередь без pull
                    ProgressOutboxController.getInstance().flushOutboxSync(db, api);
                    if (runPendingCardsPush(api, db)) {
                        libChanged = true;
                    }
                    if (flushLegacyPendingQueuesBlocking(db) > 0) {
                        libChanged = true;
                    }
                }

                if (doFull && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                    if (doForceFull) {
                        notifyManualStage("Обновление ваших полок, серий и авторов...");
                    }
                    syncBookshelvesAndAuthorsBlocking(api, db, startEpoch);
                    if (isNetworkConnected(appContext)) {
                        com.onyx.yandexbooks.core.ui.CoverLoader.getInstance(appContext)
                                .prefetchLibraryCovers(db.getBooksByShelf("all"));
                    }
                } else if (doFlush && libAppliedCount.get() > 0
                        && TokenStorage.getCurrentAuthEpoch() == startEpoch
                        && isNetworkConnected(appContext)) {
                    com.onyx.yandexbooks.core.ui.CoverLoader.getInstance(appContext)
                            .prefetchLibraryCovers(db.getBooksByShelf("all"));
                }

                if (doForceFull && !pendingForceFull.get()) {
                    boolean epochOk = TokenStorage.getCurrentAuthEpoch() == startEpoch;
                    int allCnt = db.getBooksCountByShelf("all");
                    int readCnt = db.getBooksCountByShelf("reading");
                    int toReadCnt = db.getBooksCountByShelf("to_read");
                    int doneCnt = db.getBooksCountByShelf("done");
                    int ownShelves = db.getBookshelvesByKind("own").size();
                    int folShelves = db.getBookshelvesByKind("followed").size();
                    int serCnt = db.getBooksCountByShelf("series_count");
                    int authCnt = db.getBooksCountByShelf("followed_authors");
                    finishManualListeners(new SyncSummary(
                            epochOk && cycleError == null,
                            doForceFull,
                            localPushedCount,
                            libAppliedCount.get(),
                            progAppliedCount.get(),
                            allCnt,
                            readCnt,
                            toReadCnt,
                            doneCnt,
                            ownShelves,
                            folShelves,
                            serCnt,
                            authCnt,
                            epochOk ? cycleError : "Сессия устарела, войдите в аккаунт повторно."));
                }

                if (TokenStorage.getCurrentAuthEpoch() == startEpoch && (libChanged || progChanged || doFull)) {
                    final String finalMode = mode;
                    final boolean finalLib = libChanged;
                    final boolean finalProg = progChanged;
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            for (SyncObserver obs : observers) {
                                try {
                                    obs.onSyncCompleted(finalMode, finalLib, finalProg);
                                } catch (Throwable t) {
                                    DiagLogger.w(TAG, "SyncObserver callback failed: " + t.getMessage());
                                }
                            }
                        }
                    });
                }
            } catch (Throwable t) {
                DiagLogger.w(TAG, "Cycle error (" + mode + "): " + t.getMessage());
                cycleError = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                if (doForceFull && !pendingForceFull.get()) {
                    int allCnt = db.getBooksCountByShelf("all");
                    int readCnt = db.getBooksCountByShelf("reading");
                    int toReadCnt = db.getBooksCountByShelf("to_read");
                    int doneCnt = db.getBooksCountByShelf("done");
                    int ownShelves = db.getBookshelvesByKind("own").size();
                    int folShelves = db.getBookshelvesByKind("followed").size();
                    int serCnt = db.getBooksCountByShelf("series_count");
                    int authCnt = db.getBooksCountByShelf("followed_authors");
                    finishManualListeners(new SyncSummary(
                            false,
                            doForceFull,
                            localPushedCount,
                            libAppliedCount.get(),
                            progAppliedCount.get(),
                            allCnt,
                            readCnt,
                            toReadCnt,
                            doneCnt,
                            ownShelves,
                            folShelves,
                            serCnt,
                            authCnt,
                            cycleError));
                }
            } finally {
                onCloudSyncFinished();
            }
        }
        return true;
    }

    public static final String SYNC_RECONCILE_SCHEMA_VERSION = "2";

    public static boolean needsReconcileSchemaUpgrade(@Nullable String storedVersion) {
        return !SYNC_RECONCILE_SCHEMA_VERSION.equals(storedVersion != null ? storedVersion.trim() : "");
    }

    /**
     * Определяет, нужно ли повысить REST-дельту до FULL_SYNC:
     * 1) при сжатии серверного курсора (serverChanges < localMax после удаления карточки на другом устройстве),
     * 2) при NOOP по changes_count, если изменилась сигнатура /profile/counters.
     */
    public static boolean shouldUpgradeActionToFullSync(
            SyncEngineFSM.DeltaAction action,
            long localMaxChanges,
            long serverChanges,
            String prevCountersSig,
            String curCountersSig) {
        if (action == SyncEngineFSM.DeltaAction.INCREMENTAL_SYNC) {
            return serverChanges > 0L && serverChanges < localMaxChanges;
        }
        if (action == SyncEngineFSM.DeltaAction.NOOP) {
            return curCountersSig != null && !curCountersSig.isEmpty()
                    && !curCountersSig.equals(prevCountersSig != null ? prevCountersSig : "");
        }
        return false;
    }

    private boolean runRestDeltaPull(
            YandexBooksApiClient api,
            DatabaseHelper db,
            java.util.concurrent.atomic.AtomicInteger appliedOut,
            List<String> removedCacheUuidsOut,
            boolean forceFull) {
        YandexBooksApiClient.SyncStateResult st = api.fetchSyncStateSync();
        if (!st.success && !forceFull) {
            DiagLogger.w(TAG, "fetchSyncStateSync failed; skipping rest delta");
            return false;
        }
        long lastSyncSec = 0L;
        try {
            lastSyncSec = Long.parseLong(db.getSyncMeta("rest_last_sync_time", "0"));
        } catch (Throwable t) {
            DiagLogger.w(TAG, "Invalid rest_last_sync_time meta: " + t.getMessage());
        }
        long localMaxChanges = db.getMaxLibraryChangesCount();

        SyncEngineFSM.DeltaAction action = forceFull
                ? SyncEngineFSM.DeltaAction.FULL_SYNC
                : SyncEngineFSM.decideDeltaSync(lastSyncSec, st.fullSyncBefore, localMaxChanges, st.changesCount);
        String prevSig = db.getSyncMeta("last_counters_sig", "");
        String storedReconcileVersion = db.getSyncMeta("sync_reconcile_version", "");
        if (action != SyncEngineFSM.DeltaAction.FULL_SYNC && needsReconcileSchemaUpgrade(storedReconcileVersion)) {
            DiagLogger.i(TAG, "Reconcile schema upgraded (" + storedReconcileVersion + " -> "
                    + SYNC_RECONCILE_SCHEMA_VERSION + "); upgrading to FULL_SYNC");
            action = SyncEngineFSM.DeltaAction.FULL_SYNC;
        } else if (action == SyncEngineFSM.DeltaAction.INCREMENTAL_SYNC
                && shouldUpgradeActionToFullSync(action, localMaxChanges, st.changesCount, prevSig, "")) {
            DiagLogger.i(TAG, "REST cursor shrank (" + localMaxChanges + " -> " + st.changesCount + "); upgrading to FULL_SYNC");
            action = SyncEngineFSM.DeltaAction.FULL_SYNC;
        } else if (action == SyncEngineFSM.DeltaAction.NOOP) {
            String curSig = api.fetchLibraryCountersSignatureSync();
            if (shouldUpgradeActionToFullSync(action, localMaxChanges, st.changesCount, prevSig, curSig)) {
                DiagLogger.i(TAG, "Counters signature changed (" + prevSig + " -> " + curSig + "); upgrading NOOP to FULL_SYNC");
                action = SyncEngineFSM.DeltaAction.FULL_SYNC;
            }
        }
        boolean pulled = false;
        if (action == SyncEngineFSM.DeltaAction.FULL_SYNC) {
            if (api.fetchLibraryCardsDeltaSync(true, 0L, db, appliedOut, removedCacheUuidsOut)) {
                pulled = true;
                db.setSyncMeta("sync_reconcile_version", SYNC_RECONCILE_SCHEMA_VERSION);
                if (st.changesCount > 0L) db.setSyncMeta("rest_max_changes_count", String.valueOf(st.changesCount));
                if (st.currentTime > 0L) db.setSyncMeta("rest_last_sync_time", String.valueOf(st.currentTime));
                String postSig = api.getLastCountersSignature();
                if (postSig != null && !postSig.isEmpty()) db.setSyncMeta("last_counters_sig", postSig);
            }
        } else if (action == SyncEngineFSM.DeltaAction.INCREMENTAL_SYNC) {
            if (api.fetchLibraryCardsDeltaSync(false, localMaxChanges, db, appliedOut, removedCacheUuidsOut)) {
                pulled = true;
                if (st.changesCount > localMaxChanges) db.updateMaxLibraryChangesCount(st.changesCount);
                if (st.currentTime > 0L) db.setSyncMeta("rest_last_sync_time", String.valueOf(st.currentTime));
                String postSig = api.fetchLibraryCountersSignatureSync();
                if (postSig != null && !postSig.isEmpty()) db.setSyncMeta("last_counters_sig", postSig);
            }
            int audioAdded = api.syncAudioCardsDeltaSync(db, null, null, false);
            if (appliedOut != null && audioAdded > 0) {
                appliedOut.set(appliedOut.get() + audioAdded);
            }
        } else {
            // NOOP: changes_count и счётчики /profile/counters совпадают — пропускаем скачивание текстовой библиотеки,
            // но проверяем лёгкую дельту аудиокарточек (/audio_cards/incremental_sync)
            if (st.currentTime > 0L) db.setSyncMeta("rest_last_sync_time", String.valueOf(st.currentTime));
            int audioAdded = api.syncAudioCardsDeltaSync(db, null, null, false);
            if (appliedOut != null && audioAdded > 0) {
                appliedOut.set(appliedOut.get() + audioAdded);
            }
            pulled = true;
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
        } catch (Throwable t) {
            DiagLogger.w(TAG, "syncFollowedAuthors failed: " + t.getMessage());
        }

        try {
            List<YandexBooksApiClient.BookshelfInfo> own = api.fetchUserBookshelvesSync();
            if (own != null && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                db.saveBookshelvesByKind("own", own);
            }
        } catch (Throwable t) {
            DiagLogger.w(TAG, "syncOwnBookshelves failed: " + t.getMessage());
        }

        try {
            List<YandexBooksApiClient.BookshelfInfo> followed = api.fetchFollowedBookshelvesSync();
            if (followed != null && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                db.saveBookshelvesByKind("followed", followed);
            }
        } catch (Throwable t) {
            DiagLogger.w(TAG, "syncFollowedBookshelves failed: " + t.getMessage());
        }

        try {
            List<YandexBooksApiClient.SeriesDetails> followedSeries = api.fetchFollowedSeriesSync();
            if (followedSeries != null && TokenStorage.getCurrentAuthEpoch() == startEpoch) {
                db.replaceFollowedSeries(followedSeries);
            }
        } catch (Throwable t) {
            DiagLogger.w(TAG, "syncFollowedSeries failed: " + t.getMessage());
        }
    }

    public static boolean isNetworkConnected(Context ctx) {
        if (ctx == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                NetworkInfo ni = cm.getActiveNetworkInfo();
                return ni != null && ni.isConnected();
            }
        } catch (Throwable t) {
            DiagLogger.w(TAG, "Connectivity check fallback: " + t.getMessage());
        }
        return true;
    }
}
