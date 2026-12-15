package com.onyx.yandexbooks.core.network;

import com.onyx.yandexbooks.YandexBooksApp;
import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Калиброванные часы клиента: вычисляют смещение относительно сервера по HTTP-заголовку Date
 * с компенсацией RTT/2 и предоставляют API-17-безопасный форматтер/парсер ISO-8601.
 */
public class ServerTimeClock {

    private static final String TAG = "ServerTimeClock";

    public static final long SERVER_OFFSET_TTL_MS = 3_600_000L;      // 1 час
    public static final long DISCARD_OFFSET_AGE_MS = 259_200_000L;  // 3 дня
    public static final long CLOCK_JUMP_THRESHOLD_MS = 600_000L;    // 10 минут

    private static final String META_OFFSET = "server_time_offset_ms";
    private static final String META_SYNCED_AT = "server_time_synced_at_ms";
    private static final String META_COUNTRY = "subscription_country";

    private static final ServerTimeClock INSTANCE = new ServerTimeClock();

    private volatile long offsetMs = 0L;
    private volatile long syncedAtSystemMs = 0L;
    private volatile long syncedAtMonoMs = 0L;
    private volatile String subscriptionCountry = "";
    private volatile boolean loadedFromDb = false;

    private volatile long lastPersistedOffsetMs = Long.MIN_VALUE;
    private volatile long lastPersistedAtMs = 0L;

    private static long currentMonotonicMs() {
        try {
            long er = android.os.SystemClock.elapsedRealtime();
            if (er > 0L) return er;
        } catch (Throwable ignored) {}
        return System.nanoTime() / 1_000_000L;
    }

    public static ServerTimeClock getInstance() {
        return INSTANCE;
    }

    private ServerTimeClock() {
    }

    private void ensureLoadedFromDb() {
        if (loadedFromDb) return;
        try {
            YandexBooksApp app = YandexBooksApp.getInstance();
            if (app == null) return;
            DatabaseHelper db = DatabaseHelper.getInstance(app);
            String off = db.getSyncMeta(META_OFFSET, "0");
            String ts = db.getSyncMeta(META_SYNCED_AT, "0");
            String country = db.getSyncMeta(META_COUNTRY, "");
            long parsedOff = 0L;
            long parsedTs = 0L;
            try { parsedOff = Long.parseLong(off); } catch (Throwable ignored) {}
            try { parsedTs = Long.parseLong(ts); } catch (Throwable ignored) {}
            synchronized (this) {
                if (!loadedFromDb) {
                    if (syncedAtSystemMs <= 0L && parsedTs > 0L) {
                        offsetMs = parsedOff;
                        syncedAtSystemMs = parsedTs;
                        lastPersistedOffsetMs = parsedOff;
                        lastPersistedAtMs = parsedTs;
                    }
                    if ((subscriptionCountry == null || subscriptionCountry.isEmpty()) && country != null) {
                        subscriptionCountry = country.trim();
                    }
                    loadedFromDb = true;
                }
            }
        } catch (Throwable ignored) {}
    }

    public synchronized void resetForLogout() {
        this.offsetMs = 0L;
        this.syncedAtSystemMs = 0L;
        this.syncedAtMonoMs = 0L;
        this.subscriptionCountry = "";
        this.loadedFromDb = false;
        this.lastPersistedOffsetMs = Long.MIN_VALUE;
        this.lastPersistedAtMs = 0L;
    }

    public void updateFromHttpDate(String rfc1123DateHeader, long rttMs) {
        if (rfc1123DateHeader == null || rfc1123DateHeader.trim().isEmpty()) return;
        ensureLoadedFromDb();
        long serverEpochMs = parseRfc1123DateMs(rfc1123DateHeader.trim());
        if (serverEpochMs <= 0L) return;
        long nowSys = System.currentTimeMillis();
        updateFromServerEpochMs(serverEpochMs, rttMs, nowSys);
    }

    public void updateFromServerEpochMs(long serverEpochMs, long rttMs, long currentSystemMs) {
        long safeRtt = Math.max(0L, Math.min(rttMs, 60_000L));
        long estimatedServerNowMs = serverEpochMs + (safeRtt / 2L);
        long newOffset = estimatedServerNowMs - currentSystemMs;
        long monoNow = currentMonotonicMs();
        boolean persistNow = false;
        synchronized (this) {
            if (syncedAtSystemMs > 0L && Math.abs(newOffset - offsetMs) > CLOCK_JUMP_THRESHOLD_MS) {
                DiagLogger.w(TAG, "System clock jump detected: oldOffset=" + offsetMs + "ms, newOffset=" + newOffset + "ms");
            }
            this.offsetMs = newOffset;
            this.syncedAtSystemMs = currentSystemMs;
            this.syncedAtMonoMs = monoNow;
            if (lastPersistedAtMs <= 0L
                    || Math.abs(newOffset - lastPersistedOffsetMs) >= 2_000L
                    || Math.abs(currentSystemMs - lastPersistedAtMs) >= 60_000L) {
                lastPersistedOffsetMs = newOffset;
                lastPersistedAtMs = currentSystemMs;
                persistNow = true;
            }
        }
        // Пишем в SQLite строго вне synchronized(this), исключая AB-BA deadlock с DatabaseHelper
        if (persistNow) {
            persistMeta(META_OFFSET, String.valueOf(newOffset));
            persistMeta(META_SYNCED_AT, String.valueOf(currentSystemMs));
        }
    }

