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

    private static void setInstance(YandexBooksApp app) {
        instance = app;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        setInstance(this);

        com.onyx.yandexbooks.core.diag.CrashLoopGuard.markProcessStart();

        // 0. Установка перехватчика падений, QA StrictMode (в debug/QA) и ANR-монитора
        com.onyx.yandexbooks.core.diag.CrashHandler.install(this);
        com.onyx.yandexbooks.core.diag.QaStrictMode.installIfEnabled(this);
        com.onyx.yandexbooks.core.diag.AnrWatchdog.startIfNeeded();
        com.onyx.yandexbooks.core.diag.CrashLoopGuard.scheduleHealthyMark(this);

        // 1. Активация современного TLS 1.2 / TLS 1.3 через Conscrypt
        boolean securityInitialized = SecurityProvider.initializeSecurityProvider();
        com.onyx.yandexbooks.core.diag.DiagLogger.breadcrumb("APP", "onCreate conscrypt=" + securityInitialized);
        if (securityInitialized) {
            Log.i(TAG, "Conscrypt security provider successfully installed. TLS 1.2/1.3 active.");
        } else {
            Log.w(TAG, "Conscrypt provider initialization skipped or failed, fallback to system TLS.");
        }

        // 2. Инициализация базы данных SQLite
        DatabaseHelper.getInstance(this);

        // 3. Инициализация масштабирования интерфейса (UI & Font Scale)
        com.onyx.yandexbooks.core.ui.UiScaleHelper.init(this);
        com.onyx.yandexbooks.core.storage.AppSettings settings = new com.onyx.yandexbooks.core.storage.AppSettings(this);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(this, settings.getUiScale());

        // 4. Регистрация слушателя восстановления сети для отложенной синхронизации
        com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).registerConnectivityReceiver();
    }

    public static YandexBooksApp getInstance() {
        return instance;
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_MODERATE || level == TRIM_MEMORY_UI_HIDDEN) {
            boolean aggressive = (level >= TRIM_MEMORY_RUNNING_LOW);
            com.onyx.yandexbooks.core.diag.DiagLogger.breadcrumb("MEM", "onTrimMemory level=" + level + " aggressive=" + aggressive);
            com.onyx.yandexbooks.core.storage.CacheManager.trimMemoryCaches(aggressive);
            if (aggressive) {
                com.onyx.yandexbooks.core.ui.CoverLoader.clearAllCaches(this);
                com.onyx.yandexbooks.core.typography.TeXHyphenator.getInstance().clearCache();
            }
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        com.onyx.yandexbooks.core.storage.CacheManager.trimMemoryCaches(true);
        com.onyx.yandexbooks.core.ui.CoverLoader.clearAllCaches(this);
        com.onyx.yandexbooks.core.typography.TeXHyphenator.getInstance().clearCache();
    }
}
