package com.onyx.yandexbooks;

import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.api.models.ReadingProgress;
import com.onyx.yandexbooks.core.sync.ProgressOutboxController;
import com.onyx.yandexbooks.core.sync.SyncEngineFSM;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.DoubleRange;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;
import net.jqwik.api.constraints.Size;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic Simulation Testing (DST) & Property-Based Testing (jqwik)
 * для проверки инвариантов конечного автомата синхронизации и конвейера прогресса V3.
 */
class SyncDstPropertyTest {

    enum TraceOp {
        READ_LOCAL_FORWARD,
        USER_MOVE_SHELF_IN_FLIGHT,
        PUSH_SUCCESS_ECHO,
        REMOTE_STALE_CONFLICT,
        CLOCK_REWIND_OR_ADVANCE
    }

    @Property(tries = 1000)
    void deltaSyncDecisionNeverSkipsFullSyncOrDeltaCursor(
            @ForAll @LongRange(min = 0L, max = 2_000_000_000L) long lastSyncSec,
            @ForAll @LongRange(min = 0L, max = 2_000_000_000L) long fullSyncBeforeSec,
            @ForAll @LongRange(min = 0L, max = 500_000L) long localMaxChanges,
            @ForAll @LongRange(min = 0L, max = 500_000L) long serverChanges
    ) {
        SyncEngineFSM.DeltaAction action = SyncEngineFSM.decideDeltaSync(
                lastSyncSec, fullSyncBeforeSec, localMaxChanges, serverChanges);

        if (lastSyncSec <= 0L || lastSyncSec < fullSyncBeforeSec) {
            assertEquals(SyncEngineFSM.DeltaAction.FULL_SYNC, action);
        } else if (localMaxChanges != serverChanges) {
            assertEquals(SyncEngineFSM.DeltaAction.INCREMENTAL_SYNC, action);
        } else {
            assertEquals(SyncEngineFSM.DeltaAction.NOOP, action);
        }
    }

    @Property(tries = 1000)
    void threeWayPushMergeNeverClobbersInFlightLocalEdits(
            @ForAll @IntRange(min = 0, max = 2) int oldShelfIdx,
            @ForAll @IntRange(min = 0, max = 2) int currentShelfIdx,
            @ForAll @IntRange(min = 0, max = 2) int serverShelfIdx,
            @ForAll @DoubleRange(min = 0.0, max = 100.0) double oldPct,
            @ForAll @DoubleRange(min = 0.0, max = 100.0) double currentPct,
            @ForAll @DoubleRange(min = 0.0, max = 100.0) double serverPct
    ) {
        String[] shelves = {"to_read", "reading", "done"};
        Book oldSnap = new Book("book-1", "Title", "Author", "");
        oldSnap.setShelfType(shelves[oldShelfIdx]);
        oldSnap.setPercent(oldPct);

        Book currentDb = new Book("book-1", "Title", "Author", "");
        currentDb.setShelfType(shelves[currentShelfIdx]);
        currentDb.setPercent(currentPct);
        currentDb.setUpdatedAtMs(10_000L);

        Book serverResp = new Book("book-1", "Title", "Author", "");
        serverResp.setLibraryCardId("card-99");
        serverResp.setChangesCount(42L);
        serverResp.setUpdatedAtMs(9_000L);
        serverResp.setShelfType(shelves[serverShelfIdx]);
        serverResp.setPercent(serverPct);

        SyncEngineFSM.MergeOutcome outcome =
                SyncEngineFSM.resolvePushResponse3WayMerge(oldSnap, currentDb, serverResp);
        assertNotNull(outcome);

        boolean expectedLocalChanged = !shelves[currentShelfIdx].equals(shelves[oldShelfIdx])
                || Math.abs(currentPct - oldPct) > 0.01;
        assertEquals(expectedLocalChanged, outcome.localChangedInFlight);
        assertEquals("card-99", outcome.cardId);

        if (expectedLocalChanged) {
            assertEquals("pending", outcome.localStatus);
            assertEquals(null, outcome.shelfType, "In-flight local shelf edit must not be overwritten");
            assertFalse(outcome.applyPercent, "In-flight local progress edit must not be overwritten");
        } else {
            assertEquals("updated", outcome.localStatus);
            if (!"to_read".equals(shelves[oldShelfIdx]) && !"to_read".equals(shelves[serverShelfIdx])) {
                assertTrue(outcome.applyPercent);
                assertTrue(outcome.percent >= currentPct - 1e-9);
            }
        }
    }