    public void setSubscriptionCountry(String country) {
        ensureLoadedFromDb();
        String safe = (country != null) ? country.trim().toUpperCase(Locale.US) : "";
        boolean changed = false;
        synchronized (this) {
            if (!safe.isEmpty() && !safe.equals(this.subscriptionCountry)) {
                this.subscriptionCountry = safe;
                changed = true;
            }
        }
        if (changed) {
            persistMeta(META_COUNTRY, safe);
        }
    }

    public String getSubscriptionCountry() {
        ensureLoadedFromDb();
        return subscriptionCountry;
    }

    public long calibratedNowMs() {
        ensureLoadedFromDb();
        return calibratedFromSystemMs(System.currentTimeMillis());
    }

    public synchronized long calibratedFromSystemMs(long systemNowMs) {
        return calibratedFromSystemAndMonoMs(systemNowMs, currentMonotonicMs());
    }

    public synchronized long calibratedFromSystemAndMonoMs(long systemNowMs, long monoNowMs) {
        long syncTs = this.syncedAtSystemMs;
        if (syncTs <= 0L) {
            return systemNowMs;
        }
        long syncMono = this.syncedAtMonoMs;
        if (syncMono > 0L && monoNowMs >= syncMono) {
            long elapsedMono = monoNowMs - syncMono;
            long elapsedWall = systemNowMs - syncTs;
            if (Math.abs(elapsedWall - elapsedMono) > CLOCK_JUMP_THRESHOLD_MS) {
                // Системные часы переведены/скорректированы по NTP оффлайн: опираемся на монотонный отсчёт от последней калибровки
                if (elapsedMono <= DISCARD_OFFSET_AGE_MS) {
                    return syncTs + this.offsetMs + elapsedMono;
                }
                return systemNowMs;
            }
        }
        long ageMs = systemNowMs - syncTs;
        if (ageMs < -DISCARD_OFFSET_AGE_MS || ageMs > DISCARD_OFFSET_AGE_MS) {
            return systemNowMs;
        }
        // Свежий офсет <= 1 часа и оффлайн-резерв до 3 дней при отсутствии скачка системных часов
        return systemNowMs + this.offsetMs;
    }

    public synchronized boolean isOffsetFresh(long systemNowMs) {
        long syncTs = this.syncedAtSystemMs;
        if (syncTs <= 0L) return false;
        long syncMono = this.syncedAtMonoMs;
        if (syncMono > 0L) {
            long monoNow = currentMonotonicMs();
            if (monoNow >= syncMono) {
                long elapsedMono = monoNow - syncMono;
                long elapsedWall = systemNowMs - syncTs;
                if (Math.abs(elapsedWall - elapsedMono) > CLOCK_JUMP_THRESHOLD_MS) {
                    return elapsedMono <= SERVER_OFFSET_TTL_MS;
                }
            }
        }
        long ageMs = systemNowMs - syncTs;
        return ageMs >= 0L && ageMs <= SERVER_OFFSET_TTL_MS;
    }

    public long getOffsetMs() {
        ensureLoadedFromDb();
        return offsetMs;
    }

    private void persistMeta(String key, String value) {
        try {
            YandexBooksApp app = YandexBooksApp.getInstance();
            if (app != null) {
                DatabaseHelper.getInstance(app).setSyncMeta(key, value);
            }
        } catch (Throwable ignored) {}
    }

    public static long parseRfc1123DateMs(String header) {
        if (header == null || header.trim().isEmpty()) return 0L;
        String[] patterns = new String[]{
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                "EEEE, dd-MMM-yy HH:mm:ss zzz",
                "EEE MMM d HH:mm:ss yyyy"
        };
        for (int i = 0; i < patterns.length; i++) {
            try {
                SimpleDateFormat fmt = new SimpleDateFormat(patterns[i], Locale.US);
                fmt.setTimeZone(TimeZone.getTimeZone("GMT"));
                Date d = fmt.parse(header.trim());
                if (d != null) return d.getTime();
            } catch (Throwable ignored) {}
        }
        return 0L;
    }

