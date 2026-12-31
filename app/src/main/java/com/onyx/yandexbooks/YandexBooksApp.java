package com.onyx.yandexbooks;

import android.app.Application;
import android.util.Log;

import com.onyx.yandexbooks.core.network.SecurityProvider;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;

/**
 * Главный класс приложения.
 * Выполняет первичную инициализацию криптопровайдера Conscrypt для поддержки TLS 1.2/1.3
 * на старых версиях Android 4.2 (Darwin 3) и Android 4.4 (Darwin 5/6).
 */
public class YandexBooksApp extends Application {

    private static final String TAG = "YandexBooksApp";
    private static volatile YandexBooksApp instance;
    private static final java.util.concurrent.atomic.AtomicBoolean heavyServicesInitialized =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static void setInstance(YandexBooksApp app) {
        instance = app;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        setInstance(this);

        com.onyx.yandexbooks.core.diag.CrashLoopGuard.markProcessStart();

        // 0. Установка перехватчика падений и отслеживания переднего плана для ANR-монитора
        com.onyx.yandexbooks.core.diag.CrashHandler.install(this);
        com.onyx.yandexbooks.core.diag.QaStrictMode.installIfEnabled(this);
        final boolean safeModePending = com.onyx.yandexbooks.core.diag.CrashLoopGuard.shouldEnterSafeMode(this);
        if (safeModePending) {
            com.onyx.yandexbooks.core.diag.CrashLoopGuard.markSafeModeEntered();
        }
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            private int startedCount = 0;
            @Override public void onActivityCreated(android.app.Activity a, android.os.Bundle s) {}
            @Override public void onActivityStarted(android.app.Activity a) {
                if (startedCount == 0) {
                    com.onyx.yandexbooks.core.diag.AnrWatchdog.setAppInForeground(true);
                }
                startedCount++;
            }
            @Override public void onActivityResumed(android.app.Activity a) {}
            @Override public void onActivityPaused(android.app.Activity a) {}
            @Override public void onActivityStopped(android.app.Activity a) {
                startedCount = Math.max(0, startedCount - 1);
                if (startedCount == 0) {
                    com.onyx.yandexbooks.core.diag.AnrWatchdog.setAppInForeground(false);
                }
            }
            @Override public void onActivitySaveInstanceState(android.app.Activity a, android.os.Bundle o) {}
            @Override public void onActivityDestroyed(android.app.Activity a) {}
        });
        com.onyx.yandexbooks.core.diag.AnrWatchdog.startIfNeeded();
        if (safeModePending) {
            // При переходе в SafeMode не инициализируем тяжёлые компоненты и не сбрасываем счётчик
            com.onyx.yandexbooks.core.ui.UiScaleHelper.init(this);
            com.onyx.yandexbooks.core.diag.DiagLogger.breadcrumb("APP", "onCreate safeModePending=true");
            return;
        }
        com.onyx.yandexbooks.core.diag.CrashLoopGuard.scheduleHealthyMark(this);
        ensureServicesInitialized(this);
    }

    public static void ensureServicesInitialized(android.content.Context context) {
        if (context == null || !heavyServicesInitialized.compareAndSet(false, true)) {
            return;
        }
        android.content.Context appCtx = context.getApplicationContext();

        // 1. Активация современного TLS 1.2 / TLS 1.3 через Conscrypt
        boolean securityInitialized = SecurityProvider.initializeSecurityProvider();
        com.onyx.yandexbooks.core.diag.DiagLogger.breadcrumb("APP", "onCreate conscrypt=" + securityInitialized);
        if (securityInitialized) {
            Log.i(TAG, "Conscrypt security provider successfully installed. TLS 1.2/1.3 active.");
        } else {
            Log.w(TAG, "Conscrypt provider initialization skipped or failed, fallback to system TLS.");
        }

        // 2. Инициализация базы данных SQLite
        DatabaseHelper.getInstance(appCtx);

        // 3. Инициализация масштабирования интерфейса (UI & Font Scale) и таблиц переносов TeX
        com.onyx.yandexbooks.core.ui.UiScaleHelper.init(appCtx);
        com.onyx.yandexbooks.core.typography.TeXHyphenator.getInstance().init(appCtx);
        com.onyx.yandexbooks.core.storage.AppSettings settings = new com.onyx.yandexbooks.core.storage.AppSettings(appCtx);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(appCtx, settings.getUiScale());

        // 4. Регистрация слушателя восстановления сети для отложенной синхронизации
        com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(appCtx).registerConnectivityReceiver();
    }

    public static YandexBooksApp getInstance() {
        return instance;
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_MODERATE) {
            boolean aggressive = (level >= TRIM_MEMORY_RUNNING_LOW);
            com.onyx.yandexbooks.core.diag.DiagLogger.breadcrumb("MEM", "onTrimMemory level=" + level + " aggressive=" + aggressive);
            com.onyx.yandexbooks.core.storage.CacheManager.trimMemoryCaches(aggressive);
            if (aggressive) {
                com.onyx.yandexbooks.core.ui.CoverLoader.clearMemoryCacheIfInitialized();
                com.onyx.yandexbooks.core.typography.TeXHyphenator.getInstance().clearCache();
            }
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        com.onyx.yandexbooks.core.storage.CacheManager.trimMemoryCaches(true);
        com.onyx.yandexbooks.core.ui.CoverLoader.clearMemoryCacheIfInitialized();
        com.onyx.yandexbooks.core.typography.TeXHyphenator.getInstance().clearCache();
    }
}
