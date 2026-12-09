package com.onyx.yandexbooks.core.network;

import android.util.Log;

import java.security.Provider;
import java.security.Security;

/**
 * Инициализатор современного криптографического провайдера Google Conscrypt.
 * Решает проблему устаревшего системного OpenSSL на Android 4.2 / 4.4,
 * добавляя поддержку TLSv1.2, TLSv1.3 и современных наборов шифров (GCM, ChaCha20).
 */
public class SecurityProvider {

    private static final String TAG = "SecurityProvider";
    private static boolean isInitialized = false;

    public static synchronized boolean initializeSecurityProvider() {
        if (isInitialized) {
            return true;
        }

        // На Android 10+ (API 29+) системный Conscrypt уже содержит TLS 1.3 и поддерживается Android10Platform (ALPN/session tickets).
        // Установка старого Conscrypt 2.5.2 поверх системного на API 29+ отключает HTTP/2 ALPN в OkHttp 3.12.
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            isInitialized = true;
            Log.i(TAG, "API " + android.os.Build.VERSION.SDK_INT + " >= 29: using native platform TLS 1.3 / ALPN provider.");
            com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "API>=29 native Conscrypt active");
            return true;
        }

        try {
            // Динамическая загрузка Conscrypt для предотвращения сбоя при отсутствии в classpath
            Class<?> conscryptClass = Class.forName("org.conscrypt.Conscrypt");
            Provider provider = (Provider) conscryptClass.getMethod("newProvider").invoke(null);
            
            if (provider != null) {
                // Вставляем на первое место в списке провайдеров
                int position = Security.insertProviderAt(provider, 1);
                Log.i(TAG, "Conscrypt provider installed at position " + position);
                com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "Conscrypt installed at pos=" + position);
                isInitialized = true;
                return true;
            }
        } catch (ClassNotFoundException e) {
            Log.w(TAG, "Conscrypt library not found in classpath. Relying on system SSL engine.");
            com.onyx.yandexbooks.core.diag.DiagLogger.w(TAG, "Conscrypt missing, using system SSL");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to initialize Conscrypt provider", t);
            com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "Conscrypt init failed", t);
        }

        return false;
    }

    public static boolean isModernTlsAvailable() {
        return isInitialized;
    }
}