    /**
     * API-17-безопасный форматтер ISO-8601 (не использует 'XXX', вызывающий IllegalArgumentException на Android 4.2/4.4).
     */
    public static String formatIso8601WithOffset(long epochMs, TimeZone tz) {
        TimeZone safeTz = (tz != null) ? tz : TimeZone.getDefault();
        SimpleDateFormat base = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US);
        base.setTimeZone(safeTz);
        String prefix = base.format(new Date(epochMs));
        int offset = safeTz.getOffset(epochMs);
        if (offset == 0) {
            return prefix + "Z";
        }
        char sign = offset >= 0 ? '+' : '-';
        int absMin = Math.abs(offset) / 60000;
        int hours = absMin / 60;
        int mins = absMin % 60;
        return String.format(Locale.US, "%s%c%02d:%02d", prefix, sign, hours, mins);
    }

    /**
     * API-17-безопасный парсер ISO-8601 с поддержкой 'Z', '+HH:MM', '+HHMM', миллисекунд и без них.
     */
    public static long parseIso8601ToEpochMs(String iso) {
        if (iso == null) return 0L;
        String s = iso.trim();
        if (s.isEmpty()) return 0L;
        if (s.matches("^\\d{9,13}$")) {
            try {
                long raw = Long.parseLong(s);
                return (raw > 0L && raw < 10_000_000_000L) ? raw * 1000L : raw;
            } catch (Throwable ignored) {}
        }
        try {
            int tIdx = s.indexOf('T');
            if (tIdx < 0) tIdx = s.indexOf(' ');
            if (tIdx <= 0) return 0L;
            String datePart = s.substring(0, tIdx);
            String timeAndTz = s.substring(tIdx + 1);

            int tzOffsetMinutes = 0;
            boolean hasTz = false;
            String timePart = timeAndTz;
            if (timeAndTz.endsWith("Z") || timeAndTz.endsWith("z")) {
                hasTz = true;
                tzOffsetMinutes = 0;
                timePart = timeAndTz.substring(0, timeAndTz.length() - 1);
            } else {
                int plusIdx = timeAndTz.lastIndexOf('+');
                int minusIdx = timeAndTz.lastIndexOf('-');
                int tzIdx = Math.max(plusIdx, minusIdx);
                if (tzIdx >= 0) {
                    hasTz = true;
                    String tzStr = timeAndTz.substring(tzIdx);
                    timePart = timeAndTz.substring(0, tzIdx);
                    int sign = tzStr.charAt(0) == '-' ? -1 : 1;
                    String rawTz = tzStr.substring(1);
                    if (rawTz.contains(":")) {
                        String[] tzParts = rawTz.split(":");
                        int h = (tzParts.length >= 1 && !tzParts[0].isEmpty()) ? Integer.parseInt(tzParts[0]) : 0;
                        int m = (tzParts.length >= 2 && !tzParts[1].isEmpty()) ? Integer.parseInt(tzParts[1]) : 0;
                        tzOffsetMinutes = sign * (h * 60 + m);
                    } else if (rawTz.length() >= 2) {
                        int h = Integer.parseInt(rawTz.substring(0, 2));
                        int m = rawTz.length() >= 4 ? Integer.parseInt(rawTz.substring(2, 4)) : 0;
                        tzOffsetMinutes = sign * (h * 60 + m);
                    }
                }
            }

            String[] dParts = datePart.split("-");
            if (dParts.length != 3) return 0L;
            int year = Integer.parseInt(dParts[0]);
            int month = Integer.parseInt(dParts[1]) - 1;
            int day = Integer.parseInt(dParts[2]);

            int dotIdx = timePart.indexOf('.');
            String hmsPart = dotIdx >= 0 ? timePart.substring(0, dotIdx) : timePart;
            String msPart = dotIdx >= 0 ? timePart.substring(dotIdx + 1) : "0";
            String[] tParts = hmsPart.split(":");
            if (tParts.length < 2) return 0L;
            int hour = Integer.parseInt(tParts[0]);
            int minute = Integer.parseInt(tParts[1]);
            int second = tParts.length >= 3 ? Integer.parseInt(tParts[2]) : 0;
            int millis = 0;
            if (!msPart.isEmpty()) {
                String padded = (msPart + "000").substring(0, 3);
                millis = Integer.parseInt(padded);
            }

            Calendar cal = Calendar.getInstance(hasTz ? TimeZone.getTimeZone("UTC") : TimeZone.getDefault());
            cal.clear();
            cal.set(year, month, day, hour, minute, second);
            cal.set(Calendar.MILLISECOND, millis);
            long utcMs = cal.getTimeInMillis();
            if (hasTz) {
                utcMs -= tzOffsetMinutes * 60_000L;
            }
            return utcMs;
        } catch (Throwable ignored) {
            return 0L;
        }
    }
}
