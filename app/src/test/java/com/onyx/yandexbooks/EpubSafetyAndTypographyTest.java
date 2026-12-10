package com.onyx.yandexbooks;

import com.onyx.yandexbooks.core.epub.ArchiveSafetyGuard;
import com.onyx.yandexbooks.core.epub.EpubFormatting;
import com.onyx.yandexbooks.core.epub.EpubParser;
import com.onyx.yandexbooks.core.typography.TeXHyphenator;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.StringLength;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Тесты безопасности архивов (Zip-Slip, ZIP-bomb, XXE, ReDoS, поддельные шрифты)
 * и инвариантов русской типографики/переносов по корпусу из 32 токсичных книг.
 */
class EpubSafetyAndTypographyTest {

    private static File resolveFixturesDir() {
        File relFromQa = new File("../../tools/test_fixtures/books");
        if (relFromQa.isDirectory()) return relFromQa;
        File relFromRoot = new File("tools/test_fixtures/books");
        if (relFromRoot.isDirectory()) return relFromRoot;
        throw new IllegalStateException("Toxic books corpus not found at tools/test_fixtures/books");
    }

    @Test
    void all32ToxicCorpusFixturesParseSafelyWithoutOomCrashOrHang(@TempDir Path tempDir) {
        File dir = resolveFixturesDir();
        File[] files = dir.listFiles((d, name) -> name.endsWith(".epub") || name.endsWith(".fb2") || name.endsWith(".fb2.zip"));
        assertNotNull(files);
        assertTrue(files.length >= 32, "Expected at least 32 corpus files, found " + files.length);

        long totalMs = 0L;
        for (File f : files) {
            long t0 = System.nanoTime();
            EpubParser.ParseResult res = EpubParser.parseEpubFull(f);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            totalMs += elapsedMs;
            assertTrue(elapsedMs < 1500L, "Slow parse/DoS risk on " + f.getName() + ": " + elapsedMs + "ms");
            assertNotNull(res, "ParseResult must never be null for " + f.getName());
            if (res.chapters != null) {
                for (EpubParser.ChapterData ch : res.chapters) {
                    if (ch.textContent != null) {
                        assertFalse(ch.textContent.contains("\uFFFC"), "[OBJ] U+FFFC leaked in " + f.getName());
                        assertFalse(ch.textContent.contains("\uFFFD"), "Replacement char leaked in " + f.getName());
                        assertFalse(ch.textContent.contains("root:x:0:0"), "XXE leaked /etc/passwd in " + f.getName());
                    }
                }
            }
        }
        assertTrue(totalMs < 5000L, "Total corpus parse exceeded budget: " + totalMs + "ms");
    }

    @Test
    void zipSlipAndBombsAreBlockedByArchiveSafetyGuard(@TempDir Path tempDir) throws Exception {
        File dir = resolveFixturesDir();
        File baseOut = tempDir.resolve("extracted_fonts").toFile();
        assertTrue(baseOut.mkdirs());

        assertFalse(ArchiveSafetyGuard.isSafeEntryName("../../../etc/passwd"));
        assertFalse(ArchiveSafetyGuard.isSafeEntryName("..\\..\\evil.ttf"));
        assertFalse(ArchiveSafetyGuard.isSafeEntryName("/absolute/path.xhtml"));
        assertFalse(ArchiveSafetyGuard.isSafeEntryName("bad\u0000name.xhtml"));
        assertTrue(ArchiveSafetyGuard.isSafeEntryName("OEBPS/chapters/ch01.xhtml"));

        assertThrows(SecurityException.class, () ->
                ArchiveSafetyGuard.resolveSafeChildFile(baseOut, "../../escape.ttf"));
        assertThrows(SecurityException.class, () ->
                ArchiveSafetyGuard.resolveSafeChildFile(baseOut, "..\\..\\escape.ttf"));

        try (ZipFile zEntryCount = new ZipFile(new File(dir, "03_zip_bomb_entry_count.epub"))) {
            assertThrows(SecurityException.class, () -> ArchiveSafetyGuard.validateZipArchive(zEntryCount));
        }
        try (ZipFile zBombRatio = new ZipFile(new File(dir, "04_zip_bomb_high_ratio.epub"))) {
            assertThrows(SecurityException.class, () -> ArchiveSafetyGuard.validateZipArchive(zBombRatio));
        }

        byte[] huge = new byte[128 * 1024];
        assertThrows(IOException.class, () ->
                ArchiveSafetyGuard.readStreamBounded(new ByteArrayInputStream(huge), 64 * 1024));
    }

