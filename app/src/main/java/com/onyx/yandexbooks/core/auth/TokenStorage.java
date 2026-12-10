package com.onyx.yandexbooks.core.auth;

import android.content.Context;
import android.content.SharedPreferences;

import org.jspecify.annotations.Nullable;

/**
 * Хранилище токенов авторизации OAuth.
 */
public class TokenStorage {

    private static final String PREF_NAME = "yandex_auth_prefs";
    private static final String KEY_ACCESS_TOKEN = "access_token";
    private static final String KEY_REFRESH_TOKEN = "refresh_token";
    private static final String KEY_EXPIRES_AT = "expires_at";
    private static final String KEY_USER_LOGIN = "user_login";

    private static final java.util.concurrent.atomic.AtomicLong AUTH_SESSION_EPOCH =
            new java.util.concurrent.atomic.AtomicLong(1L);

    private final @Nullable SharedPreferences prefs;
    private @Nullable String inMemoryAccessToken;
    private @Nullable String inMemoryRefreshToken;
    private long inMemoryExpiresAt;
    private String inMemoryUserLogin = "";

    public TokenStorage(Context context) {
        this.prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        this.inMemoryAccessToken = null;
        this.inMemoryRefreshToken = null;
    }

    private TokenStorage(@Nullable String inMemoryAccessToken, @Nullable String inMemoryUserLogin) {
        this.prefs = null;
        this.inMemoryAccessToken = inMemoryAccessToken;
        this.inMemoryRefreshToken = "";
        this.inMemoryExpiresAt = 0L;
        this.inMemoryUserLogin = inMemoryUserLogin != null ? inMemoryUserLogin : "";
    }

    public static TokenStorage createInMemoryForTest(String accessToken, String userLogin) {
        return new TokenStorage(accessToken, userLogin);
    }

    public static long getCurrentAuthEpoch() {
        return AUTH_SESSION_EPOCH.get();
    }

    public synchronized void saveTokens(String accessToken, String refreshToken, long expiresInSeconds) {
        long safeExpires = expiresInSeconds > 0L ? expiresInSeconds : 31536000L;
        long expiresAt = System.currentTimeMillis() + (safeExpires * 1000L);
        if (prefs == null) {
            this.inMemoryAccessToken = accessToken;
            this.inMemoryRefreshToken = refreshToken;
            this.inMemoryExpiresAt = expiresAt;
        } else {
            prefs.edit()
                    .putString(KEY_ACCESS_TOKEN, accessToken)
                    .putString(KEY_REFRESH_TOKEN, refreshToken)
                    .putLong(KEY_EXPIRES_AT, expiresAt)
                    .commit();
        }
        AUTH_SESSION_EPOCH.incrementAndGet();
    }

    public synchronized @Nullable String getAccessToken() {
        return prefs != null ? prefs.getString(KEY_ACCESS_TOKEN, null) : inMemoryAccessToken;
    }

    public synchronized @Nullable String getRefreshToken() {
        return prefs != null ? prefs.getString(KEY_REFRESH_TOKEN, null) : inMemoryRefreshToken;
    }

    public synchronized long getExpiresAt() {
        return prefs != null ? prefs.getLong(KEY_EXPIRES_AT, 0L) : inMemoryExpiresAt;
    }

    public synchronized boolean isTokenExpired() {
        long exp = getExpiresAt();
        return exp > 0L && System.currentTimeMillis() >= exp;
    }

    public synchronized boolean isAuthorized() {
        String token = getAccessToken();
        return token != null && !token.isEmpty();
    }

    public synchronized void clear() {
        AUTH_SESSION_EPOCH.incrementAndGet();
        if (prefs == null) {
            inMemoryAccessToken = null;
            inMemoryRefreshToken = null;
            inMemoryExpiresAt = 0L;
            inMemoryUserLogin = "";
        } else {
            prefs.edit().clear().commit();
        }
    }

    public synchronized void setUserLogin(@Nullable String login) {
        if (prefs == null) {
            inMemoryUserLogin = login != null ? login : "";
        } else {
            prefs.edit().putString(KEY_USER_LOGIN, login).apply();
        }
    }

    public synchronized String getUserLogin() {
        return prefs != null ? prefs.getString(KEY_USER_LOGIN, "") : inMemoryUserLogin;
    }
}
