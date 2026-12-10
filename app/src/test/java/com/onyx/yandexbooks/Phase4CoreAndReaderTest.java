package com.onyx.yandexbooks;

import com.onyx.yandexbooks.core.api.ApiCfiCodec;
import com.onyx.yandexbooks.core.reader.ReaderSessionFSM;
import com.onyx.yandexbooks.core.storage.dao.DatabaseSchemaManager;

import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Юнит-тесты модулей, декомпозированных в Фазе 4 (ReaderSessionFSM, ApiCfiCodec, DatabaseSchemaManager).
 */
class Phase4CoreAndReaderTest {

    @Test
    void readerSessionFsmResumeThresholdIs15Minutes() {
        assertFalse(ReaderSessionFSM.shouldQuickSyncOnResume(900_000L, 0L));
        assertFalse(ReaderSessionFSM.shouldQuickSyncOnResume(900_000L, 1L));
        assertTrue(ReaderSessionFSM.shouldQuickSyncOnResume(900_001L, 1L));
        assertTrue(ReaderSessionFSM.shouldQuickSyncOnResume(1_500_000L, 500_000L));
    }

    @Test
    void readerSessionFsmProtectsFinishedBookAndDecidesAllCardTransitions() {
        // Finished preview guard (< 120s active)
        assertTrue(ReaderSessionFSM.isProtectedFinishedPreview(false, "done", 12.0, 60_000L));
        assertFalse(ReaderSessionFSM.isProtectedFinishedPreview(false, "done", 12.0, 120_000L));
        assertFalse(ReaderSessionFSM.isProtectedFinishedPreview(false, "done", 99.5, 5_000L));
        assertFalse(ReaderSessionFSM.isProtectedFinishedPreview(true, "done", 12.0, 5_000L));

        // 1. AutoAdd when not in library and read > 120s or delta > 2% (and <= 95%)
        assertEquals(ReaderSessionFSM.CardTransitionAction.NONE,
                ReaderSessionFSM.decideAutoCardTransition(false, false, null, true, 1.0, 0.0, 30_000L));
        assertEquals(ReaderSessionFSM.CardTransitionAction.AUTO_ADD_TO_READING,
                ReaderSessionFSM.decideAutoCardTransition(false, false, null, true, 1.0, 0.0, 121_000L));
        assertEquals(ReaderSessionFSM.CardTransitionAction.AUTO_ADD_TO_READING,
                ReaderSessionFSM.decideAutoCardTransition(false, false, null, true, 5.0, 0.0, 10_000L));
        assertEquals(ReaderSessionFSM.CardTransitionAction.NONE,
                ReaderSessionFSM.decideAutoCardTransition(false, false, null, true, 96.0, 0.0, 180_000L));

        // 2. MoveToInProgress when on "to_read" and user interacted
        assertEquals(ReaderSessionFSM.CardTransitionAction.NONE,
                ReaderSessionFSM.decideAutoCardTransition(false, true, "to_read", false, 0.0, 0.0, 10_000L));
        assertEquals(ReaderSessionFSM.CardTransitionAction.MOVE_TO_IN_PROGRESS,
                ReaderSessionFSM.decideAutoCardTransition(false, true, "to_read", true, 0.0, 0.0, 10_000L));

        // 3. ReopenFinished when on "done", < 99.5%, >= 120s
        assertEquals(ReaderSessionFSM.CardTransitionAction.REOPEN_FINISHED,
                ReaderSessionFSM.decideAutoCardTransition(false, true, "done", true, 40.0, 40.0, 120_000L));
        assertEquals(ReaderSessionFSM.CardTransitionAction.NONE,
                ReaderSessionFSM.decideAutoCardTransition(true, true, "to_read", true, 10.0, 0.0, 200_000L));
    }

    @Test
    void readerSessionFsmWeightedPercentAndLastPage() {
        long[] lengths = new long[]{1000L, 3000L}; // 25% ch0, 75% ch1
        double midCh1 = ReaderSessionFSM.calculateStablePercent(
                1, 2, lengths, 4000L, 1500, 3000, 0, 4, 1, 4);
        assertEquals(62.5, midCh1, 0.5);

        double endBook = ReaderSessionFSM.calculateStablePercent(
                1, 2, lengths, 4000L, 3000, 3000, 3, 4, 4, 4);
        assertEquals(100.0, endBook, 0.01);

        double estCh1 = ReaderSessionFSM.estimatePercentForChapter(1, 2, lengths, 4000L);
        assertEquals(25.0, estCh1, 0.01);
    }

    @Test
    void apiCfiCodecNormalizesReaderV2PathsAndRoundTrips() {
        String raw = "epubcfi(/6/10[ch5_id]!/4/8/1:42)";
        ApiCfiCodec.CfiPosition pos = ApiCfiCodec.parseCfiPosition(raw);
        assertEquals(4, pos.chapterIndex);
        assertEquals(3, pos.paragraphIndex);
        assertEquals(42, pos.charOffset);
        assertEquals("ch5_id", pos.opfItemId);

        ApiCfiCodec.CfiPosition wrapped = ApiCfiCodec.parseCfiPosition("epubcfi(/6/10[ch5_id]!/4/2/8/2/1:15)");
        assertEquals(4, wrapped.chapterIndex);
        assertEquals(3, wrapped.paragraphIndex);
        assertEquals(15, wrapped.charOffset);

        assertEquals("/6/10!/2/4/8/1:42", ApiCfiCodec.stripEpubCfiWrapper(raw));
        assertEquals("/6/8!/2/4/10/1:0", ApiCfiCodec.stripEpubCfiWrapper("/6/8!,/4/10:0,/4/10:5"));

        String endFromZero = ApiCfiCodec.buildCanonicalCfiEndFromStart("epubcfi(/6/4[c1]!/4/2/1:0)", 1, "c1", 0, 0);
        assertEquals("epubcfi(/6/4[c1]!/4/2/1:1)", endFromZero);

        String iso = ApiCfiCodec.formatIsoWithTimezone(1_700_000_000_000L);
        assertTrue(Pattern.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}[+-]\\d{2}:\\d{2}", iso), iso);
    }

    @Test
    void databaseSchemaManagerExposesCompleteMigrations() {
        assertTrue(DatabaseSchemaManager.COLUMN_MIGRATIONS.size() >= 30);
        assertTrue(DatabaseSchemaManager.CHAPTERS_COMPOSITE_DDL.contains("PRIMARY KEY (book_uuid, chapter_index)"));
    }
}
