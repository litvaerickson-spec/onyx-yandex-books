package com.onyx.yandexbooks.ui.library;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.onyx.yandexbooks.core.concurrency.AppExecutors;
import com.onyx.yandexbooks.core.eink.EinkScrollView;
import com.onyx.yandexbooks.core.eink.EpdController;
import com.onyx.yandexbooks.core.network.ServerTimeClock;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;
import com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator;
import com.onyx.yandexbooks.core.sync.SyncOrchestrator;
import com.onyx.yandexbooks.core.ui.UiScaleHelper;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Полноэкранная монохромная статистика чтения для E-Ink (Календарь / День / Графики / Награды).
 * Данные строятся из постоянного локального журнала reading_stats_log и синхронизированного engagement/done.
 */
public final class ReadingStatsDialog {

    private static final int TAB_CALENDAR = 0;
    private static final int TAB_DAY = 1;
    private static final int TAB_CHARTS = 2;
    private static final int TAB_AWARDS = 3;

    private static final int PERIOD_WEEK = 0;
    private static final int PERIOD_MONTH = 1;
    private static final int PERIOD_ALL = 2;

    public interface DialogLifecycleListener {
        void onDialogCreated(Dialog dialog);
        void onDialogDismissed(Dialog dialog);
    }

    private ReadingStatsDialog() {}

    private static boolean isActivityAlive(Activity activity) {
        if (activity == null || activity.isFinishing()) return false;
        return Build.VERSION.SDK_INT < 17 || !activity.isDestroyed();
    }

    public static void show(final Activity activity, final DatabaseHelper dbHelper) {
        show(activity, dbHelper, null);
    }

