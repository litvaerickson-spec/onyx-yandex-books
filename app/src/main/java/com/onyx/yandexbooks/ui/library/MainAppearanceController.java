package com.onyx.yandexbooks.ui.library;

import android.app.Activity;
import android.app.Dialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.onyx.yandexbooks.R;
import com.onyx.yandexbooks.core.eink.EinkScrollView;
import com.onyx.yandexbooks.core.eink.EpdController;
import com.onyx.yandexbooks.core.storage.AppSettings;
import com.onyx.yandexbooks.core.ui.CoverLoader;
import com.onyx.yandexbooks.core.ui.UiScaleHelper;

/**
 * Контроллер диалогов «Внешний вид и интерфейс ПО» и «Масштаб интерфейса».
 * Вынесен из монолита MainActivity по паттерну Strangler Fig.
 */
public final class MainAppearanceController {

    public interface Host {
        void applyMainVisualPreferences();
        void notifyLibraryAdapterChanged();
        void refreshBooksAfterVisualChange();
        void onPrereleaseChannelChanged(boolean enabled);
        void registerActiveDialog(Dialog dialog);
        void removeActiveDialog(Dialog dialog);
        Button createMenuButton(String text, View.OnClickListener listener, float density);
    }

    private MainAppearanceController() {}

    public static String getUiScaleLabel(AppSettings appSettings) {
        float scale = appSettings.getUiScale();
        int pct = Math.round(scale * 100);
        if (pct >= 195) return pct + "% (Макс 10.3\")";
        if (pct >= 175) return pct + "% (Планшет 10.3\")";
        if (pct >= 155) return pct + "% (Огромный)";
        if (pct >= 140) return pct + "% (Очень крупный)";
        if (pct >= 125) return pct + "% (Крупный)";
        if (pct >= 110) return pct + "% (Увеличенный)";
        return pct + "% (Стандарт)";
    }

    public static void showAppAppearanceDialog(
            final Activity activity,
            final AppSettings appSettings,
            final Host host) {
        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setWindowAnimations(0);
        }

        final float density = activity.getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = activity.getResources().getDisplayMetrics();

        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int padH = (int) (14 * density);
        int padV = (int) (12 * density);
        root.setPadding(padH, padV, padH, padV);

        TextView titleView = new TextView(activity);
        titleView.setText("Внешний вид и интерфейс ПО");
        titleView.setTextSize(15);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(0, 0, 0, (int) (6 * density));
        root.addView(titleView);

