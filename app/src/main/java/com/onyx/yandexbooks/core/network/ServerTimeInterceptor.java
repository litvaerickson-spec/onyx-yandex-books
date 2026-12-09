package com.onyx.yandexbooks.core.network;

import android.os.SystemClock;

import java.io.IOException;

import okhttp3.Interceptor;
import okhttp3.Response;

/**
 * Перехватчик OkHttp для калибровки серверного времени по HTTP-заголовку Date (с компенсацией RTT/2)
 * и извлечения страны подписки из заголовка x-country.
 */
public class ServerTimeInterceptor implements Interceptor {

    @Override
    public Response intercept(Chain chain) throws IOException {
        long startElapsed = SystemClock.elapsedRealtime();
        Response response = chain.proceed(chain.request());
        long rttMs = Math.max(0L, SystemClock.elapsedRealtime() - startElapsed);

        try {
            if (response.networkResponse() != null
                    && com.onyx.yandexbooks.core.api.YandexBooksApiClient.isYandexOrBookmateHost(response.request().url().toString())) {
                String dateHeader = response.header("Date");
                if (dateHeader != null && !dateHeader.isEmpty()) {
                    ServerTimeClock.getInstance().updateFromHttpDate(dateHeader, rttMs);
                }
                String xCountry = response.header("x-country");
                if (xCountry != null && !xCountry.trim().isEmpty()) {
                    ServerTimeClock.getInstance().setSubscriptionCountry(xCountry);
                }
            }
        } catch (Throwable ignored) {}

        return response;
    }
}
