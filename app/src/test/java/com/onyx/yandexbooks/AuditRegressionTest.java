package com.onyx.yandexbooks;

import com.onyx.yandexbooks.core.api.YandexBooksApiClient;
import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.api.models.ReadingProgress;
import com.onyx.yandexbooks.core.diag.DiagSanitizer;
import com.onyx.yandexbooks.core.epub.ArchiveSafetyGuard;
import com.onyx.yandexbooks.core.epub.EpubFormatting;
import com.onyx.yandexbooks.core.epub.EpubParser;
import com.onyx.yandexbooks.core.network.ServerTimeClock;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;
import com.onyx.yandexbooks.core.storage.dao.DatabaseSchemaManager;
import com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator;
import com.onyx.yandexbooks.core.sync.ProgressOutboxController;
import com.onyx.yandexbooks.core.sync.SyncEngineFSM;
import com.onyx.yandexbooks.core.sync.SyncOrchestrator;
import com.onyx.yandexbooks.core.ui.CoverLoader;
import com.onyx.yandexbooks.core.typography.TextPaginator;
import com.onyx.yandexbooks.core.typography.TypographyConfig;
import com.onyx.yandexbooks.core.update.AppUpdateManager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Регрессионные автотесты на все критические дефекты, устраненные в ходе аудита v2.1.0.
 */
class AuditRegressionTest {

    private static final class FixedWidthMeasurer extends TextPaginator.StyleMeasurer {
        private int activeStyle = TextPaginator.STYLE_NORMAL;
        private float activeScale = 1.0f;

        @Override
        protected void prepare(int style, float fontScale) {
            this.activeStyle = style;
            this.activeScale = fontScale;
        }

        @Override
        protected float getBaseFontHeight() {
            return 22f;
        }

        @Override
        public float measureWidth(String text) {
            if (text == null || text.isEmpty()) return 0f;
            float charW = ((activeStyle & TextPaginator.STYLE_BOLD) != 0 ? 11.5f : 10f) * activeScale;
            if ((activeStyle & TextPaginator.STYLE_ITALIC) != 0) {
                charW *= 1.05f;
            }
            return text.length() * charW;
        }
    }