    @Test
    void xxeAndFakeFontsAreNeutralizedAndUtf16Cp1251Fb2ParseCleanly(@TempDir Path tempDir) throws Exception {
        File dir = resolveFixturesDir();

        String cleanedXml = ArchiveSafetyGuard.sanitizeXmlAgainstXxe(
                "<?xml version=\"1.0\"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><root>&xxe;ok</root>");
        assertFalse(cleanedXml.toLowerCase().contains("<!doctype"));
        assertFalse(cleanedXml.toLowerCase().contains("<!entity"));
        assertTrue(cleanedXml.contains("ok"));

        EpubParser.ParseResult fb2Xx = EpubParser.parseEpubFull(new File(dir, "07_xxe_standalone.fb2"));
        assertNotNull(fb2Xx);
        assertFalse(fb2Xx.chapters.isEmpty());
        assertFalse(fb2Xx.chapters.get(0).textContent.contains("root:x:0:0"));

        EpubParser.ParseResult u16 = EpubParser.parseEpubFull(new File(dir, "14_utf16le_fb2_notes.fb2"));
        assertTrue(u16.chapters.size() >= 1);
        assertTrue(u16.chapters.get(0).textContent.contains("Текст сноски"));
        assertFalse(u16.footnotes.isEmpty());

        EpubParser.ParseResult cp1251 = EpubParser.parseEpubFull(new File(dir, "15_cp1251_fb2.fb2"));
        assertFalse(cp1251.chapters.isEmpty());
        assertTrue(cp1251.chapters.get(0).textContent.contains("Привет мир"));

        EpubParser.ParseResult fb2Zip = EpubParser.parseEpubFull(new File(dir, "20_fb2_inside_zip.fb2.zip"));
        assertFalse(fb2Zip.chapters.isEmpty());
        assertTrue(fb2Zip.chapters.get(0).textContent.contains("Содержимое"));

        File fontsOut = tempDir.resolve("fonts").toFile();
        try (ZipFile fakeFontZip = new ZipFile(new File(dir, "16_fake_font_magic.epub"))) {
            Map<String, String> extracted = EpubFormatting.extractEpubFonts(fakeFontZip, fontsOut);
            assertTrue(extracted.isEmpty(), "Fake MZ-header font must be rejected");
        }
    }

    @Test
    void redosCssAndDeepDomCfiResolveFastAndAccurately() {
        File dir = resolveFixturesDir();

        long t0 = System.nanoTime();
        EpubParser.ParseResult redosRes = EpubParser.parseEpubFull(new File(dir, "12_redos_pathological_html.epub"));
        long dtMs = (System.nanoTime() - t0) / 1_000_000L;
        assertFalse(redosRes.chapters.isEmpty());
        assertTrue(dtMs < 1000L, "ReDoS risk: took " + dtMs + "ms");

        File cfiEpub = new File(dir, "22_deep_dom_cfi.epub");
        EpubParser.CfiDomLocation loc = EpubParser.resolveCfiInEpub(cfiEpub, "epubcfi(/6/2!/4/2/2/4/1:0)");
        assertNotNull(loc);
        assertTrue(loc.hasSnippet());
        assertTrue(loc.blockSnippet.contains("Кристальный абзац") || loc.inlineSnippet.contains("Кристальный абзац"));

        File navEpub = new File(dir, "21_epub3_nav_hierarchy.epub");
        EpubParser.ParseResult navRes = EpubParser.parseEpubFull(navEpub);
        assertTrue(navRes.tocTree.size() >= 1);
        assertEquals("Часть I", navRes.tocTree.get(0).title);
    }

