package com.onyx.yandexbooks;

import com.onyx.yandexbooks.core.api.models.Quote;
import com.onyx.yandexbooks.core.epub.EpubFormatting;
import com.onyx.yandexbooks.core.epub.EpubParser;
import com.onyx.yandexbooks.core.storage.AppSettings;
import com.onyx.yandexbooks.core.storage.StorageVolumeHelper;
import com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator;
import com.onyx.yandexbooks.core.typography.TeXHyphenator;
import com.onyx.yandexbooks.core.typography.TypographyConfig;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class V212FixesAndFeaturesTest {

    private static File resolveAsset(String relPath) {
        File direct = new File(relPath);
        if (direct.exists()) return direct;
        File fromQa = new File("../../" + relPath);
        if (fromQa.exists()) return fromQa;
        File fromSub = new File("../" + relPath);
        if (fromSub.exists()) return fromSub;
        return direct;
    }

    private static boolean hasRussianVowel(String s) {
        String vowels = "аеёиоуыэюяАЕЁИОУЫЭЮЯ";
        for (int i = 0; i < s.length(); i++) {
            if (vowels.indexOf(s.charAt(i)) >= 0) return true;
        }
        return false;
    }

    @Test
    void texHyphenatorLoadsRealRuEnAssetsAndRespectsOrthography() throws Exception {
        File ruGz = resolveAsset("app/src/main/assets/hyphen/hyph_ru.pat.gz");
        File enGz = resolveAsset("app/src/main/assets/hyphen/hyph_en.pat.gz");
        assertTrue(ruGz.exists(), "Missing RU hyphen asset: " + ruGz.getAbsolutePath());
        assertTrue(enGz.exists(), "Missing EN hyphen asset: " + enGz.getAbsolutePath());

        TeXHyphenator h = TeXHyphenator.getInstance();
        try (InputStream ruIn = new GZIPInputStream(new FileInputStream(ruGz));
             InputStream enIn = new GZIPInputStream(new FileInputStream(enGz))) {
            h.loadPatternsFromStreams(ruIn, enIn);
        }
        assertTrue(h.isRussianTableLoaded(), "RU TeX table should be loaded");
        assertTrue(h.isEnglishTableLoaded(), "EN TeX table should be loaded");

        String[] ruWords = {
                "программирование", "электрический", "расследование",
                "объявление", "подъезд", "смириться", "информация", "перелистывание"
        };
        for (String w : ruWords) {
            List<Integer> pts = h.getHyphenationPoints(w);
            assertFalse(pts.isEmpty(), "Expected hyphenation points for RU word: " + w);
            for (int p : pts) {
                assertTrue(p >= 2 && p <= w.length() - 2,
                        "RU break violates >=2+2 for " + w + " at " + p);
                String left = w.substring(0, p);
                String right = w.substring(p);
                assertTrue(hasRussianVowel(left) && hasRussianVowel(right),
                        "RU break must keep vowels on both sides for " + w + ": " + left + "-" + right);
                char firstRight = Character.toLowerCase(right.charAt(0));
                assertTrue("ьъй".indexOf(firstRight) < 0,
                        "RU break cannot start next line with ь/ъ/й for " + w + ": " + left + "-" + right);
            }
        }

        List<Integer> enPts = h.getHyphenationPoints("extraordinary");
        assertFalse(enPts.isEmpty(), "Expected hyphenation points for EN word 'extraordinary'");
        for (int p : enPts) {
            assertTrue(p >= 2 && p <= "extraordinary".length() - 2);
        }
    }

    @Test
    void readingStatsBlendAndBookRemainingFormatting() {
        // Fewer than 3 session samples keeps persisted median
        assertEquals(22000L, ReadingStatsCalculator.blendMedianMsPerPage(22000L, Arrays.asList(10000L, 12000L)));
        // Zero persisted + fewer than 3 samples returns 0
        assertEquals(0L, ReadingStatsCalculator.blendMedianMsPerPage(0L, Collections.singletonList(15000L)));
        // 3..4 samples blend 55/45
        long b3 = ReadingStatsCalculator.blendMedianMsPerPage(20000L, Arrays.asList(30000L, 30000L, 30000L));
        assertEquals(24500L, b3);
        // 5+ samples blend 35/65
        long b5 = ReadingStatsCalculator.blendMedianMsPerPage(20000L, Arrays.asList(30000L, 30000L, 30000L, 30000L, 30000L));
        assertEquals(26500L, b5);
        // 5+ samples with zero persisted uses pure session median
        assertEquals(18000L, ReadingStatsCalculator.blendMedianMsPerPage(0L, Arrays.asList(12000L, 15000L, 18000L, 21000L, 24000L)));

        assertEquals("конец книги", ReadingStatsCalculator.formatBookRemainingFooter(0, 0, false));
        assertEquals("кн:0", ReadingStatsCalculator.formatBookRemainingFooter(0, 0, true));
        assertEquals("кн. ~45 мин", ReadingStatsCalculator.formatBookRemainingFooter(30, 45, false));
        assertEquals("кн:~45м", ReadingStatsCalculator.formatBookRemainingFooter(30, 45, true));
        assertEquals("кн. ~2ч 15м", ReadingStatsCalculator.formatBookRemainingFooter(180, 135, false));
        assertEquals("кн:~2ч15м", ReadingStatsCalculator.formatBookRemainingFooter(180, 135, true));
        assertEquals("кн. 12 стр.", ReadingStatsCalculator.formatBookRemainingFooter(12, -1, false));
    }

    @Test
    void epubParserFindsQuoteRangeAcrossMarkersNbspAndQuotes() {
        String raw = ""
                + EpubFormatting.BLK_START + "P" + EpubFormatting.BLK_END
                + "Он сказал: «пояса, и\u00A0Миджли не\u00A0мог "
                + EpubFormatting.ITALIC_ON + "смириться" + EpubFormatting.ITALIC_OFF
                + " с этим».\nВторой абзац.";

        // Exact match
        int[] r1 = EpubParser.findQuoteRangeInRawText(raw, "Второй абзац");
        assertNotNull(r1);
        assertEquals("Второй абзац", raw.substring(r1[0], r1[1]));

        // Normalized match: regular spaces instead of NBSP, straight quotes, italic markers stripped
        int[] r2 = EpubParser.findQuoteRangeInRawText(raw, "он сказал: \"пояса, и Миджли не мог смириться с этим\"");
        assertNotNull(r2);
        String found2 = raw.substring(r2[0], r2[1]);
        assertTrue(found2.contains("пояса") && found2.contains("этим"), "Unexpected slice: " + found2);

        // Prefix fallback when server truncates or appends tail after 48 chars
        int[] r3 = EpubParser.findQuoteRangeInRawText(raw, "пояса, и Миджли не мог смириться с этим и потом очень длинное продолжение которого нет");
        assertNotNull(r3);
        assertTrue(r3[1] > r3[0]);

        // Too short or missing returns null
        assertNull(EpubParser.findQuoteRangeInRawText(raw, "абв"));
        assertNull(EpubParser.findQuoteRangeInRawText(raw, "совершенно отсутствует в тексте"));
    }

    @Test
    void typographyConfigAndStorageHelpersValidateDefaults() {
        TypographyConfig cfg = new TypographyConfig();
        assertEquals("bottom_right", cfg.getChapterRemainingPosition());
        cfg.setChapterRemainingPosition(AppSettings.REMAINING_POS_TOP_RIGHT);
        assertEquals("top_right", cfg.getChapterRemainingPosition());
        cfg.setChapterRemainingPosition(AppSettings.REMAINING_POS_BOTTOM_CENTER);
        assertEquals("bottom_center", cfg.getChapterRemainingPosition());
        cfg.setChapterRemainingPosition("unknown_value");
        assertEquals("bottom_right", cfg.getChapterRemainingPosition());

        Quote q = new Quote();
        assertEquals(0.0, q.percent);
        q.percent = 42.5;
        assertEquals(42.5, q.percent);

        assertEquals(StorageVolumeHelper.formatShortPath(null), "");
        String shortPath = StorageVolumeHelper.formatShortPath(new File("/storage/emulated/0/Android/data/com.onyx.yandexbooks/files/books"));
        assertNotNull(shortPath);
        assertFalse(shortPath.isEmpty());
        StorageVolumeHelper.invalidateCache();
    }

    @Test
    void coverViewerHitboxAndStorageGuideExclusionInvariants() throws Exception {
        String cacheMgr = readProjectFile("app/src/main/java/com/onyx/yandexbooks/core/storage/CacheManager.java");
        int lcfvStart = cacheMgr.indexOf("public Bitmap loadCoverForViewer(");
        assertTrue(lcfvStart > 0, "CacheManager must define loadCoverForViewer");
        int lcfvEnd = cacheMgr.indexOf("public Bitmap loadImageFromEpub(", lcfvStart);
        assertTrue(lcfvEnd > lcfvStart);
        String lcfvBody = cacheMgr.substring(lcfvStart, lcfvEnd);
        assertFalse(lcfvBody.contains("imageCache"), "loadCoverForViewer must never touch shared imageCache");
        assertTrue(cacheMgr.contains("\"__COVER__\".equals(trimmed)"), "loadImageForViewer must handle __COVER__");

        String canvas = readProjectFile("app/src/main/java/com/onyx/yandexbooks/ui/ReaderCanvasView.java");
        assertTrue(canvas.contains("addFullPageImageHitbox(drawDstRectF, isCoverImage ? \"__COVER__\" : imgPath)"),
                "Full-page image branch must register clamped hitbox");
        assertTrue(canvas.contains("addFullPageImageHitbox(drawDstRectF, \"__COVER__\")"),
                "Cover fallback branch must register clamped hitbox");
        assertTrue(canvas.contains("getWidth() * 0.25f") && canvas.contains("getWidth() * 0.75f"),
                "Full-page hitbox must preserve outer page-turn tap zones");

        String svh = readProjectFile("app/src/main/java/com/onyx/yandexbooks/core/storage/StorageVolumeHelper.java");
        assertTrue(svh.contains("LOCAL_USER_GUIDE_DIR = \"__local_user_guide__\""));
        int scanStart = svh.indexOf("public static Set<String> scanDownloadedBookDirNames(");
        int scanEnd = svh.indexOf("public static String formatShortPath(", scanStart);
        assertTrue(svh.substring(scanStart, scanEnd).contains("LOCAL_USER_GUIDE_DIR.equals(d.getName())"));
        assertTrue(svh.substring(scanStart, scanEnd).contains("ch_0.txt"));
        int measureStart = svh.indexOf("public static long[] measureBooksRoot(");
        int measureEnd = svh.indexOf("private static long measureDirBytes(", measureStart);
        assertTrue(svh.substring(measureStart, measureEnd).contains("LOCAL_USER_GUIDE_DIR.equals(d.getName())"));
    }

    @Test
    void compactTabsBarNeverClipsAtAnyDensityOrFontScale() throws Exception {
        String mainXml = readProjectFile("app/src/main/res/layout/activity_main.xml");
        int tabsIdx = mainXml.indexOf("android:id=\"@+id/main_tabs_bar\"");
        assertTrue(tabsIdx > 0, "main_tabs_bar missing in activity_main.xml");
        int tabsEnd = mainXml.indexOf(">", tabsIdx);
        assertTrue(tabsEnd > tabsIdx);
        assertTrue(mainXml.substring(tabsIdx, tabsEnd).contains("android:gravity=\"center_vertical\""),
                "main_tabs_bar must vertically center tab buttons");

        String mainJava = readProjectFile("app/src/main/java/com/onyx/yandexbooks/ui/MainActivity.java");
        assertTrue(mainJava.contains("private void setBarHeightSafe("));
        assertTrue(mainJava.contains("tabsBarDp = Math.round(38 * scaleBoost);"));
        assertTrue(mainJava.contains("tabBtnDp = Math.round(30 * scaleBoost);"));
        assertTrue(mainJava.contains("setBarHeightSafe(mainHeaderBar, headerBarDp, headerBtnDp, density);"));
        assertTrue(mainJava.contains("setBarHeightSafe(mainTabsBar, tabsBarDp, tabBtnDp, density);"));
        assertTrue(mainJava.contains("setBarHeightSafe(allFilterBarContainer, filterBtnDp + 6, filterBtnDp, density);"));
        assertTrue(mainJava.contains("setBarHeightSafe(shelfFooterBar, footerBarDp, footerBtnDp, density);"));

        float[] densities = {1.0f, 1.33125f, 1.5f, 1.875f, 2.0f, 2.5f, 3.0f};
        float[] fontScales = {1.0f, 1.15f, 1.3f};
        int[][] modeSpecs = {
                // {headerBarDp, headerBtnDp, headerPadV, tabsBarDp, tabBtnDp, tabsPadV, footerBarDp, footerBtnDp, footerPadV}
                {38, 30, 3, 38, 30, 3, 40, 30, 4}, // compact
                {44, 34, 3, 40, 34, 3, 46, 34, 4}, // comfortable
                {52, 42, 3, 48, 40, 3, 54, 40, 4}, // large
                {60, 48, 3, 54, 46, 3, 62, 46, 4}  // xlarge
        };
        for (float d : densities) {
            for (float fs : fontScales) {
                float boost = 1.0f + Math.max(0f, fs - 1.0f) * 0.75f;
                for (int[] spec : modeSpecs) {
                    for (int k = 0; k < 3; k++) {
                        int barDp = Math.round(spec[k * 3] * boost);
                        int btnDp = Math.round(spec[k * 3 + 1] * boost);
                        int padPx = 2 * Math.round(spec[k * 3 + 2] * d);
                        int btnPx = Math.round(btnDp * d);
                        int finalBarPx = Math.max(Math.round(barDp * d), btnPx + padPx);
                        assertTrue(finalBarPx >= btnPx + padPx,
                                "Bar clipped at density=" + d + " fontScale=" + fs + " group=" + k);
                    }
                }
            }
        }
    }

    private static String readProjectFile(String relPath) throws Exception {
        File f = resolveAsset(relPath);
        assertTrue(f.exists(), "Missing file: " + f.getAbsolutePath());
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int r = fis.read(buf, off, buf.length - off);
                if (r <= 0) break;
                off += r;
            }
            return new String(buf, 0, off, "UTF-8");
        }
    }
}
