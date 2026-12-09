package com.onyx.yandexbooks.core.diag;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.Charset;
import java.util.Locale;

/**
 * Перехватчик необработанных исключений приложения.
 * Атомарно сохраняет очищенный от персональных данных стек сбоя во внутренний файл last_crash.txt
 * и обязательно передаёт управление стандартному системному обработчику.
 */
public final class CrashHandler implements Thread.UncaughtExceptionHandler {

    private static final String TAG = "CrashHandler";
    public static final String CRASH_FILE_NAME = "last_crash.txt";
    private static final int MAX_CRASH_BYTES = 14 * 1024;
    private static final Charset UTF_8 = Charset.forName("UTF-8");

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
        File tmp = new File(target.getParentFile(), CRASH_FILE_NAME + ".tmp");
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(tmp, false);
            fos.write(text.getBytes(UTF_8));
            fos.flush();
            fos.close();
            fos = null;
            if (target.exists()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            if (!tmp.renameTo(target)) {
                FileOutputStream direct = new FileOutputStream(target, false);
                direct.write(text.getBytes(UTF_8));
                direct.close();
            }
        } catch (Throwable ignored) {
        } finally {
            if (fos != null) {
                try { fos.close(); } catch (Throwable ignored) {}
            }
            if (tmp.exists()) {
                try { tmp.delete(); } catch (Throwable ignored) {}
            }
        }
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
        if (!hasPendingCrash(context)) return "";
        File f = getCrashFile(context);
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            int total = 0;
            while ((n = fis.read(buf)) != -1 && total < MAX_CRASH_BYTES) {
                int take = Math.min(n, MAX_CRASH_BYTES - total);
                bos.write(buf, 0, take);
                total += take;
            }
            return DiagSanitizer.sanitize(new String(bos.toByteArray(), UTF_8));
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (fis != null) {
                try { fis.close(); } catch (Throwable ignored) {}
            }
        }
    }

    public static void clearPendingCrash(Context context) {
        if (context == null) return;
        File f = getCrashFile(context);
        if (f.exists()) {
            try {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            } catch (Throwable ignored) {}
        }
    }

    private static String safe(String v) {
        return v != null ? v.trim() : "unknown";
    }
}