    @Property(tries = 1000)
    void conflictResolutionRespectsTimestampSupremacyAndAntiRollback(
            @ForAll @DoubleRange(min = 0.0, max = 100.0) double localPct,
            @ForAll @DoubleRange(min = 0.01, max = 100.0) double remotePct,
            @ForAll @LongRange(min = 1_700_000_000_000L, max = 1_800_000_000_000L) long localTsMs,
            @ForAll @LongRange(min = 1_700_000_000_000L, max = 1_800_000_000_000L) long remoteTsMs
    ) {
        ReadingProgress local = new ReadingProgress("b1", localPct, 1, 0, 0, localTsMs);
        ReadingProgress remote = new ReadingProgress("b1", remotePct, 2, 0, 0, remoteTsMs);
        remote.setCfi("epubcfi(/6/6!/4/2/1:0)");

        SyncEngineFSM.ProgressDecision d = SyncEngineFSM.resolveProgressConflict(local, remote);
        assertNotEquals(SyncEngineFSM.ProgressDecision.ACCEPT_REMOTE_PULL, d);

        if (remotePct > localPct + 0.05 && remoteTsMs >= localTsMs) {
            assertEquals(SyncEngineFSM.ProgressDecision.CONFLICT_DETECTED, d);
        } else if (localTsMs > remoteTsMs + 2000L) {
            assertEquals(SyncEngineFSM.ProgressDecision.KEEP_LOCAL_PUSH, d);
        }
    }

    @Property(tries = 1000)
    void randomizedSyncInterleavingMaintainsConsistencyInvariants(
            @ForAll @Size(min = 5, max = 25) List<TraceOp> ops
    ) {
        Book dbBook = new Book("book-dst", "Title", "Author", "");
        dbBook.setShelfType("to_read");
        dbBook.setPercent(0.0);
        dbBook.setUpdatedAtMs(1_700_000_000_000L);
        String localStatus = "updated";
        long clockMs = 1_700_000_010_000L;
        Book inFlightSnapshot = null;

        for (TraceOp op : ops) {
            if (op == TraceOp.READ_LOCAL_FORWARD) {
                clockMs += 5000L;
                double next = Math.min(99.0, dbBook.getPercent() + 4.5);
                dbBook.setPercent(next);
                if ("to_read".equals(dbBook.getShelfType())) {
                    dbBook.setShelfType("reading");
                }
                dbBook.setUpdatedAtMs(clockMs);
                localStatus = "pending";
            } else if (op == TraceOp.USER_MOVE_SHELF_IN_FLIGHT) {
                if (inFlightSnapshot == null) {
                    inFlightSnapshot = cloneBook(dbBook);
                }
                clockMs += 1500L;
                dbBook.setShelfType("done");
                dbBook.setPercent(100.0);
                dbBook.setUpdatedAtMs(clockMs);
                localStatus = "pending";
            } else if (op == TraceOp.PUSH_SUCCESS_ECHO) {
                Book snap = inFlightSnapshot != null ? inFlightSnapshot : cloneBook(dbBook);
                Book echo = cloneBook(snap);
                echo.setChangesCount(100L);
                SyncEngineFSM.MergeOutcome out =
                        SyncEngineFSM.resolvePushResponse3WayMerge(snap, dbBook, echo);
                assertNotNull(out);
                boolean actuallyEditedAfterSnap =
                        !dbBook.getShelfType().equals(snap.getShelfType())
                                || Math.abs(dbBook.getPercent() - snap.getPercent()) > 0.01;
                if (actuallyEditedAfterSnap) {
                    assertEquals("pending", out.localStatus);
                    localStatus = "pending";
                } else {
                    if (out.shelfType != null) dbBook.setShelfType(out.shelfType);
                    if (out.applyPercent) dbBook.setPercent(out.percent);
                    localStatus = out.localStatus;
                }
                inFlightSnapshot = null;
            } else if (op == TraceOp.REMOTE_STALE_CONFLICT) {
                ReadingProgress loc = new ReadingProgress("book-dst", dbBook.getPercent(), 1, 0, 0, clockMs);
                ReadingProgress staleRem = new ReadingProgress(
                        "book-dst",
                        Math.max(0.0, dbBook.getPercent() - 10.0),
                        0, 0, 0,
                        clockMs - 10_000L);
                staleRem.setCfi("epubcfi(/6/4!/4/2/1:0)");
                SyncEngineFSM.ProgressDecision d = SyncEngineFSM.resolveProgressConflict(loc, staleRem);
                assertEquals(SyncEngineFSM.ProgressDecision.KEEP_LOCAL_PUSH, d);
            } else if (op == TraceOp.CLOCK_REWIND_OR_ADVANCE) {
                clockMs += 3_000L;
            }
            assertTrue(dbBook.getPercent() >= 0.0 && dbBook.getPercent() <= 100.0);
            assertNotNull(localStatus);
        }
    }

