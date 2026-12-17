import android.graphics.Bitmap;
import android.os.Looper;

import com.onyx.yandexbooks.core.api.YandexBooksApiClient;
import com.onyx.yandexbooks.core.auth.LocalAuthServer;
import com.onyx.yandexbooks.core.diag.BugReportClient;
import com.onyx.yandexbooks.core.diag.BugReportPayload;
import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.diag.DiagSanitizer;
import com.onyx.yandexbooks.core.epub.EpubFormatting;
import com.onyx.yandexbooks.core.epub.EpubParser;
import com.onyx.yandexbooks.core.typography.FontHelper;
import com.onyx.yandexbooks.core.typography.TeXHyphenator;
import com.onyx.yandexbooks.core.typography.TextPaginator;
import com.onyx.yandexbooks.core.typography.TypographyConfig;
import com.onyx.yandexbooks.core.update.AppUpdateManager;
import com.onyx.yandexbooks.ui.AboutSupportDialogs;
import com.onyx.yandexbooks.ui.AuthActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Runtime integration harness executing directly on real Android ART/Dalvik
 * inside the emulator against production compiled DEX classes.
 */
public class DeviceRuntimeHarness {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static void testLocalAuthServer() throws Exception {
        final AtomicReference<String> received = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        int port = 18889;
        LocalAuthServer server = new LocalAuthServer(port, new LocalAuthServer.ServerCallback() {
            @Override
            public void onTokenReceived(String token) {
                received.set(token);
                latch.countDown();
            }
        });
        server.start();
        try {
            Thread.sleep(250);
            // 1. Сначала получаем форму GET / и извлекаем CSRF nonce
            String pageHtml = "";
            Socket getSock = new Socket();
            try {
                getSock.connect(new InetSocketAddress("127.0.0.1", port), 3000);
                getSock.setSoTimeout(3000);
                OutputStream gos = getSock.getOutputStream();
                gos.write(("GET / HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n").getBytes("US-ASCII"));
                gos.flush();
                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                int r;
                while ((r = getSock.getInputStream().read(buf)) != -1) {
                    baos.write(buf, 0, r);
                }
                pageHtml = new String(baos.toByteArray(), "UTF-8");
            } finally {
                try { getSock.close(); } catch (Throwable ignored) {}
            }
            String nonce = "";
            java.util.regex.Matcher nm = java.util.regex.Pattern.compile("name=\"nonce\" value=\"([^\"]+)\"").matcher(pageHtml);
            check(nm.find(), "GET / must embed CSRF nonce");
            nonce = nm.group(1);

            String expectedToken = "y0_AgAAAABtestToken_206_UTF8";
            String body = "nonce=" + java.net.URLEncoder.encode(nonce, "UTF-8")
                    + "&note=" + java.net.URLEncoder.encode("проверка_UTF8", "UTF-8")
                    + "&token=" + expectedToken;
            byte[] bodyBytes = body.getBytes("UTF-8");
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress("127.0.0.1", port), 3000);
                s.setSoTimeout(3000);
                OutputStream os = s.getOutputStream();
                String req = "POST /save HTTP/1.1\r\n"
                        + "Host: 127.0.0.1:" + port + "\r\n"
                        + "Content-Type: application/x-www-form-urlencoded\r\n"
                        + "Content-Length: " + bodyBytes.length + "\r\n\r\n";
                os.write(req.getBytes("US-ASCII"));
                os.write(bodyBytes);
                os.flush();
                byte[] respBuf = new byte[256];
                int n = s.getInputStream().read(respBuf);
                String respHead = n > 0 ? new String(respBuf, 0, n, "UTF-8") : "";
                check(respHead.startsWith("HTTP/1.1 200 OK"), "Expected 200 OK from POST /save, got: " + respHead);
            } finally {
                try { s.close(); } catch (Throwable ignored) {}
            }
            check(latch.await(4, TimeUnit.SECONDS), "LocalAuthServer did not invoke callback on UTF-8 POST /save");
            check(expectedToken.equals(received.get()), "Expected token " + expectedToken + ", got: " + received.get());

