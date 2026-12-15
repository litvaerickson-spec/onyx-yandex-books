package com.onyx.yandexbooks.core.diag;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/**
 * Guards against unrecoverable startup crash loops.
 * Only real uncaught exceptions within EARLY_CRASH_UPTIME_MS of process start increment
 * the tripwire counter so OS kills / adb am kill / force-stop never cause false positives.
 */
public final class CrashLoopGuard {

    private static final String PREFS = "ybooks_crash_loop_guard";
    private static final String KEY_COUNT = "early_crash_count";
    private static final String KEY_LAST_CRASH_WALL_MS = "last_early_crash_wall_ms";
    private static final String KEY_SAFE_MODE_ACTIVE = "safe_mode_active";

    private static final long EARLY_CRASH_UPTIME_MS = 18_000L;
    private static final long WINDOW_WALL_MS = 5L * 60L * 1000L;
    private static final long HEALTHY_UPTIME_DELAY_MS = 30_000L;
    private static final int CRASH_THRESHOLD = 2;

    private static volatile long processStartElapsedMs = SystemClock.elapsedRealtime();
    private static volatile boolean safeModeActiveThisProcess = false;

    private CrashLoopGuard() {}

    public static void markProcessStart() {
        processStartElapsedMs = SystemClock.elapsedRealtime();
        safeModeActiveThisProcess = false;
    }

    public static void markSafeModeEntered() {
        safeModeActiveThisProcess = true;
    }

    public static void recordExceptionIfEarlyStartup(Context context) {
        if (context == null) return;
        long uptime = SystemClock.elapsedRealtime() - processStartElapsedMs;
        if (uptime > EARLY_CRASH_UPTIME_MS) {
            return;
        }
        try {
            long nowWall = System.currentTimeMillis();
            SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long prevWall = sp.getLong(KEY_LAST_CRASH_WALL_MS, 0L);
            int count = (prevWall > 0L && (nowWall - prevWall) <= WINDOW_WALL_MS)
                    ? sp.getInt(KEY_COUNT, 0) + 1
                    : 1;
            sp.edit()
                    .putInt(KEY_COUNT, count)
                    .putLong(KEY_LAST_CRASH_WALL_MS, nowWall)
                    .putBoolean(KEY_SAFE_MODE_ACTIVE, count >= CRASH_THRESHOLD)
                    .commit();
        } catch (Throwable spErr) {
            DiagLogger.w("CrashLoopGuard", "recordException failed: " + spErr.getMessage());
        }
    }

    public static boolean shouldEnterSafeMode(Context context) {
        if (context == null) return false;
        try {
            SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (!sp.getBoolean(KEY_SAFE_MODE_ACTIVE, false)) {
                return false;
            }
            long lastWall = sp.getLong(KEY_LAST_CRASH_WALL_MS, 0L);
            if (lastWall <= 0L || (System.currentTimeMillis() - lastWall) > WINDOW_WALL_MS) {
                reset(context);
                return false;
            }
            return true;
        } catch (Throwable readErr) {
            DiagLogger.w("CrashLoopGuard", "shouldEnterSafeMode check failed: " + readErr.getMessage());
            return false;
        }
    }

    public static void reset(Context context) {
        if (context == null) return;
        try {
            context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_COUNT, 0)
                    .putLong(KEY_LAST_CRASH_WALL_MS, 0L)
                    .putBoolean(KEY_SAFE_MODE_ACTIVE, false)
                    .commit();
        } catch (Throwable resetErr) {
            DiagLogger.w("CrashLoopGuard", "reset failed: " + resetErr.getMessage());
        }
    }

    public static void scheduleHealthyMark(final Context context) {
        if (context == null || safeModeActiveThisProcess) return;
        final Context appCtx = context.getApplicationContext();
        try {
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!safeModeActiveThisProcess) {
                        reset(appCtx);
                    }
                }
            }, HEALTHY_UPTIME_DELAY_MS);
        } catch (Throwable schedErr) {
            DiagLogger.w("CrashLoopGuard", "scheduleHealthyMark skipped: " + schedErr.getMessage());
        }
    }
}