    @Property(tries = 500)
    void progressOutboxStopwatchAndBackoffHoldUnderChaoticPauses(
            @ForAll @Size(min = 3, max = 20) List<@LongRange(min = 100L, max = 500_000L) Long> deltas
    ) {
        ProgressOutboxController ctrl = ProgressOutboxController.getInstance();
        ctrl.resetForLogout();
        long now = 10_000L;
        long expectedActiveTotal = 0L;

        String initialSid = ctrl.getOrRotateSessionIdAt("book-dst", now);
        assertNotNull(initialSid);

        for (int i = 0; i < deltas.size(); i++) {
            long dt = deltas.get(i);
            String beforeSleepSid = ctrl.getOrRotateSessionIdAt("book-dst", now);
            ctrl.resumeTrackingAt(now);
            now += dt;
            ctrl.pauseTrackingAt(now);
            expectedActiveTotal += dt;

            // Simulate screen sleep pause: should NOT add to active reading total
            long sleepDt = deltas.get(i);
            now += sleepDt;
            long gapSinceLastEvent = dt + sleepDt;
            String afterSleepSid = ctrl.getOrRotateSessionIdAt("book-dst", now);
            if (gapSinceLastEvent > ProgressOutboxController.READING_SESSION_THRESHOLD_MS) {
                assertNotEquals(beforeSleepSid, afterSleepSid);
            } else {
                assertEquals(beforeSleepSid, afterSleepSid);
            }
        }
        assertEquals(expectedActiveTotal, ctrl.getCumulativeBookActiveMs());

        // Verify exponential backoff bounds: 1 -> 2 -> 4 -> 8 -> 8, then cooldown halves cleanly
        ctrl.onBatchServerErrorAt(now);
        assertEquals(1, ctrl.getThrottleMultiplier());
        ctrl.onBatchServerErrorAt(now + 1000L);
        assertEquals(2, ctrl.getThrottleMultiplier());
        ctrl.onBatchServerErrorAt(now + 2000L);
        assertEquals(4, ctrl.getThrottleMultiplier());
        ctrl.onBatchServerErrorAt(now + 3000L);
        assertEquals(8, ctrl.getThrottleMultiplier());
        ctrl.onBatchServerErrorAt(now + 4000L);
        assertEquals(8, ctrl.getThrottleMultiplier());

        assertEquals(8000L, ctrl.consumePostRecoveryCooldownMs());
        assertEquals(4000L, ctrl.consumePostRecoveryCooldownMs());
        assertEquals(2000L, ctrl.consumePostRecoveryCooldownMs());
        assertEquals(1000L, ctrl.consumePostRecoveryCooldownMs());
        assertEquals(0L, ctrl.consumePostRecoveryCooldownMs());
        ctrl.resetForLogout();
    }

    private static Book cloneBook(Book src) {
        Book b = new Book(src.getUuid(), src.getTitle(), src.getAuthor(), src.getCoverUrl());
        b.setLibraryCardId(src.getLibraryCardId());
        b.setShelfType(src.getShelfType());
        b.setPercent(src.getPercent());
        b.setUpdatedAtMs(src.getUpdatedAtMs());
        b.setChangesCount(src.getChangesCount());
        return b;
    }
}
