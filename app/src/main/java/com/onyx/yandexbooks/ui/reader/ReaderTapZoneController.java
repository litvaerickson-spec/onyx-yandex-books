package com.onyx.yandexbooks.ui.reader;

import android.app.Activity;
import android.app.Dialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.onyx.yandexbooks.R;
import com.onyx.yandexbooks.core.eink.EinkScrollView;
import com.onyx.yandexbooks.core.eink.EpdController;
import com.onyx.yandexbooks.core.storage.AppSettings;
import com.onyx.yandexbooks.core.typography.TypographyConfig;
import com.onyx.yandexbooks.core.ui.UiScaleHelper;

/**
 * Контроллер диалогов настройки зон касания (4 пресета и кастомная сетка 3x3).
 * Вынесен из монолита ReaderActivity по паттерну Strangler Fig.
 */
public final class ReaderTapZoneController {

    public interface Host {
        void applyEinkDialogWindowFlags(Dialog dialog);
        void registerActiveDialog(Dialog dialog);
        void applyTapZoneMode(String mode);
    }

    private ReaderTapZoneController() {}

    public static void showTapZoneSettingsDialog(
            final Activity activity,
            final Host host,
            final TypographyConfig typographyConfig) {
        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        host.applyEinkDialogWindowFlags(dialog);

        final DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        float density = dm.density;
        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (14 * density);
        root.setPadding(pad, pad, pad, pad);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setStroke((int) Math.max(2, 2 * density), Color.BLACK);
        root.setBackground(bg);

        TextView titleView = new TextView(activity);
        titleView.setText("Зоны касания экрана");
        titleView.setTextSize(15);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setPadding(0, 0, 0, (int) (8 * density));
        root.addView(titleView);

        final EinkScrollView scroll = new EinkScrollView(activity);
        scroll.setVerticalScrollBarEnabled(true);
        LinearLayout listContent = new LinearLayout(activity);
        listContent.setOrientation(LinearLayout.VERTICAL);

        String cur = typographyConfig.getTapZoneMode();
        final String[] modes = new String[]{
                AppSettings.TAP_ZONE_STANDARD,
                AppSettings.TAP_ZONE_LEFT_HANDED,
                AppSettings.TAP_ZONE_TOP_BACK_BOTTOM_FWD,
                AppSettings.TAP_ZONE_CUSTOM
        };
        final String[] labels = new String[]{
                "Стандарт (Лево=Назад, Право=Вперед)",
                "Для левшей (Лево верх/низ=Вперед, центр=Назад)",
                "Верх / Низ (Верх=Назад, Низ=Вперед)",
                "Пользовательская сетка 3×3"
        };

        for (int i = 0; i < modes.length; i++) {
            final String m = modes[i];
            boolean selected = m.equalsIgnoreCase(cur);
            Button btn = new Button(activity);
            btn.setText((selected ? "✓ " : "") + labels[i]);
            btn.setTextSize(12.5f);
            btn.setTypeface(null, Typeface.BOLD);
            btn.setTextColor(selected ? Color.WHITE : Color.BLACK);
            btn.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            btn.setBackgroundResource(selected ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
            btn.setMinHeight((int) (42 * density));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, (int) (4 * density), 0, (int) (4 * density));
            btn.setLayoutParams(lp);
            int pH = (int) (10 * density);
            int pV = (int) (6 * density);
            btn.setPadding(pH, pV, pH, pV);
            btn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    host.applyTapZoneMode(m);
                    dialog.dismiss();
                    if (AppSettings.TAP_ZONE_CUSTOM.equalsIgnoreCase(m)) {
                        showCustomTapZoneGridDialog(activity, host, new AppSettings(activity));
                    }
                }
            });
            listContent.addView(btn);
        }

        scroll.addView(listContent);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout bottomRow = new LinearLayout(activity);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brLp.setMargins(0, (int) (8 * density), 0, 0);
        bottomRow.setLayoutParams(brLp);

        Button btnEditGrid = new Button(activity);
        btnEditGrid.setText("Настроить сетку 3×3");
        btnEditGrid.setTextSize(12);
        btnEditGrid.setTypeface(null, Typeface.BOLD);
        btnEditGrid.setTextColor(Color.BLACK);
        btnEditGrid.setBackgroundResource(R.drawable.btn_eink);
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(0, (int) (40 * density), 1.0f);
        gLp.setMargins(0, 0, (int) (6 * density), 0);
        btnEditGrid.setLayoutParams(gLp);
        btnEditGrid.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                showCustomTapZoneGridDialog(activity, host, new AppSettings(activity));
            }
        });
        bottomRow.addView(btnEditGrid);

        Button btnClose = new Button(activity);
        btnClose.setText("Закрыть");
        btnClose.setTextSize(12);
        btnClose.setTypeface(null, Typeface.BOLD);
        btnClose.setTextColor(Color.BLACK);
        btnClose.setBackgroundResource(R.drawable.btn_eink);
        btnClose.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (int) (40 * density)));
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        bottomRow.addView(btnClose);
        root.addView(bottomRow);

        showMeasuredEinkDialog(activity, host, dialog, root, scroll, dm);
    }

    public static void showCustomTapZoneGridDialog(
            final Activity activity,
            final Host host,
            final AppSettings appSettings) {
        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        host.applyEinkDialogWindowFlags(dialog);

        final String[] zones = appSettings.getCustomTapZones();
        final Button[] cellButtons = new Button[9];

        final DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        float density = dm.density;
        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (14 * density);
        root.setPadding(pad, pad, pad, pad);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setStroke((int) Math.max(2, 2 * density), Color.BLACK);
        root.setBackground(bg);

        TextView titleView = new TextView(activity);
        titleView.setText("Кастомная сетка тапов (3×3)");
        titleView.setTextSize(15);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        root.addView(titleView);

        TextView subView = new TextView(activity);
        subView.setText("Нажмите на любую из 9 зон для смены действия:");
        subView.setTextSize(12);
        subView.setTextColor(Color.BLACK);
        subView.setPadding(0, (int) (4 * density), 0, (int) (8 * density));
        root.addView(subView);

        final EinkScrollView scroll = new EinkScrollView(activity);
        scroll.setVerticalScrollBarEnabled(true);
        LinearLayout gridContent = new LinearLayout(activity);
        gridContent.setOrientation(LinearLayout.VERTICAL);

        for (int r = 0; r < 3; r++) {
            LinearLayout rowLayout = new LinearLayout(activity);
            rowLayout.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (58 * density));
            rLp.setMargins(0, (int) (2 * density), 0, (int) (2 * density));
            rowLayout.setLayoutParams(rLp);

            for (int c = 0; c < 3; c++) {
                final int idx = r * 3 + c;
                final Button cellBtn = new Button(activity);
                cellButtons[idx] = cellBtn;
                cellBtn.setText(formatTapActionShortLabel(zones[idx]));
                cellBtn.setTextSize(11);
                cellBtn.setTypeface(null, Typeface.BOLD);
                cellBtn.setTextColor(Color.BLACK);
                cellBtn.setBackgroundResource(R.drawable.btn_eink);
                cellBtn.setPadding((int) (4 * density), 0, (int) (4 * density), 0);
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
                cLp.setMargins((int) (2 * density), 0, (int) (2 * density), 0);
                cellBtn.setLayoutParams(cLp);
                cellBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        zones[idx] = cycleTapZoneAction(zones[idx]);
                        cellBtn.setText(formatTapActionShortLabel(zones[idx]));
                    }
                });
                rowLayout.addView(cellBtn);
            }
            gridContent.addView(rowLayout);
        }

        LinearLayout presetRow = new LinearLayout(activity);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prLp.setMargins(0, (int) (8 * density), 0, (int) (4 * density));
        presetRow.setLayoutParams(prLp);

        Button btnPresetStd = new Button(activity);
        btnPresetStd.setText("Шаблон: Правша");
        btnPresetStd.setTextSize(11);
        btnPresetStd.setTextColor(Color.BLACK);
        btnPresetStd.setBackgroundResource(R.drawable.btn_eink);
        LinearLayout.LayoutParams p1Lp = new LinearLayout.LayoutParams(0, (int) (36 * density), 1.0f);
        p1Lp.setMargins(0, 0, (int) (4 * density), 0);
        btnPresetStd.setLayoutParams(p1Lp);
        btnPresetStd.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String[] std = new String[]{
                        "prev", "menu", "next",
                        "prev", "menu", "next",
                        "prev", "menu", "next"
                };
                for (int i = 0; i < 9; i++) {
                    zones[i] = std[i];
                    cellButtons[i].setText(formatTapActionShortLabel(zones[i]));
                }
            }
        });
        presetRow.addView(btnPresetStd);

        Button btnPresetLeft = new Button(activity);
        btnPresetLeft.setText("Шаблон: Левша");
        btnPresetLeft.setTextSize(11);
        btnPresetLeft.setTextColor(Color.BLACK);
        btnPresetLeft.setBackgroundResource(R.drawable.btn_eink);
        btnPresetLeft.setLayoutParams(new LinearLayout.LayoutParams(0, (int) (36 * density), 1.0f));
        btnPresetLeft.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String[] left = new String[]{
                        "next", "menu", "next",
                        "prev", "menu", "next",
                        "next", "menu", "next"
                };
                for (int i = 0; i < 9; i++) {
                    zones[i] = left[i];
                    cellButtons[i].setText(formatTapActionShortLabel(zones[i]));
                }
            }
        });
        presetRow.addView(btnPresetLeft);
        gridContent.addView(presetRow);

        scroll.addView(gridContent);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout actionRow = new LinearLayout(activity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arLp.setMargins(0, (int) (4 * density), 0, 0);
        actionRow.setLayoutParams(arLp);

        Button btnSave = new Button(activity);
        btnSave.setText("Сохранить и включить 3×3");
        btnSave.setTextSize(12);
        btnSave.setTypeface(null, Typeface.BOLD);
        btnSave.setTextColor(Color.BLACK);
        btnSave.setBackgroundResource(R.drawable.btn_eink_primary);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, (int) (40 * density), 1.0f);
        sLp.setMargins(0, 0, (int) (6 * density), 0);
        btnSave.setLayoutParams(sLp);
        btnSave.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                appSettings.setCustomTapZones(zones);
                host.applyTapZoneMode(AppSettings.TAP_ZONE_CUSTOM);
                dialog.dismiss();
            }
        });
        actionRow.addView(btnSave);

        Button btnCancel = new Button(activity);
        btnCancel.setText("Отмена");
        btnCancel.setTextSize(12);
        btnCancel.setTextColor(Color.BLACK);
        btnCancel.setBackgroundResource(R.drawable.btn_eink);
        btnCancel.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (int) (40 * density)));
        btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        actionRow.addView(btnCancel);
        root.addView(actionRow);

        showMeasuredEinkDialog(activity, host, dialog, root, scroll, dm);
    }

    private static void showMeasuredEinkDialog(
            Activity activity,
            Host host,
            Dialog dialog,
            LinearLayout root,
            final EinkScrollView scroll,
            DisplayMetrics dm) {
        UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root);
        final int maxW = (int) (dm.widthPixels * 0.90f);
        final int maxH = (int) (dm.heightPixels * 0.90f);
        root.measure(
                View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxH * 2, View.MeasureSpec.AT_MOST)
        );
        final boolean needScroll = root.getMeasuredHeight() > maxH;
        if (needScroll) {
            scroll.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        }
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(maxW, needScroll ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                        || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        boolean down = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN);
                        scroll.pageScrollEink(down);
                    }
                    return true;
                }
                return false;
            }
        });
        host.registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(maxW, needScroll ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        EpdController.requestFullRefresh(activity, root);
    }

    public static String cycleTapZoneAction(String cur) {
        String[] order = new String[]{
                AppSettings.TAP_ACTION_NEXT,
                AppSettings.TAP_ACTION_PREV,
                AppSettings.TAP_ACTION_MENU,
                AppSettings.TAP_ACTION_TOC,
                AppSettings.TAP_ACTION_BOOKMARK,
                AppSettings.TAP_ACTION_REFRESH,
                AppSettings.TAP_ACTION_NONE
        };
        for (int i = 0; i < order.length; i++) {
            if (order[i].equalsIgnoreCase(cur)) {
                return order[(i + 1) % order.length];
            }
        }
        return order[0];
    }

    public static String formatTapActionShortLabel(String action) {
        if ("next".equalsIgnoreCase(action)) return "Вперед →";
        if ("prev".equalsIgnoreCase(action)) return "← Назад";
        if ("menu".equalsIgnoreCase(action)) return "Меню";
        if ("toc".equalsIgnoreCase(action)) return "Оглавл.";
        if ("bookmark".equalsIgnoreCase(action)) return "Закладка";
        if ("refresh".equalsIgnoreCase(action)) return "Обновить";
        return "Пусто";
    }
}
