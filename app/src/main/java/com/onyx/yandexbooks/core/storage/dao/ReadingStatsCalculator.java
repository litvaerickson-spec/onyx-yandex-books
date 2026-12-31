package com.onyx.yandexbooks.core.storage.dao;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Чистые модели и агрегатор локально-облачной статистики чтения (без привязки к Android UI).
 */
@NullMarked
public final class ReadingStatsCalculator {

    private static final long MIN_SLICE_MS = 1_000L;
    private static final long MAX_SLICE_MS = 1_800_000L; // 30 минут на один срез

    private ReadingStatsCalculator() {}

    public static final class StatsSlice {
        public final String dayKey;
        public final int hourOfDay;
        public final String bookUuid;
        public final String bookTitle;
        public final String bookAuthor;
        public final String sessionId;
        public final long readAtMs;
        public final long durationMs;

        public StatsSlice(
                String dayKey,
                int hourOfDay,
                String bookUuid,
                @Nullable String bookTitle,
                @Nullable String bookAuthor,
                @Nullable String sessionId,
                long readAtMs,
                long durationMs) {
            this.dayKey = dayKey;
            this.hourOfDay = Math.max(0, Math.min(23, hourOfDay));
            this.bookUuid = bookUuid;
            this.bookTitle = (bookTitle != null && !bookTitle.trim().isEmpty()) ? bookTitle.trim() : "Книга";
            this.bookAuthor = (bookAuthor != null) ? bookAuthor.trim() : "";
            this.sessionId = (sessionId != null) ? sessionId.trim() : "";
            this.readAtMs = readAtMs;
            this.durationMs = clampDurationMs(durationMs);
        }
    }

    public static final class DayBookStat {
        public final String bookUuid;
        public final String title;
        public final String author;
        public final long durationMs;

        public DayBookStat(String bookUuid, String title, String author, long durationMs) {
            this.bookUuid = bookUuid;
            this.title = title;
            this.author = author;
            this.durationMs = Math.max(0L, durationMs);
        }
    }

    public static final class DaySummary {
        public final String dayKey;
        public final long totalMs;
        public final int booksCount;
        public final int sessionsCount;
        public final int streakDays;
        public final long[] hourlyMs;
        public final List<DayBookStat> books;

        public DaySummary(
                String dayKey,
                long totalMs,
                int booksCount,
                int sessionsCount,
                int streakDays,
                long[] hourlyMs,
                List<DayBookStat> books) {
            this.dayKey = dayKey;
            this.totalMs = totalMs;
            this.booksCount = booksCount;
            this.sessionsCount = sessionsCount;
            this.streakDays = streakDays;
            this.hourlyMs = hourlyMs;
            this.books = books;
        }
    }

    public static final class MonthCalendarSummary {
        public final int year;
        public final int month1Based;
        public final Map<Integer, Long> dayMs;
        public final long monthTotalMs;
        public final int activeDaysInMonth;
        public final int currentStreakDays;
        public final int bestStreakDays;

        public MonthCalendarSummary(
                int year,
                int month1Based,
                Map<Integer, Long> dayMs,
                long monthTotalMs,
                int activeDaysInMonth,
                int currentStreakDays,
                int bestStreakDays) {
            this.year = year;
            this.month1Based = month1Based;
            this.dayMs = dayMs;
            this.monthTotalMs = monthTotalMs;
            this.activeDaysInMonth = activeDaysInMonth;
            this.currentStreakDays = currentStreakDays;
            this.bestStreakDays = bestStreakDays;
        }
    }

    public static final class ChartPoint {
        public final String label;
        public final long durationMs;

        public ChartPoint(String label, long durationMs) {
            this.label = label;
            this.durationMs = Math.max(0L, durationMs);
        }
    }

    public static final class AwardItem {
        public final String title;
        public final String subtitle;
        public final boolean unlocked;
        public final int progressCurrent;
        public final int progressTarget;

        public AwardItem(String title, String subtitle, boolean unlocked, int progressCurrent, int progressTarget) {
            this.title = title;
            this.subtitle = subtitle;
            this.unlocked = unlocked;
            this.progressCurrent = Math.max(0, progressCurrent);
            this.progressTarget = Math.max(1, progressTarget);
        }
    }

