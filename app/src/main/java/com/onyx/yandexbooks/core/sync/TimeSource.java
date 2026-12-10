package com.onyx.yandexbooks.core.sync;

/**
 * Абстракция часов для детерминированного моделирования времени и повторов в тестах DST/PBT.
 */
public interface TimeSource {

    long currentTimeMillis();

    long elapsedRealtime();

    TimeSource SYSTEM = new TimeSource() {
        @Override
        public long currentTimeMillis() {
            return System.currentTimeMillis();
        }

        @Override
        public long elapsedRealtime() {
            try {
                return android.os.SystemClock.elapsedRealtime();
            } catch (Throwable ignored) {
                return System.nanoTime() / 1_000_000L;
            }
        }
    };
}
