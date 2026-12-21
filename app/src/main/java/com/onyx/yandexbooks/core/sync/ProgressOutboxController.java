package com.onyx.yandexbooks.core.sync;

import android.os.SystemClock;

import com.onyx.yandexbooks.core.api.YandexBooksApiClient;
import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.api.models.ReadingProgress;
import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.network.ServerTimeClock;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Конвейер прогресса чтения V3 (очередь books_reading, батчинг 100, таймер 60с,
 * секундомер timespent, ротация sessionId 300с, шлюз SavingGate и 5xx-троттлинг).
 */
public class ProgressOutboxController {

    private static final String TAG = "ProgressOutbox";

    public static final int OUTBOX_BATCH_SIZE = 100;
    public static final long READING_SESSION_THRESHOLD_MS = 300_000L; // 300 сек
    public static final long BASE_THROTTLE_INTERVAL_MS = 60_000L;     // 60 сек -> 120 -> 240 -> 480
    public static final long AUTO_ADD_ACTIVE_MS = 120_000L;           // > 2 мин
    public static final double AUTO_ADD_PROGRESS_DELTA_PCT = 2.0;     // > 2%
    public static final double AUTO_ADD_MAX_PERCENT = 95.0;           // <= 95%
    public static final long REOPEN_FINISHED_THRESHOLD_MS = 120_000L; // >= 120 сек

    private static @Nullable ProgressOutboxController instance;

    public static synchronized ProgressOutboxController getInstance() {
        if (instance == null) {
            instance = new ProgressOutboxController();
        }
        return instance;
    }

    private ProgressOutboxController() {}

    // --- 1. Шлюз безопасности при foreground-синхронизации ---
    private final AtomicBoolean savingGateLocked = new AtomicBoolean(false);
    private final AtomicLong savingGateSeq = new AtomicLong(0L);
    private final AtomicBoolean pendingSaveWhileGated = new AtomicBoolean(false);

    public boolean isSavingGateLocked() {
        return savingGateLocked.get();
    }

    public void acquireSavingGate() {
        acquireSavingGateToken();
    }

    public long acquireSavingGateToken() {
        long token = savingGateSeq.incrementAndGet();
        savingGateLocked.set(true);
        return token;
    }

    public void releaseSavingGate() {
        savingGateLocked.set(false);
    }

    public void releaseSavingGate(long token) {
        if (token != 0L && savingGateSeq.get() == token) {
            savingGateLocked.set(false);
        }
    }

    public void markPendingSaveWhileGated() {
        pendingSaveWhileGated.set(true);
    }

    public boolean consumePendingSaveWhileGated() {
        return pendingSaveWhileGated.getAndSet(false);
    }

    // --- 2. Точный секундомер активного чтения (SystemClock.elapsedRealtime) ---
    private final Object trackingLock = new Object();
    private final Object flushLock = new Object();
    private int pauseCounter = 1;
    private long resumeAnchorElapsedMs = 0L;
    private long accumulatedOutboxMs = 0L;
    private long accumulatedBookMs = 0L;

    public void resumeTracking() {
        resumeTrackingAt(SystemClock.elapsedRealtime());
    }

    public void resumeTrackingAt(long elapsedNowMs) {
        synchronized (trackingLock) {
            pauseCounter = 0;
            if (resumeAnchorElapsedMs <= 0L) {
                resumeAnchorElapsedMs = elapsedNowMs;
            }
        }
    }

    public void pauseTracking() {
        pauseTrackingAt(SystemClock.elapsedRealtime());
    }

    public void pauseTrackingAt(long elapsedNowMs) {
        synchronized (trackingLock) {
            if (pauseCounter == 0 && resumeAnchorElapsedMs > 0L) {
                long delta = Math.max(0L, elapsedNowMs - resumeAnchorElapsedMs);
                accumulatedOutboxMs += delta;
                accumulatedBookMs += delta;
            }
            pauseCounter = 1;
            resumeAnchorElapsedMs = 0L;
        }
    }

    public void resetBookSessionCounters() {
        synchronized (trackingLock) {
            accumulatedBookMs = 0L;
            accumulatedOutboxMs = 0L;
            pauseCounter = 1;
            resumeAnchorElapsedMs = 0L;
        }
        pendingSaveWhileGated.set(false);
    }

    public long getAndResetTimespentMs() {
        return getAndResetTimespentMsAt(SystemClock.elapsedRealtime());
    }

    public long getAndResetTimespentMsAt(long elapsedNowMs) {
        synchronized (trackingLock) {
            long total = accumulatedOutboxMs;
            if (pauseCounter == 0 && resumeAnchorElapsedMs > 0L) {
                long liveDelta = Math.max(0L, elapsedNowMs - resumeAnchorElapsedMs);
                total += liveDelta;
                accumulatedBookMs += liveDelta;
                resumeAnchorElapsedMs = elapsedNowMs;
            }
            accumulatedOutboxMs = 0L;
            return total;
        }
    }