    public static final class OverallStatsSummary {
        public final long totalDurationMs;
        public final int activeDaysTotal;
        public final int finishedBooksCount;
        public final int readingBooksCount;
        public final int totalBooksCount;
        public final int currentStreakDays;
        public final int bestStreakDays;
        public final int engagementDaysInMonth;
        public final long engagementUpdatedAtMs;
        public final long avgActiveDayMs;
        public final long bestDayMs;
        public final String bestDayKey;
        public final List<ChartPoint> weekSeries;
        public final List<ChartPoint> monthSeries;
        public final List<ChartPoint> allTimeSeries;

        public OverallStatsSummary(
                long totalDurationMs,
                int activeDaysTotal,
                int finishedBooksCount,
                int readingBooksCount,
                int totalBooksCount,
                int currentStreakDays,
                int bestStreakDays,
                int engagementDaysInMonth,
                long engagementUpdatedAtMs,
                long avgActiveDayMs,
                long bestDayMs,
                String bestDayKey,
                List<ChartPoint> weekSeries,
                List<ChartPoint> monthSeries,
                List<ChartPoint> allTimeSeries) {
            this.totalDurationMs = totalDurationMs;
            this.activeDaysTotal = activeDaysTotal;
            this.finishedBooksCount = finishedBooksCount;
            this.readingBooksCount = readingBooksCount;
            this.totalBooksCount = totalBooksCount;
            this.currentStreakDays = currentStreakDays;
            this.bestStreakDays = bestStreakDays;
            this.engagementDaysInMonth = engagementDaysInMonth;
            this.engagementUpdatedAtMs = engagementUpdatedAtMs;
            this.avgActiveDayMs = avgActiveDayMs;
            this.bestDayMs = bestDayMs;
            this.bestDayKey = bestDayKey;
            this.weekSeries = weekSeries;
            this.monthSeries = monthSeries;
            this.allTimeSeries = allTimeSeries;
        }
    }

    public static long clampDurationMs(long durationMs) {
        if (durationMs < MIN_SLICE_MS) return 0L;
        return Math.min(durationMs, MAX_SLICE_MS);
    }

    public static List<long[]> splitDurationAcrossHours(long endEpochMs, long durationMs) {
        List<long[]> parts = new ArrayList<>(2);
        long clamped = clampDurationMs(durationMs);
        if (clamped <= 0L) return parts;
        long endMs = endEpochMs > 0L ? endEpochMs : System.currentTimeMillis();
        long cursor = endMs - clamped;
        Calendar cal = Calendar.getInstance();
        int safety = 0;
        while (cursor < endMs && safety < 48) {
            safety++;
            cal.setTimeInMillis(cursor);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            cal.add(Calendar.HOUR_OF_DAY, 1);
            long nextHourMs = cal.getTimeInMillis();
            if (nextHourMs <= cursor) {
                nextHourMs = cursor + 3_600_000L;
            }
            long segEnd = Math.min(endMs, nextHourMs);
            long segDur = segEnd - cursor;
            if (segDur > 0L) {
                long sampleTs = (segEnd > cursor) ? (segEnd - 1L) : cursor;
                parts.add(new long[]{sampleTs, segDur});
            }
            cursor = segEnd;
        }
        return parts;
    }

