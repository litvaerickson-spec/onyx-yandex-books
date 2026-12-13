package com.onyx.yandexbooks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onyx.yandexbooks.core.api.YandexBooksApiClient;
import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.epub.EpubFormatting;
import com.onyx.yandexbooks.core.update.AppUpdateManager;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;

class Phase5ReliabilityTest {

    @Test
    void diagLoggerBreadcrumbsRedactSecretsAndStayBounded() {
        DiagLogger.clear();
        DiagLogger.breadcrumb("MAIN", "open Bearer secret_token_123456789 /sdcard/Books/user.epub");
        for (int i = 0; i < DiagLogger.MAX_ENTRIES + 25; i++) {
            DiagLogger.breadcrumb("FSM", "transition #" + i);
        }

        String dump = DiagLogger.dumpFormatted();
        assertTrue(DiagLogger.getEntryCount() <= DiagLogger.MAX_ENTRIES, "Ring buffer must stay bounded");
        assertTrue(dump.contains("B/FSM: transition #"), "Breadcrumbs should carry B/<cat> prefix");
        assertFalse(dump.contains("secret_token_123456789"), "Sensitive bearer tokens must be redacted");

        String snap = DiagLogger.formatRuntimeSnapshot();
        assertTrue(snap.contains("heap="), "Snapshot must include JVM heap metrics");
        assertTrue(snap.contains("openFd="), "Snapshot must include open FD count");
        DiagLogger.clear();
    }

    @Test
    void otaStoragePrecheckEnforcesTripleApkMarginAndFloor() {
        final long mb = 1024L * 1024L;
        assertTrue(AppUpdateManager.hasSufficientStorageBytes(-1L, 12L * mb),
                "Unknown partition space must not block updates");
        assertFalse(AppUpdateManager.hasSufficientStorageBytes(49L * mb, 10L * mb),
                "Less than 50 MB floor must block OTA");
        assertTrue(AppUpdateManager.hasSufficientStorageBytes(50L * mb, 10L * mb),
                "50 MB satisfies 10 MB APK (max(50, 3*10))");
        assertFalse(AppUpdateManager.hasSufficientStorageBytes(70L * mb, 25L * mb),
                "25 MB APK requires 3x = 75 MB free");
        assertTrue(AppUpdateManager.hasSufficientStorageBytes(75L * mb, 25L * mb),
                "75 MB free satisfies 25 MB APK");
    }

    @Test
    void formattingTokenOffsetMapperMatchesCleanCharacterIndices() {
        String styledLine = EpubFormatting.BLK_START + "P:L" + EpubFormatting.BLK_END
                + "\uE010Привет\uE011, "
                + EpubFormatting.LINK_START + "n1" + EpubFormatting.LINK_SEP + "сноска" + EpubFormatting.LINK_END
                + " мир!";
        String clean = EpubFormatting.stripFormattingTokens(styledLine);
        assertEquals("Привет, сноска мир!", clean);

        int rawAtSpace = EpubFormatting.mapCleanCharOffsetInLine(styledLine, "Привет, сноска ".length());
        assertEquals('м', styledLine.charAt(rawAtSpace),
                "Mapped raw index must point directly at 'м' in мир despite block header, style tokens, and link wrapper");
    }

    @Test
    void compactShelfBookWithSynthesisIsNotDroppedAsAudiobook() throws Exception {
        JSONObject compactBook = new JSONObject()
                .put("uuid", "bk_123")
                .put("type", "Book")
                .put("can_be_listened", true);
        assertFalse(YandexBooksApiClient.isNonTextOrAudioBookCard(compactBook, compactBook, false),
                "Text book summary omitting can_be_read and document_uuid must not be misclassified as audio");

        JSONObject realAudio = new JSONObject()
                .put("uuid", "au_123")
                .put("type", "AudioBook")
                .put("can_be_listened", true);
        assertTrue(YandexBooksApiClient.isNonTextOrAudioBookCard(realAudio, realAudio, false),
                "Explicit AudioBook type must still be filtered");
    }

    @Test
    void bookshelfUsesPostsCountWhenAudiobookPostsExist() throws Exception {
        JSONObject shelfJson = new JSONObject()
                .put("uuid", "shelf_1")
                .put("title", "Саморазвитие")
                .put("books_count", 1)
                .put("posts_count", 3)
                .put("editable", true);
        YandexBooksApiClient.BookshelfInfo info = YandexBooksApiClient.parseBookshelfObject(shelfJson, "own");
        assertTrue(info != null);
        assertEquals(3, info.booksCount,
                "Shelf count must include audiobook posts resolvable to linked text books");

        com.onyx.yandexbooks.core.sync.SyncOrchestrator.SyncSummary okSummary =
                new com.onyx.yandexbooks.core.sync.SyncOrchestrator.SyncSummary(
                        true, true, 1, 2, 1, 16, 1, 12, 3, 1, 5, 0, 2, "");
        assertTrue(okSummary.success);
        assertEquals(16, okSummary.totalLibraryBooks);
        assertEquals(2, okSummary.cardsApplied);
    }

    @Test
    void readingStatsCalculatorAggregatesDayHoursStreaksAndAwards() {
        java.util.List<com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.StatsSlice> slices =
                new java.util.ArrayList<>();
        slices.add(new com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.StatsSlice(
                "2026-12-09", 17, "b1", "После бала", "Лев Толстой", "sess-1", 1000L, 28L * 60_000L));
        slices.add(new com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.StatsSlice(
                "2026-12-09", 17, "b1", "После бала", "Лев Толстой", "sess-1", 1500L, 28L * 60_000L));
        slices.add(new com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.StatsSlice(
                "2026-12-09", 18, "b2", "Хозяин гиблого места", "Лена Обухова", "sess-2", 2000L, 27L * 60_000L));

        java.util.Set<String> activeDays = new java.util.HashSet<>();
        activeDays.add("2026-12-08");
        activeDays.add("2026-12-09");

        com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.DaySummary day =
                com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.buildDaySummary(
                        "2026-12-09", slices, activeDays);

        assertEquals(83L * 60_000L, day.totalMs);
        assertEquals("1 ч 23 мин",
                com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.formatDurationHuman(day.totalMs));
        assertEquals(2, day.booksCount);
        assertEquals(2, day.sessionsCount);
        assertEquals(2, day.streakDays);
        assertEquals(56L * 60_000L, day.hourlyMs[17]);
        assertEquals(27L * 60_000L, day.hourlyMs[18]);
        assertEquals("После бала", day.books.get(0).title);

        java.util.Map<String, Long> totals = new java.util.HashMap<>();
        totals.put("2026-12-07", 20L * 60_000L);
        totals.put("2026-12-08", 40L * 60_000L);
        totals.put("2026-12-09", 83L * 60_000L);
        com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.OverallStatsSummary ov =
                com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.buildOverallSummary(
                        totals, 1, 2, 16, 3, 5000L, "2026-12-09");
        assertEquals(3, ov.currentStreakDays);
        assertEquals(3, ov.bestStreakDays);
        assertEquals(7, ov.weekSeries.size());

        java.util.List<com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.AwardItem> awards =
                com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.buildAwards(ov);
        assertTrue(awards.get(0).unlocked, "Первая прочитанная книга должна разблокироваться при finishedBooksCount=1");
        assertTrue(awards.get(3).unlocked, "Награда серии 3 дня должна разблокироваться");
    }
}
