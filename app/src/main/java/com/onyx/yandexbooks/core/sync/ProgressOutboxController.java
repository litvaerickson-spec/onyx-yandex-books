package com.onyx.yandexbooks.core.sync;

import android.os.SystemClock;

import com.onyx.yandexbooks.core.api.YandexBooksApiClient;
import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.api.models.ReadingProgress;
import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.network.ServerTimeClock;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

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

    private static ProgressOutboxController instance;

    public static synchronized ProgressOutboxController getInstance() {
        if (instance == null) {
            instance = new ProgressOutboxController();
        }
        return instance;
    }

    private ProgressOutboxController() {}

    // --- 1. Шлюз безопасности при foreground-синхронизации ---
    private final AtomicBoolean savingGateLocked = new AtomicBoolean(false);

    public boolean isSavingGateLocked() {
        return savingGateLocked.get();
    }

    public void acquireSavingGate() {
        savingGateLocked.set(true);
    }

    public void releaseSavingGate() {
        savingGateLocked.set(false);
    }

    // --- 2. Точный секундомер активного чтения (SystemClock.elapsedRealtime) ---
    private int pauseCounter = 1;
    private long resumeAnchorElapsedMs = 0L;
    private long accumulatedOutboxMs = 0L;
    private long accumulatedBookMs = 0L;

    public synchronized void resumeTracking() {
        resumeTrackingAt(SystemClock.elapsedRealtime());
    }

    public synchronized void resumeTrackingAt(long elapsedNowMs) {
        if (pauseCounter == 1) {
            resumeAnchorElapsedMs = elapsedNowMs;
        }
        if (pauseCounter > 0) {
            pauseCounter--;
        }
    }

    public synchronized void pauseTracking() {
        pauseTrackingAt(SystemClock.elapsedRealtime());
    }

    public synchronized void pauseTrackingAt(long elapsedNowMs) {
        pauseCounter++;
        if (pauseCounter == 1 && resumeAnchorElapsedMs > 0L) {
            long delta = Math.max(0L, elapsedNowMs - resumeAnchorElapsedMs);
            accumulatedOutboxMs += delta;
            accumulatedBookMs += delta;
        }
    }

    public synchronized void resetBookSessionCounters() {
        accumulatedBookMs = 0L;
        accumulatedOutboxMs = 0L;
        resumeAnchorElapsedMs = SystemClock.elapsedRealtime();
    }

    public synchronized long getAndResetTimespentMs() {
        return getAndResetTimespentMsAt(SystemClock.elapsedRealtime());
    }

    public synchronized long getAndResetTimespentMsAt(long elapsedNowMs) {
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

    public synchronized long getCumulativeBookActiveMs() {
        long live = 0L;
        if (pauseCounter == 0 && resumeAnchorElapsedMs > 0L) {
            live = Math.max(0L, SystemClock.elapsedRealtime() - resumeAnchorElapsedMs);
        }
        return accumulatedBookMs + live;
    }

    // --- 3. Ротация sessionId (UUIDv4, сброс при смене книги или >300с простоя) ---
    private String sessionBookUuid = "";
    private String currentSessionId = "";
    private long lastSessionEventElapsedMs = 0L;

    public synchronized String getOrRotateSessionId(String bookUuid) {
        return getOrRotateSessionIdAt(bookUuid, SystemClock.elapsedRealtime());
    }

    public synchronized String getOrRotateSessionIdAt(String bookUuid, long elapsedNowMs) {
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

    // --- 4. Локальная запись события чтения ---
    public boolean recordReadingEvent(DatabaseHelper db, String bookUuid, String docUuid,
                                      String rawStartCfi, String rawEndCfi, double percent,
                                      int chapterIndex, int paragraphIndex, int pageIndex) {
        if (db == null || bookUuid == null || bookUuid.isEmpty()) return false;
        if (isSavingGateLocked()) {
            DiagLogger.i(TAG, "SavingGate locked: skipping stale local progress save for " + bookUuid);
            return false;
        }
        long elapsedNow = SystemClock.elapsedRealtime();
        long timespentMs = getAndResetTimespentMsAt(elapsedNow);
        String sessionId = getOrRotateSessionIdAt(bookUuid, elapsedNow);
        long calibratedNowMs = ServerTimeClock.getInstance().calibratedNowMs();
        String tzId = TimeZone.getDefault().getID();

        String cleanStart = YandexBooksApiClient.stripEpubCfiWrapper(rawStartCfi);
        String cleanEnd = YandexBooksApiClient.stripEpubCfiWrapper(rawEndCfi);
        if (cleanEnd == null || cleanEnd.isEmpty()) cleanEnd = cleanStart;

        DatabaseHelper.ReadingOutboxRow row = new DatabaseHelper.ReadingOutboxRow();
        row.bookUuid = bookUuid;
        row.documentUuid = (docUuid != null && !docUuid.isEmpty()) ? docUuid : bookUuid;
        row.cfiStart = (cleanStart != null && !cleanStart.isEmpty()) ? cleanStart : "epubcfi(/6/2!/2/4/2/1:0)";
        row.cfiEnd = (cleanEnd != null && !cleanEnd.isEmpty()) ? cleanEnd : row.cfiStart;
        row.readAtMs = calibratedNowMs;
        row.timezoneId = tzId;
        row.timespentMs = timespentMs;
        row.sessionId = sessionId;
        row.consumptionType = "CONSUMPTION";

        ReadingProgress rp = new ReadingProgress(bookUuid, percent, chapterIndex, paragraphIndex, pageIndex, calibratedNowMs);
        rp.setCfi(rawStartCfi);
        rp.setDocumentUuid(docUuid);
        rp.setTimespentMs(timespentMs);
        rp.setSessionId(sessionId);
        rp.setSyncedWithServer(false);

        Book existing = db.getBookByUuid(bookUuid);
        if (existing != null && existing.getLibraryCardId() != null) {
            rp.setLibraryCardId(existing.getLibraryCardId());
        }

        SyncManager.markBookSavedRecently(bookUuid);
        db.insertReadingOutboxAndUpdateProgress(row, rp);
        return true;
    }

    // --- 5. Отправка очереди батчами до 100 шт. с 5xx экспоненциальным троттлингом и cooldown ---
    private int throttleMultiplier = 0;
    private long throttleUntilElapsedMs = 0L;

    public synchronized int getThrottleMultiplier() {
        return throttleMultiplier;
    }

    public synchronized long getThrottleUntilElapsedMs() {
        return throttleUntilElapsedMs;
    }

    public synchronized void onBatchServerErrorAt(long elapsedNowMs) {
        throttleMultiplier = (throttleMultiplier <= 0) ? 1 : Math.min(8, throttleMultiplier * 2);
        throttleUntilElapsedMs = elapsedNowMs + (BASE_THROTTLE_INTERVAL_MS * throttleMultiplier);
    }

    public synchronized long consumePostRecoveryCooldownMs() {
        if (throttleMultiplier <= 0) return 0L;
        long cooldownMs = throttleMultiplier * 1000L; // 8с -> 4с -> 2с -> 1с
        throttleMultiplier = throttleMultiplier / 2;
        if (throttleMultiplier == 0) {
            throttleUntilElapsedMs = 0L;
        }
        return cooldownMs;
    }

    public synchronized void resetThrottle() {
        throttleMultiplier = 0;
        throttleUntilElapsedMs = 0L;
    }

    public synchronized boolean flushOutboxSync(DatabaseHelper db, YandexBooksApiClient api) {
        if (db == null || api == null) return false;
        long nowElapsed = SystemClock.elapsedRealtime();
        if (throttleMultiplier > 0 && nowElapsed < throttleUntilElapsedMs) {
            return false;
        }
        while (true) {
            List<DatabaseHelper.ReadingOutboxRow> batch = db.getReadingOutboxBatch(OUTBOX_BATCH_SIZE);
            if (batch == null || batch.isEmpty()) {
                return true;
            }
            YandexBooksApiClient.GqlBatchResult res = api.executeProgressUpdatedBatchSync(batch);
            if (res.confirmed) {
                List<Long> ids = new ArrayList<>(batch.size());
                for (int i = 0; i < batch.size(); i++) {
                    ids.add(batch.get(i).id);
                }
                db.deleteReadingOutboxByIds(ids);
                long cooldownMs = consumePostRecoveryCooldownMs();
                if (cooldownMs > 0L) {
                    try {
                        Thread.sleep(cooldownMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            } else if (res.isServerOrGqlError) {
                onBatchServerErrorAt(SystemClock.elapsedRealtime());
                DiagLogger.w(TAG, "ProgressUpdated server/GQL error (" + res.httpCode + "), throttling x" + throttleMultiplier);
                return false;
            } else {
                // Обычный сетевой сбой или протухшая сессия — сохраняем очередь без включения 5xx-троттлинга
                return false;
            }
        }
    }
}