    public static String formatDayKey(long epochMs) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(epochMs > 0L ? epochMs : System.currentTimeMillis());
        return formatCalendarDayKey(cal);
    }

    public static String formatCalendarDayKey(Calendar cal) {
        return String.format(Locale.US, "%04d-%02d-%02d",
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH));
    }

    public static int hourOfDay(long epochMs) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(epochMs > 0L ? epochMs : System.currentTimeMillis());
        int h = cal.get(Calendar.HOUR_OF_DAY);
        return Math.max(0, Math.min(23, h));
    }

    public static String shiftDayKey(@Nullable String dayKey, int deltaDays) {
        if (dayKey == null || dayKey.trim().isEmpty()) return "";
        Calendar cal = parseDayKey(dayKey);
        if (cal == null) return "";
        cal.add(Calendar.DAY_OF_MONTH, deltaDays);
        return formatCalendarDayKey(cal);
    }

    public static @Nullable Calendar parseDayKey(@Nullable String dayKey) {
        if (dayKey == null) return null;
        String s = dayKey.trim();
        if (s.length() != 10 || s.charAt(4) != '-' || s.charAt(7) != '-') return null;
        try {
            int y = Integer.parseInt(s.substring(0, 4));
            int m = Integer.parseInt(s.substring(5, 7));
            int d = Integer.parseInt(s.substring(8, 10));
            if (m < 1 || m > 12 || d < 1 || d > 31) return null;
            Calendar cal = Calendar.getInstance();
            cal.setLenient(false);
            cal.clear();
            cal.set(y, m - 1, d, 12, 0, 0);
            cal.getTimeInMillis();
            return cal;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String formatDurationHuman(long durationMs) {
        if (durationMs <= 0L) return "0 мин";
        long totalMin = durationMs / 60_000L;
        if (totalMin == 0L) return "< 1 мин";
        long hours = totalMin / 60L;
        long mins = totalMin % 60L;
        if (hours == 0L) {
            return mins + " мин";
        }
        if (mins == 0L) {
            return hours + " ч";
        }
        return hours + " ч " + mins + " мин";
    }

    public static String formatDayOfMonthNumber(String dayKey) {
        Calendar cal = parseDayKey(dayKey);
        if (cal == null) return "?";
        return String.valueOf(cal.get(Calendar.DAY_OF_MONTH));
    }

    public static String formatDayDisplayRu(@Nullable String dayKey) {
        if (dayKey == null) return "";
        Calendar cal = parseDayKey(dayKey);
        if (cal == null) return dayKey;
        String[] dows = {"", "вс", "пн", "вт", "ср", "чт", "пт", "сб"};
        String[] months = {
                "января", "февраля", "марта", "апреля", "мая", "июня",
                "июля", "августа", "сентября", "октября", "ноября", "декабря"
        };
        int dow = cal.get(Calendar.DAY_OF_WEEK);
        int dom = cal.get(Calendar.DAY_OF_MONTH);
        int mo = cal.get(Calendar.MONTH);
        String dStr = (dow >= 1 && dow <= 7) ? dows[dow] : "";
        String mStr = (mo >= 0 && mo < 12) ? months[mo] : "";
        return dStr + ", " + dom + " " + mStr;
    }

    public static String formatMonthYearRu(int year, int month1Based) {
        String[] months = {
                "Январь", "Февраль", "Март", "Апрель", "Май", "Июнь",
                "Июль", "Август", "Сентябрь", "Октябрь", "Ноябрь", "Декабрь"
        };
        String mName = (month1Based >= 1 && month1Based <= 12) ? months[month1Based - 1] : "";
        return mName + " " + year;
    }

    public static String pluralRu(int n, String one, String few, String many) {
        int a = Math.abs(n) % 100;
        int b = a % 10;
        if (a > 10 && a < 20) return many;
        if (b > 1 && b < 5) return few;
        if (b == 1) return one;
        return many;
    }

    public static int computeStreakEndingAt(@Nullable Set<String> activeDayKeys, @Nullable String targetDayKey) {
        if (activeDayKeys == null || activeDayKeys.isEmpty() || targetDayKey == null || targetDayKey.isEmpty()) return 0;
        String cur = targetDayKey;
        if (!activeDayKeys.contains(cur)) {
            return 0;
        }
        int streak = 0;
        for (int i = 0; i < 3660; i++) {
            if (cur.isEmpty() || !activeDayKeys.contains(cur)) break;
            streak++;
            cur = shiftDayKey(cur, -1);
        }
        return streak;
    }

    public static int[] computeCurrentAndBestStreak(@Nullable Set<String> activeDayKeys, @Nullable String todayKey) {
        if (activeDayKeys == null || activeDayKeys.isEmpty()) return new int[]{0, 0};
        String safeToday = (todayKey != null && parseDayKey(todayKey) != null)
                ? todayKey.trim()
                : formatDayKey(System.currentTimeMillis());
        int curStreak = computeStreakEndingAt(activeDayKeys, safeToday);
        if (curStreak == 0) {
            String yesterday = shiftDayKey(safeToday, -1);
            if (!yesterday.isEmpty()) {
                curStreak = computeStreakEndingAt(activeDayKeys, yesterday);
            }
        }
        List<String> sorted = new ArrayList<>(activeDayKeys);
        Collections.sort(sorted);
        int best = 0;
        int run = 0;
        String prev = "";
        for (int i = 0; i < sorted.size(); i++) {
            String d = sorted.get(i);
            if (d == null || d.isEmpty()) continue;
            String expectedNext = prev.isEmpty() ? "" : shiftDayKey(prev, 1);
            if (!expectedNext.isEmpty() && d.equals(expectedNext)) {
                run++;
            } else {
                run = 1;
            }
            if (run > best) best = run;
            prev = d;
        }
        return new int[]{curStreak, best};
    }

    public static DaySummary buildDaySummary(String dayKey, List<StatsSlice> daySlices, Set<String> allActiveDayKeys) {
        long[] hourly = new long[24];
        long total = 0L;
        Set<String> sessions = new HashSet<>();
        Map<String, Long> bookDur = new LinkedHashMap<>();
        Map<String, String> bookTitles = new HashMap<>();
        Map<String, String> bookAuthors = new HashMap<>();

        for (int i = 0; i < daySlices.size(); i++) {
            StatsSlice s = daySlices.get(i);
            if (s.durationMs <= 0L) continue;
            total += s.durationMs;
            hourly[s.hourOfDay] += s.durationMs;
            String sessKey = !s.sessionId.isEmpty() ? s.sessionId : (s.bookUuid + "@" + s.hourOfDay);
            sessions.add(sessKey);
            Long prevDur = bookDur.get(s.bookUuid);
            bookDur.put(s.bookUuid, (prevDur != null ? prevDur : 0L) + s.durationMs);
            if (!bookTitles.containsKey(s.bookUuid) || "Книга".equals(bookTitles.get(s.bookUuid))) {
                bookTitles.put(s.bookUuid, s.bookTitle);
            }
            if (!bookAuthors.containsKey(s.bookUuid) || "".equals(bookAuthors.get(s.bookUuid))) {
                bookAuthors.put(s.bookUuid, s.bookAuthor);
            }
        }

        List<DayBookStat> books = new ArrayList<>(bookDur.size());
        for (Map.Entry<String, Long> e : bookDur.entrySet()) {
            String bu = e.getKey();
            String t = bookTitles.get(bu);
            String a = bookAuthors.get(bu);
            books.add(new DayBookStat(bu, t != null ? t : "Книга", a != null ? a : "", e.getValue()));
        }
        Collections.sort(books, new Comparator<DayBookStat>() {
            @Override
            public int compare(DayBookStat o1, DayBookStat o2) {
                return Long.compare(o2.durationMs, o1.durationMs);
            }
        });

        int streak = computeStreakEndingAt(allActiveDayKeys, dayKey);
        return new DaySummary(dayKey, total, books.size(), sessions.size(), streak, hourly, books);
    }

    public static MonthCalendarSummary buildMonthSummary(
            int year,
            int month1Based,
            Map<Integer, Long> dayMsMap,
            Set<String> allActiveDayKeys,
            String todayKey) {
        long monthTotal = 0L;
        int activeDays = 0;
        for (Map.Entry<Integer, Long> e : dayMsMap.entrySet()) {
            long v = e.getValue();
            if (v > 0L) {
                monthTotal += v;
                activeDays++;
            }
        }
        int[] streaks = computeCurrentAndBestStreak(allActiveDayKeys, todayKey);
        return new MonthCalendarSummary(year, month1Based, dayMsMap, monthTotal, activeDays, streaks[0], streaks[1]);
    }

    public static OverallStatsSummary buildOverallSummary(
            Map<String, Long> dailyTotals,
            int finishedBooksCount,
            int readingBooksCount,
            int totalBooksCount,
            int engagementDaysInMonth,
            long engagementUpdatedAtMs,
            String todayKey) {
        long totalMs = 0L;
        long bestDayMs = 0L;
        String bestDayKey = "";
        Set<String> activeDays = new HashSet<>();
        TreeMap<String, Long> monthlyTotals = new TreeMap<>();

        for (Map.Entry<String, Long> e : dailyTotals.entrySet()) {
            String dKey = e.getKey();
            long ms = e.getValue();
            if (ms <= 0L) continue;
            totalMs += ms;
            activeDays.add(dKey);
            if (ms > bestDayMs) {
                bestDayMs = ms;
                bestDayKey = dKey;
            }
            if (dKey.length() >= 7) {
                String ym = dKey.substring(0, 7);
                Long mPrev = monthlyTotals.get(ym);
                monthlyTotals.put(ym, (mPrev != null ? mPrev : 0L) + ms);
            }
        }

        int activeCount = activeDays.size();
        long avgMs = activeCount > 0 ? (totalMs / activeCount) : 0L;
        String safeTodayKey = (todayKey != null && parseDayKey(todayKey) != null)
                ? todayKey.trim()
                : formatDayKey(System.currentTimeMillis());
        int[] streaks = computeCurrentAndBestStreak(activeDays, safeTodayKey);

        // 1. Неделя (последние 7 дней включая todayKey)
        List<ChartPoint> weekSeries = new ArrayList<>(7);
        for (int delta = -6; delta <= 0; delta++) {
            String dk = shiftDayKey(safeTodayKey, delta);
            Long v = dk.isEmpty() ? null : dailyTotals.get(dk);
            String label = dk.length() == 10 ? dk.substring(8, 10) : dk;
            weekSeries.add(new ChartPoint(label, v != null ? v : 0L));
        }

        // 2. Текущий месяц (дни 1..maxDay)
        Calendar todayCal = parseDayKey(safeTodayKey);
        if (todayCal == null) todayCal = Calendar.getInstance();
        int yr = todayCal.get(Calendar.YEAR);
        int mo1 = todayCal.get(Calendar.MONTH) + 1;
        int maxDom = todayCal.getActualMaximum(Calendar.DAY_OF_MONTH);
        List<ChartPoint> monthSeries = new ArrayList<>(maxDom);
        for (int d = 1; d <= maxDom; d++) {
            String dk = String.format(Locale.US, "%04d-%02d-%02d", yr, mo1, d);
            Long v = dailyTotals.get(dk);
            monthSeries.add(new ChartPoint(String.valueOf(d), v != null ? v : 0L));
        }

        // 3. Всё время (до 12 последних месяцев)
        List<ChartPoint> allTimeSeries = new ArrayList<>();
        if (!monthlyTotals.isEmpty()) {
            List<String> yms = new ArrayList<>(monthlyTotals.keySet());
            int start = Math.max(0, yms.size() - 12);
            for (int i = start; i < yms.size(); i++) {
                String ym = yms.get(i);
                Long v = monthlyTotals.get(ym);
                String lbl = ym.length() == 7 ? (ym.substring(5, 7) + "." + ym.substring(2, 4)) : ym;
                allTimeSeries.add(new ChartPoint(lbl, v != null ? v : 0L));
            }
        }

        return new OverallStatsSummary(
                totalMs,
                activeCount,
                finishedBooksCount,
                readingBooksCount,
                totalBooksCount,
                streaks[0],
                streaks[1],
                engagementDaysInMonth,
                engagementUpdatedAtMs,
                avgMs,
                bestDayMs,
                bestDayKey,
                weekSeries,
                monthSeries,
                allTimeSeries
        );
    }

    public static List<AwardItem> buildAwards(OverallStatsSummary s) {
        List<AwardItem> out = new ArrayList<>();
        int totalHours = (int) (s.totalDurationMs / 3_600_000L);
        int bestStreak = Math.max(s.currentStreakDays, s.bestStreakDays);

        out.add(new AwardItem("Первая прочитанная книга", "Завершите хотя бы 1 книгу до конца",
                s.finishedBooksCount >= 1, Math.min(1, s.finishedBooksCount), 1));
        out.add(new AwardItem("Читатель: 5 книг", "Отметка «Закончено» у 5 книг",
                s.finishedBooksCount >= 5, Math.min(5, s.finishedBooksCount), 5));
        out.add(new AwardItem("Библиофил: 10 книг", "Отметка «Закончено» у 10 книг",
                s.finishedBooksCount >= 10, Math.min(10, s.finishedBooksCount), 10));

        out.add(new AwardItem("Ритм: серия 3 дня", "Читайте 3 дня подряд без пропусков",
                bestStreak >= 3, Math.min(3, bestStreak), 3));
        out.add(new AwardItem("Привычка: серия 7 дней", "Неделя ежедневного чтения",
                bestStreak >= 7, Math.min(7, bestStreak), 7));
        out.add(new AwardItem("Марафон: серия 30 дней", "30 дней чтения подряд",
                bestStreak >= 30, Math.min(30, bestStreak), 30));

        out.add(new AwardItem("Погружение: 10 часов", "Накопите 10 часов активного чтения",
                totalHours >= 10, Math.min(10, totalHours), 10));
        out.add(new AwardItem("Знаток: 50 часов", "Накопите 50 часов активного чтения",
                totalHours >= 50, Math.min(50, totalHours), 50));
        out.add(new AwardItem("Мастер: 100 часов", "Накопите 100 часов активного чтения",
                totalHours >= 100, Math.min(100, totalHours), 100));
        return out;
    }

    /**
     * Вычисляет медианное время чтения одной страницы (мс) с отсечением выбросов
     * (< 3 с — быстрое пролистывание, > 10 мин — пауза/сон). При < 5 валидных замерах возвращает 0.
     */
    public static long computeMedianMsPerPage(@Nullable List<Long> pageDurationsMs) {
        if (pageDurationsMs == null || pageDurationsMs.isEmpty()) {
            return 0L;
        }
        List<Long> valid = new ArrayList<>();
        for (int i = 0; i < pageDurationsMs.size(); i++) {
            Long v = pageDurationsMs.get(i);
            if (v != null && v >= 3_000L && v <= 600_000L) {
                valid.add(v);
            }
        }
        if (valid.size() < 5) {
            return 0L;
        }
        Collections.sort(valid);
        int mid = valid.size() / 2;
        if ((valid.size() & 1) == 1) {
            return valid.get(mid);
        }
        return (valid.get(mid - 1) + valid.get(mid)) / 2L;
    }

    /**
     * Оценка оставшегося времени (в минутах) до конца главы. Возвращает -1, если оценка недоступна.
     */
    public static int estimateRemainingMinutes(int remainingPages, long msPerPage) {
        if (remainingPages <= 0 || msPerPage < 3_000L || msPerPage > 600_000L) {
            return -1;
        }
        double mins = (remainingPages * (double) msPerPage) / 60_000.0;
        return Math.max(1, (int) Math.round(mins));
    }

    /**
     * Смешивает сохранённую скорость чтения (мс/стр) с текущими замерами сессии.
     * Позволяет показывать оценку времени сразу с первой страницы после повторного открытия книги.
     */
    public static long blendMedianMsPerPage(long persistedMs, @Nullable List<Long> sessionSamples) {
        long safePersisted = (persistedMs >= 3_000L && persistedMs <= 600_000L) ? persistedMs : 0L;
        List<Long> valid = new ArrayList<>();
        if (sessionSamples != null) {
            for (int i = 0; i < sessionSamples.size(); i++) {
                Long v = sessionSamples.get(i);
                if (v != null && v >= 3_000L && v <= 600_000L) {
                    valid.add(v);
                }
            }
        }
        if (valid.size() >= 5) {
            Collections.sort(valid);
            int mid = valid.size() / 2;
            long sessMed = ((valid.size() & 1) == 1)
                    ? valid.get(mid)
                    : (valid.get(mid - 1) + valid.get(mid)) / 2L;
            if (safePersisted > 0L) {
                return Math.round(safePersisted * 0.35 + sessMed * 0.65);
            }
            return sessMed;
        }
        if (valid.size() >= 3) {
            Collections.sort(valid);
            long sessMed = valid.get(valid.size() / 2);
            if (safePersisted > 0L) {
                return Math.round(safePersisted * 0.55 + sessMed * 0.45);
            }
            return sessMed;
        }
        return safePersisted;
    }

    /**
     * Компактная строка оставшегося времени до конца всей книги для колонтитула.
     */
    public static String formatBookRemainingFooter(int remainingBookPages, int estimatedMinutes, boolean compact) {
        int rem = Math.max(0, remainingBookPages);
        if (rem == 0) {
            return compact ? "кн:0" : "конец книги";
        }
        if (estimatedMinutes > 0) {
            String t;
            if (estimatedMinutes >= 60) {
                int h = estimatedMinutes / 60;
                int m = estimatedMinutes % 60;
                t = m > 0 ? (h + "ч " + m + "м") : (h + "ч");
                if (compact) {
                    t = m > 0 ? (h + "ч" + m + "м") : (h + "ч");
                }
            } else {
                t = compact ? (estimatedMinutes + "м") : (estimatedMinutes + " мин");
            }
            return compact ? ("кн:~" + t) : ("кн. ~" + t);
        }
        return compact ? ("кн:" + rem) : ("кн. " + rem + " стр.");
    }

    /**
     * Компактная строка остатка текущей главы для нижнего колонтитула экрана чтения.
     */
    public static String formatChapterRemainingFooter(
            int remainingPages,
            int estimatedMinutes,
            boolean showTime,
            boolean compact) {
        int rem = Math.max(0, remainingPages);
        if (rem == 0) {
            return compact ? "гл:0" : "конец главы";
        }
        String base = compact ? ("гл:" + rem) : ("гл. " + rem + " стр.");
        if (showTime && estimatedMinutes > 0) {
            if (estimatedMinutes >= 60) {
                int h = estimatedMinutes / 60;
                int m = estimatedMinutes % 60;
                String t = m > 0 ? (h + "ч" + m + "м") : (h + "ч");
                return compact ? (base + "~" + t) : (base + " ~" + t);
            }
            return compact ? (base + "~" + estimatedMinutes + "м") : (base + " ~" + estimatedMinutes + " мин");
        }
        return base;
    }
}