    public static void show(final Activity activity, final DatabaseHelper dbHelper, final DialogLifecycleListener lifecycleListener) {
        if (!isActivityAlive(activity) || dbHelper == null) return;

        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.WHITE));
            dialog.getWindow().setWindowAnimations(0);
        }

        final float density = activity.getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = activity.getResources().getDisplayMetrics();

        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        // --- 1. Верхняя шапка ---
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(10, density), dp(8, density), dp(12, density), dp(8, density));

        Button btnBack = new Button(activity);
        btnBack.setText("<  Статистика");
        btnBack.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        btnBack.setTypeface(null, Typeface.BOLD);
        btnBack.setTextColor(Color.BLACK);
        btnBack.setBackgroundColor(Color.TRANSPARENT);
        btnBack.setPadding(dp(4, density), dp(4, density), dp(12, density), dp(4, density));
        btnBack.setMinimumHeight(0);
        btnBack.setMinHeight(0);
        btnBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        header.addView(btnBack, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView updatedTv = new TextView(activity);
        updatedTv.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        updatedTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        updatedTv.setTextColor(Color.BLACK);
        long nowMs = ServerTimeClock.getInstance().calibratedNowMs();
        String timeStr = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(nowMs));
        updatedTv.setText("Обновлено " + timeStr);
        header.addView(updatedTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        root.addView(header);

        root.addView(makeDivider(activity, density, 2));

        // --- 2. Полоса 4 вкладок ---
        LinearLayout tabsRow = new LinearLayout(activity);
        tabsRow.setOrientation(LinearLayout.HORIZONTAL);
        tabsRow.setPadding(dp(10, density), dp(10, density), dp(10, density), dp(8, density));

        final Button[] tabBtns = new Button[4];
        final String[] tabLabels = {"Календарь", "День", "Графики", "Награды"};
        for (int i = 0; i < 4; i++) {
            Button tb = new Button(activity);
            tb.setText(tabLabels[i]);
            tb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            tb.setTypeface(null, Typeface.BOLD);
            tb.setSingleLine(true);
            tb.setEllipsize(TextUtils.TruncateAt.END);
            tb.setMinimumWidth(0);
            tb.setMinWidth(0);
            tb.setMinimumHeight(0);
            tb.setMinHeight(0);
            tb.setPadding(dp(4, density), dp(6, density), dp(4, density), dp(6, density));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, dp(36, density), 1.0f);
            if (i < 3) tlp.setMargins(0, 0, dp(6, density), 0);
            tabsRow.addView(tb, tlp);
            tabBtns[i] = tb;
        }
        root.addView(tabsRow);

        // --- 3. Прокручиваемый контент ---
        final EinkScrollView scroll = new EinkScrollView(activity);
        final LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(12, density), dp(4, density), dp(12, density), dp(16, density));
        scroll.addView(content, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        final long[] lastTapElapsed = new long[]{0L};
        final float fontScaleMult = activity.getResources().getConfiguration().fontScale;
        final String[] todayKey = new String[]{ReadingStatsCalculator.formatDayKey(nowMs)};
        Calendar calNow = ReadingStatsCalculator.parseDayKey(todayKey[0]);
        if (calNow == null) calNow = Calendar.getInstance();

        final int[] curYear = new int[]{calNow.get(Calendar.YEAR)};
        final int[] curMonth = new int[]{calNow.get(Calendar.MONTH) + 1};
        final int[] activeTab = new int[]{TAB_DAY};
        final String[] selectedDayKey = new String[]{todayKey[0]};
        final int[] calYear = new int[]{curYear[0]};
        final int[] calMonth = new int[]{curMonth[0]};
        final int[] chartPeriod = new int[]{PERIOD_WEEK};
        final int[] renderSeq = new int[]{0};

        UiScaleHelper.enhanceEinkContrast(header);
        UiScaleHelper.enhanceEinkContrast(tabsRow);

        final Runnable[] renderHolder = new Runnable[1];
        renderHolder[0] = new Runnable() {
            @Override
            public void run() {
                if (!isActivityAlive(activity)) return;
                for (int i = 0; i < 4; i++) {
                    styleToggleChip(tabBtns[i], i == activeTab[0], density);
                }
                final int reqId = ++renderSeq[0];
                final int tabSnap = activeTab[0];
                final String daySnap = selectedDayKey[0];
                final String todaySnap = todayKey[0];
                final int curYearSnap = curYear[0];
                final int curMonthSnap = curMonth[0];
                final int yearSnap = calYear[0];
                final int monthSnap = calMonth[0];
                if (content.getChildCount() == 0) {
                    TextView loadingTv = new TextView(activity);
                    loadingTv.setText("Загрузка статистики...");
                    loadingTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                    loadingTv.setTextColor(Color.BLACK);
                    loadingTv.setPadding(0, dp(12, density), 0, dp(12, density));
                    content.addView(loadingTv);
                }
                AppExecutors.getInstance().io().execute(new Runnable() {
                    @Override
                    public void run() {
                        final ReadingStatsCalculator.DaySummary daySum = (tabSnap == TAB_DAY)
                                ? dbHelper.getReadingDaySummary(daySnap) : null;
                        final ReadingStatsCalculator.MonthCalendarSummary monthSum = (tabSnap == TAB_CALENDAR)
                                ? dbHelper.getReadingMonthSummary(yearSnap, monthSnap, todaySnap) : null;
                        final ReadingStatsCalculator.OverallStatsSummary ovSum = (tabSnap != TAB_DAY)
                                ? dbHelper.getOverallReadingStatsSummary(todaySnap) : null;

                        activity.runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (reqId != renderSeq[0] || !isActivityAlive(activity) || !dialog.isShowing()) {
                                    return;
                                }
                                content.removeAllViews();
                                if (tabSnap == TAB_CALENDAR && monthSum != null && ovSum != null) {
                                    renderCalendarTab(activity, content, density, fontScaleMult, calYear, calMonth,
                                            curYearSnap, curMonthSnap, monthSum, ovSum,
                                            selectedDayKey, activeTab, renderHolder[0]);
                                } else if (tabSnap == TAB_DAY && daySum != null) {
                                    renderDayTab(activity, content, density, daySum, selectedDayKey, renderHolder[0]);
                                } else if (tabSnap == TAB_CHARTS && ovSum != null) {
                                    renderChartsTab(activity, content, density, ovSum, chartPeriod, renderHolder[0]);
                                } else if (tabSnap == TAB_AWARDS && ovSum != null) {
                                    renderAwardsTab(activity, content, density, ovSum);
                                } else {
                                    TextView errTv = new TextView(activity);
                                    errTv.setText("Не удалось загрузить статистику чтения. Попробуйте позже.");
                                    errTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                                    errTv.setTextColor(Color.BLACK);
                                    errTv.setPadding(0, dp(14, density), 0, dp(14, density));
                                    content.addView(errTv);
                                }
                                scroll.scrollTo(0, 0);
                                EpdController.requestFullRefresh(activity, root);
                            }
                        });
                    }
                });
            }
        };

        for (int i = 0; i < 4; i++) {
            final int idx = i;
            tabBtns[i].setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    long nowTap = android.os.SystemClock.elapsedRealtime();
                    if (nowTap - lastTapElapsed[0] < 220L) return;
                    lastTapElapsed[0] = nowTap;
                    if (activeTab[0] != idx) {
                        activeTab[0] = idx;
                        renderHolder[0].run();
                    }
                }
            });
        }

        final SyncOrchestrator.SyncObserver syncObserver = new SyncOrchestrator.SyncObserver() {
            @Override
            public void onSyncCompleted(String mode, boolean libraryChanged, boolean progressChanged) {
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isActivityAlive(activity) || !dialog.isShowing()) return;
                        long refreshNow = ServerTimeClock.getInstance().calibratedNowMs();
                        String freshToday = ReadingStatsCalculator.formatDayKey(refreshNow);
                        if (!freshToday.equals(todayKey[0])) {
                            if (todayKey[0].equals(selectedDayKey[0])) {
                                selectedDayKey[0] = freshToday;
                            }
                            todayKey[0] = freshToday;
                            Calendar freshCal = ReadingStatsCalculator.parseDayKey(freshToday);
                            if (freshCal != null) {
                                curYear[0] = freshCal.get(Calendar.YEAR);
                                curMonth[0] = freshCal.get(Calendar.MONTH) + 1;
                            }
                        }
                        updatedTv.setText("Обновлено "
                                + new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(refreshNow)));
                        renderHolder[0].run();
                    }
                });
            }
        };
        SyncOrchestrator.getInstance(activity).addObserver(syncObserver);

        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                        || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP
                        || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    if (event != null && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        boolean down = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN
                                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN);
                        scroll.pageScrollEink(down);
                    }
                    return true;
                }
                return false;
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                SyncOrchestrator.getInstance(activity).removeObserver(syncObserver);
                if (lifecycleListener != null) {
                    lifecycleListener.onDialogDismissed(dialog);
                }
                if (isActivityAlive(activity)) {
                    EpdController.requestFullRefresh(activity, null);
                }
            }
        });

        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (lifecycleListener != null) {
            lifecycleListener.onDialogCreated(dialog);
        }
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(dm.widthPixels, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        renderHolder[0].run();
    }

    private static void renderDayTab(
            final Context ctx,
            LinearLayout container,
            final float density,
            final ReadingStatsCalculator.DaySummary sum,
            final String[] selectedDayKey,
            final Runnable rerender) {
        final String dayKey = selectedDayKey[0];

        // Переключатель < дата >
        container.addView(buildStepperRow(
                ctx,
                ReadingStatsCalculator.formatDayDisplayRu(dayKey),
                density,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        selectedDayKey[0] = ReadingStatsCalculator.shiftDayKey(selectedDayKey[0], -1);
                        rerender.run();
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        selectedDayKey[0] = ReadingStatsCalculator.shiftDayKey(selectedDayKey[0], 1);
                        rerender.run();
                    }
                }));

        // Главная карточка дня (число в чёрном квадрате + общее время + книги/сессии/серия)
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(makeBorderBox(Color.WHITE, Color.BLACK, dp(1.5f, density), 0));
        card.setPadding(dp(12, density), dp(12, density), dp(12, density), dp(12, density));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(0, dp(8, density), 0, dp(14, density));

        TextView badge = new TextView(ctx);
        badge.setText(ReadingStatsCalculator.formatDayOfMonthNumber(dayKey));
        badge.setGravity(Gravity.CENTER);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        badge.setTypeface(null, Typeface.BOLD);
        badge.setTextColor(Color.WHITE);
        badge.setBackgroundColor(Color.BLACK);
        card.addView(badge, new LinearLayout.LayoutParams(dp(44, density), dp(44, density)));

        LinearLayout infoCol = new LinearLayout(ctx);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        infoCol.setPadding(dp(12, density), 0, 0, 0);

        TextView mainDur = new TextView(ctx);
        mainDur.setText(ReadingStatsCalculator.formatDurationHuman(sum.totalMs));
        mainDur.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        mainDur.setTypeface(null, Typeface.BOLD);
        mainDur.setTextColor(Color.BLACK);
        infoCol.addView(mainDur);

        TextView subLine = new TextView(ctx);
        if (sum.totalMs > 0L) {
            String booksWord = ReadingStatsCalculator.pluralRu(sum.booksCount, "книга", "книги", "книг");
            String sessWord = ReadingStatsCalculator.pluralRu(sum.sessionsCount, "сессия", "сессии", "сессий");
            String streakWord = ReadingStatsCalculator.pluralRu(sum.streakDays, "день", "дня", "дней");
            StringBuilder sb = new StringBuilder();
            sb.append(sum.booksCount).append(" ").append(booksWord)
                    .append(" · ").append(sum.sessionsCount).append(" ").append(sessWord);
            if (sum.streakDays > 0) {
                sb.append(" · Серия ").append(sum.streakDays).append(" ").append(streakWord);
            }
            subLine.setText(sb.toString());
        } else {
            subLine.setText("В этот день чтения не зафиксировано");
        }
        subLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        subLine.setTextColor(Color.BLACK);
        infoCol.addView(subLine);

        card.addView(infoCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        container.addView(card, cardLp);

        // Почасовая диаграмма
        container.addView(makeSectionTitle(ctx, "Распределение по часам", density));
        long[] vals = sum.hourlyMs;
        String[] labels = new String[24];
        for (int h = 0; h < 24; h++) {
            labels[h] = (h % 3 == 0) ? String.valueOf(h) : "";
        }
        BarChartView chart = new BarChartView(ctx, vals, labels, density);
        LinearLayout.LayoutParams chartLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(136, density));
        chartLp.setMargins(0, dp(6, density), 0, dp(14, density));
        container.addView(chart, chartLp);

        // Книги за день
        container.addView(makeSectionTitle(ctx, "Книги за день", density));
        if (sum.books.isEmpty()) {
            TextView empty = new TextView(ctx);
            empty.setText("Откройте книгу и почитайте — статистика сохранится автоматически, даже без Wi-Fi.");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            empty.setTextColor(Color.BLACK);
            empty.setPadding(0, dp(8, density), 0, dp(8, density));
            container.addView(empty);
        } else {
            for (int i = 0; i < sum.books.size(); i++) {
                ReadingStatsCalculator.DayBookStat b = sum.books.get(i);
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(makeBorderBox(Color.WHITE, Color.BLACK, dp(1.5f, density), 0));
                row.setPadding(dp(12, density), dp(10, density), dp(12, density), dp(10, density));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.setMargins(0, dp(6, density), 0, 0);

                LinearLayout left = new LinearLayout(ctx);
                left.setOrientation(LinearLayout.VERTICAL);
                TextView tTv = new TextView(ctx);
                tTv.setText(b.title);
                tTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                tTv.setTypeface(null, Typeface.BOLD);
                tTv.setTextColor(Color.BLACK);
                left.addView(tTv);
                if (!b.author.isEmpty()) {
                    TextView aTv = new TextView(ctx);
                    aTv.setText(b.author);
                    aTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                    aTv.setTextColor(Color.BLACK);
                    left.addView(aTv);
                }
                row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

                TextView durTv = new TextView(ctx);
                durTv.setText(ReadingStatsCalculator.formatDurationHuman(b.durationMs));
                durTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                durTv.setTypeface(null, Typeface.BOLD);
                durTv.setTextColor(Color.BLACK);
                durTv.setPadding(dp(10, density), 0, 0, 0);
                row.addView(durTv);

                container.addView(row, rlp);
            }
        }
    }

    private static void renderCalendarTab(
            final Context ctx,
            LinearLayout container,
            final float density,
            final float fontScaleMult,
            final int[] calYear,
            final int[] calMonth,
            final int curYear,
            final int curMonth,
            final ReadingStatsCalculator.MonthCalendarSummary ms,
            final ReadingStatsCalculator.OverallStatsSummary ov,
            final String[] selectedDayKey,
            final int[] activeTab,
            final Runnable rerender) {
        final int year = calYear[0];
        final int month = calMonth[0];
        final int minYear = 2015;
        final int maxYear = Math.max(curYear + 1, 2030);

        container.addView(buildStepperRow(
                ctx,
                ReadingStatsCalculator.formatMonthYearRu(year, month),
                density,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (calYear[0] <= minYear && calMonth[0] == 1) return;
                        if (calMonth[0] == 1) {
                            calMonth[0] = 12;
                            calYear[0]--;
                        } else {
                            calMonth[0]--;
                        }
                        rerender.run();
                    }
                },
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (calYear[0] >= maxYear && calMonth[0] == 12) return;
                        if (calMonth[0] == 12) {
                            calMonth[0] = 1;
                            calYear[0]++;
                        } else {
                            calMonth[0]++;
                        }
                        rerender.run();
                    }
                }));

        // Шапка Пн..Вс
        LinearLayout dowRow = new LinearLayout(ctx);
        dowRow.setOrientation(LinearLayout.HORIZONTAL);
        dowRow.setPadding(0, dp(10, density), 0, dp(4, density));
        String[] dows = {"Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс"};
        for (int i = 0; i < 7; i++) {
            TextView tv = new TextView(ctx);
            tv.setText(dows[i]);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tv.setTypeface(null, Typeface.BOLD);
            tv.setTextColor(Color.BLACK);
            dowRow.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        }
        container.addView(dowRow);

        Calendar first = Calendar.getInstance();
        first.clear();
        first.set(year, month - 1, 1, 12, 0, 0);
        int maxDom = first.getActualMaximum(Calendar.DAY_OF_MONTH);
        int javaDow = first.get(Calendar.DAY_OF_WEEK); // Sun=1..Sat=7
        int offsetMon0 = (javaDow == Calendar.SUNDAY) ? 6 : (javaDow - Calendar.MONDAY);

        int totalCells = offsetMon0 + maxDom;
        int rows = (totalCells + 6) / 7;
        float safeFontBoost = Math.max(1.0f, Math.min(2.2f, fontScaleMult));
        int cellHeightPx = Math.round(dp(46, density) * (1.0f + (safeFontBoost - 1.0f) * 0.65f));
        for (int r = 0; r < rows; r++) {
            LinearLayout weekRow = new LinearLayout(ctx);
            weekRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 7; col++) {
                int cellIdx = r * 7 + col;
                int dom = cellIdx - offsetMon0 + 1;
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, cellHeightPx, 1.0f);
                clp.setMargins(dp(2, density), dp(2, density), dp(2, density), dp(2, density));
                if (dom < 1 || dom > maxDom) {
                    View spacer = new View(ctx);
                    weekRow.addView(spacer, clp);
                    continue;
                }
                Long durObj = ms.dayMs.get(dom);
                long dur = durObj != null ? durObj : 0L;
                final String targetDk = String.format(Locale.US, "%04d-%02d-%02d", year, month, dom);
                boolean hasRead = dur > 0L;

                Button cellBtn = new Button(ctx);
                cellBtn.setMinimumWidth(0);
                cellBtn.setMinWidth(0);
                cellBtn.setMinimumHeight(0);
                cellBtn.setMinHeight(0);
                cellBtn.setMaxLines(2);
                cellBtn.setPadding(dp(2, density), dp(2, density), dp(2, density), dp(2, density));
                if (hasRead) {
                    long mins = Math.max(1L, dur / 60_000L);
                    cellBtn.setText(dom + "\n" + mins + "м");
                    cellBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                    cellBtn.setTypeface(null, Typeface.BOLD);
                    cellBtn.setTextColor(Color.WHITE);
                    cellBtn.setBackground(makeBorderBox(Color.BLACK, Color.BLACK, dp(1, density), 0));
                } else {
                    cellBtn.setText(String.valueOf(dom));
                    cellBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                    cellBtn.setTextColor(Color.BLACK);
                    cellBtn.setBackground(makeBorderBox(Color.WHITE, Color.BLACK, dp(1, density), 0));
                }
                cellBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        selectedDayKey[0] = targetDk;
                        activeTab[0] = TAB_DAY;
                        rerender.run();
                    }
                });
                weekRow.addView(cellBtn, clp);
            }
            container.addView(weekRow);
        }

        // Итоги месяца
        StringBuilder sb = new StringBuilder();
        sb.append("За месяц: ").append(ReadingStatsCalculator.formatDurationHuman(ms.monthTotalMs))
                .append(" · активных дней: ").append(ms.activeDaysInMonth);
        if (ov.engagementDaysInMonth > 0 && year == curYear && month == curMonth) {
            sb.append(" (сервер Яндекса: ").append(ov.engagementDaysInMonth).append(")");
        }
        sb.append("\nСерия: ").append(ms.currentStreakDays)
                .append(" ").append(ReadingStatsCalculator.pluralRu(ms.currentStreakDays, "день", "дня", "дней"))
                .append(" · лучшая: ").append(ms.bestStreakDays)
                .append("\nПрочитано книг (Закончено): ").append(ov.finishedBooksCount);
        container.addView(makeSummaryBox(ctx, "Итоги месяца (нажмите на день для деталей)", sb.toString(), density));
    }

    private static void renderChartsTab(
            final Context ctx,
            LinearLayout container,
            final float density,
            final ReadingStatsCalculator.OverallStatsSummary ov,
            final int[] chartPeriod,
            final Runnable rerender) {

        LinearLayout periodRow = new LinearLayout(ctx);
        periodRow.setOrientation(LinearLayout.HORIZONTAL);
        periodRow.setPadding(0, dp(4, density), 0, dp(10, density));
        String[] pNames = {"Неделя", "Месяц", "Всё время"};
        for (int i = 0; i < 3; i++) {
            final int pIdx = i;
            Button pb = new Button(ctx);
            pb.setText(pNames[i]);
            pb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            pb.setTypeface(null, Typeface.BOLD);
            pb.setMinimumWidth(0);
            pb.setMinWidth(0);
            pb.setMinimumHeight(0);
            pb.setMinHeight(0);
            styleToggleChip(pb, chartPeriod[0] == i, density);
            pb.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (chartPeriod[0] != pIdx) {
                        chartPeriod[0] = pIdx;
                        rerender.run();
                    }
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(34, density), 1.0f);
            if (i < 2) lp.setMargins(0, 0, dp(6, density), 0);
            periodRow.addView(pb, lp);
        }
        container.addView(periodRow);

        List<ReadingStatsCalculator.ChartPoint> pts = (chartPeriod[0] == PERIOD_WEEK)
                ? ov.weekSeries
                : (chartPeriod[0] == PERIOD_MONTH ? ov.monthSeries : ov.allTimeSeries);

        boolean fallbackToWeek = false;
        if (pts.isEmpty()) {
            pts = ov.weekSeries;
            fallbackToWeek = (chartPeriod[0] == PERIOD_ALL);
        }

        String title;
        if (chartPeriod[0] == PERIOD_WEEK) {
            title = "Чтение за последние 7 дней";
        } else if (chartPeriod[0] == PERIOD_MONTH) {
            title = "Чтение за текущий месяц";
        } else {
            title = fallbackToWeek ? "Чтение за последние 7 дней (нет архива)" : "Чтение по месяцам";
        }
        container.addView(makeSectionTitle(ctx, title, density));
        long[] vals = new long[pts.size()];
        String[] labels = new String[pts.size()];
        int step = (pts.size() > 16) ? 5 : ((pts.size() > 8) ? 2 : 1);
        long seriesSum = 0L;
        for (int i = 0; i < pts.size(); i++) {
            vals[i] = pts.get(i).durationMs;
            seriesSum += vals[i];
            labels[i] = (i % step == 0 || i == pts.size() - 1) ? pts.get(i).label : "";
        }
        if (seriesSum <= 0L) {
            TextView noChartTv = new TextView(ctx);
            noChartTv.setText("Нет данных о времени чтения за выбранный период.");
            noChartTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            noChartTv.setTextColor(Color.BLACK);
            noChartTv.setPadding(0, dp(10, density), 0, dp(14, density));
            container.addView(noChartTv);
        } else {
            BarChartView chart = new BarChartView(ctx, vals, labels, density);
            LinearLayout.LayoutParams chartLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150, density));
            chartLp.setMargins(0, dp(6, density), 0, dp(14, density));
            container.addView(chart, chartLp);
        }

        String bestStr = ov.bestDayMs > 0L
                ? (ReadingStatsCalculator.formatDurationHuman(ov.bestDayMs)
                        + " (" + ReadingStatsCalculator.formatDayDisplayRu(ov.bestDayKey) + ")")
                : "нет данных";
        StringBuilder kpi = new StringBuilder();
        kpi.append("• Всего времени чтения: ").append(ReadingStatsCalculator.formatDurationHuman(ov.totalDurationMs)).append("\n");
        kpi.append("• Активных дней: ").append(ov.activeDaysTotal)
                .append(" · Серия: ").append(ov.currentStreakDays)
                .append(" (рекорд ").append(ov.bestStreakDays).append(")\n");
        kpi.append("• В среднем в активный день: ").append(ReadingStatsCalculator.formatDurationHuman(ov.avgActiveDayMs)).append("\n");
        kpi.append("• Лучший день: ").append(bestStr).append("\n");
        kpi.append("• Закончено книг: ").append(ov.finishedBooksCount)
                .append(" · Сейчас читаю: ").append(ov.readingBooksCount)
                .append(" · Всего в библиотеке: ").append(ov.totalBooksCount);
        if (ov.engagementDaysInMonth > 0) {
            kpi.append("\n• Дней чтения за месяц (Яндекс Книги): ").append(ov.engagementDaysInMonth);
        }
        container.addView(makeSummaryBox(ctx, "Сводные показатели", kpi.toString(), density));
    }

    private static void renderAwardsTab(
            Context ctx,
            LinearLayout container,
            float density,
            ReadingStatsCalculator.OverallStatsSummary ov) {
        List<ReadingStatsCalculator.AwardItem> awards = ReadingStatsCalculator.buildAwards(ov);

        int unlockedCount = 0;
        for (int i = 0; i < awards.size(); i++) {
            if (awards.get(i).unlocked) unlockedCount++;
        }
        container.addView(makeSectionTitle(ctx, "Достижения: " + unlockedCount + " из " + awards.size(), density));

        for (int i = 0; i < awards.size(); i++) {
            ReadingStatsCalculator.AwardItem aw = awards.get(i);
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(makeBorderBox(Color.WHITE, Color.BLACK, dp(aw.unlocked ? 2.0f : 1.0f, density), 0));
            row.setPadding(dp(10, density), dp(10, density), dp(10, density), dp(10, density));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.setMargins(0, dp(6, density), 0, 0);

            TextView badge = new TextView(ctx);
            badge.setText(aw.unlocked ? "✓" : "•");
            badge.setGravity(Gravity.CENTER);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            badge.setTypeface(null, Typeface.BOLD);
            badge.setTextColor(aw.unlocked ? Color.WHITE : Color.BLACK);
            badge.setBackground(makeBorderBox(aw.unlocked ? Color.BLACK : Color.WHITE, Color.BLACK, dp(1.5f, density), 0));
            row.addView(badge, new LinearLayout.LayoutParams(dp(34, density), dp(34, density)));

            LinearLayout col = new LinearLayout(ctx);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(10, density), 0, 0, 0);

            TextView titleTv = new TextView(ctx);
            titleTv.setText(aw.title);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            titleTv.setTypeface(null, Typeface.BOLD);
            titleTv.setTextColor(Color.BLACK);
            col.addView(titleTv);

            TextView subTv = new TextView(ctx);
            subTv.setText(aw.subtitle + " · " + aw.progressCurrent + " / " + aw.progressTarget);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            subTv.setTextColor(Color.BLACK);
            col.addView(subTv);

            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
            container.addView(row, rlp);
        }
    }

    private static LinearLayout buildStepperRow(
            Context ctx,
            String centerText,
            float density,
            View.OnClickListener onPrev,
            View.OnClickListener onNext) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(2, density), 0, dp(4, density));

        Button prevBtn = makeNavArrowButton(ctx, "<", density, onPrev);
        Button nextBtn = makeNavArrowButton(ctx, ">", density, onNext);

        TextView label = new TextView(ctx);
        label.setText(centerText);
        label.setGravity(Gravity.CENTER);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        label.setTypeface(null, Typeface.BOLD);
        label.setTextColor(Color.BLACK);

        row.addView(prevBtn, new LinearLayout.LayoutParams(dp(38, density), dp(36, density)));
        row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        row.addView(nextBtn, new LinearLayout.LayoutParams(dp(38, density), dp(36, density)));
        return row;
    }

    private static Button makeNavArrowButton(Context ctx, String text, float density, View.OnClickListener click) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(null, Typeface.BOLD);
        b.setTextColor(Color.BLACK);
        b.setMinimumWidth(0);
        b.setMinWidth(0);
        b.setMinimumHeight(0);
        b.setMinHeight(0);
        b.setPadding(0, 0, 0, 0);
        b.setBackground(makeBorderBox(Color.WHITE, Color.BLACK, dp(1, density), 0));
        b.setOnClickListener(click);
        return b;
    }

    private static LinearLayout makeSummaryBox(Context ctx, String title, String body, float density) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(makeBorderBox(Color.WHITE, Color.BLACK, dp(1.5f, density), 0));
        box.setPadding(dp(12, density), dp(10, density), dp(12, density), dp(10, density));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(12, density), 0, 0);
        box.setLayoutParams(lp);

        TextView t = new TextView(ctx);
        t.setText(title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        t.setTypeface(null, Typeface.BOLD);
        t.setTextColor(Color.BLACK);
        t.setPadding(0, 0, 0, dp(4, density));
        box.addView(t);

        TextView b = new TextView(ctx);
        b.setText(body);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        b.setTextColor(Color.BLACK);
        b.setLineSpacing(0f, 1.25f);
        box.addView(b);
        return box;
    }

    private static TextView makeSectionTitle(Context ctx, String text, float density) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(Color.BLACK);
        tv.setPadding(0, dp(4, density), 0, dp(2, density));
        return tv;
    }

    private static View makeDivider(Context ctx, float density, int dpHeight) {
        View v = new View(ctx);
        v.setBackgroundColor(Color.BLACK);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(dpHeight, density)));
        return v;
    }

    private static void styleToggleChip(Button btn, boolean active, float density) {
        btn.setTextColor(active ? Color.WHITE : Color.BLACK);
        btn.setBackground(makeBorderBox(active ? Color.BLACK : Color.WHITE, Color.BLACK, dp(1.5f, density), 0));
    }

    private static GradientDrawable makeBorderBox(int fillColor, int strokeColor, int strokePx, int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setStroke(Math.max(1, strokePx), strokeColor);
        if (radiusPx > 0) gd.setCornerRadius(radiusPx);
        return gd;
    }

    private static int dp(float dpVal, float density) {
        return Math.max(1, Math.round(dpVal * density));
    }

    /**
     * Контрастный монохромный столбчатый график для E-Ink без сглаживания и полутонов.
     */
    private static final class BarChartView extends View {
        private final long[] values;
        private final String[] labels;
        private final float density;
        private final Paint barPaint;
        private final Paint tickPaint;
        private final Paint textPaint;
        private final Paint maxLabelPaint;

        BarChartView(Context ctx, long[] values, String[] labels, float density) {
            super(ctx);
            this.values = values != null ? values : new long[0];
            this.labels = labels != null ? labels : new String[0];
            this.density = density;

            this.barPaint = new Paint();
            this.barPaint.setColor(Color.BLACK);
            this.barPaint.setStyle(Paint.Style.FILL);
            this.barPaint.setAntiAlias(false);

            this.tickPaint = new Paint();
            this.tickPaint.setColor(Color.BLACK);
            this.tickPaint.setStrokeWidth(Math.max(1f, density));
            this.tickPaint.setAntiAlias(false);

            this.textPaint = new Paint();
            this.textPaint.setColor(Color.BLACK);
            this.textPaint.setTextSize(11f * density);
            this.textPaint.setTextAlign(Paint.Align.CENTER);
            this.textPaint.setAntiAlias(true);

            this.maxLabelPaint = new Paint();
            this.maxLabelPaint.setColor(Color.BLACK);
            this.maxLabelPaint.setTextSize(10.5f * density);
            this.maxLabelPaint.setTextAlign(Paint.Align.RIGHT);
            this.maxLabelPaint.setAntiAlias(true);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int n = values.length;
            if (n == 0) return;

            int w = getWidth();
            int h = getHeight();
            float leftPad = 6f * density;
            float rightPad = 6f * density;
            float topPad = 16f * density;
            float bottomTextH = 18f * density;
            float chartW = Math.max(10f, w - leftPad - rightPad);
            float baseLineY = h - bottomTextH;
            float chartH = Math.max(10f, baseLineY - topPad);

            long maxVal = 0L;
            for (int i = 0; i < n; i++) {
                if (values[i] > maxVal) maxVal = values[i];
            }
            if (maxVal > 0L) {
                String maxStr = "макс: " + ReadingStatsCalculator.formatDurationHuman(maxVal);
                canvas.drawText(maxStr, w - rightPad, topPad - 4f * density, maxLabelPaint);
            }

            float slotW = chartW / (float) n;
            float barW = Math.max(3f * density, Math.min(slotW * 0.58f, 14f * density));

            for (int i = 0; i < n; i++) {
                float cx = leftPad + slotW * (i + 0.5f);
                long v = values[i];
                if (v > 0L && maxVal > 0L) {
                    float bh = Math.max(4f * density, ((float) v / (float) maxVal) * chartH);
                    float bl = cx - barW * 0.5f;
                    float br = cx + barW * 0.5f;
                    canvas.drawRect(bl, baseLineY - bh, br, baseLineY, barPaint);
                } else {
                    float tickHalf = Math.max(2f * density, barW * 0.45f);
                    canvas.drawLine(cx - tickHalf, baseLineY, cx + tickHalf, baseLineY, tickPaint);
                }
                if (i < labels.length && labels[i] != null && !labels[i].isEmpty()) {
                    canvas.drawText(labels[i], cx, h - 3f * density, textPaint);
                }
            }
        }
    }
}