    @Property(tries = 1000)
    void texHyphenatorNeverLeavesSingleLetterSegmentsAroundSplit(
            @ForAll @StringLength(min = 1, max = 30) String rawWord,
            @ForAll @IntRange(min = 1, max = 20) int widthFactor
    ) {
        String word = rawWord.replace('\r', ' ').replace('\n', ' ').trim();
        TeXHyphenator hy = TeXHyphenator.getInstance();
        List<Integer> pts = hy.getHyphenationPoints(word);

        for (int i = 0; i < pts.size(); i++) {
            int split = pts.get(i);
            assertTrue(split >= 2, "Split index < 2 on word '" + word + "'");
            assertTrue(word.length() - split >= 2, "Trailing segment < 2 chars on word '" + word + "'");

            int lettersBefore = 0;
            int leftStart = (split > 0 && word.charAt(split - 1) == '-') ? (split - 2) : (split - 1);
            for (int k = leftStart; k >= 0 && Character.isLetter(word.charAt(k)); k--) {
                lettersBefore++;
            }
            int lettersAfter = 0;
            for (int k = split; k < word.length() && Character.isLetter(word.charAt(k)); k++) {
                lettersAfter++;
            }
            assertTrue(lettersBefore >= 2, "Left letter segment < 2 in '" + word + "' @ " + split);
            assertTrue(lettersAfter >= 2, "Right letter segment < 2 in '" + word + "' @ " + split);
        }

        if (!word.isEmpty()) {
            String[] split = hy.splitWordForWidth(word, widthFactor * 10f, text -> text.length() * 10f);
            if (split != null) {
                assertEquals(2, split.length);
                assertTrue(split[0].length() >= 3 || split[0].endsWith("-"));
                assertTrue(split[1].length() >= 2);
            }
        }
    }

    @Test
    void russianEdgeWordsNeverLeaveOrphanSingleLetters() {
        TeXHyphenator hy = TeXHyphenator.getInstance();
        String[] edgeWords = {
                "в\u00A0дом", "к\u00A0окну", "у\u00A0ворот", "и\u00A0кот",
                "кто-то", "по-моему", "а-ля", "о-кно", "я-блоко", "программирование", "электрификация"
        };
        for (String w : edgeWords) {
            List<Integer> pts = hy.getHyphenationPoints(w);
            for (int split : pts) {
                int lb = 0;
                int leftStart = (split > 0 && w.charAt(split - 1) == '-') ? (split - 2) : (split - 1);
                for (int k = leftStart; k >= 0 && Character.isLetter(w.charAt(k)); k--) lb++;
                int la = 0;
                for (int k = split; k < w.length() && Character.isLetter(w.charAt(k)); k++) la++;
                assertTrue(lb >= 2 && la >= 2, "Forbidden 1-letter hyphenation on '" + w + "' at " + split);
            }
        }
    }

    @Test
    void malformedTagAttributesNeverInfiniteLoop() {
        String[] malformedSamples = {
                "<p >class=\"a\">Привет</p>",
                "<span =x href=\"y\">Мир</span>",
                "<a a>b=1 href=\"#fn1\">Сноска</a>",
                "<div style=\"x'>y\" >>class=\"z\" =broken>Текст</div>",
                "<body ><section id='s1' >>>=foo=bar><p>Конец</p></section></body>"
        };
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            for (String sample : malformedSamples) {
                String rendered = EpubFormatting.extractRichHtmlText(sample, "OEBPS/ch1.xhtml", null);
                assertNotNull(rendered);
            }
        });
    }
}
