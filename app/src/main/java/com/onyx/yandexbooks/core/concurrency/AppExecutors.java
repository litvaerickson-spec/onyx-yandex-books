package com.onyx.yandexbooks.core.concurrency;

import android.os.Handler;
import android.os.Looper;

import com.onyx.yandexbooks.core.diag.DiagLogger;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Централизованный реестр фоновых пулов потоков приложения.
 * Все потоки именованы, являются daemon-потоками и логируют неперехваченные исключения в DiagLogger.
 */
public final class AppExecutors {

    private static final String TAG = "AppExecutors";
    private static volatile @Nullable AppExecutors instance;

    private final ExecutorService dbWriteExecutor;
    private final ExecutorService syncExecutor;
    private final ExecutorService networkExecutor;
    private final ExecutorService downloadsExecutor;
    private final ExecutorService epubPrepExecutor;
    private final ExecutorService coversExecutor;
    private final ExecutorService ioExecutor;
    private final ExecutorService updateCheckExecutor;
    private final ExecutorService updateDownloadExecutor;
    private final @Nullable Handler mainHandler;

    private AppExecutors() {
        this.dbWriteExecutor = newSingleDaemonExecutor("ybooks-db-write");
        this.syncExecutor = newSingleDaemonExecutor("ybooks-sync");
        ThreadPoolExecutor netPool = new ThreadPoolExecutor(
                3,
                6,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(512),
                namedDaemonFactory("ybooks-net"),
                new RejectedExecutionHandler() {
                    @Override
                    public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
                        DiagLogger.w(TAG, "network pool saturated, dropping task");
                    }
                });
        netPool.allowCoreThreadTimeOut(true);
        this.networkExecutor = netPool;
        this.downloadsExecutor = Executors.newFixedThreadPool(2, namedDaemonFactory("ybooks-dl"));
        this.epubPrepExecutor = Executors.newFixedThreadPool(2, namedDaemonFactory("ybooks-epub", -4));
        this.coversExecutor = Executors.newFixedThreadPool(3, namedDaemonFactory("ybooks-covers"));
        ThreadPoolExecutor ioPool = new ThreadPoolExecutor(
                2,
                6,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(256),
                namedDaemonFactory("ybooks-io"),
                new RejectedExecutionHandler() {
                    @Override
                    public void rejectedExecution(Runnable r, ThreadPoolExecutor executor) {
                        DiagLogger.w(TAG, "io pool saturated, dropping task");
                    }
                });
        ioPool.allowCoreThreadTimeOut(true);
        this.ioExecutor = ioPool;
        this.updateCheckExecutor = newSingleDaemonExecutor("ybooks-upd-chk");
        this.updateDownloadExecutor = newSingleDaemonExecutor("ybooks-upd-dl");

        Handler h = null;
        try {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper != null) {
                h = new Handler(mainLooper);
            }
        } catch (Throwable ignored) {
            h = null;
        }
        this.mainHandler = h;
    }

    public static AppExecutors getInstance() {
        AppExecutors current = instance;
        if (current == null) {
            synchronized (AppExecutors.class) {
                current = instance;
                if (current == null) {
                    current = new AppExecutors();
                    instance = current;
                }
            }
        }
        return current;
    }

    public static ThreadFactory namedDaemonFactory(final String prefix) {
        return namedDaemonFactory(prefix, Integer.MIN_VALUE);
    }

    public static ThreadFactory namedDaemonFactory(final String prefix, final int androidThreadPriority) {
        final String safePrefix = (prefix != null && !prefix.isEmpty()) ? prefix : "ybooks-worker";
        final AtomicInteger counter = new AtomicInteger(1);
        return new ThreadFactory() {
            @Override
            public Thread newThread(final Runnable r) {
                Runnable target = (androidThreadPriority == Integer.MIN_VALUE) ? r : new Runnable() {
                    @Override
                    public void run() {
                        try {
                            android.os.Process.setThreadPriority(androidThreadPriority);
                        } catch (Throwable ignored) {}
                        r.run();
                    }
                };
                Thread t = new Thread(target, safePrefix + "-" + counter.getAndIncrement());
                t.setDaemon(true);
                t.setUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                    @Override
                    public void uncaughtException(Thread thread, Throwable e) {
                        DiagLogger.e(TAG, "Uncaught worker failure on " + thread.getName(), e);
                    }
                });
                return t;
            }
        };
    }

    public static ExecutorService newSingleDaemonExecutor(String name) {
        return Executors.newSingleThreadExecutor(namedDaemonFactory(name));
    }

    public ExecutorService dbWrite() {
        return dbWriteExecutor;
    }

    public ExecutorService sync() {
        return syncExecutor;
    }

    public ExecutorService network() {
        return networkExecutor;
    }

    /**
     * Выполняет задачу в сетевом пуле и возвращает false только при фактическом сбросе очереди.
     */
    public boolean tryExecuteNetwork(final Runnable task) {
        if (task == null) return false;
        final boolean[] executedOrQueued = new boolean[]{true};
        try {
            if (networkExecutor instanceof ThreadPoolExecutor) {
                ThreadPoolExecutor tpe = (ThreadPoolExecutor) networkExecutor;
                if (tpe.isShutdown() || (tpe.getQueue().remainingCapacity() == 0 && tpe.getActiveCount() >= tpe.getMaximumPoolSize())) {
                    return false;
                }
            }
            networkExecutor.execute(task);
            return executedOrQueued[0];
        } catch (Throwable t) {
            return false;
        }
    }

    public ExecutorService downloads() {
        return downloadsExecutor;
    }

    public ExecutorService epubPrep() {
        return epubPrepExecutor;
    }

    public ExecutorService covers() {
        return coversExecutor;
    }

    public ExecutorService io() {
        return ioExecutor;
    }

    public ExecutorService updateCheck() {
        return updateCheckExecutor;
    }

    public ExecutorService updateDownload() {
        return updateDownloadExecutor;
    }

    public void postToMain(@Nullable Runnable r) {
        if (r == null) return;
        if (mainHandler != null) {
            mainHandler.post(r);
        } else {
            r.run();
        }
    }
}