    /**
     * Списывает целые секунды чтения (>= 1000 мс, максимум 30 мин), оставляя субсекундный хвост
     * в accumulatedOutboxMs без сжигания коротких фрагментов < 1 сек.
     */
    public long consumeStatsAlignedTimespentMs() {
        return consumeStatsAlignedTimespentMsAt(SystemClock.elapsedRealtime());
    }

    public long consumeStatsAlignedTimespentMsAt(long elapsedNowMs) {
        synchronized (trackingLock) {
            long total = accumulatedOutboxMs;
            if (pauseCounter == 0 && resumeAnchorElapsedMs > 0L) {
                long liveDelta = Math.max(0L, elapsedNowMs - resumeAnchorElapsedMs);
                total += liveDelta;
                accumulatedBookMs += liveDelta;
                resumeAnchorElapsedMs = elapsedNowMs;
            }
            if (total < 1_000L) {
                accumulatedOutboxMs = total;
                return 0L;
            }
            long rem = total % 1_000L;
            long wholeMs = total - rem;
            long capped = Math.min(wholeMs, 1_800_000L);
            accumulatedOutboxMs = total - capped;
            return capped;
        }
    }

    public long getPendingTimespentMs() {
        return getPendingTimespentMsAt(SystemClock.elapsedRealtime());
    }

    public long getPendingTimespentMsAt(long elapsedNowMs) {
        synchronized (trackingLock) {
            long total = accumulatedOutboxMs;
            if (pauseCounter == 0 && resumeAnchorElapsedMs > 0L) {
                total += Math.max(0L, elapsedNowMs - resumeAnchorElapsedMs);
            }
            return total;
        }
    }

    public long getCumulativeBookActiveMs() {
        synchronized (trackingLock) {
            long live = 0L;
            if (pauseCounter == 0 && resumeAnchorElapsedMs > 0L) {
                live = Math.max(0L, SystemClock.elapsedRealtime() - resumeAnchorElapsedMs);
            }
            return accumulatedBookMs + live;
        }
    }

    // --- 3. Ротация sessionId (UUIDv4, сброс при смене книги или >300с простоя) ---
    private String sessionBookUuid = "";
    private String currentSessionId = "";
    private long lastSessionEventElapsedMs = 0L;

    public String getOrRotateSessionId(String bookUuid) {
        return getOrRotateSessionIdAt(bookUuid, SystemClock.elapsedRealtime());
    }

    public String getOrRotateSessionIdAt(String bookUuid, long elapsedNowMs) {
        synchronized (trackingLock) {
            String safeBook = (bookUuid != null) ? bookUuid : "";
            boolean bookChanged = !safeBook.equals(sessionBookUuid);
            boolean timedOut = (lastSessionEventElapsedMs > 0L)
                    && ((elapsedNowMs - lastSessionEventElapsedMs) > READING_SESSION_THRESHOLD_MS);
            if (currentSessionId.isEmpty() || bookChanged || timedOut) {
                currentSessionId = UUID.randomUUID().toString();
                sessionBookUuid = safeBook;
            }
            lastSessionEventElapsedMs = elapsedNowMs;
            return currentSessionId;
        }
    }

    public void resetForLogout() {
        savingGateSeq.incrementAndGet();
        savingGateLocked.set(false);
        pendingSaveWhileGated.set(false);
        synchronized (trackingLock) {
            pauseCounter = 1;
            resumeAnchorElapsedMs = 0L;
            accumulatedOutboxMs = 0L;
            accumulatedBookMs = 0L;
            sessionBookUuid = "";
            currentSessionId = "";
            lastSessionEventElapsedMs = 0L;
            throttleMultiplier = 0;
            throttleUntilElapsedMs = 0L;
        }
    }

