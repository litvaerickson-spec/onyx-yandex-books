package com.onyx.yandexbooks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onyx.yandexbooks.core.diag.BugReportPayload;
import com.onyx.yandexbooks.core.diag.DiagSanitizer;
import com.onyx.yandexbooks.core.typography.TeXHyphenator;
import com.onyx.yandexbooks.core.update.AppUpdateManager;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

public class BaselineSanityTest {

    @Test
    void hyphenatorDoesNotLeaveSingleLettersAroundNbspOrHyphens() {
        TeXHyphenator hyp = TeXHyphenator.getInstance();
        String[] inputs = {"и\u00A0она", "в\u00A0океан", "по-иному", "а-ля", "а1-ия"};
        for (String w : inputs) {
            List<Integer> pts = hyp.getHyphenationPoints(w);
            int prev = 0;
            for (int idx : pts) {
                String frag = w.substring(prev, idx);
                assertTrue(countLetters(frag) >= 2, "Single-letter prefix fragment in '" + w + "' -> '" + frag + "'");
                prev = idx;
            }
            if (!pts.isEmpty()) {
                String tail = w.substring(pts.get(pts.size() - 1));
                assertTrue(countLetters(tail) >= 2, "Single-letter suffix fragment in '" + w + "' -> '" + tail + "'");
            }
        }
        assertFalse(hyp.getHyphenationPoints("приложение").isEmpty());
    }

    @Test
    void sanitizerRedactsTokensPhonesIpv6AndSdcardPaths() {
        String raw = "[12:34:56] Auth-Token: y0_secretToken123456 phone=+7 (999) 123-45-67 ip6=2001:db8::1 file=/sdcard/Books/secret.epub";
        String clean = DiagSanitizer.sanitize(raw);
        assertFalse(clean.contains("y0_secretToken"), "Token leaked: " + clean);
        assertFalse(clean.contains("123-45-67"), "Phone leaked: " + clean);
        assertFalse(clean.contains("2001:db8::1"), "IPv6 leaked: " + clean);
        assertFalse(clean.contains("secret.epub"), "Book filename leaked: " + clean);
        assertTrue(clean.contains("[12:34:56]"), "Timestamp must remain intact");
    }

    @Test
    void bugReportPayloadCapsCyrillicUtf8WithoutBrokenSurrogates() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 45000; i++) {
            sb.append('Б');
        }
        String capped = BugReportPayload.capUtf8Bytes(sb.toString(), 36 * 1024);
        int byteLen = capped.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(byteLen <= 36 * 1024, "Exceeded UTF-8 byte cap: " + byteLen);
        assertTrue(capped.endsWith("...[truncated]"));
    }

    @Test
    void semVerComparisonHandlesPreReleaseAndBuildMetadata() {
        assertTrue(AppUpdateManager.isVersionNewer("2.1.0-beta10", "2.1.0-beta2"));
        assertFalse(AppUpdateManager.isVersionNewer("2.1.0+build99", "2.1.0"));
        assertFalse(AppUpdateManager.isVersionNewer("2.1.0", "2.1.0+build1"));
        assertEquals(false, AppUpdateManager.isVersionNewer("2.1.0-beta.1", "2.1.0"));
    }

    private static int countLetters(String s) {
        int count = 0;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetter(s.charAt(i))) {
                count++;
            }
        }
        return count;
    }
}
