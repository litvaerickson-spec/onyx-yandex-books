package com.onyx.yandexbooks.core.sync;

import android.content.Context;
import android.util.Log;

import com.onyx.yandexbooks.core.api.YandexBooksApiClient;
import com.onyx.yandexbooks.core.api.models.ReadingProgress;
import com.onyx.yandexbooks.core.auth.TokenStorage;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;

import java.util.List;

/**
 * Менеджер синхронизации с защитой от перезаписи (Smart Conflict Resolution).
 */
public class SyncManager {

    private static final String TAG = "SyncManager";

    public interface ConflictResolutionCallback {
        void onProgressUpdated(ReadingProgress progress);
        void onConflictDetected(ReadingProgress localProgress, ReadingProgress remoteProgress);
    }

    public interface SyncCompleteCallback {
        void onSyncFinished(int count);
    }

    private final Context appContext;
    private final DatabaseHelper dbHelper;
    private final YandexBooksApiClient apiClient;
    private final TokenStorage tokenStorage;
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> RECENT_LOCAL_SAVES_ELAPSED =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger ACTIVE_CLOUD_SYNCS =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.ConcurrentLinkedQueue<Runnable> IDLE_WAITERS =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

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
                } catch (Throwable ignored) {}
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
                try { r.run(); } catch (Throwable ignored) {}
                r = IDLE_WAITERS.poll();
            }
        }
    }

    public static void resetForLogout() {
        RECENT_LOCAL_SAVES_ELAPSED.clear();
        ACTIVE_CLOUD_SYNCS.set(0);
        IDLE_WAITERS.clear();
    }

    public static void markBookSavedRecently(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        try {
            RECENT_LOCAL_SAVES_ELAPSED.put(bookUuid, android.os.SystemClock.elapsedRealtime());
        } catch (Throwable ignored) {}
    }

    public static boolean wasBookSavedRecently(String bookUuid, long windowMs) {
        if (bookUuid == null || bookUuid.isEmpty()) return false;
        Long ts = RECENT_LOCAL_SAVES_ELAPSED.get(bookUuid);
        if (ts == null) return false;
        try {
            return (android.os.SystemClock.elapsedRealtime() - ts) <= windowMs;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public SyncManager(Context context, YandexBooksApiClient apiClient) {
        this.appContext = context != null ? context.getApplicationContext() : null;
        this.dbHelper = DatabaseHelper.getInstance(context);
        this.apiClient = apiClient;
        this.tokenStorage = context != null ? new TokenStorage(context) : null;
    }

    private static boolean isNetworkConnected(Context ctx) {
        if (ctx == null) return true;
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
                return ni != null && ni.isConnected();
            }
        } catch (Throwable ignored) {}
        return true;
    }

    private long currentAuthEpoch() {
        return tokenStorage != null ? TokenStorage.getCurrentAuthEpoch() : 0L;
    }

    private boolean isAuthEpochActive(long expectedEpoch) {
        return tokenStorage == null || TokenStorage.getCurrentAuthEpoch() == expectedEpoch;
    }

    private static long normalizeEpochMs(long ts) {
        if (ts > 0L && ts < 1000000000000L) {
            return ts * 1000L;
        }
        return ts;
    }

    /**
     * Сохранение новой позиции чтения с умным решением конфликтов.
     */
    public void saveAndSyncProgress(final ReadingProgress localProgress, boolean isOnline, final ConflictResolutionCallback callback) {
        saveAndSyncProgress(localProgress, isOnline, callback, null);
    }

    public void saveAndSyncProgress(final ReadingProgress localProgress, boolean isOnline,
                                    final ConflictResolutionCallback callback,
                                    final YandexBooksApiClient.ApiCallback<Boolean> resultCallback) {
        if (localProgress == null || localProgress.getBookUuid() == null) return;
        try {
            if (localProgress.getLibraryCardId() == null || localProgress.getLibraryCardId().isEmpty()
                    || localProgress.getDocumentUuid() == null || localProgress.getDocumentUuid().isEmpty()) {
                try {
                    com.onyx.yandexbooks.core.api.models.Book b = dbHelper.getBookByUuid(localProgress.getBookUuid());
                    if (b != null) {
                        if (b.getLibraryCardId() != null && !b.getLibraryCardId().isEmpty()) {
                            localProgress.setLibraryCardId(b.getLibraryCardId());
                        }
                        if (b.getDocumentUuid() != null && !b.getDocumentUuid().isEmpty()) {
                            localProgress.setDocumentUuid(b.getDocumentUuid());
                        }
                    }
                } catch (Exception ignored) {}
            }

            // Всегда сохраняем в локальную БД мгновенно (если SavingGate не заблокирован)
            if (ProgressOutboxController.getInstance().isSavingGateLocked()) {
                if (resultCallback != null) resultCallback.onError("saving_gate_locked");
                return;
            }
            markBookSavedRecently(localProgress.getBookUuid());
            dbHelper.saveProgress(localProgress);

            if (!isOnline || !isNetworkConnected(appContext)) {
                // Офлайн-режим: добавляем в очередь синхронизации без лишних сетевых запросов и засорения лога
                dbHelper.enqueueOfflineProgress(localProgress);
                Log.d(TAG, "Device is offline. Progress enqueued for future sync: " + localProgress.getPercent() + "%");
                if (callback != null) {
                    callback.onProgressUpdated(localProgress);
                }
                if (resultCallback != null) {
                    resultCallback.onError("offline");
                }
                return;
            }

            // Онлайн: отправляем на сервер
            final ReadingProgress snapshot = new ReadingProgress(
                    localProgress.getBookUuid(),
                    localProgress.getPercent(),
                    localProgress.getChapterIndex(),
                    localProgress.getParagraphIndex(),
                    localProgress.getPageIndex(),
                    localProgress.getTimestamp()
            );
            snapshot.setLibraryCardId(localProgress.getLibraryCardId());
            snapshot.setDocumentUuid(localProgress.getDocumentUuid());
            snapshot.setCfi(localProgress.getCfi());
            snapshot.setLinkedAudioUuid(localProgress.getLinkedAudioUuid());
            snapshot.setAudioPercent(localProgress.getAudioPercent());
            snapshot.setAudioUpdatedAt(localProgress.getAudioUpdatedAt());
            snapshot.setTimespentMs(localProgress.getTimespentMs());
            snapshot.setSessionId(localProgress.getSessionId());

            final long authEpoch = currentAuthEpoch();
            onCloudSyncStarted();
            boolean dispatched = false;
            try {
                apiClient.sendReadingProgress(snapshot, new YandexBooksApiClient.ApiCallback<Boolean>() {
                    @Override
                    public void onSuccess(Boolean result) {
                        try {
                            if (!isAuthEpochActive(authEpoch)) {
                                Log.d(TAG, "Discarding stale progress sync success from previous auth epoch");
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
                            Log.d(TAG, "Progress successfully synced to Yandex cloud.");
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
                            if (!isAuthEpochActive(authEpoch)) {
                                return;
                            }
                            ReadingProgress latest = dbHelper.getProgress(snapshot.getBookUuid());
                            if (latest == null || latest.getTimestamp() <= snapshot.getTimestamp()) {
                                Log.w(TAG, "Failed to send progress: " + errorMessage + ". Enqueuing.");
                                com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Send progress failed, queued: " + errorMessage);
                                dbHelper.enqueueOfflineProgress(snapshot);
                            } else {
                                Log.d(TAG, "Skipping enqueue for superseded progress error (" + snapshot.getTimestamp() + " < " + latest.getTimestamp() + ")");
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
            Log.e(TAG, "Error in saveAndSyncProgress", t);
            com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "saveAndSyncProgress error", t);
            if (resultCallback != null) {
                resultCallback.onError(t.getMessage());
            }
        }
    }

    /**
     * Сравнение прогресса между сервером и устройством при входе или подключении Wi-Fi.
     * Разрешает конфликты с учётом обоих направлений (вперёд/назад) и актуальности timestamp.
     */
    public void evaluateProgressConflict(ReadingProgress local, ReadingProgress remote, ConflictResolutionCallback callback) {
        if (remote == null || (remote.getPercent() <= 0.0 && (remote.getCfi() == null || remote.getCfi().isEmpty()))) {
            if (callback != null) callback.onProgressUpdated(local);
            return;
        }
        if (local == null) {
            dbHelper.saveProgress(remote);
            if (callback != null) callback.onProgressUpdated(remote);
            return;
        }

        long localTs = normalizeEpochMs(local.getTimestamp());
        long remoteTs = normalizeEpochMs(remote.getTimestamp());

        // 1. Позиция на сервере строго дальше и при этом серверная метка времени не старше локальной -> конфликт
        if (remote.getPercent() > (local.getPercent() + 0.05) && (remoteTs <= 0L || localTs <= 0L || remoteTs >= localTs)) {
            Log.i(TAG, "Conflict: Remote progress is further (" + remote.getPercent() + "%) than local (" + local.getPercent() + "%).");
            if (callback != null) {
                callback.onConflictDetected(local, remote);
            }
            return;
        }

        // 2. Локальная позиция строго свежее по времени (в т.ч. осознанный откат к ранней главе) -> обновляем облако
        if (localTs > 0L && remoteTs > 0L && localTs > (remoteTs + 2000L)) {
            saveAndSyncProgress(local, true, callback);
            return;
        }

        // 3. Серверная позиция строго свежее (например, пользователь дочитал или перенёс позицию на другом устройстве)
        if (remoteTs > 0L && localTs > 0L && remoteTs > (localTs + 2000L) && Math.abs(remote.getPercent() - local.getPercent()) > 0.05) {
            if (callback != null) {
                callback.onConflictDetected(local, remote);
            }
            return;
        }

        // 4. Локальная позиция больше или совпадает -> обновляем облако
        if (local.getPercent() >= remote.getPercent() - 0.05) {
            saveAndSyncProgress(local, true, callback);
        } else {
            if (callback != null) {
                callback.onConflictDetected(local, remote);
            }
        }
    }

    /**
     * Отправка накопившейся офлайн-очереди при восстановлении Wi-Fi.
     */
    public void flushOfflineQueue() {
        flushOfflineQueue(null);
    }

    public void flushOfflineQueue(final SyncCompleteCallback onComplete) {
        if (appContext != null) {
            SyncOrchestrator.getInstance(appContext).triggerFlushUpdates("legacy_flush");
        }
        if (!isNetworkConnected(appContext)) {
            if (onComplete != null) onComplete.onSyncFinished(0);
            return;
        }
        java.util.Set<String> v3OutboxBooks = new java.util.HashSet<>();
        try {
            List<DatabaseHelper.ReadingOutboxRow> v3Rows = dbHelper.getReadingOutboxBatch(500);
            if (v3Rows != null) {
                for (DatabaseHelper.ReadingOutboxRow r : v3Rows) {
                    if (r.bookUuid != null) v3OutboxBooks.add(r.bookUuid);
                }
            }
        } catch (Throwable ignored) {}

        List<ReadingProgress> rawQueue = dbHelper.getUnsyncedProgressList();
        List<ReadingProgress> queue = new java.util.ArrayList<>();
        for (ReadingProgress rp : rawQueue) {
            if (rp != null && rp.getBookUuid() != null && !v3OutboxBooks.contains(rp.getBookUuid())) {
                queue.add(rp);
            }
        }
        List<com.onyx.yandexbooks.core.api.models.Book> pendingResets = dbHelper.getBooksNeedingCloudReset();
        List<com.onyx.yandexbooks.core.api.models.Book> rawShelfMoves = dbHelper.getPendingShelfMoves();
        List<com.onyx.yandexbooks.core.api.models.Book> pendingShelfMoves = new java.util.ArrayList<>();
        for (com.onyx.yandexbooks.core.api.models.Book mv : rawShelfMoves) {
            if (mv != null && mv.getUuid() != null) {
                com.onyx.yandexbooks.core.api.models.Book curB = dbHelper.getBookByUuid(mv.getUuid());
                if (curB == null || !"pending".equals(curB.getLocalStatus())) {
                    pendingShelfMoves.add(mv);
                }
            }
        }
        if (queue.isEmpty() && pendingResets.isEmpty() && pendingShelfMoves.isEmpty()) {
            if (onComplete != null) onComplete.onSyncFinished(0);
            return;
        }

        final long authEpoch = currentAuthEpoch();
        final int total = queue.size() + pendingResets.size() + pendingShelfMoves.size();
        final java.util.concurrent.atomic.AtomicInteger syncedCount = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger processedCount = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicBoolean completedCallbackFired = new java.util.concurrent.atomic.AtomicBoolean(false);
        final Runnable notifyDoneOnce = new Runnable() {
            @Override
            public void run() {
                if (onComplete != null && completedCallbackFired.compareAndSet(false, true)) {
                    onComplete.onSyncFinished(syncedCount.get());
                }
            }
        };

        Log.i(TAG, "Flushing " + queue.size() + " progress events, " + pendingResets.size()
                + " cloud resets, and " + pendingShelfMoves.size() + " shelf moves to Yandex cloud...");

        for (final com.onyx.yandexbooks.core.api.models.Book moveBook : pendingShelfMoves) {
            if (!isAuthEpochActive(authEpoch)) {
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
                            if (isAuthEpochActive(authEpoch)) {
                                dbHelper.clearPendingShelfMoveIfMatches(moveBook.getUuid(), moveBook.getShelfType());
                                syncedCount.incrementAndGet();
                            }
                            if (processedCount.incrementAndGet() >= total && isAuthEpochActive(authEpoch)) {
                                notifyDoneOnce.run();
                            }
                        } finally {
                            onCloudSyncFinished();
                        }
                    }

                    @Override
                    public void onError(String errorMessage) {
                        try {
                            if (processedCount.incrementAndGet() >= total && isAuthEpochActive(authEpoch)) {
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
                    if (processedCount.incrementAndGet() >= total && isAuthEpochActive(authEpoch)) {
                        notifyDoneOnce.run();
                    }
                }
            }
        }
        for (final ReadingProgress p : queue) {
            if (!isAuthEpochActive(authEpoch)) {
                notifyDoneOnce.run();
                return;
            }
            if (p.getLibraryCardId() == null || p.getLibraryCardId().isEmpty()
                    || p.getDocumentUuid() == null || p.getDocumentUuid().isEmpty()) {
                try {
                    com.onyx.yandexbooks.core.api.models.Book b = dbHelper.getBookByUuid(p.getBookUuid());
                    if (b != null) {
                        if (b.getLibraryCardId() != null && !b.getLibraryCardId().isEmpty()) {
                            p.setLibraryCardId(b.getLibraryCardId());
                        }
                        if (b.getDocumentUuid() != null && !b.getDocumentUuid().isEmpty()) {
                            p.setDocumentUuid(b.getDocumentUuid());
                        }
                    }
                } catch (Exception ignored) {}
            }

            onCloudSyncStarted();
            boolean dispatchedProg = false;
            try {
                apiClient.sendReadingProgress(p, new YandexBooksApiClient.ApiCallback<Boolean>() {
                    @Override
                    public void onSuccess(Boolean result) {
                        try {
                            if (!isAuthEpochActive(authEpoch)) {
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
                            if (latest == null || latest.getTimestamp() <= p.getTimestamp()) {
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
                            Log.w(TAG, "Sync retry failed: " + errorMessage + ". Will retry later.");
                            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Flush item failed: " + errorMessage);
                            checkDone();
                        } finally {
                            onCloudSyncFinished();
                        }
                    }

                    private void checkDone() {
                        if (processedCount.incrementAndGet() >= total) {
                            Log.i(TAG, "Flush completed. Successfully synced " + syncedCount.get() + " of " + total + " items.");
                            if (isAuthEpochActive(authEpoch)) {
                                notifyDoneOnce.run();
                            }
                        }
                    }
                });
                dispatchedProg = true;
            } finally {
                if (!dispatchedProg) {
                    onCloudSyncFinished();
                    if (processedCount.incrementAndGet() >= total && isAuthEpochActive(authEpoch)) {
                        notifyDoneOnce.run();
                    }
                }
            }
        }

        for (final com.onyx.yandexbooks.core.api.models.Book resetBook : pendingResets) {
            if (!isAuthEpochActive(authEpoch)) {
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
                apiClient.sendReadingProgress(zeroProg, "want_to_read", new YandexBooksApiClient.ApiCallback<Boolean>() {
                    @Override
                    public void onSuccess(Boolean result) {
                        try {
                            if (isAuthEpochActive(authEpoch)) {
                                dbHelper.markCloudResetSynced(resetBook.getUuid());
                                syncedCount.incrementAndGet();
                            }
                            if (processedCount.incrementAndGet() >= total && isAuthEpochActive(authEpoch)) {
                                notifyDoneOnce.run();
                            }
                        } finally {
                            onCloudSyncFinished();
                        }
                    }

                    @Override
                    public void onError(String errorMessage) {
                        try {
                            if (processedCount.incrementAndGet() >= total && isAuthEpochActive(authEpoch)) {
                                notifyDoneOnce.run();
                            }
                        } finally {
                            onCloudSyncFinished();
                        }
                    }
                });
                dispatchedReset = true;
            } finally {
                if (!dispatchedReset) {
                    onCloudSyncFinished();
                    if (processedCount.incrementAndGet() >= total && isAuthEpochActive(authEpoch)) {
                        notifyDoneOnce.run();
                    }
                }
            }
        }
    }
}
