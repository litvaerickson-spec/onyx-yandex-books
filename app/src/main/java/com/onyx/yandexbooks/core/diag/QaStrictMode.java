package com.onyx.yandexbooks.core.diag;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.StrictMode;

/**
 * Installs StrictMode thread and VM leak detectors strictly in debug/QA builds
 * or when system property debug.ybooks.strict=1 is set on test devices/emulators.
 */
public final class QaStrictMode {

    private static final String TAG = "QaStrictMode";

    private QaStrictMode() {}

    public static void installIfEnabled(Context context) {
        if (context == null || !isQaStrictEnabled(context)) {
            return;
        }
        try {
            StrictMode.ThreadPolicy.Builder tb = new StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .penaltyLog();
            StrictMode.setThreadPolicy(tb.build());

            StrictMode.VmPolicy.Builder vb = new StrictMode.VmPolicy.Builder()
                    .detectLeakedSqlLiteObjects()
                    .detectLeakedClosableObjects()
                    .detectActivityLeaks()
                    .penaltyLog();
            StrictMode.setVmPolicy(vb.build());

            DiagLogger.i(TAG, "StrictMode enabled for QA verification");
        } catch (Throwable t) {
            DiagLogger.w(TAG, "StrictMode setup skipped: " + t.getMessage());
        }
    }

    public static boolean isQaStrictEnabled(Context context) {
        try {
            ApplicationInfo ai = context.getApplicationInfo();
            if (ai != null && (ai.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                return true;
            }
        } catch (Throwable infoErr) {
            DiagLogger.w(TAG, "ApplicationInfo lookup failed: " + infoErr.getMessage());
        }
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object val = sp.getMethod("get", String.class, String.class).invoke(null, "debug.ybooks.strict", "0");
            return "1".equals(String.valueOf(val).trim());
        } catch (Throwable propErr) {
            return false;
        }
    }
}