    // --- 4. Локальная запись события чтения ---
    public boolean recordReadingEvent(DatabaseHelper db, String bookUuid, String docUuid,
                                      String rawStartCfi, String rawEndCfi, double percent,
                                      int chapterIndex, int paragraphIndex, int pageIndex) {
        if (db == null || bookUuid == null || bookUuid.isEmpty()) return false;
        if (isSavingGateLocked()) {
            markPendingSaveWhileGated();
            DiagLogger.i(TAG, "SavingGate locked: deferring local progress save");
            return false;
        }
        long elapsedNow = SystemClock.elapsedRealtime();
        long timespentMs = consumeStatsAlignedTimespentMsAt(elapsedNow);
        String sessionId = getOrRotateSessionIdAt(bookUuid, elapsedNow);
        long calibratedNowMs = ServerTimeClock.getInstance().calibratedNowMs();
        String tzId = TimeZone.getDefault().getID();

        String cleanStart = YandexBooksApiClient.stripEpubCfiWrapper(rawStartCfi);
        String cleanEnd = YandexBooksApiClient.stripEpubCfiWrapper(rawEndCfi);
        if (cleanEnd == null || cleanEnd.isEmpty()) cleanEnd = cleanStart;

        DatabaseHelper.ReadingOutboxRow row = new DatabaseHelper.ReadingOutboxRow();
        row.bookUuid = bookUuid;
        row.documentUuid = (docUuid != null && !docUuid.isEmpty() && !docUuid.equals(bookUuid)) ? docUuid : "";
        row.cfiStart = (cleanStart != null && !cleanStart.isEmpty()) ? cleanStart : "epubcfi(/6/2!/2/4/2/1:0)";
        row.cfiEnd = (cleanEnd != null && !cleanEnd.isEmpty()) ? cleanEnd : row.cfiStart;
        row.readAtMs = calibratedNowMs;
        row.timezoneId = tzId;
        row.timespentMs = timespentMs;
        row.sessionId = sessionId;
        row.consumptionType = "CONSUMPTION";

        ReadingProgress rp = new ReadingProgress(bookUuid, percent, chapterIndex, paragraphIndex, pageIndex, calibratedNowMs);
        rp.setCfi(rawStartCfi);
        rp.setDocumentUuid(row.documentUuid);
        rp.setTimespentMs(timespentMs);
        rp.setSessionId(sessionId);
        rp.setSyncedWithServer(false);

        Book existing = db.getBookByUuid(bookUuid);
        if (existing != null && existing.getLibraryCardId() != null) {
            rp.setLibraryCardId(existing.getLibraryCardId());
        }

        SyncOrchestrator.markBookSavedRecently(bookUuid);
        return db.insertReadingOutboxAndUpdateProgressChecked(row, rp);
    }

    // --- 5. Отправка очереди батчами до 100 шт. с 5xx экспоненциальным троттлингом и cooldown ---
    private int throttleMultiplier = 0;
    private long throttleUntilElapsedMs = 0L;

    public int getThrottleMultiplier() {
        synchronized (trackingLock) {
            return throttleMultiplier;
        }
    }

    public long getThrottleUntilElapsedMs() {
        synchronized (trackingLock) {
            return throttleUntilElapsedMs;
        }
    }

    public void onBatchServerErrorAt(long elapsedNowMs) {
        synchronized (trackingLock) {
            throttleMultiplier = (throttleMultiplier <= 0) ? 1 : Math.min(8, throttleMultiplier * 2);
            throttleUntilElapsedMs = elapsedNowMs + (BASE_THROTTLE_INTERVAL_MS * throttleMultiplier);
        }
    }

    public long consumePostRecoveryCooldownMs() {
        synchronized (trackingLock) {
            if (throttleMultiplier <= 0) return 0L;
            long cooldownMs = throttleMultiplier * 1000L; // 8с -> 4с -> 2с -> 1с
            throttleMultiplier = throttleMultiplier / 2;
            if (throttleMultiplier == 0) {
                throttleUntilElapsedMs = 0L;
            }
            return cooldownMs;
        }
    }

    public void resetThrottle() {
        synchronized (trackingLock) {
            throttleMultiplier = 0;
            throttleUntilElapsedMs = 0L;
        }
    }