        View divTop = new View(activity);
        divTop.setBackgroundColor(Color.BLACK);
        root.addView(divTop, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(2, 2 * density)));

        final EinkScrollView scroll = new EinkScrollView(activity);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        scrollLp.setMargins(0, (int) (6 * density), 0, (int) (6 * density));
        scroll.setLayoutParams(scrollLp);

        final LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);

        addAppearanceSectionLabel(activity, content, "1. Панели и кнопки («Меню», вкладки, статус версии):", density);
        final String[] panelValues = new String[]{
                AppSettings.PANEL_SIZE_COMPACT,
                AppSettings.PANEL_SIZE_COMFORTABLE,
                AppSettings.PANEL_SIZE_LARGE,
                AppSettings.PANEL_SIZE_XLARGE
        };
        final String[] panelNames = new String[]{"Компактный", "Оптим. (Darwin)", "Крупный", "Максимум"};
        final Button[] panelBtns = new Button[4];
        for (int rowIdx = 0; rowIdx < 2; rowIdx++) {
            LinearLayout row = createHorizontalOptionRow(activity, density);
            for (int col = 0; col < 2; col++) {
                final int idx = rowIdx * 2 + col;
                Button b = createOptionChipButton(activity, panelNames[idx], density, col == 0);
                panelBtns[idx] = b;
                b.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        appSettings.setPanelSizeMode(panelValues[idx]);
                        host.applyMainVisualPreferences();
                        refreshChipGroup(panelBtns, panelValues, panelValues[idx]);
                    }
                });
                row.addView(b);
            }
            content.addView(row);
        }
        refreshChipGroup(panelBtns, panelValues, appSettings.getPanelSizeMode());

        addAppearanceSectionLabel(activity, content, "2. Карточки книг и кнопки на полке:", density);
        final String[] cardValues = new String[]{
                AppSettings.CARD_DENSITY_COMPACT,
                AppSettings.CARD_DENSITY_NORMAL,
                AppSettings.CARD_DENSITY_LARGE
        };
        final String[] cardNames = new String[]{"Комп.", "Стандарт", "Крупные"};
        final Button[] cardBtns = new Button[3];
        LinearLayout cardRow = createHorizontalOptionRow(activity, density);
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            Button b = createOptionChipButton(activity, cardNames[idx], density, i < 2);
            cardBtns[idx] = b;
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    appSettings.setCardDensityMode(cardValues[idx]);
                    host.notifyLibraryAdapterChanged();
                    refreshChipGroup(cardBtns, cardValues, cardValues[idx]);
                }
            });
            cardRow.addView(b);
        }
        content.addView(cardRow);
        refreshChipGroup(cardBtns, cardValues, appSettings.getCardDensityMode());

        addAppearanceSectionLabel(activity, content, "3. Отступ часов/заряда в ридере Lite (от бортика):", density);
        LinearLayout offsetRow = createHorizontalOptionRow(activity, density);
        final TextView offsetValView = new TextView(activity);
        offsetValView.setText(appSettings.getReaderFooterOffsetDp() + " dp");
        offsetValView.setTextSize(13.5f);
        offsetValView.setTypeface(null, Typeface.BOLD);
        offsetValView.setTextColor(Color.BLACK);
        offsetValView.setGravity(Gravity.CENTER);

        Button btnMinusOffset = createOptionChipButton(activity, "- 4 dp", density, true);
        btnMinusOffset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int next = appSettings.getReaderFooterOffsetDp() - 4;
                appSettings.setReaderFooterOffsetDp(next);
                offsetValView.setText(appSettings.getReaderFooterOffsetDp() + " dp");
            }
        });
        Button btnPlusOffset = createOptionChipButton(activity, "+ 4 dp", density, false);
        btnPlusOffset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int next = appSettings.getReaderFooterOffsetDp() + 4;
                appSettings.setReaderFooterOffsetDp(next);
                offsetValView.setText(appSettings.getReaderFooterOffsetDp() + " dp");
            }
        });
        offsetRow.addView(btnMinusOffset);
        offsetRow.addView(offsetValView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));
        offsetRow.addView(btnPlusOffset);
        content.addView(offsetRow);

        addAppearanceSectionLabel(activity, content, "4. Общий масштаб текста и диалогов:", density);
        Button btnGlobalScale = host.createMenuButton("Масштаб ОС: " + getUiScaleLabel(appSettings) + " (изменить)", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                showUiScaleDialog(activity, appSettings, host);
            }
        }, density);
        content.addView(btnGlobalScale);

        addAppearanceSectionLabel(activity, content, "5. Обновления приложения (тестовые версии):", density);
        final CheckBox cbPrerelease = new CheckBox(activity);
        boolean includePre = appSettings.isIncludePrereleasesEnabled();
        cbPrerelease.setText("Получать тестовые версии (pre-release)");
        cbPrerelease.setTextSize(12);
        cbPrerelease.setTypeface(null, Typeface.BOLD);
        cbPrerelease.setTextColor(Color.BLACK);
        cbPrerelease.setChecked(includePre);
        cbPrerelease.setBackgroundResource(includePre ? R.drawable.btn_eink_primary : R.drawable.btn_eink);
        int cbPadH = (int) (10 * density);
        int cbPadV = (int) (8 * density);
        cbPrerelease.setPadding(cbPadH, cbPadV, cbPadH, cbPadV);
        cbPrerelease.setMinHeight((int) (40 * density));
        LinearLayout.LayoutParams lpCb = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpCb.setMargins(0, 0, 0, (int) (4 * density));
        cbPrerelease.setLayoutParams(lpCb);
        cbPrerelease.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                appSettings.setIncludePrereleasesEnabled(isChecked);
                cbPrerelease.setBackgroundResource(isChecked ? R.drawable.btn_eink_primary : R.drawable.btn_eink);
                host.onPrereleaseChannelChanged(isChecked);
            }
        });
        content.addView(cbPrerelease);

        TextView preHintView = new TextView(activity);
        preHintView.setText("По умолчанию выключено: приходят только стабильные релизы (release).");
        preHintView.setTextSize(12.5f);
        preHintView.setTextColor(Color.BLACK);
        preHintView.getPaint().setFakeBoldText(true);
        preHintView.setPadding(0, 0, 0, (int) (6 * density));
        content.addView(preHintView);

        Button btnResetVisual = host.createMenuButton("Сбросить визуал по умолчанию (Darwin)", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                appSettings.setPanelSizeMode(AppSettings.PANEL_SIZE_COMFORTABLE);
                appSettings.setCardDensityMode(AppSettings.CARD_DENSITY_NORMAL);
                appSettings.setReaderFooterOffsetDp(AppSettings.DEFAULT_FOOTER_OFFSET_DP);
                host.applyMainVisualPreferences();
                host.notifyLibraryAdapterChanged();
                refreshChipGroup(panelBtns, panelValues, appSettings.getPanelSizeMode());
                refreshChipGroup(cardBtns, cardValues, appSettings.getCardDensityMode());
                offsetValView.setText(appSettings.getReaderFooterOffsetDp() + " dp");
            }
        }, density);
        content.addView(btnResetVisual);

        scroll.addView(content);
        root.addView(scroll);

        View divBot = new View(activity);
        divBot.setBackgroundColor(Color.BLACK);
        root.addView(divBot, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density)));

        Button btnDone = new Button(activity);
        btnDone.setText("Готово");
        btnDone.setTextSize(13);
        btnDone.setTypeface(null, Typeface.BOLD);
        btnDone.setTextColor(Color.BLACK);
        btnDone.setBackgroundResource(R.drawable.btn_eink_primary);
        LinearLayout.LayoutParams lpDone = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (38 * density));
        lpDone.setMargins(0, (int) (6 * density), 0, 0);
        btnDone.setLayoutParams(lpDone);
        btnDone.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        root.addView(btnDone);

        UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        final int targetW = (int) (dm.widthPixels * 0.92);
        final int targetH = Math.min((int) (dm.heightPixels * 0.88), (int) (540 * density));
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
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                if (dialog.getWindow() != null) {
                    dialog.getWindow().setLayout(targetW, targetH);
                }
                EpdController.requestFullRefresh(activity, root);
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                host.removeActiveDialog(dialog);
                EpdController.requestFullRefresh(activity, null);
            }
        });
        host.registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, targetH);
        }
    }

    public static void showUiScaleDialog(
            final Activity activity,
            final AppSettings appSettings,
            final Host host) {
        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setWindowAnimations(0);
        }

        float density = activity.getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = activity.getResources().getDisplayMetrics();

        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int padH = (int) (14 * density);
        int padV = (int) (12 * density);
        root.setPadding(padH, padV, padH, padV);

        TextView titleView = new TextView(activity);
        titleView.setText("Масштаб интерфейса и шрифта");
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(0, 0, 0, (int) (6 * density));
        root.addView(titleView);

        View divider = new View(activity);
        divider.setBackgroundColor(Color.BLACK);
        root.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density)));

        final EinkScrollView scaleScroll = new EinkScrollView(activity);
        LinearLayout.LayoutParams scaleScrollLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        scaleScrollLp.setMargins(0, (int) (4 * density), 0, (int) (4 * density));
        scaleScroll.setLayoutParams(scaleScrollLp);

        LinearLayout optionsLayout = new LinearLayout(activity);
        optionsLayout.setOrientation(LinearLayout.VERTICAL);
        optionsLayout.setPadding(0, (int) (4 * density), 0, (int) (4 * density));

        final float[] scales = new float[]{
                AppSettings.UI_SCALE_DEFAULT,
                AppSettings.UI_SCALE_MEDIUM,
                AppSettings.UI_SCALE_LARGE,
                AppSettings.UI_SCALE_EXTRA_LARGE,
                AppSettings.UI_SCALE_MAX,
                AppSettings.UI_SCALE_180,
                AppSettings.UI_SCALE_200
        };
        final String[] labels = new String[]{
                "100% — Стандартный",
                "115% — Увеличенный (комфорт для 6\")",
                "130% — Крупный (рекомендуется)",
                "145% — Очень крупный (макс. четкость)",
                "160% — Огромный",
                "180% — Для планшетов 10.3\" (Go 10.3)",
                "200% — Максимальный (10.3\" 300 PPI)"
        };

        float currentScale = appSettings.getUiScale();
        for (int i = 0; i < scales.length; i++) {
            final float s = scales[i];
            boolean selected = Math.abs(currentScale - s) < 0.05f;
            String text = (selected ? "• " : "  ") + labels[i];
            Button btn = host.createMenuButton(text, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    appSettings.setUiScale(s);
                    UiScaleHelper.applyScale(activity, s);
                    activity.finish();
                    activity.startActivity(activity.getIntent());
                    activity.overridePendingTransition(0, 0);
                }
            }, density);
            if (selected) {
                btn.setBackgroundResource(R.drawable.btn_eink_primary);
            }
            optionsLayout.addView(btn);
        }

        final boolean ditherOn = appSettings.isDitherCoversEnabled();
        final Button btnDither = host.createMenuButton(
                "Дизеринг обложек (E-Ink 16 градаций): " + (ditherOn ? "Вкл" : "Выкл"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        boolean next = !appSettings.isDitherCoversEnabled();
                        appSettings.setDitherCoversEnabled(next);
                        CoverLoader.getInstance(activity).clearMemoryCache();
                        com.onyx.yandexbooks.core.storage.CacheManager.trimMemoryCaches(true);
                        dialog.dismiss();
                        host.refreshBooksAfterVisualChange();
                    }
                }, density);
        btnDither.setBackgroundResource(ditherOn ? R.drawable.btn_eink_primary : R.drawable.btn_eink);
        optionsLayout.addView(btnDither);

        scaleScroll.addView(optionsLayout);
        root.addView(scaleScroll);

        Button btnClose = new Button(activity);
        btnClose.setText("Отмена");
        btnClose.setTextSize(12);
        btnClose.setTypeface(null, Typeface.BOLD);
        UiScaleHelper.applyEinkButtonStyle(btnClose, false);
        btnClose.setPadding(0, 0, 0, 0);
        btnClose.setSingleLine(true);
        LinearLayout.LayoutParams lpClose = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (34 * density));
        btnClose.setLayoutParams(lpClose);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        root.addView(btnClose);

        UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final int targetW = (int) (dm.widthPixels * 0.88);
        final int targetH = Math.min((int) (dm.heightPixels * 0.88), (int) (465 * density));
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                        || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        boolean down = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN);
                        scaleScroll.pageScrollEink(down);
                    }
                    return true;
                }
                return false;
            }
        });

        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                if (dialog.getWindow() != null) {
                    dialog.getWindow().setLayout(targetW, targetH);
                }
                EpdController.requestFullRefresh(activity, root);
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                host.removeActiveDialog(dialog);
                EpdController.requestFullRefresh(activity, null);
            }
        });

        host.registerActiveDialog(dialog);
        dialog.show();

        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, targetH);
        }
    }

    private static void addAppearanceSectionLabel(Activity activity, LinearLayout parent, String text, float density) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(Color.BLACK);
        tv.setPadding(0, (int) (6 * density), 0, (int) (4 * density));
        parent.addView(tv);
    }

    private static LinearLayout createHorizontalOptionRow(Activity activity, float density) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (36 * density));
        lp.setMargins(0, 0, 0, (int) (4 * density));
        row.setLayoutParams(lp);
        return row;
    }

    private static Button createOptionChipButton(Activity activity, String text, float density, boolean addRightMargin) {
        Button b = new Button(activity);
        b.setText(text);
        b.setTextSize(11.5f);
        b.setTypeface(null, Typeface.BOLD);
        UiScaleHelper.applyEinkButtonStyle(b, false);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setPadding((int) (4 * density), 0, (int) (4 * density), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        if (addRightMargin) {
            lp.setMargins(0, 0, (int) (4 * density), 0);
        }
        b.setLayoutParams(lp);
        return b;
    }

    private static void refreshChipGroup(Button[] buttons, String[] values, String activeValue) {
        if (buttons == null || values == null) return;
        for (int i = 0; i < buttons.length && i < values.length; i++) {
            boolean sel = values[i].equalsIgnoreCase(activeValue);
            buttons[i].setBackgroundResource(sel ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
            buttons[i].setTextColor(sel ? Color.WHITE : Color.BLACK);
            buttons[i].setTypeface(null, Typeface.BOLD);
        }
    }
}
