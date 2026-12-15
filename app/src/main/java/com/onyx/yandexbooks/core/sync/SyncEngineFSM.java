package com.onyx.yandexbooks.core.sync;

import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.api.models.ReadingProgress;

import org.jspecify.annotations.Nullable;

/**
 * Детерминированный конечный автомат решений синхронизации (REST delta pull, 3-way push merge и конфликты прогресса).
 * Не зависит от Android SDK и тестируется через property-based (jqwik) симуляции.
 */
public final class SyncEngineFSM {

    private SyncEngineFSM() {}

    public enum DeltaAction {
        NOOP,
        INCREMENTAL_SYNC,
        FULL_SYNC
    }

    public enum ProgressDecision {
        NO_OP,
        KEEP_LOCAL_PUSH,
        ACCEPT_REMOTE_PULL,
        CONFLICT_DETECTED
    }

    public static final class MergeOutcome {
        public final boolean localChangedInFlight;
        public final @Nullable String cardId;
        public final long changesCount;
        public final long updatedAtMs;
        public final @Nullable String shelfType;
        public final double percent;
        public final boolean applyPercent;
        public final String localStatus;

        public MergeOutcome(
                boolean localChangedInFlight,
                @Nullable String cardId,
                long changesCount,
                long updatedAtMs,
                @Nullable String shelfType,
                double percent,
                boolean applyPercent,
                String localStatus) {
            this.localChangedInFlight = localChangedInFlight;
            this.cardId = cardId;
            this.changesCount = changesCount;
            this.updatedAtMs = updatedAtMs;
            this.shelfType = shelfType;
            this.percent = percent;
            this.applyPercent = applyPercent;
            this.localStatus = localStatus;
        }
    }

    public static long normalizeEpochMs(long ts) {
        if (ts > 0L && ts < 1_000_000_000_000L) {
            return ts * 1000L;
        }
        return ts;
    }

    public static DeltaAction decideDeltaSync(
            long lastSyncSec,
            long fullSyncBeforeSec,
            long localMaxChangesCount,
            long serverChangesCount) {
        if (lastSyncSec <= 0L || lastSyncSec < fullSyncBeforeSec) {
            return DeltaAction.FULL_SYNC;
        }
        if (localMaxChangesCount != serverChangesCount) {
            return DeltaAction.INCREMENTAL_SYNC;
        }
        return DeltaAction.NOOP;
    }

    public static ProgressDecision resolveProgressConflict(@Nullable ReadingProgress local, @Nullable ReadingProgress remote) {
        if (remote == null || (remote.getPercent() <= 0.0 && (remote.getCfi() == null || remote.getCfi().isEmpty()))) {
            return ProgressDecision.NO_OP;
        }
        if (local == null) {
            return ProgressDecision.ACCEPT_REMOTE_PULL;
        }
        long localTs = normalizeEpochMs(local.getTimestamp());
        long remoteTs = normalizeEpochMs(remote.getTimestamp());

        // 1. Позиция на сервере строго дальше и серверная метка не старше локальной
        if (remote.getPercent() > (local.getPercent() + 0.05)
                && (remoteTs <= 0L || localTs <= 0L || remoteTs >= localTs)) {
            return ProgressDecision.CONFLICT_DETECTED;
        }
        // 2. Локальная позиция строго свежее (> +2 с) — сохраняем/пушим локальную (в т.ч. осознанный откат)
        if (localTs > 0L && remoteTs > 0L && localTs > (remoteTs + 2000L)) {
            return ProgressDecision.KEEP_LOCAL_PUSH;
        }
        // 3. Серверная позиция строго свежее (> +2 с) при значимой разнице процента
        if (remoteTs > 0L && localTs > 0L && remoteTs > (localTs + 2000L)
                && Math.abs(remote.getPercent() - local.getPercent()) > 0.05) {
            return ProgressDecision.CONFLICT_DETECTED;
        }
        // 4. Локальная позиция >= серверной (с учётом эпсилон)
        if (local.getPercent() >= remote.getPercent() - 0.05) {
            return ProgressDecision.KEEP_LOCAL_PUSH;
        }
        return ProgressDecision.CONFLICT_DETECTED;
    }

    public static @Nullable MergeOutcome resolvePushResponse3WayMerge(
            @Nullable Book oldSnapshot,
            @Nullable Book currentDb,
            @Nullable Book serverResponse) {
        if (oldSnapshot == null || currentDb == null) {
            return null;
        }
        boolean shelfChanged = currentDb.getShelfType() != null
                && !currentDb.getShelfType().equals(oldSnapshot.getShelfType());
        boolean percentChanged = Math.abs(currentDb.getPercent() - oldSnapshot.getPercent()) > 0.01;
        boolean localChangedInFlight = shelfChanged || percentChanged;

        String mergedCardId = null;
        long mergedChanges = 0L;
        long mergedUpdatedAt = 0L;
        String mergedShelf = null;
        double mergedPercent = currentDb.getPercent();
        boolean applyPercent = false;

        if (serverResponse != null) {
            if (serverResponse.getLibraryCardId() != null && !serverResponse.getLibraryCardId().isEmpty()) {
                mergedCardId = serverResponse.getLibraryCardId();
            }
            if (serverResponse.getChangesCount() > 0L) {
                mergedChanges = serverResponse.getChangesCount();
            }
            if (serverResponse.getUpdatedAtMs() > 0L) {
                mergedUpdatedAt = Math.max(currentDb.getUpdatedAtMs(), serverResponse.getUpdatedAtMs());
            }
            if (!localChangedInFlight) {
                if (serverResponse.getShelfType() != null && !serverResponse.getShelfType().isEmpty()) {
                    mergedShelf = serverResponse.getShelfType();
                }
                if ("to_read".equals(mergedShelf)
                        && ("user_books".equals(oldSnapshot.getShelfType()) || "user_books".equals(currentDb.getShelfType()))) {
                    mergedShelf = "user_books";
                }
                boolean reopenedReadingProtect = "reading".equals(oldSnapshot.getShelfType())
                        && currentDb.getPercent() < 95.0;
                if (reopenedReadingProtect && "done".equals(mergedShelf)) {
                    mergedShelf = "reading";
                }
                boolean isResetToRead = "to_read".equals(oldSnapshot.getShelfType())
                        || "to_read".equals(serverResponse.getShelfType());
                if (!isResetToRead && !(reopenedReadingProtect && serverResponse.getPercent() >= 95.0)) {
                    mergedPercent = Math.max(currentDb.getPercent(), serverResponse.getPercent());
                    applyPercent = true;
                }
            }
        }
        String localStatus = localChangedInFlight ? "pending" : "updated";
        return new MergeOutcome(
                localChangedInFlight,
                mergedCardId,
                mergedChanges,
                mergedUpdatedAt,
                mergedShelf,
                mergedPercent,
                applyPercent,
                localStatus);
    }
}