    public boolean flushOutboxSync(DatabaseHelper db, YandexBooksApiClient api) {
        if (db == null || api == null) return false;
        long startEpoch = com.onyx.yandexbooks.core.auth.TokenStorage.getCurrentAuthEpoch();
        while (true) {
            long cooldownToSleepMs = 0L;
            synchronized (flushLock) {
                long nowElapsed = SystemClock.elapsedRealtime();
                synchronized (trackingLock) {
                    if (throttleMultiplier > 0 && nowElapsed < throttleUntilElapsedMs) {
                        return false;
                    }
                }
                if (com.onyx.yandexbooks.core.auth.TokenStorage.getCurrentAuthEpoch() != startEpoch) {
                    return false;
                }
                List<DatabaseHelper.ReadingOutboxRow> batch = db.getReadingOutboxBatch(OUTBOX_BATCH_SIZE);
                if (batch == null || batch.isEmpty()) {
                    return true;
                }
                YandexBooksApiClient.GqlBatchResult res = api.executeProgressUpdatedBatchSync(batch);
                if (com.onyx.yandexbooks.core.auth.TokenStorage.getCurrentAuthEpoch() != startEpoch) {
                    return false;
                }
                if (res.confirmed) {
                    markBatchSyncedAndDelete(db, batch);
                    long cooldownMs = consumePostRecoveryCooldownMs();
                    if (cooldownMs > 0L) {
                        List<DatabaseHelper.ReadingOutboxRow> remaining = db.getReadingOutboxBatch(1);
                        if (remaining != null && !remaining.isEmpty()) {
                            cooldownToSleepMs = cooldownMs;
                        }
                    }
                } else if (res.isClientRejected) {
                    // 4xx (кроме 401/403/429): не блокируем всю очередь 5xx-троттлингом — изолируем проблемную запись
                    if (batch.size() == 1) {
                        dropRejectedOutboxBatch(db, batch);
                        DiagLogger.w(TAG, "Dropped rejected outbox item HTTP " + res.httpCode);
                    } else {
                        for (int i = 0; i < batch.size(); i++) {
                            if (com.onyx.yandexbooks.core.auth.TokenStorage.getCurrentAuthEpoch() != startEpoch) {
                                return false;
                            }
                            DatabaseHelper.ReadingOutboxRow singleRow = batch.get(i);
                            List<DatabaseHelper.ReadingOutboxRow> singleBatch = new ArrayList<>(1);
                            singleBatch.add(singleRow);
                            YandexBooksApiClient.GqlBatchResult singleRes = api.executeProgressUpdatedBatchSync(singleBatch);
                            if (com.onyx.yandexbooks.core.auth.TokenStorage.getCurrentAuthEpoch() != startEpoch) {
                                return false;
                            }
                            if (singleRes.confirmed) {
                                markBatchSyncedAndDelete(db, singleBatch);
                            } else if (singleRes.isClientRejected) {
                                dropRejectedOutboxBatch(db, singleBatch);
                                DiagLogger.w(TAG, "Dropped single rejected outbox item HTTP " + singleRes.httpCode);
                            } else if (singleRes.isServerOrGqlError) {
                                onBatchServerErrorAt(SystemClock.elapsedRealtime());
                                return false;
                            } else {
                                return false;
                            }
                        }
                    }
                } else if (res.isServerOrGqlError) {
                    onBatchServerErrorAt(SystemClock.elapsedRealtime());
                    int curMult;
                    synchronized (trackingLock) { curMult = throttleMultiplier; }
                    DiagLogger.w(TAG, "ProgressUpdated server/GQL error (" + res.httpCode + "), throttling x" + curMult);
                    return false;
                } else {
                    // Обычный сетевой сбой или протухшая сессия — сохраняем очередь без включения 5xx-троттлинга
                    return false;
                }
            }
            // Выполняем post-recovery паузу строго вне flushLock
            if (cooldownToSleepMs > 0L) {
                try {
                    Thread.sleep(cooldownToSleepMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    private void dropRejectedOutboxBatch(DatabaseHelper db, List<DatabaseHelper.ReadingOutboxRow> dropped) {
        java.util.Map<String, Long> maxTsByBook = new java.util.HashMap<>();
        List<Long> ids = new ArrayList<>(dropped.size());
        for (int i = 0; i < dropped.size(); i++) {
            DatabaseHelper.ReadingOutboxRow r = dropped.get(i);
            ids.add(r.id);
            if (r.bookUuid != null && !r.bookUuid.isEmpty()) {
                Long prev = maxTsByBook.get(r.bookUuid);
                if (prev == null || r.readAtMs > prev) {
                    maxTsByBook.put(r.bookUuid, r.readAtMs);
                }
            }
        }
        db.deleteReadingOutboxByIds(ids);
        for (java.util.Map.Entry<String, Long> e : maxTsByBook.entrySet()) {
            com.onyx.yandexbooks.core.api.models.ReadingProgress latest = db.getProgress(e.getKey());
            if (latest == null || latest.isSyncedWithServer() || latest.getTimestamp() <= e.getValue()) {
                db.removeFromSyncQueue(e.getKey());
            }
        }
    }

    private void markBatchSyncedAndDelete(DatabaseHelper db, List<DatabaseHelper.ReadingOutboxRow> batch) {
        java.util.Map<String, Long> maxTsByBook = new java.util.HashMap<>();
        List<Long> ids = new ArrayList<>(batch.size());
        for (int i = 0; i < batch.size(); i++) {
            DatabaseHelper.ReadingOutboxRow r = batch.get(i);
            ids.add(r.id);
            if (r.bookUuid != null && !r.bookUuid.isEmpty()) {
                Long prev = maxTsByBook.get(r.bookUuid);
                if (prev == null || r.readAtMs > prev) {
                    maxTsByBook.put(r.bookUuid, r.readAtMs);
                }
            }
        }
        for (java.util.Map.Entry<String, Long> e : maxTsByBook.entrySet()) {
            db.markProgressSynced(e.getKey(), e.getValue());
            com.onyx.yandexbooks.core.api.models.ReadingProgress latest = db.getProgress(e.getKey());
            if (latest == null || latest.isSyncedWithServer() || latest.getTimestamp() <= e.getValue()) {
                db.removeFromSyncQueue(e.getKey());
            }
        }
        db.deleteReadingOutboxByIds(ids);
    }
}