    private static void addZipEntry(ZipOutputStream zos, String name, byte[] data) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    private static File buildMinimalEpub(Path dir, String fileName, boolean includeNav, boolean withDrm,
                                         boolean fontObfuscationOnly, boolean useRightsXml) throws Exception {
        File out = dir.resolve(fileName).toFile();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(out))) {
            addZipEntry(zos, "mimetype", "application/epub+zip".getBytes(StandardCharsets.US_ASCII));
            addZipEntry(zos, "META-INF/container.xml",
                    ("<?xml version=\"1.0\"?><container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                            + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles>"
                            + "</container>").getBytes(StandardCharsets.UTF_8));
            String navItem = includeNav
                    ? "<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>"
                    : "";
            String opf = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\">"
                    + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>Test</dc:title></metadata>"
                    + "<manifest>"
                    + navItem
                    + "<item id=\"c1\" href=\"ch1.xhtml\" media-type=\"application/xhtml+xml\"/>"
                    + "<item id=\"c2\" href=\"ch2.xhtml\" media-type=\"application/xhtml+xml\"/>"
                    + "</manifest>"
                    + "<spine><itemref idref=\"c1\"/><itemref idref=\"c2\"/></spine>"
                    + "</package>";
            addZipEntry(zos, "OEBPS/content.opf", opf.getBytes(StandardCharsets.UTF_8));

            if (includeNav) {
                String nav = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                        + "<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\">"
                        + "<body><nav epub:type=\"toc\"><ol>"
                        + "<li><span>Часть Первая</span><ol>"
                        + "<li><a href=\"ch1.xhtml\"><span>Глава 1</span></a><nav><ol><li><a href=\"ch2.xhtml\">Внутренняя</a></li></ol></nav></li>"
                        + "<li><a href=\"ch2.xhtml\"><span>Глава 2</span></a></li>"
                        + "</ol></li></ol></nav></body></html>";
                addZipEntry(zos, "OEBPS/nav.xhtml", nav.getBytes(StandardCharsets.UTF_8));
            }

            addZipEntry(zos, "OEBPS/ch1.xhtml",
                    "<html><body><h1>Глава 1</h1><p>Текст первой главы.</p></body></html>".getBytes(StandardCharsets.UTF_8));
            addZipEntry(zos, "OEBPS/ch2.xhtml",
                    "<html><body><h1>Глава 2</h1><p>Текст второй главы.</p></body></html>".getBytes(StandardCharsets.UTF_8));

            if (useRightsXml) {
                addZipEntry(zos, "META-INF/rights.xml", "<rights/>".getBytes(StandardCharsets.UTF_8));
            }
            if (withDrm) {
                String algo = fontObfuscationOnly
                        ? "http://ns.adobe.com/pdf/enc#RC"
                        : "http://www.w3.org/2001/04/xmlenc#aes128-cbc";
                String encXml = "<encryption xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\" "
                        + "xmlns:enc=\"http://www.w3.org/2001/04/xmlenc#\">"
                        + "<enc:EncryptedData><enc:EncryptionMethod Algorithm=\"" + algo + "\"/>"
                        + "<enc:CipherData><enc:CipherReference URI=\"OEBPS/ch1.xhtml\"/></enc:CipherData></enc:EncryptedData>"
                        + "</encryption>";
                addZipEntry(zos, "META-INF/encryption.xml", encXml.getBytes(StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    @Test
    void paginatorNeverLeavesSingleLetterOrPunctuationWrappedFragment() {
        TextPaginator paginator = new TextPaginator();
        FixedWidthMeasurer measurer = new FixedWidthMeasurer();
        TypographyConfig cfg = new TypographyConfig();
        cfg.setHyphenationEnabled(false);
        cfg.setPaddingLeftPx(10);
        cfg.setPaddingRightPx(10);
        cfg.setPaddingTopPx(10);
        cfg.setPaddingBottomPx(10);
        cfg.setHeaderReservedHeightPx(10);
        cfg.setFooterReservedHeightPx(10);

        String sample = "огромноедлиннющееслово. «сверхдлиннющееслово» синхрофазотрон.";
        // Узкий экран заставляет canForceCharSplit переносить сверхдлинное слово посимвольно
        List<TextPaginator.Page> pages = paginator.paginateCancellable(
                sample, 130, 800, null, measurer, cfg, new AtomicLong(1L), 1L);
        assertNotNull(pages);
        assertFalse(pages.isEmpty());
        for (TextPaginator.Page page : pages) {
            for (TextPaginator.Line line : page.lines) {
                String txt = line.text != null ? line.text.trim() : "";
                if (txt.isEmpty()) continue;
                int letters = 0;
                for (int i = 0; i < txt.length(); i++) {
                    if (Character.isLetter(txt.charAt(i))) letters++;
                }
                assertTrue(letters >= 2, "Forbidden 1-letter wrapped fragment on line: '" + txt + "'");
            }
        }
    }

    @Test
    void tableCellsAndHtmlEntitiesAndListWrappersRenderCleanly() {
        String html = "<html><body>"
                + "<!-- <img src=\"hidden_comment.png\"/> <p>Скрытый комментарий</p> -->"
                + "<p style=\"margin: 0 2em\">Просто отступ</p>"
                + "<blockquote>Настоящая цитата</blockquote>"
                + "<table><caption>Таблица 1</caption>"
                + "<tr><th>Колонка А</th><th>Колонка Б</th></tr>"
                + "<tr><td>Значение 1</td><td>Значение 2</td></tr></table>"
                + "<ul><li><div><p>Вложенный&shy;пункт &ldquo;текст&rdquo; &copy;&thinsp;&mdash;&amp;shy;</p></div></li></ul>"
                + "<p><a href=\"notes.xhtml#n1\">Первая<br/>Вторая</a></p>"
                + "</body></html>";

        String rich = EpubFormatting.extractRichHtmlText(html, "OEBPS/ch1.xhtml", null);
        String clean = EpubFormatting.stripFormattingTokens(rich);

        assertFalse(clean.contains("hidden_comment.png"), "HTML comments must be stripped before image extraction");
        assertFalse(clean.contains("Скрытый комментарий"));
        assertFalse(clean.contains("Колонка АКолонка Б"), "Table headers must stay separated");
        assertFalse(clean.contains("Значение 1Значение 2"), "Table cells must stay separated");
        assertTrue(clean.contains("Таблица 1"));
        assertTrue(clean.contains("Вложенныйпункт"), "&shy; must be removed cleanly");
        assertTrue(clean.contains("&shy;"), "&amp;shy; must not be double-unescaped");
        assertTrue(clean.contains("“текст”"), "Curly quotes must decode");
        assertTrue(clean.contains("©"), "Copyright symbol must decode");
        assertTrue(clean.contains("• Вложенныйпункт"), "<li><div><p> must preserve bullet on first child line");
        assertFalse(rich.contains(":Q\uE002Просто отступ"), "margin: 0 2em must not create false quote role Q");
        assertTrue(rich.contains(":Q"), "blockquote must retain quote role Q");

        int linkCount = 0;
        int pos = 0;
        while ((pos = rich.indexOf(EpubFormatting.LINK_START, pos)) >= 0) {
            linkCount++;
            pos++;
        }
        assertEquals(2, linkCount, "Multi-line link across <br/> must keep activeLinkTarget on both lines");
    }

    @Test
    void epubNavTreeDrmDetectionAndBomlessUtf16Fb2Work(@TempDir Path tempDir) throws Exception {
        File navEpub = buildMinimalEpub(tempDir, "nav_nested.epub", true, false, false, false);
        EpubParser.ParseResult res = EpubParser.parseEpubFull(navEpub);
        assertNotNull(res);
        assertFalse(res.drmProtected);
        assertFalse(res.tocTree.isEmpty(), "Nested <nav> with <li><span> header + <a><span> must parse");
        EpubParser.TocNode section = res.tocTree.get(0);
        assertEquals("Часть Первая", section.title);
        assertFalse(section.children.isEmpty());
        assertEquals("Часть Первая • Глава 1", section.children.get(0).title);
        assertFalse(section.children.get(0).children.isEmpty(), "Inner <nav> inside <li> must be parsed");
        assertEquals("Внутренняя", section.children.get(0).children.get(0).title);

        File drmAes = buildMinimalEpub(tempDir, "drm_aes.epub", false, true, false, false);
        EpubParser.ParseResult drmRes = EpubParser.parseEpubFull(drmAes);
        assertTrue(drmRes.drmProtected, "AES encrypted content must be detected as DRM");
        assertNotNull(drmRes.errorDetail);

        File drmRights = buildMinimalEpub(tempDir, "drm_rights.epub", false, false, false, true);
        assertTrue(EpubParser.parseEpubFull(drmRights).drmProtected, "META-INF/rights.xml must signal DRM");

        File fontOnly = buildMinimalEpub(tempDir, "fonts_only.epub", false, true, true, false);
        assertFalse(EpubParser.parseEpubFull(fontOnly).drmProtected, "Font obfuscation alone is not book DRM");

        String fb2 = "<?xml version=\"1.0\" encoding=\"utf-16\"?>"
                + "<FictionBook xmlns=\"http://www.gribuser.ru/xml/fictionbook/2.0\" "
                + "xmlns:l=\"http://www.w3.org/1999/xlink\">"
                + "<description><title-info><book-title>Сказка</book-title>"
                + "<coverpage><image l:href=\"#cov1\"/></coverpage>"
                + "</title-info></description>"
                + "<body><section><title><p>Глава 1</p></title>"
                + "<p><emphasis>Курсив</emphasis> и <strong>Жирный</strong></p>"
                + "<p><image l:href=\"#cov1\"/></p></section></body>"
                + "<binary id=\"cov1\" content-type=\"image/png\">AQIDBA==</binary>"
                + "</FictionBook>";
        byte[] bomlessUtf16Le = fb2.getBytes(Charset.forName("UTF-16LE"));
        String decoded = ArchiveSafetyGuard.decodeTextBytes(bomlessUtf16Le);
        assertTrue(decoded.contains("Сказка"), "BOM-less UTF-16LE must auto-detect cleanly");

        File fb2File = tempDir.resolve("book.fb2").toFile();
        try (FileOutputStream fos = new FileOutputStream(fb2File)) {
            fos.write(bomlessUtf16Le);
        }
        EpubParser.ParseResult fb2Res = EpubParser.parseEpubFull(fb2File);
        assertEquals("fb2_bin:cov1", fb2Res.coverImagePath);
        assertArrayEquals(new byte[]{1, 2, 3, 4}, fb2Res.fb2Binaries.get("cov1"));
        assertFalse(fb2Res.chapters.isEmpty());
        assertTrue(fb2Res.chapters.get(0).textContent.contains("[IMG:fb2_bin:cov1]"));
    }

    @Test
    void progressOutboxSavingGateSubSecondCarryCapAndClockJump() {
        ProgressOutboxController outbox = ProgressOutboxController.getInstance();
        outbox.resetForLogout();

        long t1 = outbox.acquireSavingGateToken();
        long t2 = outbox.acquireSavingGateToken();
        assertTrue(outbox.isSavingGateLocked());
        outbox.releaseSavingGate(t1);
        assertTrue(outbox.isSavingGateLocked(), "Stale SavingGate token must not release newer gate");
        outbox.releaseSavingGate(t2);
        assertFalse(outbox.isSavingGateLocked());

        // Субсекундный остаток не теряется при паузах, а срез жёстко ограничен 30 минутами
        outbox.resumeTrackingAt(1_000L);
        long first = outbox.consumeStatsAlignedTimespentMsAt(1_400L); // 400ms
        assertEquals(0L, first, "Less than 1s must yield 0 stats yet keep 400ms remainder");
        assertEquals(400L, outbox.getPendingTimespentMsAt(1_400L));

        long second = outbox.consumeStatsAlignedTimespentMsAt(2_100L); // +700ms -> 1100ms total -> 1000ms consumed, 100ms carried
        assertEquals(1_000L, second);
        assertEquals(100L, outbox.getPendingTimespentMsAt(2_100L));

        outbox.resumeTrackingAt(10_000L);
        long capped = outbox.consumeStatsAlignedTimespentMsAt(10_000L + 3_600_000L);
        assertEquals(1_800_000L, capped, "Single session slice must cap cleanly at 30 min");

        // Monotonic clock jump guard in ServerTimeClock (2h backward system clock jump offline)
        ServerTimeClock clock = ServerTimeClock.getInstance();
        clock.resetForLogout();
        clock.updateFromServerEpochMs(1_700_000_000_000L, 0L, 1_700_000_000_000L);
        long calAfterJump = clock.calibratedFromSystemMs(1_700_000_000_000L - 7_200_000L);
        assertTrue(calAfterJump >= 1_700_000_000_000L && calAfterJump <= 1_700_000_010_000L,
                "Calibrated clock must follow monotonic elapsed time across backward wall-clock jump: " + calAfterJump);

        outbox.resetForLogout();
        clock.resetForLogout();
    }

    @Test
    void syncMergeProtectsReopenAndUserBooksAndDiagnosticsSanitize(@TempDir Path tempDir) throws Exception {
        // 1. User-uploaded book must never downgrade from user_books to server catalog shelf
        Book prevUser = new Book("u1", "Lib", "A", "u1");
        prevUser.setUserBook(true);
        prevUser.setShelfType("user_books");
        Book srv = new Book("u1", "Lib", "A", "u1");
        srv.setShelfType("to_read");
        SyncEngineFSM.MergeOutcome m1 = SyncEngineFSM.resolvePushResponse3WayMerge(prevUser, prevUser, srv);
        assertEquals("user_books", m1.shelfType);

        // 2. Reopened finished book (done -> reading with 0%) must keep target shelf/percent against echo done
        Book prevReopen = new Book("b2", "Title", "A", "b2");
        prevReopen.setShelfType("reading");
        prevReopen.setPercent(0.0);
        Book echoDone = new Book("b2", "Title", "A", "b2");
        echoDone.setShelfType("done");
        echoDone.setPercent(100.0);
        SyncEngineFSM.MergeOutcome m2 = SyncEngineFSM.resolvePushResponse3WayMerge(prevReopen, prevReopen, echoDone);
        assertEquals("reading", m2.shelfType);
        assertFalse(m2.applyPercent);

        // 3. DiagSanitizer preserves Java method references Foo::add while redacting tokens/UID/cached_books
        String raw = "Method Foo::add failed at /data/data/com.onyx.yandexbooks/files/cached_books/abc/ch1.txt "
                + "{\"auth_token\":\"tok_x\",\"uid\":987654321} ipv6=2001:db8::1";
        String safe = DiagSanitizer.sanitize(raw);
        assertTrue(safe.contains("Foo::add"), "Method reference :: must not be corrupted as IPv6: " + safe);
        assertFalse(safe.contains("tok_x"));
        assertFalse(safe.contains("987654321"));
        assertFalse(safe.contains("ch1.txt"));
        assertTrue(safe.contains("<IPv6>"));

        // 4. Zero-byte free storage must fail OTA check (never bypass via -1L fallback)
        assertFalse(AppUpdateManager.hasSufficientStorageBytes(0L, 10_000_000L));
        assertTrue(ReadingStatsCalculator.clampDurationMs(2_400_000L) <= 1_800_000L);
        assertTrue(DatabaseSchemaManager.COLUMN_MIGRATIONS.size() >= 30);
        assertTrue(DatabaseSchemaManager.CHAPTERS_COMPOSITE_DDL.contains("PRIMARY KEY (book_uuid, chapter_index)"));

        // 5. Empty local DB must never overwrite existing non-empty public backup file,
        // yet refreshing an already-empty backup (books_count=0) must remain allowed.
        File backupDir = tempDir.resolve("bk_dir").toFile();
        assertTrue(backupDir.mkdirs());
        File existingBackup = new File(backupDir, "yandex_books.db");
        try (FileOutputStream bfos = new FileOutputStream(existingBackup)) {
            bfos.write(new byte[64]);
        }
        assertTrue(DatabaseHelper.shouldSkipEmptyDbBackupOverwrite(0, existingBackup));
        assertFalse(DatabaseHelper.shouldSkipEmptyDbBackupOverwrite(3, existingBackup));

        File metaFile = new File(backupDir, "backup_meta.json");
        try (FileOutputStream mfos = new FileOutputStream(metaFile)) {
            mfos.write("{\"books_count\":0,\"quotes_count\":0}".getBytes(StandardCharsets.UTF_8));
        }
        assertFalse(DatabaseHelper.shouldSkipEmptyDbBackupOverwrite(0, existingBackup));

        try (FileOutputStream mfos = new FileOutputStream(metaFile)) {
            mfos.write("{\"books_count\":5,\"quotes_count\":0}".getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(DatabaseHelper.shouldSkipEmptyDbBackupOverwrite(0, existingBackup));
    }

    @Test
    void livePairedReconcileAndExactPagePreservationRulesHold() {
        // 1. Stale local shelf mismatch at equal changes_count (done locally vs reading on server) must reconcile
        assertTrue(DatabaseHelper.hasRemoteShelfMismatchRequiringReconcile("done", "reading"));
        assertTrue(DatabaseHelper.hasRemoteShelfMismatchRequiringReconcile("to_read", "reading"));
        assertFalse(DatabaseHelper.hasRemoteShelfMismatchRequiringReconcile("reading", "reading"));
        // Uploaded local user books are never reconciled to server shelf
        assertFalse(DatabaseHelper.hasRemoteShelfMismatchRequiringReconcile("user_books", "reading"));

        // 2. REST card sync touching the same paragraph (±1) must preserve sub-paragraph pageIndex instead of wiping to 0
        ReadingProgress local = new ReadingProgress("b1", 15.27, 2, 10, 42, 10_000L);
        assertTrue(DatabaseHelper.shouldPreserveLocalExactPage(local, 2, 10, "reading"));
        assertTrue(DatabaseHelper.shouldPreserveLocalExactPage(local, 2, 11, "reading"));
        assertFalse(DatabaseHelper.shouldPreserveLocalExactPage(local, 2, 14, "reading"));
        assertFalse(DatabaseHelper.shouldPreserveLocalExactPage(local, 3, 10, "reading"));
        assertFalse(DatabaseHelper.shouldPreserveLocalExactPage(local, 2, 10, "done"));

        // 3. Remote card deletion: cursor shrinkage OR /profile/counters mismatch upgrades to FULL_SYNC
        assertTrue(SyncOrchestrator.shouldUpgradeActionToFullSync(
                SyncEngineFSM.DeltaAction.INCREMENTAL_SYNC, 19783L, 19770L, "", ""));
        assertFalse(SyncOrchestrator.shouldUpgradeActionToFullSync(
                SyncEngineFSM.DeltaAction.INCREMENTAL_SYNC, 19770L, 19783L, "", ""));
        assertTrue(SyncOrchestrator.shouldUpgradeActionToFullSync(
                SyncEngineFSM.DeltaAction.NOOP, 19770L, 19770L, "25|9|12|4|21|1|0|0|0", "24|8|12|4|20|1|0|0|0"));
        assertFalse(SyncOrchestrator.shouldUpgradeActionToFullSync(
                SyncEngineFSM.DeltaAction.NOOP, 19770L, 19770L, "24|8|12|4|20|1|0|0|0", "24|8|12|4|20|1|0|0|0"));
        assertFalse(SyncOrchestrator.shouldUpgradeActionToFullSync(
                SyncEngineFSM.DeltaAction.NOOP, 19770L, 19770L, "24|8|12|4|20|1|0|0|0", null));
    }

    @Test
    void audioCardMappingAndReconcileSchemaUpgradeRulesHold() throws Exception {
        // 1. Official AudioCardModel state mapping ("listening" -> "reading")
        assertEquals("reading", YandexBooksApiClient.mapAudioCardStateToShelf("listening"));
        assertEquals("reading", YandexBooksApiClient.mapAudioCardStateToShelf("LISTENING"));
        assertEquals("reading", YandexBooksApiClient.mapAudioCardStateToShelf("reading"));
        assertEquals("reading", YandexBooksApiClient.mapAudioCardStateToShelf("in_progress"));
        assertEquals("done", YandexBooksApiClient.mapAudioCardStateToShelf("finished"));
        assertEquals("done", YandexBooksApiClient.mapAudioCardStateToShelf("completed"));
        assertEquals("to_read", YandexBooksApiClient.mapAudioCardStateToShelf("pending"));
        assertEquals("to_read", YandexBooksApiClient.mapAudioCardStateToShelf(null));

        // 2. Audio progress percent normalization
        assertEquals(37.0, YandexBooksApiClient.extractAudioCardProgressPercent(
                new org.json.JSONObject("{\"progress\":37}"), "reading"), 0.01);
        assertEquals(25.0, YandexBooksApiClient.extractAudioCardProgressPercent(
                new org.json.JSONObject("{\"progress\":0.25}"), "reading"), 0.01);
        assertEquals(100.0, YandexBooksApiClient.extractAudioCardProgressPercent(
                new org.json.JSONObject("{\"progress\":1}"), "done"), 0.01);
        assertEquals(1.0, YandexBooksApiClient.extractAudioCardProgressPercent(
                new org.json.JSONObject("{\"progress\":1}"), "reading"), 0.01);
        assertEquals(0.0, YandexBooksApiClient.extractAudioCardProgressPercent(
                new org.json.JSONObject("{}"), "reading"), 0.01);

        // 3. Linked audio shelf resolution rules
        Book pendingZero = new Book("b1", "T", "A", "");
        pendingZero.setShelfType("to_read");
        pendingZero.setPercent(0.0);
        pendingZero.setUpdatedAtMs(5000L);
        assertEquals("reading", YandexBooksApiClient.resolveShelfWithLinkedAudio(pendingZero, true, "reading", 30.0, 4000L));

        Book pendingWithProgress = new Book("b2", "T", "A", "");
        pendingWithProgress.setShelfType("to_read");
        pendingWithProgress.setPercent(20.0);
        pendingWithProgress.setUpdatedAtMs(5000L);
        assertEquals("to_read", YandexBooksApiClient.resolveShelfWithLinkedAudio(pendingWithProgress, true, "reading", 30.0, 4000L));
        assertEquals("reading", YandexBooksApiClient.resolveShelfWithLinkedAudio(pendingWithProgress, true, "reading", 30.0, 6000L));

        Book activeReading = new Book("b3", "T", "A", "");
        activeReading.setShelfType("reading");
        assertEquals("reading", YandexBooksApiClient.resolveShelfWithLinkedAudio(activeReading, true, "to_read", 0.0, 9000L));

        Book doneBook = new Book("b4", "T", "A", "");
        doneBook.setShelfType("done");
        assertEquals("done", YandexBooksApiClient.resolveShelfWithLinkedAudio(doneBook, true, "reading", 50.0, 9000L));

        Book pendingLocal = new Book("b5", "T", "A", "");
        pendingLocal.setShelfType("to_read");
        pendingLocal.setLocalStatus("pending");
        assertEquals("to_read", YandexBooksApiClient.resolveShelfWithLinkedAudio(pendingLocal, false, "reading", 50.0, 9000L));

        // 4. One-time reconcile schema version upgrade
        assertTrue(SyncOrchestrator.needsReconcileSchemaUpgrade(null));
        assertTrue(SyncOrchestrator.needsReconcileSchemaUpgrade(""));
        assertTrue(SyncOrchestrator.needsReconcileSchemaUpgrade("1"));
        assertFalse(SyncOrchestrator.needsReconcileSchemaUpgrade(SyncOrchestrator.SYNC_RECONCILE_SCHEMA_VERSION));
    }

    @Test
    void persistentCoverCopyAtomicWritesAndReplacesWithoutCorruption(@TempDir Path tempDir) throws Exception {
        File src = tempDir.resolve("src.jpg").toFile();
        File dst = tempDir.resolve("nested/cached_books/b_1/cover.jpg").toFile();
        byte[] payload1 = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x01, 0x02};
        try (FileOutputStream fos = new FileOutputStream(src)) {
            fos.write(payload1);
        }
        assertTrue(CoverLoader.copyFileAtomic(src, dst));
        assertTrue(dst.exists());
        assertEquals(payload1.length, dst.length());

        byte[] payload2 = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x09, 0x08, 0x07};
        try (FileOutputStream fos = new FileOutputStream(src)) {
            fos.write(payload2);
        }
        assertTrue(CoverLoader.copyFileAtomic(src, dst));
        assertEquals(payload2.length, dst.length());
        assertFalse(CoverLoader.copyFileAtomic(tempDir.resolve("missing.jpg").toFile(), dst));
    }

    @Test
    void fastAtomicCacheWritesWithoutFsyncAndSixHexReportIds(@TempDir Path tempDir) throws Exception {
        File cacheTarget = tempDir.resolve("ch_0.txt").toFile();
        assertTrue(com.onyx.yandexbooks.core.storage.AtomicFileCompat.writeUtf8(cacheTarget, "Глава 1", false));
        assertEquals("Глава 1", com.onyx.yandexbooks.core.storage.AtomicFileCompat.readUtf8(cacheTarget, 1024));
        assertTrue(com.onyx.yandexbooks.core.storage.AtomicFileCompat.writeUtf8(cacheTarget, "Глава 1 обновлена", false));
        assertEquals("Глава 1 обновлена", com.onyx.yandexbooks.core.storage.AtomicFileCompat.readUtf8(cacheTarget, 1024));
        assertFalse(tempDir.resolve("ch_0.txt.bak").toFile().exists());

        String id1 = com.onyx.yandexbooks.core.diag.BugReportPayload.generateReportId();
        String id2 = com.onyx.yandexbooks.core.diag.BugReportPayload.generateReportId();
        assertTrue(id1.matches("^#RPT-[0-9A-F]{6}$"), "Expected 6-hex report ID, got: " + id1);
        assertTrue(id2.matches("^#RPT-[0-9A-F]{6}$"), "Expected 6-hex report ID, got: " + id2);
        java.util.Set<String> generated = new java.util.HashSet<>();
        for (int i = 0; i < 16; i++) {
            String next = com.onyx.yandexbooks.core.diag.BugReportPayload.generateReportId();
            assertTrue(next.matches("^#RPT-[0-9A-F]{6}$"));
            generated.add(next);
        }
        assertTrue(generated.size() >= 15, "Generated IDs must not collide trivially");
    }

    @Test
    void headingTopPageAccountsForFirstLineAscentAndPreservesHyphenatedWordContinuity() {
        TextPaginator paginator = new TextPaginator();
        FixedWidthMeasurer measurer = new FixedWidthMeasurer();
        TypographyConfig cfg = new TypographyConfig();
        cfg.setFontSizeSp(18);
        cfg.setLineSpacingMultiplier(1.0f);
        cfg.setHyphenationEnabled(true);
        cfg.setPaddingLeftPx(18);
        cfg.setPaddingRightPx(18);
        cfg.setPaddingTopPx(12);
        cfg.setPaddingBottomPx(16);
        cfg.setHeaderReservedHeightPx(26);
        cfg.setFooterReservedHeightPx(26);

        StringBuilder chapter = new StringBuilder();
        chapter.append("\uFFF21C00ДЕЙСТВИЕ ПЕРВОЕ\n");
        chapter.append("\uFFF22C00ЯВЛЕНИЕ 1\n");
        for (int i = 0; i < 24; i++) {
            chapter.append("Замечательные достоинства произведения открываются внимательному читателю постепенно.\n");
        }

        int screenW = 480;
        int screenH = 520;
        List<TextPaginator.Page> pages = paginator.paginateCancellable(
                chapter.toString(), screenW, screenH, null, measurer, cfg, null, 0L);
        assertNotNull(pages);
        assertTrue(pages.size() >= 2, "Expected multiple pages to exercise page-break + heading ascent");

        // Exact vertical parity check against ReaderCanvasView.onDraw
        float fmTop = -22f * 0.78f;
        float fmBottom = 22f * 0.22f;
        float lineHeight = 22f * cfg.getLineSpacingMultiplier();
        float screenLimitY = screenH - cfg.getPaddingBottomPx() - cfg.getFooterReservedHeightPx();

        StringBuilder reconstructed = new StringBuilder();
        for (TextPaginator.Page page : pages) {
            float currentY = cfg.getPaddingTopPx() + cfg.getHeaderReservedHeightPx() - fmTop;
            boolean isFirstRendered = true;
            for (TextPaginator.Line line : page.lines) {
                if (isFirstRendered && line.fontScale > 1.0f) {
                    currentY += (-fmTop) * (line.fontScale - 1.0f);
                }
                if (!isFirstRendered && line.extraTopPx > 0f) {
                    currentY += line.extraTopPx;
                }
                assertTrue(currentY + (fmBottom * line.fontScale) <= screenLimitY + 0.01f,
                        "Bottom line on page " + page.pageIndex + " would overflow ReaderCanvasView and be clipped");
                if (!line.text.isEmpty()) {
                    if (reconstructed.length() > 0 && !reconstructed.toString().endsWith("-")) {
                        reconstructed.append(' ');
                    } else if (reconstructed.length() > 0 && reconstructed.toString().endsWith("-")) {
                        reconstructed.setLength(reconstructed.length() - 1);
                    }
                    reconstructed.append(line.text);
                }
                currentY += (lineHeight * line.fontScale) + line.extraBottomPx;
                isFirstRendered = false;
            }
        }

        String joined = reconstructed.toString();
        int countWord = 0;
        int idx = 0;
        while ((idx = joined.indexOf("достоинства", idx)) >= 0) {
            countWord++;
            idx += "достоинства".length();
        }
        assertEquals(24, countWord, "Every word across hyphenated line/page breaks must remain intact");
    }

    @Test
    void anchoredTocNavigatesToExactHeadingPageAcrossPageBreak(@TempDir Path tmpDir) throws Exception {
        File epub = tmpDir.resolve("play_toc.epub").toFile();
        StringBuilder html = new StringBuilder();
        html.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                .append("<html xmlns=\"http://www.w3.org/1999/xhtml\"><body>")
                .append("<h2 id=\"act1\">ДЕЙСТВИЕ I</h2>")
                .append("<h3 id=\"scene_1\">Явление 1</h3>");
        for (int i = 0; i < 8; i++) {
            html.append("<p>Светает!&nbsp;&mdash; Ах! как скоро ночь минула и&nbsp;время пробежало быстро.</p>");
        }
        html.append("<a id=\"scene_2\"></a><h3>Явление&nbsp;2</h3>");
        for (int i = 0; i < 7; i++) {
            html.append("<p><i>(Отходит&nbsp;от дверей.)</i> Послушайте, пора будить господ.</p>");
        }
        // Styled paragraph anchor (non-h1..h6) starting with block formatting prefix \uFFF2
        html.append("<p id=\"scene_3\" style=\"text-align:center;\"><b>Явление&nbsp;3</b></p>");
        html.append("<p>София&nbsp;&mdash; Который час теперь в гостиной?</p>");
        html.append("</body></html>");

        String nav = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\"><body>"
                + "<nav epub:type=\"toc\"><ol><li><a href=\"act1.xhtml#act1\">ДЕЙСТВИЕ I</a><ol>"
                + "<li><a href=\"act1.xhtml#scene_1\">Явление 1</a></li>"
                + "<li><a href=\"act1.xhtml#scene_2\">Явление 2</a></li>"
                + "<li><a href=\"act1.xhtml#scene_3\">Явление 3</a></li>"
                + "</ol></li></ol></nav></body></html>";

        String opf = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\">"
                + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>Play</dc:title></metadata>"
                + "<manifest>"
                + "<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>"
                + "<item id=\"act1\" href=\"act1.xhtml\" media-type=\"application/xhtml+xml\"/>"
                + "</manifest><spine><itemref idref=\"act1\"/></spine></package>";

        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(epub))) {
            addZipEntry(zos, "mimetype", "application/epub+zip".getBytes(StandardCharsets.US_ASCII));
            addZipEntry(zos, "META-INF/container.xml",
                    ("<?xml version=\"1.0\"?><container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                            + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>").getBytes(StandardCharsets.UTF_8));
            addZipEntry(zos, "OEBPS/content.opf", opf.getBytes(StandardCharsets.UTF_8));
            addZipEntry(zos, "OEBPS/nav.xhtml", nav.getBytes(StandardCharsets.UTF_8));
            addZipEntry(zos, "OEBPS/act1.xhtml", html.toString().getBytes(StandardCharsets.UTF_8));
        }

        EpubParser.ParseResult parsed = EpubParser.parseEpubFull(epub, null, null, false);
        assertNotNull(parsed);
        assertFalse(parsed.chapters.isEmpty());
        assertEquals(1, parsed.tocTree.size());
        List<EpubParser.TocNode> scenes = parsed.tocTree.get(0).children;
        assertEquals(3, scenes.size());

        EpubParser.TocNode s2 = scenes.get(1);
        EpubParser.TocNode s3 = scenes.get(2);
        String chText = parsed.chapters.get(s3.spineIndex).textContent;
        assertTrue(s2.charOffset > 0, "Scene 2 anchor offset must be non-zero: " + s2.charOffset);
        assertTrue(s3.charOffset > s2.charOffset, "Scene 3 offset must follow Scene 2");

        TextPaginator paginator = new TextPaginator();
        FixedWidthMeasurer measurer = new FixedWidthMeasurer();
        TypographyConfig cfg = new TypographyConfig();
        cfg.setFontSizeSp(18);
        cfg.setLineSpacingMultiplier(1.1f);
        cfg.setHyphenationEnabled(false);
        cfg.setPaddingLeftPx(18);
        cfg.setPaddingRightPx(18);
        cfg.setPaddingTopPx(12);
        cfg.setPaddingBottomPx(16);
        cfg.setHeaderReservedHeightPx(26);
        cfg.setFooterReservedHeightPx(26);

        // Choose a height that forces multiple pages so scene_2/scene_3 cross page boundaries
        List<TextPaginator.Page> pages = paginator.paginateCancellable(
                chText, 480, 320, null, measurer, cfg, null, 0L);
        assertNotNull(pages);
        assertTrue(pages.size() >= 3);

        for (EpubParser.TocNode scene : new EpubParser.TocNode[]{s2, s3}) {
            int resolvedPage = -1;
            for (int i = 0; i < pages.size(); i++) {
                TextPaginator.Page p = pages.get(i);
                boolean inPage = (i == pages.size() - 1)
                        ? (scene.charOffset >= p.startCharOffset && scene.charOffset <= p.endCharOffset)
                        : (scene.charOffset >= p.startCharOffset && scene.charOffset < p.endCharOffset);
                if (inPage) {
                    resolvedPage = i;
                    break;
                }
            }
            assertTrue(resolvedPage >= 0, "Target page not found for " + scene.title);
            StringBuilder pageText = new StringBuilder();
            for (TextPaginator.Line line : pages.get(resolvedPage).lines) {
                pageText.append(line.text).append('\n');
            }
            assertTrue(pageText.toString().contains(scene.title.replace(" ", "\u00A0"))
                            || pageText.toString().contains(scene.title),
                    "TOC target '" + scene.title + "' must land on the exact page containing its heading, got page "
                            + resolvedPage + " text=[" + pageText + "]");
        }
    }

    @Test
    void extractCleanCoverUrlRejectsNullAndJsonObjectsAndFallsBack() throws Exception {
        org.json.JSONObject withNullMedium = new org.json.JSONObject(
                "{\"cover\":{\"medium\":null,\"large\":\"https://cdn.example/large.jpg\"}}");
        assertEquals("https://cdn.example/large.jpg",
                com.onyx.yandexbooks.core.api.YandexBooksApiClient.extractCleanCoverUrl(withNullMedium));

        org.json.JSONObject withRatioOnly = new org.json.JSONObject(
                "{\"cover\":{\"ratio\":0.67}}");
        assertEquals("",
                com.onyx.yandexbooks.core.api.YandexBooksApiClient.extractCleanCoverUrl(withRatioOnly));

        org.json.JSONObject withStringCover = new org.json.JSONObject(
                "{\"cover\":\"https://cdn.example/direct.jpg\"}");
        assertEquals("https://cdn.example/direct.jpg",
                com.onyx.yandexbooks.core.api.YandexBooksApiClient.extractCleanCoverUrl(withStringCover));

        org.json.JSONObject withNullString = new org.json.JSONObject(
                "{\"cover\":\"null\",\"cover_url\":\"https://cdn.example/fallback.jpg\"}");
        assertEquals("https://cdn.example/fallback.jpg",
                com.onyx.yandexbooks.core.api.YandexBooksApiClient.extractCleanCoverUrl(withNullString));
    }

    @Test
    void consumeStatsAlignedTimespentMsPreservesOverflowAboveThirtyMinutes() {
        ProgressOutboxController ctrl = ProgressOutboxController.getInstance();
        ctrl.resetBookSessionCounters();
        ctrl.resumeTrackingAt(1000L);
        long first = ctrl.consumeStatsAlignedTimespentMsAt(1000L + 2_500_450L);
        assertEquals(1_800_000L, first, "First aligned flush must cap at 30 minutes");
        assertEquals(700_450L, ctrl.getPendingTimespentMsAt(1000L + 2_500_450L),
                "Remaining time above 30 minutes must stay accumulated instead of being discarded");
        long second = ctrl.consumeStatsAlignedTimespentMsAt(1000L + 2_500_450L);
        assertEquals(700_000L, second);
        assertEquals(450L, ctrl.getPendingTimespentMsAt(1000L + 2_500_450L));
        ctrl.resetBookSessionCounters();
    }

    @Test
    void textPaginatorWhitespaceOnlyParagraphPreservesCharOffsets() {
        String wsPara = "   \t  ";
        String target = "Конец главы";
        String text = "Начало\n" + wsPara + "\n" + target;
        int expectedTargetOffset = text.indexOf(target);

        TypographyConfig cfg = new TypographyConfig();
        cfg.setFontSizeSp(16);
        cfg.setHyphenationEnabled(false);
        cfg.setPaddingLeftPx(10);
        cfg.setPaddingRightPx(10);
        cfg.setPaddingTopPx(10);
        cfg.setPaddingBottomPx(10);
        cfg.setHeaderReservedHeightPx(0);
        cfg.setFooterReservedHeightPx(0);
        FixedWidthMeasurer measurer = new FixedWidthMeasurer();

        TextPaginator paginator = new TextPaginator();
        List<TextPaginator.Page> pages = paginator.paginateCancellable(
                text, 400, 60, null, measurer, cfg, null, 0L);
        int foundStart = -1;
        for (TextPaginator.Page p : pages) {
            StringBuilder sb = new StringBuilder();
            for (TextPaginator.Line line : p.lines) {
                sb.append(line.text);
            }
            if (sb.toString().contains(target)) {
                foundStart = p.startCharOffset;
                break;
            }
        }
        assertEquals(expectedTargetOffset, foundStart,
                "Whitespace-only paragraph length must be accounted for in globalCharOffset");
    }
}