            // Slow/truncated client must not hang server
            Socket bad = new Socket();
            try {
                bad.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                bad.getOutputStream().write("GET /bad HTTP/1.1\r\n".getBytes("US-ASCII"));
                bad.getOutputStream().flush();
            } finally {
                try { bad.close(); } catch (Throwable ignored) {}
            }
            System.out.println("[harness] LocalAuthServer loopback /save UTF-8 & socket cleanup: OK");
        } finally {
            server.stop();
        }
    }

    private static void testAppUpdateSemVerAndJson() throws Exception {
        check(AppUpdateManager.isVersionNewer("2.0.6", "2.0.5"), "2.0.6 > 2.0.5");
        check(AppUpdateManager.isVersionNewer("2.0.6", "2.0.6-rc.1"), "stable > rc");
        check(AppUpdateManager.isVersionNewer("2.0.6-beta.10", "2.0.6-beta.2"), "beta.10 > beta.2 numeric SemVer");
        check(AppUpdateManager.isVersionNewer("2.0.6-rc.1", "2.0.6-beta.99"), "rc.1 > beta.99");
        check(!AppUpdateManager.isVersionNewer("2.0.6-beta", "2.0.6"), "beta not newer than stable");

        JSONObject draft = new JSONObject();
        draft.put("tag_name", "v9.9.9");
        draft.put("draft", true);
        check(AppUpdateManager.parseReleaseFromJson(draft) == null, "draft release must return null");

        JSONObject rel = new JSONObject();
        rel.put("tag_name", "v2.0.6");
        rel.put("name", "v2.0.6 Release");
        rel.put("body", "• Фикс 1\n**Важно**");
        JSONArray assets = new JSONArray();
        JSONObject asset = new JSONObject();
        asset.put("name", "yandex-books-lite-v2.0.6.apk");
        asset.put("browser_download_url", "https://example.invalid/app.apk");
        asset.put("size", 5401154);
        assets.put(asset);
        rel.put("assets", assets);
        AppUpdateManager.ReleaseInfo parsed = AppUpdateManager.parseReleaseFromJson(rel);
        check(parsed != null && "2.0.6".equals(parsed.versionName) && parsed.apkSize == 5401154 && !parsed.prerelease, "parseReleaseFromJson failed");

        check(AppUpdateManager.isPrereleaseTag("v2.0.9-beta"), "v2.0.9-beta must be detected as prerelease");
        check(AppUpdateManager.isPrereleaseTag("v2.1.0-rc1"), "v2.1.0-rc1 must be detected as prerelease");
        check(!AppUpdateManager.isPrereleaseTag("v2.0.8"), "v2.0.8 must NOT be prerelease");

        JSONArray relArr = new JSONArray();
        JSONObject stableOld = new JSONObject();
        stableOld.put("tag_name", "v2.0.7");
        stableOld.put("prerelease", false);
        stableOld.put("assets", assets);
        relArr.put(stableOld);

        JSONObject stableCur = new JSONObject();
        stableCur.put("tag_name", "v2.0.8");
        stableCur.put("prerelease", false);
        stableCur.put("assets", assets);
        relArr.put(stableCur);

        JSONObject betaNew = new JSONObject();
        betaNew.put("tag_name", "v2.0.9-beta");
        betaNew.put("prerelease", true);
        betaNew.put("assets", assets);
        relArr.put(betaNew);

        JSONObject rcNoFlag = new JSONObject();
        rcNoFlag.put("tag_name", "v2.1.0-rc1");
        rcNoFlag.put("prerelease", false);
        rcNoFlag.put("assets", assets);
        relArr.put(rcNoFlag);

        AppUpdateManager.ReleaseInfo stableOnly = AppUpdateManager.selectLatestReleaseFromList(relArr, false);
        check(stableOnly != null && "v2.0.8".equals(stableOnly.tagName),
                "Stable channel must ignore pre-releases and pick v2.0.8, got: " + (stableOnly != null ? stableOnly.tagName : "null"));

        AppUpdateManager.ReleaseInfo withBeta = AppUpdateManager.selectLatestReleaseFromList(relArr, true);
        check(withBeta != null && "v2.1.0-rc1".equals(withBeta.tagName) && withBeta.prerelease,
                "Prerelease channel must pick v2.1.0-rc1, got: " + (withBeta != null ? withBeta.tagName : "null"));

        // Проверка детектора и автоочистки устаревших установочных APK (с защитой чужих файлов)
        check(AppUpdateManager.isAppInstallerArtifact("yandex-books-lite-v1.5.10.apk"), "old v1.5.10 apk must match");
        check(AppUpdateManager.isAppInstallerArtifact("yandex-books-lite-v2.0.7 (1).apk"), "browser duplicate apk must match");
        check(AppUpdateManager.isAppInstallerArtifact("yandex-books-update.apk.tmp"), "tmp update apk must match");
        check(AppUpdateManager.isAppInstallerArtifact("yandex_books_lite_v2.0.apk.part"), "part apk must match");
        check(!AppUpdateManager.isAppInstallerArtifact("alreader-3.0.apk"), "foreign apk must NOT match");
        check(!AppUpdateManager.isAppInstallerArtifact("yandex-books-lite-v2.0.8.pdf"), "pdf must NOT match");
        check(!AppUpdateManager.isAppInstallerArtifact("../yandex-books-lite-v2.0.8.apk"), "path traversal must NOT match");
        check(!AppUpdateManager.isAppInstallerArtifact(null), "null must NOT match");

        File tmpCleanupDir = new File("/data/local/tmp/harness_apk_cleanup");
        if (tmpCleanupDir.exists()) {
            File[] prev = tmpCleanupDir.listFiles();
            if (prev != null) {
                for (File pf : prev) pf.delete();
            }
        } else {
            tmpCleanupDir.mkdirs();
        }
        String[] obsoleteNames = new String[] {
                "yandex-books-lite-v1.5.10.apk",
                "yandex-books-lite-v2.0.3-beta.apk",
                "yandex-books-lite-v2.0.7 (1).apk",
                "yandex-books-update.apk.tmp"
        };
        String protectedName = "yandex-books-lite-v1.6.1-beta.apk";
        String[] foreignNames = new String[] {
                "alreader-3.0.apk",
                "book_sample.epub",
                "backup_meta.json"
        };
        byte[] dummy = new byte[128];
        for (String n : obsoleteNames) {
            FileOutputStream fos = new FileOutputStream(new File(tmpCleanupDir, n));
            fos.write(dummy);
            fos.close();
        }
        {
            FileOutputStream fos = new FileOutputStream(new File(tmpCleanupDir, protectedName));
            fos.write(dummy);
            fos.close();
        }
        for (String n : foreignNames) {
            FileOutputStream fos = new FileOutputStream(new File(tmpCleanupDir, n));
            fos.write(dummy);
            fos.close();
        }

        AppUpdateManager.ApkCleanupResult pass1 = AppUpdateManager.cleanupApksInDirectory(tmpCleanupDir, protectedName);
        check(pass1.deletedFiles == 4 && pass1.freedBytes == 512L,
                "Pass1 cleanup mismatch: deleted=" + pass1.deletedFiles + ", bytes=" + pass1.freedBytes);
        check(new File(tmpCleanupDir, protectedName).exists(), "Protected rollback APK must survive pass1");
        for (String n : foreignNames) {
            check(new File(tmpCleanupDir, n).exists(), "Foreign file must NOT be deleted: " + n);
        }

        AppUpdateManager.ApkCleanupResult pass2 = AppUpdateManager.cleanupApksInDirectory(tmpCleanupDir, null);
        check(pass2.deletedFiles == 1 && pass2.freedBytes == 128L,
                "Pass2 cleanup mismatch: deleted=" + pass2.deletedFiles + ", bytes=" + pass2.freedBytes);
        check(!new File(tmpCleanupDir, protectedName).exists(), "Unprotected APK must be deleted in pass2");
        for (String n : foreignNames) {
            check(new File(tmpCleanupDir, n).exists(), "Foreign file must survive pass2: " + n);
            new File(tmpCleanupDir, n).delete();
        }
        tmpCleanupDir.delete();

        System.out.println("[harness] AppUpdateManager SemVer 2.0.0, Pre-release filter & Obsolete APK cleanup: OK");
    }

    private static File buildTrickyEpub() throws Exception {
        File f = new File("/data/local/tmp/harness_tricky.epub");
        if (f.exists()) f.delete();

        String ch1 = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<html xmlns=\"http://www.w3.org/1999/xhtml\">\n"
                + "<head><title>Ch1</title><style>\n"
                + "@media screen and (min-width: 1px) { .nested { font-style: italic; } }\n"
                + ".emph { font-style: italic; }\n"
                + "</style></head>\n"
                + "<body>\n"
                + "  <div id=\"wrapper\">\n"
                + "    <p>Первый абзац с сущностями &amp;lt;ok&amp;gt; и &lt;br/&gt; и смайлом &#128512;.</p>\n"
                + "    <p>Второй целевой абзац внутри обёртки wrapper для DOM CFI.</p>\n"
                + "  </div>\n"
                + "  <ul><li><p>Маркированный элемент списка</p></li></ul>\n"
                + "  <div id=\"local_sec\"><p>Содержимое локального якоря найдено успешно.</p></div>\n"
                + "</body></html>";

        String opf = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"2.0\" unique-identifier=\"uid\">\n"
                + "  <metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">\n"
                + "    <dc:title>Harness Book</dc:title><dc:creator>Tester</dc:creator>\n"
                + "  </metadata>\n"
                + "  <manifest>\n"
                + "    <item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>\n"
                + "    <item href=\"ch1.xhtml\" id=\"item_ch1\" media-type=\"application/xhtml+xml\"/>\n"
                + "  </manifest>\n"
                + "  <spine toc=\"ncx\"><itemref idref=\"item_ch1\"/></spine>\n"
                + "</package>";

        String ncx = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\" version=\"2005-1\">\n"
                + "  <navMap><navPoint id=\"n1\" playOrder=\"1\"><navLabel><text>Глава 1</text></navLabel><content src=\"ch1.xhtml\"/></navPoint></navMap>\n"
                + "</ncx>";

        String container = "<?xml version=\"1.0\"?><container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>";

        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(f));
        try {
            Charset utf8 = Charset.forName("UTF-8");
            zos.putNextEntry(new ZipEntry("mimetype"));
            zos.write("application/epub+zip".getBytes("US-ASCII"));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("META-INF/container.xml"));
            zos.write(container.getBytes(utf8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("OEBPS/content.opf"));
            zos.write(opf.getBytes(utf8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("OEBPS/toc.ncx"));
            zos.write(ncx.getBytes(utf8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("OEBPS/ch1.xhtml"));
            zos.write(ch1.getBytes(utf8));
            zos.closeEntry();
        } finally {
            zos.close();
        }
        return f;
    }

    private static void testEpubCssCfiHyphenation() throws Exception {
        File epub = buildTrickyEpub();
        try {
            EpubParser.ParseResult res = EpubParser.parseEpubFull(epub);
            check(res != null && res.chapters != null && res.chapters.size() == 1, "parseEpubFull chapter count != 1");
            String text = res.chapters.get(0).textContent;
            check(text.contains("&lt;ok&gt;"), "Double-escaped &amp;lt; decoded too early: " + text);
            check(text.contains("\uD83D\uDE00"), "Surrogate Unicode codepoint &#128512; missing in: " + text);
            check(text.contains("Маркированный элемент списка") && !text.contains("•\n"), "<li><p> split bullet from text!");

            String[] preview = EpubFormatting.extractInternalLinkPreview(epub, "#local_sec");
            check(preview != null && preview.length > 1 && preview[1].contains("Содержимое локального якоря"),
                    "#local_sec preview failed");

            EpubParser.CfiDomLocation loc = EpubParser.resolveCfiInEpub(
                    epub, "epubcfi(/6/2[item_ch1]!/4/2[wrapper]/4/1:5)");
            check(loc != null && loc.spineIndex == 0 && "item_ch1".equals(loc.opfItemId)
                            && loc.blockSnippet.contains("Второй целевой абзац") && loc.charOffsetInInline == 5,
                    "resolveCfiInEpub failed with intermediate [id] wrapper");

            List<Integer> pts = TeXHyphenator.getInstance().getHyphenationPoints("синхронизация");
            check(pts != null && !pts.isEmpty(), "TeXHyphenator returned empty points");
            for (int p : pts) {
                check(p >= 2 && ("синхронизация".length() - p) >= 2, "Hyphen point violates min 2-char rule: " + p);
            }
            System.out.println("[harness] EpubParser (attr-order OPF, [id] DOM CFI), EpubFormatting (@media, li>p, #local, entities) & TeXHyphenator: OK");
        } finally {
            if (epub.exists()) epub.delete();
        }
    }

    private static void testApiCfiHelpers() throws Exception {
        YandexBooksApiClient.CfiPosition cp = YandexBooksApiClient.parseCfiPosition("epubcfi(/6/4[item_2]!/4/2/6/1:14)");
        check(cp.chapterIndex == 1 && cp.charOffset == 14 && "item_2".equals(cp.opfItemId),
                "parseCfiPosition mismatch: ch=" + cp.chapterIndex + " off=" + cp.charOffset + " id=" + cp.opfItemId);

        String cfi = YandexBooksApiClient.buildCanonicalCfiWithDomPath(1, "item_2", "/4/2/6", 14);
        check("epubcfi(/6/4[item_2]!/4/2/6/1:14)".equals(cfi), "Canonical CFI mismatch: " + cfi);

        String endCfi = YandexBooksApiClient.buildCanonicalCfiEndFromStart(cfi, 1, "item_2", 3, 20);
        check("epubcfi(/6/4[item_2]!/4/2/6/1:14)".equals(endCfi), "Canonical endCfi mismatch: " + endCfi);
        String endZeroCfi = YandexBooksApiClient.buildCanonicalCfiEndFromStart("epubcfi(/6/4[item_2]!/4/2/6/1:0)", 1, "item_2", 3, 20);
        check("epubcfi(/6/4[item_2]!/4/2/6/1:1)".equals(endZeroCfi), "Canonical zero endCfi mismatch: " + endZeroCfi);

        String genCfi = YandexBooksApiClient.generateCfi(2, 4);
        check("epubcfi(/6/6!/4/10/1:0)".equals(genCfi), "generateCfi must emit epubcfi(...): " + genCfi);
        String genEnd = YandexBooksApiClient.generateCfiEnd(2, 4);
        check("epubcfi(/6/6!/4/10/1:100)".equals(genEnd), "generateCfiEnd must emit epubcfi(...): " + genEnd);

        String sid = YandexBooksApiClient.generateSessionId();
        check(sid != null && sid.length() == 36 && sid.contains("-"), "generateSessionId must be UUID v4: " + sid);

        check(TextPaginator.computeBionicFixationLength(1) == 1
                && TextPaginator.computeBionicFixationLength(4) == 2
                && TextPaginator.computeBionicFixationLength(10) == 5,
                "Bionic fixation formula mismatch");

        TypographyConfig bCfg = new TypographyConfig();
        bCfg.setBionicReading(true);
        check(bCfg.isBionicReading(), "TypographyConfig.isBionicReading failed");
        check(TextPaginator.computeBionicFixationLength(0) == 0
                && TextPaginator.computeBionicFixationLength(3) == 1
                && TextPaginator.computeBionicFixationLength(5) == 2
                && TextPaginator.computeBionicFixationLength(6) == 3
                && TextPaginator.computeBionicFixationLength(8) == 4,
                "Bionic fixation table check failed");

        String[] expectedBuiltIns = new String[] {
                "literata", "charis_sil", "merriweather", "pt_serif",
                "pt_sans", "inglobal", "serif", "sans-serif", "monospace"
        };
        List<FontHelper.FontItem> builtInFonts = FontHelper.getAvailableFonts();
        check(builtInFonts.size() >= 9, "Built-in font count >= 9");
        File tmpDir = new File("/data/local/tmp");
        if (!tmpDir.exists() || !tmpDir.canWrite()) {
            tmpDir = new File(System.getProperty("java.io.tmpdir", "/tmp"));
        }
        File goodTtf = new File(tmpDir, "harness_good.ttf");
        File badTtf = new File(tmpDir, "harness_corrupt.ttf");
        try {
            FileOutputStream gf = new FileOutputStream(goodTtf);
            gf.write(new byte[]{0x00, 0x01, 0x00, 0x00, 0, 12, 0, 0, 0, 0, 0, 0, 1, 2, 3, 4});
            gf.close();
            FileOutputStream bf = new FileOutputStream(badTtf);
            bf.write("NOT_A_FONT_HEADER_CORRUPT_DATA".getBytes("US-ASCII"));
            bf.close();
            check(FontHelper.hasValidFontMagicHeader(goodTtf), "Valid TTF magic 0x00010000 must pass");
            check(!FontHelper.hasValidFontMagicHeader(badTtf), "Corrupt TTF magic must be rejected");
        } finally {
            if (goodTtf.exists()) goodTtf.delete();
            if (badTtf.exists()) badTtf.delete();
        }
        for (String fid : expectedBuiltIns) {
            boolean foundFont = false;
            for (FontHelper.FontItem fi : builtInFonts) {
                if (fid.equals(fi.id)) {
                    foundFont = true;
                    break;
                }
            }
            check(foundFont, "FontHelper missing built-in font id: " + fid);
        }

        // Real live Bookmate API v5 snapshot verification (captured from live Yandex Books cloud + ReaderV2 <html> /2 prefix)
        check("/6/8!/2/4/2/1:0".equals(YandexBooksApiClient.stripEpubCfiWrapper("epubcfi(/6/8!/4/2/1:0)")),
                "stripEpubCfiWrapper must unwrap epubcfi(...) and add /2 ReaderV2 root: " + YandexBooksApiClient.stripEpubCfiWrapper("epubcfi(/6/8!/4/2/1:0)"));
        check("/6/8!/2/4/2/1:0".equals(YandexBooksApiClient.stripEpubCfiWrapper("/6/8!,/4/2/1:0,/4/2/1:1")),
                "stripEpubCfiWrapper must extract start segment from Bookmate range-CFI");
        check("/6/14!/2/4/2/16/1:24".equals(YandexBooksApiClient.stripEpubCfiWrapper("epubcfi(/6/14[item_ch7]!/4/2[sec1]/16/1:24)")),
                "stripEpubCfiWrapper must strip [opfItemId] and [domId] bracket assertions for live Bookmate ProgressUpdated");
        check("/6/10!/2/4/10/1:0".equals(YandexBooksApiClient.stripEpubCfiWrapper("epubcfi(/6/10!/4/10:0)")),
                "stripEpubCfiWrapper must repair missing /1 text-node step before :offset");
        check("/6/8!/2/4/2/1:0".equals(YandexBooksApiClient.stripEpubCfiWrapper("/6/8!/2/4/2/1:0")),
                "stripEpubCfiWrapper must be idempotent for /2/4/ paths");
        check("epubcfi(/6/10!/4/2/1:0)".equals(YandexBooksApiClient.buildCanonicalCfi(4, "", 0, 0)),
                "buildCanonicalCfi without opfItemId must emit valid /1:offset step");

        // Verify fragment parsing fallback (documentUuid + percent from Bookmate v5 fragment string)
        org.json.JSONObject fragCard = new org.json.JSONObject(
                "{\"accessed_at\":1795726160,\"cfi\":\"/6/14!,/4/6/1:0,/4/6/1:100\","
                        + "\"fragment\":\"d=Vb0Y5lPq&i=oy86nu1s:31.0\",\"state\":\"reading\",\"uuid\":\"sH6ty6DQ\","
                        + "\"book\":{\"uuid\":\"AAWMSh89\",\"title\":\"Капитанская дочка\"}}");
        YandexBooksApiClient.ParsedProgress fragPr = YandexBooksApiClient.extractProgress(fragCard, fragCard.getJSONObject("book"));
        check("Vb0Y5lPq".equals(fragPr.documentUuid), "fragment documentUuid expected Vb0Y5lPq, got " + fragPr.documentUuid);
        check(Math.abs(fragPr.percent - 31.0) < 0.01, "fragment percent expected 31.0, got " + fragPr.percent);

        // Verify normalizeForCfiMatch unifies NBSP, soft hyphen, quotes, dashes
        String normA = com.onyx.yandexbooks.core.epub.EpubParser.normalizeForCfiMatch("«Важные\u00A040+» — со\u00ADветы");
        String normB = com.onyx.yandexbooks.core.epub.EpubParser.normalizeForCfiMatch("\"Важные 40+\" - советы");
        check(normA.equals(normB), "normalizeForCfiMatch mismatch: '" + normA + "' vs '" + normB + "'");

        YandexBooksApiClient.CfiPosition rangePos = YandexBooksApiClient.parseCfiPosition("/6/8!,/4/2/1:0,/4/2/1:1");
        check(rangePos.chapterIndex == 3 && rangePos.paragraphIndex == 0 && rangePos.charOffset == 0,
                "Bookmate range-CFI parsed wrongly: ch=" + rangePos.chapterIndex
                        + " p=" + rangePos.paragraphIndex + " off=" + rangePos.charOffset);

        org.json.JSONObject liveCard = new org.json.JSONObject(
                "{\"accessed_at\":1795706866,\"cfi\":\"/6/18!,/4/2/1:0,/4/2/1:1\","
                        + "\"document_uuid\":\"Vb0Y5lPq\",\"finished_at\":0,\"is_uploaded\":false,"
                        + "\"progress\":44,\"started_at\":1795706576,\"state\":\"reading\",\"uuid\":\"aImdOUfc\","
                        + "\"book\":{\"uuid\":\"AAWMSh89\",\"title\":\"Капитанская дочка\"}}");
        YandexBooksApiClient.ParsedProgress livePr = YandexBooksApiClient.extractProgress(liveCard, liveCard.getJSONObject("book"));
        check(Math.abs(livePr.percent - 44.0) < 0.01, "Live card progress expected 44.0, got " + livePr.percent);
        check(livePr.timestamp == 1795706866000L, "Live card accessed_at timestamp expected 1795706866000, got " + livePr.timestamp);
        check("Vb0Y5lPq".equals(livePr.documentUuid), "Live card documentUuid mismatch: " + livePr.documentUuid);
        check(livePr.chapterIndex == 8, "Live card chapterIndex from /6/18 expected 8, got " + livePr.chapterIndex);

        String liveQuotesResp = "{\"quotes\":[{\"uuid\":\"l7h4XnkQ\",\"item_uuid\":\"429t90sb\","
                + "\"content\":\"Цитата с комментарием QA\",\"comment\":\"Моя заметка QA\","
                + "\"cfi\":\"/6/4!/4/4/1:0\",\"created_at\":1795706590,"
                + "\"book\":{\"uuid\":\"AAWMSh89\"},\"creator\":{\"login\":\"b0882257954\"}}]}";
        java.util.List<com.onyx.yandexbooks.core.api.models.Quote> parsedQuotes =
                new YandexBooksApiClient(null).parseQuotesJson(liveQuotesResp, "AAWMSh89", "bestwebstudia", true);
        check(parsedQuotes.size() == 1
                        && "l7h4XnkQ".equals(parsedQuotes.get(0).quoteUuid)
                        && "Моя заметка QA".equals(parsedQuotes.get(0).note),
                "Live /profile/quotes parsing failed: size=" + parsedQuotes.size());

        System.out.println("[harness] YandexBooksApiClient live v5 CFI/UUID/Quotes + TextPaginator Bionic + Merriweather: OK");
    }

    private static void testDiagnosticsAndSanitizer() throws Exception {
        String dirty = "Auth Authorization: Bearer secret123 user=ivan@example.org "
                + "tok=y0_AgAAAAAbCdEfGhIjKlMnOpQrStUvWx ip=192.168.10.2 "
                + "mac=AA:BB:CC:DD:EE:FF path=/Users/ivan/books "
                + "Android 4.2.2 v2.0.8 other=AQAD1234567890";
        String clean = DiagSanitizer.sanitize(dirty);
        check(!clean.contains("y0_AgAAAA"), "OAuth y0_ token must be redacted: " + clean);
        check(!clean.contains("AQAD1234567890"), "AQAD token must be redacted: " + clean);
        check(!clean.contains("secret123"), "Bearer header must be redacted: " + clean);
        check(!clean.contains("ivan@example.org"), "Email must be redacted: " + clean);
        check(!clean.contains("192.168.10.2"), "IPv4 must be redacted: " + clean);
        check(!clean.contains("AA:BB:CC:DD:EE:FF"), "MAC must be redacted: " + clean);
        check(!clean.contains("/Users/ivan/"), "User path must be redacted: " + clean);
        check(clean.contains("4.2.2") && clean.contains("v2.0.8"),
                "Android/app version numbers must remain intact: " + clean);

        String stack = "Device: ONYX Darwin 7\njava.lang.NullPointerException: boom\n"
                + "\tat com.onyx.yandexbooks.core.typography.TextPaginator.layout(TextPaginator.java:418)\n";
        String summaryLine = DiagSanitizer.extractFirstExceptionLine(stack);
        check("NullPointerException (TextPaginator.java:418)".equals(summaryLine),
                "Unexpected crash summary line: " + summaryLine);

        DiagLogger.clear();
        for (int i = 0; i < 210; i++) {
            DiagLogger.i("Harness", "msg " + i + " y0_AgAAAAAbCdEfGhIjKlMn");
        }
        check(DiagLogger.getEntryCount() == DiagLogger.MAX_ENTRIES,
                "Ring buffer must stay bounded at " + DiagLogger.MAX_ENTRIES);
        String dump = DiagLogger.dumpFormatted();
        check(!dump.contains("y0_AgAAAA"), "Ring log dump must remain sanitized");
        DiagLogger.clear();
        for (int i = 0; i < 10; i++) {
            DiagLogger.e("SyncManager", "Send progress failed: Unable to resolve host");
        }
        check(DiagLogger.getEntryCount() == 1,
                "Repeated identical DiagLogger errors must be deduplicated, got " + DiagLogger.getEntryCount());
        DiagLogger.w("SyncManager", "Lifecycle transition check 1");
        DiagLogger.w("SyncManager", "Lifecycle transition check 1");
        check(DiagLogger.getEntryCount() == 3,
                "DiagLogger W transitions must not be suppressed, got " + DiagLogger.getEntryCount());
        DiagLogger.clear();

        String rid = BugReportPayload.generateReportId();
        check(rid.matches("^#RPT-[0-9A-F]{4,12}$"), "Invalid reportId format: " + rid);

        String resolvedReport = BugReportClient.resolveReportUrl(null);
        String resolvedSupport = BugReportClient.resolveSupportUrl(null);
        check("https://functions.yandexcloud.net/d4edrj1nusj5icj144c6".equals(resolvedReport),
                "Unexpected default reportUrl: " + resolvedReport);
        check("https://pay.cloudtips.ru/p/e9104d63".equals(resolvedSupport),
                "Unexpected default supportUrl: " + resolvedSupport);

        String[] qrTargets = new String[] {
                AboutSupportDialogs.URL_RELEASES_LATEST,
                AboutSupportDialogs.URL_DISCUSSIONS,
                resolvedSupport
        };
        for (int i = 0; i < qrTargets.length; i++) {
            String url = qrTargets[i];
            Bitmap bmp = AuthActivity.generateQrBitmap(url, 256, 256);
            check(bmp != null && bmp.getWidth() == 256 && bmp.getHeight() == 256,
                    "QR bitmap generation failed for: " + url);
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int[] pixels = new int[w * h];
            bmp.getPixels(pixels, 0, w, 0, 0, w, h);
            int darkCount = 0;
            int lightCount = 0;
            for (int px : pixels) {
                if ((px & 0x00FFFFFF) == 0) darkCount++;
                else lightCount++;
            }
            check(darkCount > 500 && lightCount > 500,
                    "QR bitmap lacks dark/light finder modules for " + url + " (dark=" + darkCount + ", light=" + lightCount + ")");
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                com.google.zxing.qrcode.QRCodeReader qrReader = new com.google.zxing.qrcode.QRCodeReader();
                com.google.zxing.RGBLuminanceSource source = new com.google.zxing.RGBLuminanceSource(w, h, pixels);
                com.google.zxing.BinaryBitmap bmap = new com.google.zxing.BinaryBitmap(
                        new com.google.zxing.common.HybridBinarizer(source));
                com.google.zxing.Result decoded = qrReader.decode(bmap);
                check(decoded != null && url.equals(decoded.getText()),
                        "QR decode mismatch: expected " + url + ", got " + (decoded != null ? decoded.getText() : "null"));
            }
            bmp.recycle();
        }

        System.out.println("[harness] DiagSanitizer, BugReport URLs & 3x ZXing QR round-trip: OK");
    }

    private static void testV209RuntimeFixes() throws Exception {
        // 1. Плотный межстрочный интервал от 0.75x
        com.onyx.yandexbooks.core.typography.TypographyConfig tc = new com.onyx.yandexbooks.core.typography.TypographyConfig();
        tc.setLineSpacingMultiplier(0.75f);
        check(Math.abs(tc.getLineSpacingMultiplier() - 0.75f) < 0.001f,
                "TypographyConfig must accept 0.75f, got " + tc.getLineSpacingMultiplier());
        tc.setLineSpacingMultiplier(0.50f);
        check(Math.abs(tc.getLineSpacingMultiplier() - 0.75f) < 0.001f,
                "TypographyConfig must clamp below 0.75f, got " + tc.getLineSpacingMultiplier());

        // 2. Потоковый JsonReader для /profile/library_cards (защита от OOM на 48 MB Heap) + фильтр аудиокниг + isUserBook
        YandexBooksApiClient api = new YandexBooksApiClient(null);
        String mockLibJson = "{\"meta\":{\"total\":3},\"library_cards\":["
                + "{\"uuid\":\"c1\",\"state\":\"reading\",\"book\":{\"uuid\":\"b_text\",\"title\":\"Текстовая книга\",\"type\":\"Book\",\"can_be_read\":true,\"authors\":\"Автор 1\",\"authors_objects\":[{\"bio\":\"heavy\"}]}},"
                + "{\"uuid\":\"c2\",\"state\":\"reading\",\"audiobook\":{\"uuid\":\"b_audio\",\"title\":\"Аудиокнига\",\"type\":\"Audiobook\",\"can_be_listened\":true}},"
                + "{\"uuid\":\"c3\",\"state\":\"reading\",\"is_uploaded\":true,\"book\":{\"uuid\":\"b_user\",\"title\":\"Личный EPUB\",\"is_uploaded\":true,\"file_url\":\"https://example.com/u.epub\",\"can_be_read\":false}}"
                + "]}";
        java.util.List<com.onyx.yandexbooks.core.api.models.Book> acc = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        int[] stats = api.streamLibraryPageInto(new java.io.StringReader(mockLibJson), acc, seen);
        check(stats[0] == 3 && stats[1] == 2 && stats[2] == 3 && stats[3] == 3,
                "streamLibraryPageInto stats mismatch: " + java.util.Arrays.toString(stats));
        check(acc.size() == 2, "Expected 2 readable books (1 text + 1 user_book, audiobook excluded), got " + acc.size());
        check("b_text".equals(acc.get(0).getUuid()) && "reading".equals(acc.get(0).getShelfType()) && !acc.get(0).isUserBook(),
                "First streamed book mismatch");
        check("b_user".equals(acc.get(1).getUuid()) && "reading".equals(acc.get(1).getShelfType()) && acc.get(1).isUserBook(),
                "Personal uploaded book must keep isUserBook=true AND shelfType=reading!");

        // 2б. Потоковая пагинация при целой странице одних аудиокниг (meta отсутствует) должна продолжаться на page+1,
        // а повторная отдача той же страницы сервером (игнор ?page=) должна останавливаться.
        String audioOnlyPageJson = "{\"library_cards\":["
                + "{\"uuid\":\"ca1\",\"state\":\"reading\",\"kind\":\"audiobook\",\"audiobook\":{\"uuid\":\"a1\",\"title\":\"Audio 1\"}},"
                + "{\"uuid\":\"ca2\",\"state\":\"reading\",\"kind\":\"Book\",\"book\":{\"uuid\":\"a2\",\"title\":\"Audio 2\",\"type\":\"Book\",\"can_be_read\":false}}"
                + "]}";
        java.util.List<com.onyx.yandexbooks.core.api.models.Book> audioAcc = new java.util.ArrayList<>();
        java.util.Set<String> audioSeenBooks = new java.util.HashSet<>();
        java.util.Set<String> seenRawKeys = new java.util.HashSet<>();
        int[] statsAudioOnly = api.streamLibraryPageInto(new java.io.StringReader(audioOnlyPageJson), audioAcc, audioSeenBooks, seenRawKeys);
        check(statsAudioOnly[0] == 2 && statsAudioOnly[1] == 0 && statsAudioOnly[3] == 2 && audioAcc.isEmpty(),
                "Audio-only page must record freshRawCards=2 so pagination advances: " + java.util.Arrays.toString(statsAudioOnly));
        int[] statsReplay = api.streamLibraryPageInto(new java.io.StringReader(audioOnlyPageJson), audioAcc, audioSeenBooks, seenRawKeys);
        check(statsReplay[0] == 2 && statsReplay[1] == 0 && statsReplay[3] == 0,
                "Repeated identical page must yield freshRawCards=0 so pagination terminates: " + java.util.Arrays.toString(statsReplay));

        // 3. Проверка фильтра аудиокниг / can_be_read:false напрямую
        org.json.JSONObject unreadable = new org.json.JSONObject("{\"uuid\":\"x1\",\"title\":\"Только аудио\",\"type\":\"Book\",\"can_be_read\":false}");
        check(YandexBooksApiClient.isNonTextOrAudioBookCard(unreadable, unreadable, false),
                "can_be_read:false catalog card must be rejected");
        check(!YandexBooksApiClient.isNonTextOrAudioBookCard(unreadable, unreadable, true),
                "Uploaded user book must never be rejected");

        // 4. EpubFormatting: скрытие display:none и popup-блока .footnotes/.footnote-content без дублирования ссылок
        String htmlWithPopupNotes = "<html><head><style>.inlineanchor{display:none}</style></head><body>"
                + "<p>Текст главы с примечанием<span class=\"inlineanchor\">1</span><a href=\"#fn1\">1</a>.</p>"
                + "<div class=\"footnotes\"><div class=\"footnote-content\" id=\"fn1\"><p>1</p><p>Текст сноски 1</p></div></div>"
                + "</body></html>";
        String rich = EpubFormatting.extractRichHtmlText(htmlWithPopupNotes, "OEBPS/ch1.xhtml", null);
        String plain = EpubFormatting.stripFormattingTokens(rich);
        check(plain.contains("Текст главы с примечанием") && plain.contains("[1]"),
                "Main chapter text and [1] marker must survive: " + plain);
        check(!plain.contains("Текст сноски 1"),
                "Popup .footnote-content must NOT duplicate at chapter end: " + plain);
        check(!plain.contains("примечанием1"),
                "display:none .inlineanchor must NOT leak into text: " + plain);

        // 4б. Кейс Crystal EPUB (slqiuomw.html): <div class="toc"> с голыми <a class="footnote" href="#...">1,2,3</a> + .footnotes
        String crystalTocHtml = "<html><body>"
                + "<div class=\"toc\" id=\"t0\"><div id=\"toc\" class=\"h1\">Content</div>"
                + "<div class=\"indent1\"></div>"
                + "<div class=\"indent4\"><a class=\"footnote\" href=\"#f1\">1</a></div>"
                + "<div class=\"indent4\"><a class=\"footnote\" href=\"#f2\">2</a></div>"
                + "<div class=\"indent4\"><a class=\"footnote\" href=\"#f3\">3</a></div></div>"
                + "<div class=\"footnotes\"><div class=\"footnote-content\" id=\"f1\"><p class=\"title\">1</p></div>"
                + "<div class=\"footnote-content\" id=\"f2\"><p class=\"title\">2</p></div></div>"
                + "</body></html>";
        String crystalPlain = EpubFormatting.stripFormattingTokens(
                EpubFormatting.extractRichHtmlText(crystalTocHtml, "OEBPS/slqiuomw.html", null));
        check(crystalPlain.contains("Content")
                && !crystalPlain.contains("[1]") && !crystalPlain.contains("[2]") && !crystalPlain.contains("[3]"),
                "Broken div.toc footnote stubs (1,2,3) must be stripped: " + crystalPlain);

        // 4в. Легитимное HTML-оглавление <div class="toc"><a href="ch1.html">Глава 1</a></div> должно сохраняться
        String realTocHtml = "<html><body><div class=\"toc\"><a href=\"ch1.html\">Глава 1. Начало</a></div></body></html>";
        String realTocPlain = EpubFormatting.stripFormattingTokens(
                EpubFormatting.extractRichHtmlText(realTocHtml, "OEBPS/toc.html", null));
        check(realTocPlain.contains("Глава 1. Начало"),
                "Legitimate div.toc chapter link must NOT be stripped: " + realTocPlain);

        // 5. Fallback: отдельная глава notes.xhtml целиком из .footnotes не должна становиться пустой
        String standaloneNotes = "<html><body><div class=\"footnotes\"><div class=\"footnote-content\" id=\"fn1\"><p>Отдельное примечание</p></div></div></body></html>";
        String notesPlain = EpubFormatting.stripFormattingTokens(EpubFormatting.extractRichHtmlText(standaloneNotes, "OEBPS/notes.xhtml", null));
        check(notesPlain.contains("Отдельное примечание"),
                "Standalone notes.xhtml must remain readable via fallback: " + notesPlain);

        System.out.println("[harness] v2.0.9 OOM stream parser, audiobook filter, 0.75x spacing & EPUB footnotes dedup: OK");
    }

    private static void testV210RuntimeFixes() throws Exception {
        // 1. Баг #2 (v2.0.10): все форматы текстов сносок в конце главы должны исчезать,
        // а основной текст книги (даже при обратной ссылке ↑ на id абзаца) и всплывающие сноски — работать.
        String chHtml1 = "<html><body>"
                + "<p id=\"ref1\">Первый абзац книги с примечанием<a href=\"#fn1\">1</a>.</p>"
                + "<p>Второй абзац книги со сноской<a id=\"ref2\" href=\"#fn2\">&nbsp;2&nbsp;</a>.</p>"
                + "<p>Третий абзац с заголовком сноски<a href=\"#fn3\">3</a> и якорем<a href=\"#fn4\">4</a>.</p>"
                + "<p>Четвёртый абзац со сноской в диве<a href=\"#fn5\">5</a> и числом до якоря<a href=\"#fn6\">6</a>.</p>"
                + "<hr/><h3>Примечания</h3>"
                + "<p id=\"fn1\"><a href=\"#ref1\">1</a> Текст первой сноски в p#fn1.</p>"
                + "<p><a id=\"fn2\" href=\"#ref2\">2</a> Текст второй сноски через a#fn2 с backlink.</p>"
                + "<h4 id=\"fn3\">3</h4><p>Текст третьей сноски после h4#fn3.</p><p>Второй абзац третьей сноски.</p>"
                + "<a id=\"fn4\"></a><p>Текст четвёртой сноски после голого якоря a#fn4.</p>"
                + "<div class=\"footnote\" id=\"fn5\"><p>Текст пятой сноски в div.footnote.</p></div>"
                + "<p><b>6.</b> <span id=\"fn6\"></span>Текст шестой сноски с числом до якоря.</p>"
                + "<aside epub:type=\"footnote\"><p>Текст седьмой сноски в aside.</p></aside>"
                + "</body></html>";
        String plain1 = EpubFormatting.stripFormattingTokens(
                EpubFormatting.extractRichHtmlText(chHtml1, "OEBPS/ch1.xhtml", null));
        check(plain1.contains("Первый абзац книги с примечанием")
                && plain1.contains("Второй абзац книги со сноской")
                && plain1.contains("Третий абзац с заголовком сноски")
                && plain1.contains("Четвёртый абзац со сноской в диве"),
                "Main book paragraphs must NEVER be hidden by footnote backlinks: " + plain1);
        check(plain1.contains("[1]") && plain1.contains("[2]") && plain1.contains("[3]")
                && plain1.contains("[4]") && plain1.contains("[5]") && plain1.contains("[6]"),
                "Inline clickable footnote markers [1]..[6] must stay in chapter text: " + plain1);
        check(!plain1.contains("Текст первой сноски")
                && !plain1.contains("Текст второй сноски")
                && !plain1.contains("Текст третьей сноски")
                && !plain1.contains("Второй абзац третьей сноски")
                && !plain1.contains("Текст четвёртой сноски")
                && !plain1.contains("Текст пятой сноски")
                && !plain1.contains("Текст шестой сноски")
                && !plain1.contains("Текст седьмой сноски")
                && !plain1.contains("Примечания"),
                "ALL chapter-end footnote texts (including multi-para & leading-number) and Примечания must be stripped: " + plain1);

        // 2. Полный цикл EPUB через EpubParser.parseEpubFull: всплывающая сноска извлекается, а в конце главы её текста нет
        java.io.File workTmpDir = new java.io.File("/data/local/tmp");
        if (!workTmpDir.exists() || !workTmpDir.canWrite()) {
            workTmpDir = new java.io.File(System.getProperty("java.io.tmpdir", "/data/local/tmp"));
        }
        java.io.File tmpEpub = new java.io.File(workTmpDir, "v210_fn_test.epub");
        try {
            java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(tmpEpub));
            zos.putNextEntry(new java.util.zip.ZipEntry("META-INF/container.xml"));
            zos.write(("<?xml version=\"1.0\"?><container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                    + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>").getBytes("UTF-8"));
            zos.closeEntry();
            zos.putNextEntry(new java.util.zip.ZipEntry("OEBPS/content.opf"));
            zos.write(("<?xml version=\"1.0\" encoding=\"utf-8\"?><package xmlns=\"http://www.idpf.org/2007/opf\" version=\"2.0\">"
                    + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>Footnote E2E</dc:title></metadata>"
                    + "<manifest><item id=\"c1\" href=\"ch1.xhtml\" media-type=\"application/xhtml+xml\"/></manifest>"
                    + "<spine><itemref idref=\"c1\"/></spine></package>").getBytes("UTF-8"));
            zos.closeEntry();
            zos.putNextEntry(new java.util.zip.ZipEntry("OEBPS/ch1.xhtml"));
            zos.write(chHtml1.getBytes("UTF-8"));
            zos.closeEntry();
            zos.close();

            EpubParser.ParseResult parsed = EpubParser.parseEpubFull(tmpEpub);
            check(parsed.chapters != null && parsed.chapters.size() == 1,
                    "Expected 1 parsed chapter, got " + (parsed.chapters != null ? parsed.chapters.size() : -1));
            String chPlain = EpubFormatting.stripFormattingTokens(parsed.chapters.get(0).textContent);
            check(!chPlain.contains("Текст первой сноски") && !chPlain.contains("Текст второй сноски"),
                    "Parsed EPUB chapter text must not contain trailing footnote bodies: " + chPlain);
            String pop1 = parsed.footnotes.get("ch:0|[1]");
            String pop2 = parsed.footnotes.get("ch:0|[2]");
            check(pop1 != null && pop1.contains("Текст первой сноски"),
                    "Popup footnote [1] must still be extracted for tap dialog: " + pop1);
            check(pop2 != null && pop2.contains("Текст второй сноски"),
                    "Popup footnote [2] must still be extracted for tap dialog: " + pop2);
        } finally {
            tmpEpub.delete();
        }

        // 3. Баг #1 (v2.0.10): валидация файла книги + разбор личных файлов FB2 и FB2.ZIP (в т.ч. с <body name="notes">)
        String sampleFb2 = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<FictionBook xmlns=\"http://www.gribuser.ru/xml/fictionbook/2.0\" xmlns:l=\"http://www.w3.org/1999/xlink\">"
                + "<description><title-info><book-title>Личный FB2</book-title></title-info></description>"
                + "<body><section><title><p>Глава 1</p></title>"
                + "<p>Текст личной книги с примечанием<a type=\"note\" l:href=\"#n1\">1</a>.</p></section></body>"
                + "<body name=\"notes\"><section id=\"n1\"><title><p>1</p></title><p>Сноска из FB2</p></section></body>"
                + "</FictionBook>";
        java.io.File tmpFb2 = new java.io.File(workTmpDir, "v210_user.fb2");
        java.io.File tmpFb2Zip = new java.io.File(workTmpDir, "v210_user.fb2.zip");
        java.io.File tmpHtmlGarbage = new java.io.File(workTmpDir, "v210_garbage.html");
        try {
            java.io.FileOutputStream fos1 = new java.io.FileOutputStream(tmpFb2);
            fos1.write(sampleFb2.getBytes("UTF-8"));
            fos1.close();

            java.util.zip.ZipOutputStream zos2 = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(tmpFb2Zip));
            zos2.putNextEntry(new java.util.zip.ZipEntry("book.fb2"));
            zos2.write(sampleFb2.getBytes("UTF-8"));
            zos2.closeEntry();
            zos2.close();

            java.io.FileOutputStream fos3 = new java.io.FileOutputStream(tmpHtmlGarbage);
            fos3.write("<html><body>403 Forbidden</body></html>".getBytes("UTF-8"));
            fos3.close();

            check(EpubParser.isSupportedBookFile(tmpFb2), "Raw .fb2 must be accepted by isSupportedBookFile");
            check(EpubParser.isSupportedBookFile(tmpFb2Zip), ".fb2.zip must be accepted by isSupportedBookFile");
            check(!EpubParser.isSupportedBookFile(tmpHtmlGarbage), "HTML 403 error page must be REJECTED by isSupportedBookFile");

            EpubParser.ParseResult fb2Parsed = EpubParser.parseEpubFull(tmpFb2);
            check(fb2Parsed.chapters != null && fb2Parsed.chapters.size() == 1,
                    "Raw .fb2 must parse into 1 chapter");
            String fb2Plain = EpubFormatting.stripFormattingTokens(fb2Parsed.chapters.get(0).textContent);
            check(fb2Plain.contains("Текст личной книги с примечанием") && fb2Plain.contains("[1]")
                    && !fb2Plain.contains("Сноска из FB2"),
                    "Raw .fb2 chapter text mismatch: " + fb2Plain);
            check(fb2Parsed.footnotes.get("ch:0|[1]") != null && fb2Parsed.footnotes.get("ch:0|[1]").contains("Сноска из FB2"),
                    "Raw .fb2 popup footnote missing: " + fb2Parsed.footnotes);

            EpubParser.ParseResult fb2ZipParsed = EpubParser.parseEpubFull(tmpFb2Zip);
            check(fb2ZipParsed.chapters != null && fb2ZipParsed.chapters.size() == 1,
                    ".fb2.zip must parse into 1 chapter");
            check(fb2ZipParsed.footnotes.get("ch:0|[1]") != null && fb2ZipParsed.footnotes.get("ch:0|[1]").contains("Сноска из FB2"),
                    ".fb2.zip popup footnote missing");
        } finally {
            tmpFb2.delete();
            tmpFb2Zip.delete();
            tmpHtmlGarbage.delete();
        }

        // 4. Фильтр хостов для OAuth-заголовков и скорость findAnchorOffset на 400 КБ HTML с отсутствующим якорем
        check(YandexBooksApiClient.isYandexOrBookmateHost("https://api.bookmate.yandex.net/api/v5/books/abc/content"),
                "api.bookmate.yandex.net must be trusted Yandex host");
        check(!YandexBooksApiClient.isYandexOrBookmateHost("https://storage.yandexcloud.net/bucket/presigned.epub?X-Amz-Signature=123"),
                "Pre-signed S3 storage URL must NOT receive OAuth headers");
        check(!YandexBooksApiClient.isYandexOrBookmateHost("https://cdn.example.com/file.epub"),
                "External CDN must NOT receive OAuth headers");

        StringBuilder bigHtml = new StringBuilder(420000);
        bigHtml.append("<html><body>");
        for (int i = 0; i < 6000; i++) {
            bigHtml.append("<p class=\"para\" data-idx=\"").append(i).append("\">Большой абзац текста книги для проверки скорости поиска якоря.</p>");
        }
        bigHtml.append("</body></html>");
        long t0 = System.currentTimeMillis();
        int missing = EpubParser.findAnchorOffset(bigHtml.toString(), "nonexistent_anchor_999");
        long dt = System.currentTimeMillis() - t0;
        check(missing == -1 && dt < 200, "findAnchorOffset on 400KB HTML must return -1 fast (<200ms), got pos=" + missing + " dt=" + dt + "ms");

        System.out.println("[harness] v2.0.10 footnote body stripping, FB2/FB2.ZIP parsing, S3 auth guard & fast findAnchorOffset (" + dt + "ms): OK");
    }

    private static void testV211RuntimeFixes() throws Exception {
        // 1. Кооперативная отмена parseEpubFull(file, fontsDir, cancelFlag)
        java.io.File workTmpDir = new java.io.File("/data/local/tmp");
        if (!workTmpDir.exists() || !workTmpDir.canWrite()) {
            workTmpDir = new java.io.File(System.getProperty("java.io.tmpdir", "/data/local/tmp"));
        }
        java.io.File tmpEpub = new java.io.File(workTmpDir, "v211_cancel_test.epub");
        try {
            java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(tmpEpub));
            zos.putNextEntry(new java.util.zip.ZipEntry("META-INF/container.xml"));
            zos.write(("<?xml version=\"1.0\"?><container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                    + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>").getBytes("UTF-8"));
            zos.closeEntry();
            zos.putNextEntry(new java.util.zip.ZipEntry("OEBPS/content.opf"));
            zos.write(("<?xml version=\"1.0\" encoding=\"utf-8\"?><package xmlns=\"http://www.idpf.org/2007/opf\" version=\"2.0\">"
                    + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>Cancel Test</dc:title></metadata>"
                    + "<manifest><item id=\"c1\" href=\"ch1.xhtml\" media-type=\"application/xhtml+xml\"/></manifest>"
                    + "<spine><itemref idref=\"c1\"/></spine></package>").getBytes("UTF-8"));
            zos.closeEntry();
            zos.putNextEntry(new java.util.zip.ZipEntry("OEBPS/ch1.xhtml"));
            zos.write("<html><body><p>Текст главы для проверки отмены.</p></body></html>".getBytes("UTF-8"));
            zos.closeEntry();
            zos.close();

            java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(true);
            EpubParser.ParseResult aborted = EpubParser.parseEpubFull(tmpEpub, null, cancelled);
            check(aborted == null, "Cancelled parseEpubFull must abort immediately and return null");

            java.util.concurrent.atomic.AtomicBoolean active = new java.util.concurrent.atomic.AtomicBoolean(false);
            EpubParser.ParseResult ok = EpubParser.parseEpubFull(tmpEpub, null, active);
            check(ok != null && ok.chapters != null && ok.chapters.size() == 1,
                    "Uncancelled parseEpubFull must parse cleanly");
        } finally {
            tmpEpub.delete();
        }

        // 2. Линейный разбор больших глав с сотнями ссылок и сносок (без regex-бэктрекинга на Dalvik)
        StringBuilder perfHtml = new StringBuilder(360000);
        perfHtml.append("<html><body>");
        for (int i = 1; i <= 100; i++) {
            perfHtml.append("<p>Длинный абзац книги номер ").append(i)
                    .append(" с обычной <a class=\"ext\" href=\"https://example.org/").append(i).append("\">внешней ссылкой</a> и примечанием<a href=\"#fn")
                    .append(i).append("\">").append(i).append("</a> для замера скорости линейного парсера на E-Ink.</p>");
        }
        for (int i = 0; i < 1200; i++) {
            perfHtml.append("<p class=\"body-text\">Обычный текст книги без сносок для проверки отсутствия лишних аллокаций в startsWithFootnoteAnchorId.</p>");
        }
        perfHtml.append("<h3>Примечания</h3>");
        for (int i = 1; i <= 100; i++) {
            perfHtml.append("<p id=\"fn").append(i).append("\">Текст сноски #").append(i).append(" должен исчезнуть из хвоста главы.</p>");
        }
        perfHtml.append("</body></html>");

        long t0 = System.currentTimeMillis();
        String out = EpubFormatting.stripFormattingTokens(
                EpubFormatting.extractRichHtmlText(perfHtml.toString(), "OEBPS/perf.xhtml", null));
        long dt = System.currentTimeMillis() - t0;
        check(out.contains("Длинный абзац книги номер 1") && out.contains("[1]") && out.contains("[100]"),
                "Main paragraphs and footnote markers must stay intact");
        check(!out.contains("Текст сноски #1 ") && !out.contains("Текст сноски #100 ") && !out.contains("Примечания"),
                "All 100 trailing footnote bodies and header must be stripped");
        check(dt < 1200, "Linear footnote scan on large chapter must be fast (<1200ms), got " + dt + "ms");

        System.out.println("[harness] v2.0.11 cooperative parse cancel & fast linear footnote stripping (" + dt + "ms): OK");
    }

    private static void testV212RuntimeFixes() throws Exception {
        // Реалистичный стресс-бенчмарк (#RPT-C864): 33-главный кириллический EPUB (~1.5 МБ HTML с <p class="p">, &#160;, CSS, сносками, TOC)
        java.io.File workTmpDir = new java.io.File("/data/local/tmp");
        if (!workTmpDir.exists() || !workTmpDir.canWrite()) {
            workTmpDir = new java.io.File(System.getProperty("java.io.tmpdir", "/data/local/tmp"));
        }
        java.io.File bigEpub = new java.io.File(workTmpDir, "v212_33ch_bench.epub");
        try {
            java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(bigEpub));
            zos.putNextEntry(new java.util.zip.ZipEntry("META-INF/container.xml"));
            zos.write(("<?xml version=\"1.0\"?><container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                    + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>").getBytes("UTF-8"));
            zos.closeEntry();

            StringBuilder manifest = new StringBuilder();
            StringBuilder spine = new StringBuilder();
            StringBuilder ncx = new StringBuilder();
            manifest.append("<item id=\"css\" href=\"style.css\" media-type=\"text/css\"/>");
            manifest.append("<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>");
            ncx.append("<?xml version=\"1.0\" encoding=\"utf-8\"?><ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\" version=\"2005-1\"><navMap>");
            for (int c = 1; c <= 33; c++) {
                manifest.append("<item id=\"ch").append(c).append("\" href=\"ch").append(c).append(".xhtml\" media-type=\"application/xhtml+xml\"/>");
                spine.append("<itemref idref=\"ch").append(c).append("\"/>");
                ncx.append("<navPoint id=\"np").append(c).append("\" playOrder=\"").append(c)
                        .append("\"><navLabel><text>Глава ").append(c)
                        .append("</text></navLabel><content src=\"ch").append(c).append(".xhtml\"/></navPoint>");
            }
            ncx.append("</navMap></ncx>");

            zos.putNextEntry(new java.util.zip.ZipEntry("OEBPS/content.opf"));
            zos.write(("<?xml version=\"1.0\" encoding=\"utf-8\"?><package xmlns=\"http://www.idpf.org/2007/opf\" version=\"2.0\">"
                    + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>33-Chapter Bench</dc:title></metadata>"
                    + "<manifest>" + manifest + "</manifest>"
                    + "<spine toc=\"ncx\">" + spine + "</spine></package>").getBytes("UTF-8"));
            zos.closeEntry();

            zos.putNextEntry(new java.util.zip.ZipEntry("OEBPS/style.css"));
            zos.write("p.p { text-indent: 1.5em; text-align: justify; } h1.t { text-align: center; font-weight: bold; }".getBytes("UTF-8"));
            zos.closeEntry();

            zos.putNextEntry(new java.util.zip.ZipEntry("OEBPS/toc.ncx"));
            zos.write(ncx.toString().getBytes("UTF-8"));
            zos.closeEntry();

            StringBuilder chTemplate = new StringBuilder(48000);
            chTemplate.append("<?xml version=\"1.0\" encoding=\"utf-8\"?><html xmlns=\"http://www.w3.org/1999/xhtml\"><head>")
                    .append("<link rel=\"stylesheet\" type=\"text/css\" href=\"style.css\"/></head><body>")
                    .append("<h1 class=\"t\">Глава книги</h1>");
            for (int p = 1; p <= 220; p++) {
                chTemplate.append("<p class=\"p\" id=\"p").append(p).append("\">")
                        .append("Длинный художественный абзац&#160;— проверка скорости разбора <i>курсива</i> и <b>жирного</b> текста &laquo;Яндекс Книг&raquo; на E-Ink.");
                if (p == 50) {
                    chTemplate.append("<sup><a href=\"#fn1\">1</a></sup>");
                }
                chTemplate.append("</p>\n");
            }
            chTemplate.append("<p id=\"fn1\">Сноска к главе для проверки быстрого вырезания из хвоста.</p></body></html>");
            byte[] chBytes = chTemplate.toString().getBytes("UTF-8");

            for (int c = 1; c <= 33; c++) {
                zos.putNextEntry(new java.util.zip.ZipEntry("OEBPS/ch" + c + ".xhtml"));
                zos.write(chBytes);
                zos.closeEntry();
            }
            zos.close();

            long t0 = System.currentTimeMillis();
            EpubParser.ParseResult parsed = EpubParser.parseEpubFull(bigEpub, null, new java.util.concurrent.atomic.AtomicBoolean(false));
            long dt = System.currentTimeMillis() - t0;
            check(parsed != null && parsed.chapters != null && parsed.chapters.size() == 33,
                    "33-chapter benchmark EPUB must parse all 33 chapters, got " + (parsed != null && parsed.chapters != null ? parsed.chapters.size() : -1));
            String ch1Plain = EpubFormatting.stripFormattingTokens(parsed.chapters.get(0).textContent);
            check(ch1Plain.contains("[1]") && !ch1Plain.contains("Сноска к главе"),
                    "33-chapter benchmark must preserve [1] and strip inline footnote body");
            check(parsed.footnotes.get("ch:0|[1]") != null && parsed.footnotes.get("ch:0|[1]").contains("Сноска к главе"),
                    "33-chapter benchmark must extract popup footnote");
            check(dt < 5000, "33-chapter 1.5MB EPUB parse must complete in <5000ms on Dalvik/ART (was 34-245s in #RPT-C864), got " + dt + "ms");
            System.out.println("[harness] v2.0.12 33-ch 1.5MB EPUB full parse benchmark (" + dt + "ms): OK");
        } finally {
            bigEpub.delete();
        }
    }

    private static void testV210ProtocolRuntimeFixes() throws Exception {
        // 1. ServerTimeClock: RTT/2 calibration + API-17-safe ISO-8601 round-trip
        com.onyx.yandexbooks.core.network.ServerTimeClock clk = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance();
        clk.resetForLogout();
        long localSysMs = 1_700_000_000_000L;
        long serverEpochMs = localSysMs + 900_000L; // +15 min server clock
        clk.updateFromServerEpochMs(serverEpochMs, 200L, localSysMs);
        long calibrated = clk.calibratedFromSystemMs(localSysMs);
        check(calibrated == serverEpochMs + 100L,
                "ServerTimeClock must apply RTT/2 (+100ms), got " + (calibrated - serverEpochMs));
        String iso = com.onyx.yandexbooks.core.network.ServerTimeClock.formatIso8601WithOffset(
                1_700_000_000_000L, java.util.TimeZone.getTimeZone("Europe/Moscow"));
        check(iso.startsWith("2023-11-15T01:13:20.000+03:00"), "ISO-8601 format mismatch on Dalvik: " + iso);
        long parsedIso = com.onyx.yandexbooks.core.network.ServerTimeClock.parseIso8601ToEpochMs(iso);
        check(parsedIso == 1_700_000_000_000L, "ISO-8601 round-trip failed: " + parsedIso);

        // 2. ProgressOutboxController: pause/resume tracking, SavingGate, session reset
        com.onyx.yandexbooks.core.sync.ProgressOutboxController outbox =
                com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance();
        outbox.resetBookSessionCounters();
        outbox.resumeTrackingAt(1_000L);
        outbox.pauseTrackingAt(6_500L);
        outbox.resumeTrackingAt(10_000L);
        outbox.pauseTrackingAt(12_500L);
        long timespent = outbox.getAndResetTimespentMsAt(12_500L);
        check(timespent == 8_000L, "ProgressOutboxController must sum active segments (5500+2500=8000), got " + timespent);
        check(outbox.getAndResetTimespentMsAt(12_500L) == 0L, "Secondary getAndResetTimespentMsAt must be 0");

        outbox.acquireSavingGate();
        check(outbox.isSavingGateLocked(), "SavingGate must be locked");
        outbox.markPendingSaveWhileGated();
        outbox.releaseSavingGate();
        check(!outbox.isSavingGateLocked() && outbox.consumePendingSaveWhileGated(),
                "SavingGate pending save flag mismatch");

        // 3. TeXHyphenator: zero single-letter fragments across NBSP & hyphens on Dalvik
        TeXHyphenator hyp = TeXHyphenator.getInstance();
        String[] tricky = new String[]{"и\u00A0она", "в\u00A0океан", "по-иному", "а-ля"};
        for (String word : tricky) {
            List<Integer> pts = hyp.getHyphenationPoints(word);
            int prev = 0;
            for (int pt : pts) {
                String frag = word.substring(prev, pt);
                int letters = 0;
                for (int i = 0; i < frag.length(); i++) {
                    if (Character.isLetter(frag.charAt(i))) letters++;
                }
                check(letters >= 2, "Hyphenation left 1 letter in '" + word + "': " + frag);
                prev = pt;
            }
            if (!pts.isEmpty()) {
                String tail = word.substring(pts.get(pts.size() - 1));
                int letters = 0;
                for (int i = 0; i < tail.length(); i++) {
                    if (Character.isLetter(tail.charAt(i))) letters++;
                }
                check(letters >= 2, "Hyphenation left 1 letter tail in '" + word + "': " + tail);
            }
        }
        System.out.println("[harness] v2.1.0 ServerTimeClock, ProgressOutboxController & TeXHyphenator Dalvik/ART: OK");

        // 4. Phase 1 AtomicFileCompat crash-safe write + .bak fallback recovery on Dalvik/ART
        File workTmp = new File("/data/local/tmp");
        if (!workTmp.exists() || !workTmp.canWrite()) {
            workTmp = new File(System.getProperty("java.io.tmpdir", "/data/local/tmp"));
        }
        File atomicTarget = new File(workTmp, "phase1_atomic_test.txt");
        File atomicBak = new File(workTmp, "phase1_atomic_test.txt.bak");
        try {
            boolean wr = com.onyx.yandexbooks.core.storage.AtomicFileCompat.writeUtf8(atomicTarget, "v1-payload");
            check(wr && atomicTarget.exists(), "AtomicFileCompat initial write must succeed");
            check("v1-payload".equals(com.onyx.yandexbooks.core.storage.AtomicFileCompat.readUtf8(atomicTarget, 4096)),
                    "AtomicFileCompat readUtf8 mismatch");
            // Simulate swap crash: remove target and leave .bak
            check(atomicTarget.delete(), "Test setup delete");
            java.io.FileOutputStream bf = new java.io.FileOutputStream(atomicBak);
            bf.write("bak-recovered".getBytes("UTF-8"));
            bf.close();
            check("bak-recovered".equals(com.onyx.yandexbooks.core.storage.AtomicFileCompat.readUtf8(atomicTarget, 4096)),
                    "AtomicFileCompat must recover from .bak when primary is missing");
            com.onyx.yandexbooks.core.storage.AtomicFileCompat.deleteWithBackup(atomicTarget);
            check(!atomicTarget.exists() && !atomicBak.exists(), "deleteWithBackup must remove both files");
        } finally {
            com.onyx.yandexbooks.core.storage.AtomicFileCompat.deleteWithBackup(atomicTarget);
        }
        System.out.println("[harness] Phase 1 AtomicFileCompat & .bak recovery Dalvik/ART: OK");
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== DeviceRuntimeHarness on Real Android Runtime ===");
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    testLocalAuthServer();
                    testAppUpdateSemVerAndJson();
                    testEpubCssCfiHyphenation();
                    testApiCfiHelpers();
                    testDiagnosticsAndSanitizer();
                    testV209RuntimeFixes();
                    testV210RuntimeFixes();
                    testV211RuntimeFixes();
                    testV212RuntimeFixes();
                    testV210ProtocolRuntimeFixes();
                    System.out.println("=== ALL DEVICE RUNTIME HARNESS TESTS PASSED ===");
                } catch (Throwable t) {
                    failure.set(t);
                    t.printStackTrace(System.err);
                } finally {
                    System.out.flush();
                    System.err.flush();
                    System.exit(failure.get() == null ? 0 : 1);
                }
            }
        });
        worker.start();
        Looper.loop();
        worker.join(5000);
        if (failure.get() != null) {
            throw new RuntimeException("DeviceRuntimeHarness failed", failure.get());
        }
    }
}
