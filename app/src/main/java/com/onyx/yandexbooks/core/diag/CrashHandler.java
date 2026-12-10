package com.onyx.yandexbooks.core.diag;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Locale;

/**
 * Перехватчик необработанных исключений приложения.
 * Атомарно сохраняет очищенный от персональных данных стек сбоя во внутренний файл last_crash.txt
 * и обязательно передаёт управление стандартному системному обрабоку.
 */
public final class CrashHandler implements Thread.UncaughtExceptionHandler {

    private static final String TAG = "CrashHandler";
    public static final String CRASH_FILE_NAME = "last_crash.txt";
    private static final int MAX_CRASH_BYTES = 14 * 1024;

    private static final java.util.concurrent.atomic.AtomicBoolean INSTALLED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private final Context appContext;
    private final Thread.UncaughtExceptionHandler previousHandler;

    private CrashHandler(Context appContext, Thread.UncaughtExceptionHandler previousHandler) {
        this.appContext = appContext.getApplicationContext();
        this.previousHandler = previousHandler;
    }

    public static void install(Context context) {
        if (INSTALLED.get() || context == null) {
            return;
        }
        try {
            DiagLogger.initPersistence(context.getApplicationContext().getFilesDir());
        } catch (Throwable ignored) {}
        Thread.UncaughtExceptionHandler current = Thread.getDefaultUncaughtExceptionHandler();
        if (current instanceof CrashHandler) {
            INSTALLED.set(true);
            return;
        }
        if (INSTALLED.compareAndSet(false, true)) {
            CrashHandler handler = new CrashHandler(context, current);
            Thread.setDefaultUncaughtExceptionHandler(handler);
            DiagLogger.i(TAG, "CrashHandler installed");
        }
    }

    @Override
    public void uncaughtException(Thread thread, Throwable throwable) {
        try {
            CrashLoopGuard.recordExceptionIfEarlyStartup(appContext);
            saveCrashReport(appContext, thread, throwable);
        } catch (Throwable writeErr) {
            Log.e(TAG, "Failed to persist crash report", writeErr);
        } finally {
            if (previousHandler != null && previousHandler != this) {
                previousHandler.uncaughtException(thread, throwable);
            }
        }
    }

    public static void saveCrashReport(Context context, Thread thread, Throwable throwable) {
        if (context == null || throwable == null) return;
        String appVer = "unknown";
        int verCode = 0;
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            if (pi != null) {
                appVer = pi.versionName != null ? pi.versionName : "unknown";
                verCode = pi.versionCode;
            }
        } catch (Throwable ignored) {}

        Runtime rt = Runtime.getRuntime();
        long usedMb = Math.max(0L, (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L));
        long maxMb = Math.max(1L, rt.maxMemory() / (1024L * 1024L));

        String text;
        if (throwable instanceof OutOfMemoryError) {
            // Быстрый путь при OOM без выделения крупных буферов кольцевого лога
            StringBuilder oom = new StringBuilder(512);
            oom.append("Device: ").append(safe(Build.MANUFACTURER)).append(' ').append(safe(Build.MODEL)).append('\n');
            oom.append("Android: ").append(safe(Build.VERSION.RELEASE)).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
            oom.append("App: v").append(appVer).append(" (build ").append(verCode).append(")\n");
            oom.append("Heap: ").append(usedMb).append('/').append(maxMb).append(" MB | Thread: ")
                    .append(thread != null ? thread.getName() : "unknown").append('\n');
            oom.append("OutOfMemoryError: ").append(throwable.getMessage() != null ? throwable.getMessage() : "heap exhausted").append('\n');
            StackTraceElement[] frames = throwable.getStackTrace();
            if (frames != null) {
                int lim = Math.min(8, frames.length);
                for (int i = 0; i < lim; i++) {
                    oom.append("  at ").append(frames[i].toString()).append('\n');
                }
            }
            text = DiagSanitizer.capLength(DiagSanitizer.sanitize(oom.toString()), 2048);
        } else {
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            throwable.printStackTrace(pw);
            pw.flush();

            StringBuilder sb = new StringBuilder();
            sb.append("Device: ").append(safe(Build.MANUFACTURER)).append(" ").append(safe(Build.MODEL))
                    .append(" (").append(safe(Build.DEVICE)).append(" / ").append(safe(Build.CPU_ABI)).append(")\n");
            sb.append("Android: ").append(safe(Build.VERSION.RELEASE))
                    .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
            sb.append("App: v").append(appVer).append(" (build ").append(verCode).append(")\n");
            sb.append(String.format(Locale.US, "Heap: %d/%d MB | Thread: %s\n",
                    usedMb, maxMb, thread != null ? thread.getName() : "unknown"));
            sb.append("--- STACKTRACE ---\n");
            sb.append(DiagSanitizer.sanitize(sw.toString()));
            sb.append("\n--- RECENT LOGS ---\n");
            sb.append(DiagLogger.dumpFormatted());

            text = DiagSanitizer.capLength(DiagSanitizer.sanitize(sb.toString()), MAX_CRASH_BYTES);
        }
        File target = getCrashFile(context);
        com.onyx.yandexbooks.core.storage.AtomicFileCompat.writeUtf8(target, text);
    }

    public static File getCrashFile(Context context) {
        return new File(context.getFilesDir(), CRASH_FILE_NAME);
    }

    public static boolean hasPendingCrash(Context context) {
        if (context == null) return false;
        File f = getCrashFile(context);
        return f.exists() && f.isFile() && f.length() > 0L;
    }

    public static String readPendingCrash(Context context) {
        if (context == null) return "";
        String raw = com.onyx.yandexbooks.core.storage.AtomicFileCompat.readUtf8(getCrashFile(context), MAX_CRASH_BYTES);
        return raw.isEmpty() ? "" : DiagSanitizer.sanitize(raw);
    }

    public static void clearPendingCrash(Context context) {
        if (context == null) return;
        com.onyx.yandexbooks.core.storage.AtomicFileCompat.deleteWithBackup(getCrashFile(context));
    }

    private static String safe(String v) {
        return v != null ? v.trim() : "unknown";
    }
}
