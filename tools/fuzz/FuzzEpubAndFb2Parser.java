import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.onyx.yandexbooks.core.epub.ArchiveSafetyGuard;
import com.onyx.yandexbooks.core.epub.EpubFormatting;
import com.onyx.yandexbooks.core.epub.EpubParser;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;

/**
 * Jazzer fuzz target covering EPUB/FB2/CSS/XML/Zip-Slip/ZIP-bomb attack surfaces.
 * Fails immediately on unhandled crashes, OOMs, or excessive timeouts.
 */
public class FuzzEpubAndFb2Parser {

    private static File tempWorkDir;

    public static void fuzzerInitialize() {
        try {
            tempWorkDir = new File("tools/fuzz/.corpus_work/tmp");
            if (!tempWorkDir.exists()) {
                tempWorkDir.mkdirs();
            }
        } catch (Throwable ignored) {
            tempWorkDir = new File(".");
        }
    }

    public static void fuzzerTestOneInput(FuzzedDataProvider data) {
        int mode = data.consumeInt(0, 4);
        if (mode == 0) {
            String rawPath = data.consumeString(256);
            ArchiveSafetyGuard.isSafeEntryName(rawPath);
            ArchiveSafetyGuard.sanitizeXmlAgainstXxe(rawPath);
        } else if (mode == 1) {
            String rawHtml = data.consumeRemainingAsString();
            EpubParser.cleanHtmlText(rawHtml, "OEBPS/ch1.xhtml");
            EpubFormatting.extractRichHtmlText(rawHtml, "OEBPS/ch1.xhtml", null);
        } else if (mode == 2) {
            byte[] fb2Bytes = data.consumeRemainingAsBytes();
            if (fb2Bytes.length > 0 && fb2Bytes.length <= 262_144) {
                File tmpFb2 = new File(tempWorkDir, "fuzz.fb2");
                try (FileOutputStream fos = new FileOutputStream(tmpFb2)) {
                    fos.write(fb2Bytes);
                } catch (Throwable ignored) {
                    return;
                }
                EpubParser.parseEpubFull(tmpFb2);
            }
        } else if (mode == 3) {
            String css = data.consumeRemainingAsString();
            EpubFormatting.buildCssSheet(null, "<style>" + css + "</style><p class='a'>x</p>", "ch1.xhtml", null);
        } else {
            byte[] zipOrEpub = data.consumeRemainingAsBytes();
            if (zipOrEpub.length > 0 && zipOrEpub.length <= 262_144) {
                File tmpEpub = new File(tempWorkDir, "fuzz.epub");
                try (FileOutputStream fos = new FileOutputStream(tmpEpub)) {
                    fos.write(zipOrEpub);
                } catch (Throwable ignored) {
                    return;
                }
                EpubParser.parseEpubFull(tmpEpub);
            }
        }
    }
}
