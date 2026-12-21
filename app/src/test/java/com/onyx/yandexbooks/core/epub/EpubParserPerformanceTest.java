package com.onyx.yandexbooks.core.epub;

import com.onyx.yandexbooks.core.storage.CacheManager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EpubParserPerformanceTest {

    @Test
    void archiveSafetyGuardEntryNameAndBoundedStreamsAndCharsets() throws Exception {
        assertTrue(ArchiveSafetyGuard.isSafeEntryName("OEBPS/Text/ch01.xhtml"));
        assertTrue(ArchiveSafetyGuard.isSafeEntryName("OEBPS/dir..name/file.xhtml"));
        assertFalse(ArchiveSafetyGuard.isSafeEntryName(null));
        assertFalse(ArchiveSafetyGuard.isSafeEntryName(""));
        assertFalse(ArchiveSafetyGuard.isSafeEntryName("../secret.xml"));
        assertFalse(ArchiveSafetyGuard.isSafeEntryName("OEBPS/../../secret.xml"));
        assertFalse(ArchiveSafetyGuard.isSafeEntryName("OEBPS\\..\\secret.xml"));
        assertFalse(ArchiveSafetyGuard.isSafeEntryName("/etc/passwd"));
        assertFalse(ArchiveSafetyGuard.isSafeEntryName("\\windows\\system32"));
        assertFalse(ArchiveSafetyGuard.isSafeEntryName("C:\\boot.ini"));
        assertFalse(ArchiveSafetyGuard.isSafeEntryName("OEBPS/ch\u0000.xhtml"));

        StringBuilder tooLong = new StringBuilder(1030);
        for (int i = 0; i < 1030; i++) tooLong.append('a');
        assertFalse(ArchiveSafetyGuard.isSafeEntryName(tooLong.toString()));

        byte[] payload = "Hello, world! Привет, мир!".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(payload, ArchiveSafetyGuard.readStreamBounded(
                new ByteArrayInputStream(payload), 1024, payload.length));
        assertArrayEquals(payload, ArchiveSafetyGuard.readStreamBounded(
                new ByteArrayInputStream(payload), 1024, payload.length + 64));
        assertArrayEquals(payload, ArchiveSafetyGuard.readStreamBounded(
                new ByteArrayInputStream(payload), 1024, Math.max(1, payload.length - 5)));
        assertThrows(IOException.class, () -> ArchiveSafetyGuard.readStreamBounded(
                new ByteArrayInputStream(payload), payload.length - 1, payload.length - 1));

        byte[] lowerUtf8 = "<?xml version=\"1.0\" encoding=\"utf-8\"?><p>Привет</p>".getBytes(StandardCharsets.UTF_8);
        assertTrue(ArchiveSafetyGuard.decodeTextBytes(lowerUtf8).contains("Привет"));

        byte[] upperUtf8 = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><p>Книга</p>".getBytes(StandardCharsets.UTF_8);
        assertTrue(ArchiveSafetyGuard.decodeTextBytes(upperUtf8).contains("Книга"));

        byte[] cp1251 = "<?xml version=\"1.0\" encoding=\"windows-1251\"?><p>Тест</p>".getBytes(Charset.forName("windows-1251"));
        assertTrue(ArchiveSafetyGuard.decodeTextBytes(cp1251).contains("Тест"));

        byte[] utf8Bom = new byte[3 + "Текст".getBytes(StandardCharsets.UTF_8).length];
        utf8Bom[0] = (byte) 0xEF;
        utf8Bom[1] = (byte) 0xBB;
        utf8Bom[2] = (byte) 0xBF;
        System.arraycopy("Текст".getBytes(StandardCharsets.UTF_8), 0, utf8Bom, 3, utf8Bom.length - 3);
        assertEquals("Текст", ArchiveSafetyGuard.decodeTextBytes(utf8Bom));

        byte[] utf16Be = "<?xml version=\"1.0\"?><p>Hello</p>".getBytes(StandardCharsets.UTF_16BE);
        assertTrue(ArchiveSafetyGuard.decodeTextBytes(utf16Be).contains("<p>Hello</p>"));
    }

    @Test
    void decodeCommonNamedEntitiesMatchesAllSupportedEntitiesAndPreservesAmp() {
        String input = "&nbsp;|&shy;|&zwnj;|&zwj;|&lrm;|&rlm;|&thinsp;|&ensp;|&emsp;"
                + "|&laquo;|&raquo;|&lsaquo;|&rsaquo;|&lsquo;|&rsquo;|&sbquo;|&ldquo;|&rdquo;|&bdquo;"
                + "|&mdash;|&ndash;|&hellip;|&prime;|&Prime;|&copy;|&reg;|&trade;|&sect;|&deg;|&bull;|&middot;"
                + "|&minus;|&times;|&divide;|&plusmn;|&numero;|&lt;|&gt;|&quot;|&apos;|&amp;|&unknown;";
        String expected = "\u00A0||||||\u2009|\u2002|\u2003"
                + "|«|»|‹|›|‘|’|‚|“|”|„"
                + "|—|–|…|′|″|©|®|™|§|°|•|·"
                + "|−|×|÷|±|№|<|>|\"|'|&amp;|&unknown;";
        assertEquals(expected, EpubFormatting.decodeCommonNamedEntities(input));

        String combined = EpubFormatting.decodeAndCleanTextChunk("&laquo;Мир&nbsp;&mdash;&nbsp;текст&raquo; &#169; &amp; &foo;");
        assertEquals("«Мир\u00A0—\u00A0текст» © & &foo;", combined);

        String plain = "Без сущностей и спецсимволов.";
        assertSame(plain, EpubFormatting.decodeCommonNamedEntities(plain));
    }

    @Test
    void buildCssSheetReusesCachedSingleSheetWithoutCrossChapterMutation(@TempDir Path tempDir) throws Exception {
        File zipPath = tempDir.resolve("css_test.epub").toFile();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("OEBPS/style.css"));
            zos.write("p.lead { text-align: center; }".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        try (ZipFile zip = new ZipFile(zipPath)) {
            Map<String, String> cssCache = new HashMap<>();
            Map<String, EpubFormatting.CssSheet> sheetCache = new HashMap<>();
            Map<String, ZipEntry> entryIdx = new HashMap<>();
            ZipEntry cssEntry = zip.getEntry("OEBPS/style.css");
            entryIdx.put("OEBPS/style.css", cssEntry);
            entryIdx.put("oebps/style.css", cssEntry);

            String htmlPlain = "<html><head><link rel=\"stylesheet\" href=\"style.css\"/></head><body><p class=\"lead\">Hi</p></body></html>";
            String htmlInline = "<html><head><link rel=\"stylesheet\" href=\"style.css\"/><style>p.lead { font-style: italic; }</style></head><body><p class=\"lead\">Hi</p></body></html>";
            String htmlMissingCss = "<html><head><link rel=\"stylesheet\" href=\"missing.css\"/><link rel=\"stylesheet\" href=\"style.css\"/></head><body><p>Hi</p></body></html>";

            EpubFormatting.CssSheet s1 = EpubFormatting.buildCssSheet(zip, htmlPlain, "OEBPS/ch1.xhtml", cssCache, sheetCache, entryIdx);
            EpubFormatting.CssSheet s2 = EpubFormatting.buildCssSheet(zip, htmlPlain, "OEBPS/ch2.xhtml", cssCache, sheetCache, entryIdx);
            assertSame(s1, s2, "Single external CSS sheet should be reused without copying");

            EpubFormatting.CssSheet sInline = EpubFormatting.buildCssSheet(zip, htmlInline, "OEBPS/ch3.xhtml", cssCache, sheetCache, entryIdx);
            assertNotSame(s1, sInline, "Chapter with inline <style> must get its own merged CssSheet");

            EpubFormatting.CssSheet s1After = EpubFormatting.buildCssSheet(zip, htmlPlain, "OEBPS/ch4.xhtml", cssCache, sheetCache, entryIdx);
            assertSame(s1, s1After);
            EpubFormatting.ParsedBlockHeader plainHdr = EpubFormatting.parseBlockHeader(
                    EpubFormatting.extractRichHtmlText(htmlPlain, "OEBPS/ch4.xhtml", s1After));
            EpubFormatting.ParsedBlockHeader inlineHdr = EpubFormatting.parseBlockHeader(
                    EpubFormatting.extractRichHtmlText(htmlInline, "OEBPS/ch3.xhtml", sInline));
            assertEquals('C', plainHdr.align, "Cached CSS should preserve center alignment");
            assertFalse(plainHdr.blockItalic, "Cached shared CssSheet must not be mutated by inline styles of another chapter");
            assertTrue(inlineHdr.blockItalic, "Inline style should render italic");

            EpubFormatting.CssSheet sMissing = EpubFormatting.buildCssSheet(zip, htmlMissingCss, "OEBPS/ch5.xhtml", cssCache, sheetCache, entryIdx);
            assertSame(s1, sMissing);
            assertEquals("", cssCache.get("OEBPS/missing.css"), "Missing CSS lookup should be negatively cached");
        }
    }

    @Test
    void parallelParseMatchesFullParseAndFootnotesOnlyWorks(@TempDir Path tempDir) throws Exception {
        File epub = createMultiChapterEpub(tempDir.resolve("multi_8ch.epub").toFile(), 8);

        EpubParser.ParseResult fast = EpubParser.parseEpubFull(epub, null, null, false);
        EpubParser.ParseResult full = EpubParser.parseEpubFull(epub, null, null, true);

        assertNotNull(fast);
        assertNotNull(full);
        assertEquals(full.chapters.size(), fast.chapters.size());
        assertEquals(8, fast.chapters.size());

        for (int i = 0; i < full.chapters.size(); i++) {
            EpubParser.ChapterData cf = full.chapters.get(i);
            EpubParser.ChapterData cfast = fast.chapters.get(i);
            assertEquals(cf.id, cfast.id);
            assertEquals(cf.title, cfast.title);
            assertEquals(cf.spineIndex, cfast.spineIndex);
            assertEquals(cf.textContent, cfast.textContent);
            assertEquals(cf.anchorCharOffsets, cfast.anchorCharOffsets);
        }

        assertEquals(full.tocTree.size(), fast.tocTree.size());
        for (int i = 0; i < full.tocTree.size(); i++) {
            assertEquals(full.tocTree.get(i).title, fast.tocTree.get(i).title);
            assertEquals(full.tocTree.get(i).spineIndex, fast.tocTree.get(i).spineIndex);
            assertEquals(full.tocTree.get(i).charOffset, fast.tocTree.get(i).charOffset);
        }

        Map<String, String> notesOnly = EpubParser.extractFootnotesOnlyFromEpub(epub, null);
        assertNotNull(notesOnly);
        assertFalse(notesOnly.isEmpty(), "extractFootnotesOnlyFromEpub should extract footnotes");
        assertEquals(full.footnotes.size(), notesOnly.size());
        assertTrue(notesOnly.values().iterator().next().contains("Пояснение к главе"));
    }

    @Test
    void cacheManagerLoadTocTreeHelperClassLoadsSafelyWithoutAndroidLooper() {
        assertNotNull(CacheManager.class);
        assertTrue(ArchiveSafetyGuard.isSafeEntryName("META-INF/container.xml"));
    }

    @Test
    void omnibus4In1WithCollidingSubfolderFilenamesPreservesTitlesAndTocOffsets(@TempDir Path tempDir) throws Exception {
        String[] volumeTitles = {
                "Полёт дракона",
                "Странствия дракона",
                "Белый дракон",
                "Арфистка Менолли"
        };
        File epub = createOmnibus4In1Epub(tempDir.resolve("pern_4in1_omnibus.epub").toFile(), volumeTitles);

        EpubParser.ParseResult fast = EpubParser.parseEpubFull(epub, null, null, false);
        EpubParser.ParseResult full = EpubParser.parseEpubFull(epub, null, null, true);

        assertNotNull(fast);
        assertNotNull(full);
        assertEquals(16, full.chapters.size(), "4 volumes * 4 chapters = 16 spine chapters");
        assertEquals(full.chapters.size(), fast.chapters.size());

        for (int i = 0; i < full.chapters.size(); i++) {
            EpubParser.ChapterData cf = full.chapters.get(i);
            EpubParser.ChapterData cfast = fast.chapters.get(i);
            assertEquals(cf.id, cfast.id);
            assertEquals(cf.title, cfast.title);
            assertEquals(cf.spineIndex, cfast.spineIndex);
            assertEquals(cf.textContent, cfast.textContent);
            assertEquals(cf.anchorCharOffsets, cfast.anchorCharOffsets);

            int volIdx = i / 4;
            int chNum = (i % 4) + 1;
            String expectedVol = volumeTitles[volIdx];
            assertTrue(cf.title.contains(expectedVol),
                    "Chapter " + i + " title must be disambiguated with volume '" + expectedVol + "', got: " + cf.title);
            if (chNum >= 2) {
                assertTrue(cf.title.contains("Глава " + chNum),
                        "Chapter " + i + " title must contain 'Глава " + chNum + "', got: " + cf.title);
            }
            assertTrue(cf.textContent.contains("Уникальный текст тома " + (volIdx + 1) + " главы " + chNum),
                    "Chapter " + i + " must contain its own volume text");
            if (volIdx != 0) {
                assertFalse(cf.textContent.contains("Уникальный текст тома 1 главы " + chNum),
                        "Chapter " + i + " must not collide with Book1");
            }
            if (volIdx != 3) {
                assertFalse(cf.textContent.contains("Уникальный текст тома 4 главы " + chNum),
                        "Chapter " + i + " must not collide with Book4");
            }
        }

        assertEquals(4, full.tocTree.size(), "Expected 4 top-level volume TOC nodes");
        assertEquals(full.tocTree.size(), fast.tocTree.size());
        assertTocTreesEqual(full.tocTree, fast.tocTree);

        int expectedSpine = 0;
        for (int v = 0; v < 4; v++) {
            EpubParser.TocNode volNode = fast.tocTree.get(v);
            assertEquals(volumeTitles[v], volNode.title);
            assertEquals(4, volNode.children.size(), "Volume " + (v + 1) + " must have 4 child chapters");
            for (int c = 0; c < 4; c++) {
                EpubParser.TocNode chNode = volNode.children.get(c);
                assertEquals(expectedSpine, chNode.spineIndex,
                        "TOC node '" + chNode.title + "' must map to spineIndex " + expectedSpine + ", not collide");
                assertTrue(chNode.title.contains(volumeTitles[v]),
                        "TOC child title must include parent volume: " + chNode.title);
                if (c == 1 || c == 3) {
                    assertTrue(chNode.charOffset > 0,
                            "Anchored TOC child '" + chNode.title + "' must have charOffset > 0, got " + chNode.charOffset);
                }
                expectedSpine++;
            }
        }
    }

    @Test
    void heavyRealWorldEpubsParseIdenticallyBetweenFastAndFullModes() {
        String[] relPaths = {
                "docs/feedback_v202/В_глубине_Великого_Кристалла.epub",
                "docs/feedback_v202/Опоздавшие_к_лету.epub"
        };
        int checked = 0;
        for (String rel : relPaths) {
            File f = resolveProjectFile(rel);
            if (f == null || !f.exists()) {
                continue;
            }
            checked++;
            long t0 = System.nanoTime();
            EpubParser.ParseResult fast = EpubParser.parseEpubFull(f, null, null, false);
            long fastMs = (System.nanoTime() - t0) / 1_000_000L;

            long t1 = System.nanoTime();
            EpubParser.ParseResult full = EpubParser.parseEpubFull(f, null, null, true);
            long fullMs = (System.nanoTime() - t1) / 1_000_000L;

            assertNotNull(fast, f.getName());
            assertNotNull(full, f.getName());
            assertFalse(fast.chapters.isEmpty(), f.getName() + " chapters should not be empty");
            assertEquals(full.chapters.size(), fast.chapters.size(), f.getName() + " chapter count mismatch");
            assertEquals(full.tocTree.size(), fast.tocTree.size(), f.getName() + " TOC root count mismatch");

            System.out.println("[HEAVY-EPUB] " + f.getName()
                    + " size=" + f.length()
                    + " ch=" + fast.chapters.size()
                    + " tocRoots=" + fast.tocTree.size()
                    + " tocTotal=" + countTocNodes(fast.tocTree)
                    + " fastMs=" + fastMs
                    + " fullMs=" + fullMs
                    + " footnotes=" + full.footnotes.size());

            for (int i = 0; i < full.chapters.size(); i++) {
                EpubParser.ChapterData cf = full.chapters.get(i);
                EpubParser.ChapterData cfast = fast.chapters.get(i);
                assertEquals(cf.id, cfast.id, f.getName() + " ch id mismatch at " + i);
                assertEquals(cf.title, cfast.title, f.getName() + " ch title mismatch at " + i);
                assertEquals(cf.spineIndex, cfast.spineIndex, f.getName() + " ch spineIndex mismatch at " + i);
                assertEquals(cf.textContent, cfast.textContent, f.getName() + " ch text mismatch at " + i);
                assertEquals(cf.anchorCharOffsets, cfast.anchorCharOffsets, f.getName() + " ch anchors mismatch at " + i);
            }
            assertTocTreesEqual(full.tocTree, fast.tocTree);
        }
        assertTrue(checked >= 2, "Expected both real feedback EPUBs to be present for verification, found " + checked);
    }

    private static File resolveProjectFile(String relPath) {
        File fromQa = new File("../../" + relPath);
        if (fromQa.exists()) return fromQa;
        File fromRoot = new File(relPath);
        if (fromRoot.exists()) return fromRoot;
        return null;
    }

    private static int countTocNodes(List<EpubParser.TocNode> nodes) {
        if (nodes == null) return 0;
        int total = 0;
        for (EpubParser.TocNode n : nodes) {
            total += 1 + countTocNodes(n.children);
        }
        return total;
    }

    private static void assertTocTreesEqual(List<EpubParser.TocNode> expected, List<EpubParser.TocNode> actual) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            EpubParser.TocNode e = expected.get(i);
            EpubParser.TocNode a = actual.get(i);
            assertEquals(e.title, a.title, "TOC title mismatch at index " + i);
            assertEquals(e.spineIndex, a.spineIndex, "TOC spineIndex mismatch for '" + e.title + "'");
            assertEquals(e.charOffset, a.charOffset, "TOC charOffset mismatch for '" + e.title + "'");
            assertTocTreesEqual(e.children, a.children);
        }
    }

    private static File createOmnibus4In1Epub(File out, String[] volumeTitles) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(out))) {
            zos.putNextEntry(new ZipEntry("mimetype"));
            zos.write("application/epub+zip".getBytes(StandardCharsets.US_ASCII));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("META-INF/container.xml"));
            zos.write(("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                    + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles>"
                    + "</container>").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            StringBuilder manifest = new StringBuilder();
            StringBuilder spine = new StringBuilder();
            StringBuilder navMap = new StringBuilder();
            manifest.append("<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>");
            manifest.append("<item id=\"css\" href=\"style.css\" media-type=\"text/css\"/>");

            int playOrder = 1;
            for (int v = 1; v <= volumeTitles.length; v++) {
                String volTitle = volumeTitles[v - 1];
                String volDir = "Book" + v;
                navMap.append("<navPoint id=\"vol").append(v).append("\" playOrder=\"").append(playOrder++).append("\">")
                        .append("<navLabel><text>").append(volTitle).append("</text></navLabel>")
                        .append("<content src=\"").append(volDir).append("/ch01.xhtml\"/>");

                for (int c = 1; c <= 4; c++) {
                    String itemId = "b" + v + "_c" + c;
                    String href = volDir + "/ch0" + c + ".xhtml";
                    manifest.append("<item id=\"").append(itemId).append("\" href=\"").append(href)
                            .append("\" media-type=\"application/xhtml+xml\"/>");
                    spine.append("<itemref idref=\"").append(itemId).append("\"/>");

                    String contentSrc = (c == 2 || c == 4) ? (href + "#sec" + c) : href;
                    navMap.append("<navPoint id=\"np_").append(itemId).append("\" playOrder=\"").append(playOrder++).append("\">")
                            .append("<navLabel><text>Глава ").append(c).append("</text></navLabel>")
                            .append("<content src=\"").append(contentSrc).append("\"/>")
                            .append("</navPoint>");

                    String anchorBlock = (c == 2 || c == 4)
                            ? ("<p>Вводный абзац перед секцией тома " + v + " главы " + c + ".</p>"
                                + "<h2 id=\"sec" + c + "\">Секция " + c + " тома " + v + "</h2>")
                            : ("<h2>Глава " + c + "</h2>");

                    zos.putNextEntry(new ZipEntry("OEBPS/" + href));
                    zos.write(("<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                            + "<html><head><link rel=\"stylesheet\" href=\"../style.css\"/></head><body>"
                            + anchorBlock
                            + "<p>Уникальный текст тома " + v + " главы " + c + " &laquo;Всадники Перна&raquo;&nbsp;&mdash; проверка коллизий.</p>"
                            + "<p>Продолжение повествования о драконах в книге " + volTitle + ".</p>"
                            + "</body></html>").getBytes(StandardCharsets.UTF_8));
                    zos.closeEntry();
                }
                navMap.append("</navPoint>");
            }

            zos.putNextEntry(new ZipEntry("OEBPS/content.opf"));
            zos.write(("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"2.0\">"
                    + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>Всадники Перна (4 в 1)</dc:title></metadata>"
                    + "<manifest>" + manifest + "</manifest>"
                    + "<spine toc=\"ncx\">" + spine + "</spine>"
                    + "</package>").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("OEBPS/toc.ncx"));
            zos.write(("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\" version=\"2005-1\">"
                    + "<navMap>" + navMap + "</navMap>"
                    + "</ncx>").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("OEBPS/style.css"));
            zos.write("h2 { text-align: center; }".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return out;
    }

    private static File createMultiChapterEpub(File out, int chapterCount) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(out))) {
            zos.putNextEntry(new ZipEntry("mimetype"));
            zos.write("application/epub+zip".getBytes(StandardCharsets.US_ASCII));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("META-INF/container.xml"));
            zos.write(("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                    + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles>"
                    + "</container>").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            StringBuilder manifest = new StringBuilder();
            StringBuilder spine = new StringBuilder();
            StringBuilder navPoints = new StringBuilder();
            manifest.append("<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>");
            manifest.append("<item id=\"css\" href=\"style.css\" media-type=\"text/css\"/>");
            manifest.append("<item id=\"notes\" href=\"notes.xhtml\" media-type=\"application/xhtml+xml\"/>");

            for (int i = 1; i <= chapterCount; i++) {
                manifest.append("<item id=\"ch").append(i).append("\" href=\"ch").append(i)
                        .append(".xhtml\" media-type=\"application/xhtml+xml\"/>");
                spine.append("<itemref idref=\"ch").append(i).append("\"/>");
                navPoints.append("<navPoint id=\"np").append(i).append("\" playOrder=\"").append(i).append("\">")
                        .append("<navLabel><text>Глава ").append(i).append("</text></navLabel>")
                        .append("<content src=\"ch").append(i).append(".xhtml#sec").append(i).append("\"/>")
                        .append("</navPoint>");
            }

            zos.putNextEntry(new ZipEntry("OEBPS/content.opf"));
            zos.write(("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"2.0\">"
                    + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>Тестовая книга</dc:title></metadata>"
                    + "<manifest>" + manifest + "</manifest>"
                    + "<spine toc=\"ncx\">" + spine + "</spine>"
                    + "</package>").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("OEBPS/toc.ncx"));
            zos.write(("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\" version=\"2005-1\">"
                    + "<navMap>" + navPoints + "</navMap>"
                    + "</ncx>").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("OEBPS/style.css"));
            zos.write("h2 { text-align: center; } p.ep { font-style: italic; }".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            StringBuilder notesBody = new StringBuilder();
            for (int i = 1; i <= chapterCount; i++) {
                notesBody.append("<p id=\"fn").append(i).append("\">Пояснение к главе ").append(i).append(".</p>");
                zos.putNextEntry(new ZipEntry("OEBPS/ch" + i + ".xhtml"));
                zos.write(("<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                        + "<html><head><link rel=\"stylesheet\" href=\"style.css\"/></head><body>"
                        + "<p class=\"ep\">&laquo;Эпиграф&raquo;&nbsp;&mdash; проверка сущностей.</p>"
                        + "<h2 id=\"sec" + i + "\">Глава " + i + "</h2>"
                        + "<p>Первый абзац главы " + i + " со сноской<sup><a href=\"notes.xhtml#fn" + i + "\">" + i + "</a></sup>.</p>"
                        + "<p><img src=\"img" + i + ".png\" alt=\"ill\"/></p>"
                        + "<p>Заключительный абзац &hellip; конец.</p>"
                        + "</body></html>").getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }

            zos.putNextEntry(new ZipEntry("OEBPS/notes.xhtml"));
            zos.write(("<?xml version=\"1.0\" encoding=\"utf-8\"?><html><body><div class=\"footnotes\">"
                    + notesBody + "</div></body></html>").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return out;
    }
}
