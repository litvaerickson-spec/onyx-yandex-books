package com.onyx.yandexbooks;

import android.content.pm.ActivityInfo;
import android.view.KeyEvent;
import android.view.Surface;

import com.onyx.yandexbooks.core.eink.HardwareKeyHandler;
import com.onyx.yandexbooks.core.reader.ReaderGestureFilter;
import com.onyx.yandexbooks.core.storage.AppSettings;
import com.onyx.yandexbooks.core.storage.StorageVolumeHelper;
import com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator;
import com.onyx.yandexbooks.core.ui.OrientationHelper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class V211UxAndStorageTest {

    @Test
    void orientationHelperMapsAllModesSafely() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                OrientationHelper.resolveReaderActivityInfoOrientation(AppSettings.ORIENTATION_PORTRAIT, 28));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
                OrientationHelper.resolveReaderActivityInfoOrientation(AppSettings.ORIENTATION_REVERSE_PORTRAIT, 17));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
                OrientationHelper.resolveReaderActivityInfoOrientation(AppSettings.ORIENTATION_AUTO_PORTRAIT_180, 28));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_FULL_USER,
                OrientationHelper.resolveReaderActivityInfoOrientation(AppSettings.ORIENTATION_SYSTEM, 28));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER,
                OrientationHelper.resolveReaderActivityInfoOrientation(AppSettings.ORIENTATION_SYSTEM, 17));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
                OrientationHelper.resolveReaderActivityInfoOrientation(AppSettings.ORIENTATION_LANDSCAPE, 28));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
                OrientationHelper.resolveReaderActivityInfoOrientation(AppSettings.ORIENTATION_REVERSE_LANDSCAPE, 28));

        // Library stays portrait for landscape reading modes, follows 180° for reverse/auto portrait modes
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                OrientationHelper.resolveLibraryActivityInfoOrientation(AppSettings.ORIENTATION_LANDSCAPE, 28));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                OrientationHelper.resolveLibraryActivityInfoOrientation(AppSettings.ORIENTATION_REVERSE_LANDSCAPE, 28));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
                OrientationHelper.resolveLibraryActivityInfoOrientation(AppSettings.ORIENTATION_REVERSE_PORTRAIT, 28));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
                OrientationHelper.resolveLibraryActivityInfoOrientation(AppSettings.ORIENTATION_AUTO_PORTRAIT_180, 28));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,
                OrientationHelper.resolveLibraryActivityInfoOrientation(AppSettings.ORIENTATION_SYSTEM, 28));
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT,
                OrientationHelper.resolveLibraryActivityInfoOrientation(AppSettings.ORIENTATION_SYSTEM, 17));
    }

    @Test
    void sideButtonsInversionLogicMatchesDisplayRotation() {
        assertFalse(OrientationHelper.shouldInvertSideButtons(AppSettings.SIDE_BUTTONS_STANDARD, Surface.ROTATION_0));
        assertFalse(OrientationHelper.shouldInvertSideButtons(AppSettings.SIDE_BUTTONS_STANDARD, Surface.ROTATION_180));

        assertFalse(OrientationHelper.shouldInvertSideButtons(AppSettings.SIDE_BUTTONS_INVERT_180, Surface.ROTATION_0));
        assertFalse(OrientationHelper.shouldInvertSideButtons(AppSettings.SIDE_BUTTONS_INVERT_180, Surface.ROTATION_90));
        assertTrue(OrientationHelper.shouldInvertSideButtons(AppSettings.SIDE_BUTTONS_INVERT_180, Surface.ROTATION_180));

        assertTrue(OrientationHelper.shouldInvertSideButtons(AppSettings.SIDE_BUTTONS_ALWAYS_INVERT, Surface.ROTATION_0));
        assertTrue(OrientationHelper.shouldInvertSideButtons(AppSettings.SIDE_BUTTONS_ALWAYS_INVERT, Surface.ROTATION_180));
    }

    @Test
    void hardwareKeyHandlerSupportsInvertedDirection() {
        final AtomicInteger fwd = new AtomicInteger();
        final AtomicInteger back = new AtomicInteger();
        final AtomicInteger refresh = new AtomicInteger();
        HardwareKeyHandler handler = new HardwareKeyHandler(new HardwareKeyHandler.OnKeyActionListener() {
            @Override public void onPageForward() { fwd.incrementAndGet(); }
            @Override public void onPageBackward() { back.incrementAndGet(); }
            @Override public void onLongPressRefresh() { refresh.incrementAndGet(); }
        });

        assertTrue(handler.handleKeyDown(KeyEvent.KEYCODE_PAGE_DOWN, null));
        assertTrue(handler.handleKeyDown(KeyEvent.KEYCODE_PAGE_UP, null));
        assertEquals(1, fwd.get());
        assertEquals(1, back.get());

        handler.setInverted(true);
        assertTrue(handler.handleKeyDown(KeyEvent.KEYCODE_PAGE_DOWN, null));
        assertEquals(2, back.get());
        assertEquals(1, fwd.get());

        assertTrue(handler.handleKeyDown(KeyEvent.KEYCODE_PAGE_UP, null));
        assertEquals(2, fwd.get());
        assertEquals(2, back.get());
    }

    @Test
    void readerGestureFilterBlocksTopShadePullAndVerticalDrags() {
        // Pull down from top-left / top-right / top-center edge -> blocked as system shade swipe
        assertTrue(ReaderGestureFilter.isTopSystemShadeSwipe(50f, 10f, 52f, 60f, 48f, 18f));
        assertTrue(ReaderGestureFilter.isTopSystemShadeSwipe(700f, 5f, 695f, 45f, 48f, 18f));
        // Starting below the top edge guard is NOT a system shade pull
        assertFalse(ReaderGestureFilter.isTopSystemShadeSwipe(50f, 120f, 50f, 200f, 48f, 18f));
        // Diagonal horizontal swipe near top is NOT a shade pull
        assertFalse(ReaderGestureFilter.isTopSystemShadeSwipe(50f, 10f, 140f, 35f, 48f, 18f));

        // Tap slop rejects vertical drag
        assertTrue(ReaderGestureFilter.isTapWithinSlop(5f, -8f, 27f));
        assertFalse(ReaderGestureFilter.isTapWithinSlop(0f, 40f, 27f));

        // Horizontal swipe works normally
        assertTrue(ReaderGestureFilter.isHorizontalPageSwipe(-80f, 10f, 35f));
        assertTrue(ReaderGestureFilter.isHorizontalPageSwipe(80f, -15f, 35f));
        assertFalse(ReaderGestureFilter.isHorizontalPageSwipe(20f, 100f, 35f));
    }

    @Test
    void chapterRemainingCalculationsFilterOutliersAndCompactGracefully() {
        assertEquals(0L, ReadingStatsCalculator.computeMedianMsPerPage(null));
        assertEquals(0L, ReadingStatsCalculator.computeMedianMsPerPage(Collections.emptyList()));
        // Fewer than 5 valid samples -> 0
        assertEquals(0L, ReadingStatsCalculator.computeMedianMsPerPage(Arrays.asList(1000L, 45000L, 50000L, 55000L, 900000L)));
        // Outliers (1s fast flip, 15m pause) ignored; valid sorted = [40s, 50s, 60s, 70s, 80s] -> median 60s
        List<Long> samples = Arrays.asList(1000L, 60000L, 40000L, 900000L, 80000L, 50000L, 70000L);
        assertEquals(60_000L, ReadingStatsCalculator.computeMedianMsPerPage(samples));

        assertEquals(-1, ReadingStatsCalculator.estimateRemainingMinutes(0, 60_000L));
        assertEquals(-1, ReadingStatsCalculator.estimateRemainingMinutes(5, 0L));
        assertEquals(5, ReadingStatsCalculator.estimateRemainingMinutes(5, 60_000L));
        assertEquals(65, ReadingStatsCalculator.estimateRemainingMinutes(65, 60_000L));

        assertEquals("конец главы", ReadingStatsCalculator.formatChapterRemainingFooter(0, -1, true, false));
        assertEquals("гл:0", ReadingStatsCalculator.formatChapterRemainingFooter(0, -1, true, true));
        assertEquals("гл. 8 стр.", ReadingStatsCalculator.formatChapterRemainingFooter(8, -1, true, false));
        assertEquals("гл. 8 стр. ~12 мин", ReadingStatsCalculator.formatChapterRemainingFooter(8, 12, true, false));
        assertEquals("гл:8~12м", ReadingStatsCalculator.formatChapterRemainingFooter(8, 12, true, true));
        assertEquals("гл. 20 стр. ~1ч5м", ReadingStatsCalculator.formatChapterRemainingFooter(20, 65, true, false));
    }

    @Test
    void storageVolumeHelperMeasuresAndMigratesBooksSafely(@TempDir Path tmp) throws Exception {
        File src = tmp.resolve("src_books").toFile();
        File dst = tmp.resolve("dst_books").toFile();
        File book1 = new File(src, "uuid-1");
        File book1Fonts = new File(book1, "epub_fonts");
        assertTrue(book1Fonts.mkdirs());
        writeBytes(new File(book1, "book.epub"), "hello-epub-payload".getBytes(StandardCharsets.UTF_8));
        writeBytes(new File(book1Fonts, "font.ttf"), "fontdata".getBytes(StandardCharsets.UTF_8));
        // Empty dir without downloaded content should NOT be counted
        assertTrue(new File(src, "uuid-empty").mkdirs());

        long[] stats = StorageVolumeHelper.measureBooksRoot(src);
        assertEquals(1L, stats[0]);
        assertEquals(26L, stats[1]);

        AtomicInteger progressCalls = new AtomicInteger();
        StorageVolumeHelper.MigrationResult res = StorageVolumeHelper.migrateBooksCache(
                src, dst, (done, total) -> progressCalls.incrementAndGet());
        assertEquals(1, res.movedBooks);
        assertEquals(0, res.skippedBooks);
        assertEquals(0, res.failedBooks);
        assertEquals(26L, res.movedBytes);
        assertEquals(1, progressCalls.get());
        assertTrue(new File(dst, "uuid-1/book.epub").exists());
        assertTrue(new File(dst, "uuid-1/epub_fonts/font.ttf").exists());
        assertFalse(book1.exists());
    }

    private static void writeBytes(File f, byte[] data) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
    }
}
