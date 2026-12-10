package com.onyx.yandexbooks;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.update.AppUpdateManager;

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
}
