package com.onyx.yandexbooks.core.diag;

import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight Main-Looper watchdog that captures main + worker stacktraces
 * whenever UI responsiveness stalls >= 4000ms (without killing production users).
 */
public final class AnrWatchdog {

    private static final String TAG = "AnrWatchdog";
    private static final long POLL_INTERVAL_MS = 2_000L;
    private static final long ANR_THRESHOLD_MS = 4_000L;

    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static volatile boolean appInForeground = true;
    private static volatile boolean resetStallBaseline = false;

    private AnrWatchdog() {}

    public static void setAppInForeground(boolean inForeground) {
        if (appInForeground != inForeground) {
            appInForeground = inForeground;
            if (inForeground) {
                resetStallBaseline = true;
            }
        }
    }

    public static void startIfNeeded() {
        if (!STARTED.compareAndSet(false, true)) {
            return;
        }
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final AtomicInteger tick = new AtomicInteger(0);
        final Runnable ticker = new Runnable() {
            @Override
            public void run() {
                tick.set(0);
            }
        };

        Thread t = java.util.concurrent.Executors.defaultThreadFactory().newThread(new Runnable() {
            @Override
            public void run() {
                boolean reportedForCurrentStall = false;
                long stallStartUptimeMs = 0L;
                while (!Thread.currentThread().isInterrupted()) {
                    try {
                        if (!appInForeground) {
                            reportedForCurrentStall = false;
                            tick.set(0);
                            stallStartUptimeMs = 0L;
                            Thread.sleep(POLL_INTERVAL_MS);
                            continue;
                        }
                        if (resetStallBaseline) {
                            resetStallBaseline = false;
                            reportedForCurrentStall = false;
                            tick.set(0);
                        }
                        if (tick.get() == 0) {
                            reportedForCurrentStall = false;
                            stallStartUptimeMs = SystemClock.uptimeMillis();
                            tick.set(1);
                            mainHandler.post(ticker);
                        } else {
                            long stalledMs = SystemClock.uptimeMillis() - stallStartUptimeMs;
                            if (stalledMs >= ANR_THRESHOLD_MS && !reportedForCurrentStall && !Debug.isDebuggerConnected()) {
                                reportedForCurrentStall = true;
                                reportStall(stalledMs);
                            }
                        }
                        Thread.sleep(POLL_INTERVAL_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Throwable loopErr) {
                        DiagLogger.w(TAG, "Watchdog poll error: " + loopErr.getMessage());
                    }
                }
            }
        });
        t.setName("YBooks-AnrWatchdog");
        t.setDaemon(true);
        t.start();
    }

    private static void reportStall(long stalledMs) {
        try {
            Thread mainThread = Looper.getMainLooper().getThread();
            StackTraceElement[] mainFrames = mainThread.getStackTrace();
            StringBuilder sb = new StringBuilder();
            sb.append("YBOOKS_ANR_DETECTED main stalled ").append(stalledMs).append("ms at ");
            int limit = Math.min(8, mainFrames.length);
            for (int i = 0; i < limit; i++) {
                sb.append(mainFrames[i].toString()).append(" <- ");
            }
            Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
            int extraThreads = 0;
            for (Map.Entry<Thread, StackTraceElement[]> entry : all.entrySet()) {
                Thread th = entry.getKey();
                if (th == mainThread || !th.getName().contains("YBooks")) continue;
                StackTraceElement[] st = entry.getValue();
                if (st != null && st.length > 0 && extraThreads < 3) {
                    sb.append(" | ").append(th.getName()).append("@").append(st[0].toString());
                    extraThreads++;
                }
            }
            DiagLogger.e(TAG, sb.toString());
        } catch (Throwable logErr) {
            DiagLogger.w(TAG, "reportStall failed: " + logErr.getMessage());
        }
    }
}
