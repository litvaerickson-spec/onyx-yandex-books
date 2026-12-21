package com.onyx.yandexbooks.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.onyx.yandexbooks.R;
import com.onyx.yandexbooks.core.diag.BugReportClient;
import com.onyx.yandexbooks.core.diag.BugReportPayload;
import com.onyx.yandexbooks.core.diag.CrashHandler;
import com.onyx.yandexbooks.core.diag.DiagSanitizer;
import com.onyx.yandexbooks.core.eink.EinkScrollView;
import com.onyx.yandexbooks.core.eink.EpdController;
import com.onyx.yandexbooks.core.storage.CacheManager;
import com.onyx.yandexbooks.core.ui.EinkNotice;
import com.onyx.yandexbooks.core.update.AppUpdateManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.zip.CRC32;

/**
 * Диалоги раздела «О программе / Сообщить об ошибке» и автоматическое окно после сбоя.
 * Выполнены в высококонтрастном E-Ink оформлении без затемнения фона и без обрезки подписей.
 */
public final class AboutSupportDialogs {

    public static final String URL_RELEASES_LATEST =
            "https://github.com/litvaerickson-spec/onyx-yandex-books/releases/latest";
    public static final String URL_DISCUSSIONS =
            "https://github.com/litvaerickson-spec/onyx-yandex-books/discussions/1";
    public static final String URL_USER_GUIDE_GITHUB =
            "https://github.com/litvaerickson-spec/onyx-yandex-books/blob/main/docs/guides/user_guide.md";

    private static final String ASSET_USER_GUIDE = "user_guide.epub";
    private static final String GUIDE_CRC_FILE = "guide_crc.txt";
    private static long sLastDialogOpenElapsedMs = 0L;

    private AboutSupportDialogs() {}

    public interface DialogRegistry {
        void onDialogCreated(Dialog dialog);
        void onDialogDismissed(Dialog dialog);
    }

    private static boolean canOpenDialogNow() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - sLastDialogOpenElapsedMs < 400L) {
            return false;
        }
        sLastDialogOpenElapsedMs = now;
        return true;
    }

    private static Dialog createBaseEinkDialog(Activity activity, final DialogRegistry registry) {
        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setWindowAnimations(0);
        }
        if (registry != null) {
            registry.onDialogCreated(dialog);
        }
        return dialog;
    }

    private static GradientDrawable makeBoxDrawable(int fillColor, int strokeColor, int strokePx, int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setColor(fillColor);
        gd.setStroke(strokePx, strokeColor);
        gd.setCornerRadius(radiusPx);
        return gd;
    }

    private static boolean isActivityAlive(Activity activity) {
        if (activity == null || activity.isFinishing()) return false;
        if (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed()) return false;
        return true;
    }

    private static void installDialogKeyAndRefresh(final Activity activity, final Dialog dialog,
                                                   final DialogRegistry registry,
                                                   final View root, final EinkScrollView scroll) {
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                        || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && scroll != null) {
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
                EpdController.requestFullRefresh(activity, root);
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (registry != null) {
                    registry.onDialogDismissed(dialog);
                }
                EpdController.requestFullRefresh(activity, null);
            }
        });
    }

    private static LinearLayout createDialogHeader(final Dialog dialog, String leftBtnText,
                                                   final Runnable onLeftClick, String titleText,
                                                   float density) {
        LinearLayout headerRow = new LinearLayout(dialog.getContext());
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setPadding(0, 0, 0, (int) (6 * density));

        if (leftBtnText != null && onLeftClick != null) {
            Button btnLeft = new Button(dialog.getContext());
            btnLeft.setText(leftBtnText);
            btnLeft.setTextSize(11);
            btnLeft.setTypeface(null, Typeface.BOLD);
            btnLeft.setTextColor(Color.BLACK);
            btnLeft.setBackgroundResource(R.drawable.btn_eink);
            btnLeft.setPadding((int) (8 * density), 0, (int) (8 * density), 0);
            btnLeft.setMinHeight((int) (28 * density));
            btnLeft.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    sLastDialogOpenElapsedMs = 0L;
                    dialog.dismiss();
                    onLeftClick.run();
                }
            });
            headerRow.addView(btnLeft, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, (int) (28 * density)));
        }

        TextView titleView = new TextView(dialog.getContext());
        titleView.setText(titleText);
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding((int) (6 * density), 0, (int) (6 * density), 0);
        headerRow.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        Button btnTopClose = new Button(dialog.getContext());
        btnTopClose.setText("X");
        btnTopClose.setTextSize(12);
        btnTopClose.setTypeface(null, Typeface.BOLD);
        btnTopClose.setTextColor(Color.BLACK);
        btnTopClose.setBackgroundResource(R.drawable.btn_eink);
        btnTopClose.setPadding(0, 0, 0, 0);
        btnTopClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        headerRow.addView(btnTopClose, new LinearLayout.LayoutParams(
                (int) (30 * density), (int) (28 * density)));

        return headerRow;
    }

    private static View createDivider(Activity activity, float density) {
        View v = new View(activity);
        v.setBackgroundColor(Color.BLACK);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density)));
        return v;
    }

    public static void showAboutDialog(final Activity activity, final DialogRegistry registry,
                                       final Runnable onBackToMenu) {
        if (!isActivityAlive(activity) || !canOpenDialogNow()) return;

        final Dialog dialog = createBaseEinkDialog(activity, registry);
        final DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        final float density = dm.density;
        final int targetW = (int) (dm.widthPixels * 0.90f);
        final int targetH = Math.min((int) (dm.heightPixels * 0.90f), (int) (580 * density));

        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int padH = (int) (12 * density);
        int padV = (int) (10 * density);
        root.setPadding(padH, padV, padH, padV);

        root.addView(createDialogHeader(dialog, "← Меню", onBackToMenu, "О программе", density));
        root.addView(createDivider(activity, density));

        final EinkScrollView scrollView = new EinkScrollView(activity);
        scrollView.setVerticalScrollBarEnabled(true);
        scrollView.setScrollbarFadingEnabled(false);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        scrollLp.setMargins(0, (int) (5 * density), 0, (int) (5 * density));
        scrollView.setLayoutParams(scrollLp);

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, (int) (2 * density), (int) (2 * density), (int) (2 * density));

        // 1. Верхний блок «О программе» + «Руководство читателя (EPUB)»
        LinearLayout infoCard = new LinearLayout(activity);
        infoCard.setOrientation(LinearLayout.VERTICAL);
        infoCard.setBackground(makeBoxDrawable(
                Color.WHITE, Color.BLACK,
                Math.max(2, Math.round(2 * density)), Math.round(3 * density)));
        int cardPad = (int) (10 * density);
        infoCard.setPadding(cardPad, cardPad, cardPad, cardPad);

        String verName = AppUpdateManager.getInstance().getCurrentVersionName(activity);
        TextView tvVer = new TextView(activity);
        tvVer.setText("Яндекс Книги Lite v" + verName + " · Лицензия MIT");
        tvVer.setTextSize(14);
        tvVer.setTypeface(null, Typeface.BOLD);
        tvVer.setTextColor(Color.BLACK);
        infoCard.addView(tvVer);

        TextView tvAboutText = new TextView(activity);
        tvAboutText.setText("Сделал это приложение для себя: чтобы удобно читать на E-Ink, быстро находить и добавлять книги, синхронизировать прогресс и заметки. Работает через ваш Яндекс ID — без рекламы и скрытых ограничений.");
        tvAboutText.setTextSize(13.5f);
        tvAboutText.setTextColor(Color.BLACK);
        tvAboutText.getPaint().setFakeBoldText(true);
        tvAboutText.setLineSpacing(0f, 1.22f);
        LinearLayout.LayoutParams aboutTxtLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aboutTxtLp.setMargins(0, (int) (6 * density), 0, (int) (10 * density));
        tvAboutText.setLayoutParams(aboutTxtLp);
        infoCard.addView(tvAboutText);

        Button btnOpenGuide = new Button(activity);
        btnOpenGuide.setText("Руководство читателя (EPUB)");
        btnOpenGuide.setTextSize(13.5f);
        btnOpenGuide.setTypeface(null, Typeface.BOLD);
        btnOpenGuide.setTextColor(Color.BLACK);
        btnOpenGuide.setBackgroundResource(R.drawable.btn_eink);
        btnOpenGuide.setSingleLine(false);
        btnOpenGuide.setMaxLines(2);
        btnOpenGuide.setMinHeight((int) (38 * density));
        btnOpenGuide.setPadding((int) (8 * density), (int) (6 * density), (int) (8 * density), (int) (6 * density));
        btnOpenGuide.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                openUserGuideEpub(activity);
            }
        });
        infoCard.addView(btnOpenGuide, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams infoCardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        infoCardLp.setMargins(0, 0, 0, (int) (8 * density));
        content.addView(infoCard, infoCardLp);

        // 2. Блок «Поделиться и поддержать»: QR слева + 3 полнотекстовые кнопки справа
        LinearLayout qrCard = new LinearLayout(activity);
        qrCard.setOrientation(LinearLayout.VERTICAL);
        qrCard.setBackground(makeBoxDrawable(
                Color.WHITE, Color.BLACK,
                Math.max(2, Math.round(2 * density)), Math.round(3 * density)));
        qrCard.setPadding(cardPad, cardPad, cardPad, cardPad);

        LinearLayout topQrRow = new LinearLayout(activity);
        topQrRow.setOrientation(LinearLayout.HORIZONTAL);
        topQrRow.setGravity(Gravity.CENTER_VERTICAL);

        final int qrSizePx = Math.max((int) (92 * density),
                Math.min((int) (122 * density), (int) (targetW * 0.34f)));
        final ImageView qrImageView = new ImageView(activity);
        qrImageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qrImageView.setBackground(makeBoxDrawable(Color.WHITE, Color.BLACK, 1, 0));
        int qrPad = Math.max(2, (int) (3 * density));
        qrImageView.setPadding(qrPad, qrPad, qrPad, qrPad);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(qrSizePx, qrSizePx);
        qrLp.setMargins(0, 0, (int) (8 * density), 0);
        topQrRow.addView(qrImageView, qrLp);

        LinearLayout modeCol = new LinearLayout(activity);
        modeCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams modeColLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        modeCol.setMinimumHeight(qrSizePx);
        modeCol.setLayoutParams(modeColLp);

        final Button btnModeShare = createQrModeButton(activity, "Поделиться с друзьями", density, false);
        final Button btnModeRepo = createQrModeButton(activity, "Отзывы и GitHub", density, true);
        final Button btnModeSupport = createQrModeButton(activity, "Угостить автора кофе", density, true);
        modeCol.addView(btnModeShare);
        modeCol.addView(btnModeRepo);
        modeCol.addView(btnModeSupport);
        topQrRow.addView(modeCol);

        qrCard.addView(topQrRow);

        final TextView tvUrl = new TextView(activity);
        tvUrl.setTextSize(11.5f);
        tvUrl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvUrl.setTextColor(Color.BLACK);
        tvUrl.setGravity(Gravity.CENTER);
        tvUrl.setBackground(makeBoxDrawable(
                Color.WHITE, Color.BLACK,
                Math.max(2, Math.round(1.5f * density)), Math.round(2 * density)));
        tvUrl.setPadding((int) (6 * density), (int) (6 * density), (int) (6 * density), (int) (6 * density));
        LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        urlLp.setMargins(0, (int) (8 * density), 0, (int) (8 * density));
        tvUrl.setLayoutParams(urlLp);
        qrCard.addView(tvUrl);

        final TextView tvCaption = new TextView(activity);
        tvCaption.setTextSize(13f);
        tvCaption.setTextColor(Color.BLACK);
        tvCaption.getPaint().setFakeBoldText(true);
        tvCaption.setGravity(Gravity.CENTER);
        tvCaption.setLineSpacing(0f, 1.22f);
        qrCard.addView(tvCaption, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        content.addView(qrCard);
        scrollView.addView(content);
        root.addView(scrollView);

        final String supportUrl = BugReportClient.resolveSupportUrl(activity);
        final Runnable selectShare = new Runnable() {
            @Override
            public void run() {
                applyQrModeState(activity, qrImageView, qrSizePx, tvUrl, tvCaption,
                        new Button[]{btnModeShare, btnModeRepo, btnModeSupport}, 0,
                        URL_RELEASES_LATEST,
                        "Нравится быстрый поиск книг, синхронизация и удобное чтение на E-Ink? Покажите этот QR-код друзьям с Onyx Boox или Bigme — по нему можно сразу скачать приложение. (Официально — только на GitHub и 4PDA).");
            }
        };
        final Runnable selectRepo = new Runnable() {
            @Override
            public void run() {
                applyQrModeState(activity, qrImageView, qrSizePx, tvUrl, tvCaption,
                        new Button[]{btnModeShare, btnModeRepo, btnModeSupport}, 1,
                        URL_DISCUSSIONS,
                        "Займёт 30 секунд, а поможет многим: напишите модель вашего устройства и впечатления от работы. Другие узнают, как приложение ведёт себя на их модели, а звезда (Star) очень мотивирует развивать проект дальше.");
            }
        };
        final Runnable selectSupport = new Runnable() {
            @Override
            public void run() {
                applyQrModeState(activity, qrImageView, qrSizePx, tvUrl, tvCaption,
                        new Button[]{btnModeShare, btnModeRepo, btnModeSupport}, 2,
                        supportUrl,
                        "Развиваю проект один в свободное время, и он всегда будет бесплатным. Если приложение сэкономило вам время и сделало чтение удобнее — можете угостить меня кофе. Разовый безопасный перевод без подписок и скрытых списаний (всё строго по желанию).");
            }
        };

        btnModeShare.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectShare.run();
                EpdController.requestFullRefresh(activity, qrImageView);
            }
        });
        btnModeRepo.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectRepo.run();
                EpdController.requestFullRefresh(activity, qrImageView);
            }
        });
        btnModeSupport.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectSupport.run();
                EpdController.requestFullRefresh(activity, qrImageView);
            }
        });
        selectShare.run();

        // 3. Нижняя панель: «Сообщить об ошибке» + «Закрыть»
        root.addView(createDivider(activity, density));
        LinearLayout bottomRow = new LinearLayout(activity);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bottomLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bottomLp.setMargins(0, (int) (8 * density), 0, 0);
        bottomRow.setLayoutParams(bottomLp);

        Button btnReport = new Button(activity);
        btnReport.setText("Сообщить об ошибке");
        btnReport.setTextSize(11.5f);
        btnReport.setTypeface(null, Typeface.BOLD);
        btnReport.setTextColor(Color.BLACK);
        btnReport.setBackgroundResource(R.drawable.btn_eink_primary);
        btnReport.setSingleLine(false);
        btnReport.setMaxLines(2);
        btnReport.setMinHeight((int) (38 * density));
        btnReport.setPadding((int) (8 * density), (int) (5 * density), (int) (8 * density), (int) (5 * density));
        LinearLayout.LayoutParams lpReport = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        lpReport.setMargins(0, 0, (int) (4 * density), 0);
        btnReport.setLayoutParams(lpReport);
        btnReport.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sLastDialogOpenElapsedMs = 0L;
                dialog.dismiss();
                showBugReportDialog(activity, registry, new Runnable() {
                    @Override
                    public void run() {
                        showAboutDialog(activity, registry, onBackToMenu);
                    }
                });
            }
        });
        bottomRow.addView(btnReport);

        Button btnClose = new Button(activity);
        btnClose.setText("Закрыть");
        btnClose.setTextSize(11.5f);
        btnClose.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnClose, false);
        btnClose.setSingleLine(false);
        btnClose.setMaxLines(2);
        btnClose.setMinHeight((int) (38 * density));
        btnClose.setPadding((int) (8 * density), (int) (5 * density), (int) (8 * density), (int) (5 * density));
        LinearLayout.LayoutParams lpClose = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        lpClose.setMargins((int) (4 * density), 0, 0, 0);
        btnClose.setLayoutParams(lpClose);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        bottomRow.addView(btnClose);
        root.addView(bottomRow);

        dialog.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        installDialogKeyAndRefresh(activity, dialog, registry, root, scrollView);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, targetH);
        }
    }

    private static Button createQrModeButton(Activity activity, String text, float density, boolean topMargin) {
        Button btn = new Button(activity);
        btn.setText(text);
        btn.setTextSize(12.5f);
        btn.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        btn.setSingleLine(false);
        btn.setMaxLines(3);
        int minH = (int) (38 * density);
        btn.setMinimumHeight(minH);
        btn.setMinHeight(minH);
        btn.setPadding((int) (8 * density), (int) (5 * density), (int) (8 * density), (int) (5 * density));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        if (topMargin) {
            lp.setMargins(0, (int) (5 * density), 0, 0);
        }
        btn.setLayoutParams(lp);
        return btn;
    }

    private static void applyQrModeState(Activity activity, ImageView qrView, int qrSizePx,
                                         TextView tvUrl, TextView tvCaption,
                                         Button[] buttons, int activeIdx,
                                         String url, String caption) {
        for (int i = 0; i < buttons.length; i++) {
            boolean active = (i == activeIdx);
            buttons[i].setBackgroundResource(active ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
            buttons[i].setTypeface(null, Typeface.BOLD);
            buttons[i].setTextColor(active ? Color.WHITE : Color.BLACK);
        }
        tvUrl.setText(url);
        tvCaption.setText(caption);
        Bitmap bmp = AuthActivity.generateQrBitmap(url, qrSizePx, qrSizePx);
        if (bmp != null) {
            qrView.setImageBitmap(bmp);
        }
    }

    public static void showBugReportDialog(final Activity activity, final DialogRegistry registry,
                                           final Runnable onBackToAbout) {
        if (!isActivityAlive(activity) || !canOpenDialogNow()) return;

        final EditText[] commentInputRef = new EditText[]{null};
        final View[] focusSinkRef = new View[]{null};
        final DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        final float density = dm.density;
        final int targetW = (int) (dm.widthPixels * 0.90f);
        final int targetH = Math.min((int) (dm.heightPixels * 0.90f), (int) (580 * density));

        final Dialog dialog = new Dialog(activity) {
            @Override
            public void onBackPressed() {
                if (hideBugReportKeyboardIfActive(activity, focusSinkRef[0], commentInputRef[0], density)) {
                    return;
                }
                super.onBackPressed();
            }
        };
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setWindowAnimations(0);
            dialog.getWindow().setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                            | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }
        if (registry != null) {
            registry.onDialogCreated(dialog);
        }

        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        final View focusSink = new View(activity);
        focusSink.setFocusable(true);
        focusSink.setFocusableInTouchMode(true);
        root.addView(focusSink, new LinearLayout.LayoutParams(1, 1));
        focusSinkRef[0] = focusSink;
        int padH = (int) (14 * density);
        int padV = (int) (12 * density);
        root.setPadding(padH, padV, padH, padV);

        root.addView(createDialogHeader(
                dialog,
                onBackToAbout != null ? "← Назад" : null,
                onBackToAbout,
                "Сообщить об ошибке",
                density));
        root.addView(createDivider(activity, density));

        final EinkScrollView scrollView = new EinkScrollView(activity);
        scrollView.setVerticalScrollBarEnabled(true);
        scrollView.setScrollbarFadingEnabled(false);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        scrollLp.setMargins(0, (int) (6 * density), 0, (int) (6 * density));
        scrollView.setLayoutParams(scrollLp);

        LinearLayout formContainer = new LinearLayout(activity);
        formContainer.setOrientation(LinearLayout.VERTICAL);

        TextView tvCatLabel = new TextView(activity);
        tvCatLabel.setText("Что пошло не так?");
        tvCatLabel.setTextSize(12);
        tvCatLabel.setTypeface(null, Typeface.BOLD);
        tvCatLabel.setTextColor(Color.BLACK);
        tvCatLabel.setPadding(0, (int) (2 * density), 0, (int) (5 * density));
        formContainer.addView(tvCatLabel);

        final String[] categories = new String[]{
                "Вылет / зависание",
                "Синхронизация / вход",
                "Книга / текст",
                "Кнопки / другое"
        };
        final String[] selectedCategory = new String[]{categories[0]};
        final Button[] chipButtons = new Button[4];

        for (int r = 0; r < 2; r++) {
            LinearLayout chipRow = new LinearLayout(activity);
            chipRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.setMargins(0, 0, 0, (int) (5 * density));
            chipRow.setLayoutParams(rowLp);

            for (int c = 0; c < 2; c++) {
                final int idx = r * 2 + c;
                Button chip = new Button(activity);
                chip.setText(categories[idx]);
                chip.setTextSize(11.5f);
                chip.setGravity(Gravity.CENTER);
                chip.setSingleLine(false);
                chip.setMaxLines(2);
                chip.setMinHeight((int) (36 * density));
                chip.setPadding((int) (6 * density), (int) (4 * density), (int) (6 * density), (int) (4 * density));
                LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
                if (c == 0) {
                    chipLp.setMargins(0, 0, (int) (3 * density), 0);
                } else {
                    chipLp.setMargins((int) (3 * density), 0, 0, 0);
                }
                chip.setLayoutParams(chipLp);
                chipButtons[idx] = chip;
                chip.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        selectedCategory[0] = categories[idx];
                        updateCategoryChips(chipButtons, idx, density);
                    }
                });
                chipRow.addView(chip);
            }
            formContainer.addView(chipRow);
        }
        updateCategoryChips(chipButtons, 0, density);

        LinearLayout commentLabelRow = new LinearLayout(activity);
        commentLabelRow.setOrientation(LinearLayout.HORIZONTAL);
        commentLabelRow.setGravity(Gravity.CENTER_VERTICAL);
        commentLabelRow.setPadding(0, (int) (4 * density), 0, (int) (4 * density));

        TextView tvCommentLabel = new TextView(activity);
        tvCommentLabel.setText("Комментарий (по желанию):");
        tvCommentLabel.setTextSize(12);
        tvCommentLabel.setTypeface(null, Typeface.BOLD);
        tvCommentLabel.setTextColor(Color.BLACK);
        commentLabelRow.addView(tvCommentLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        final Button btnHideKb = new Button(activity);
        btnHideKb.setText("Скрыть клав.");
        btnHideKb.setTextSize(10.5f);
        btnHideKb.setTypeface(null, Typeface.BOLD);
        btnHideKb.setTextColor(Color.BLACK);
        btnHideKb.setBackgroundResource(R.drawable.btn_eink);
        btnHideKb.setMinHeight(0);
        btnHideKb.setMinimumHeight(0);
        btnHideKb.setPadding((int) (8 * density), (int) (3 * density), (int) (8 * density), (int) (3 * density));
        commentLabelRow.addView(btnHideKb, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        formContainer.addView(commentLabelRow);

        final EditText commentInput = new EditText(activity);
        commentInputRef[0] = commentInput;
        commentInput.setHint("Коротко: что делали перед ошибкой...");
        commentInput.setHintTextColor(Color.parseColor("#333333"));
        commentInput.setTextColor(Color.BLACK);
        commentInput.setTextSize(13);
        commentInput.setMinLines(2);
        commentInput.setMaxLines(4);
        commentInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        commentInput.setGravity(Gravity.TOP | Gravity.LEFT);
        commentInput.setBackground(makeBoxDrawable(
                Color.WHITE, Color.BLACK, Math.max(2, Math.round(2 * density)), Math.round(2 * density)));
        commentInput.setPadding((int) (8 * density), (int) (6 * density), (int) (8 * density), (int) (6 * density));
        commentInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                    hideBugReportKeyboardForce(activity, focusSink, commentInput);
                    return true;
                }
                return false;
            }
        });
        btnHideKb.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideBugReportKeyboardForce(activity, focusSink, commentInput);
            }
        });
        LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        editLp.setMargins(0, 0, 0, (int) (8 * density));
        formContainer.addView(commentInput, editLp);

        // Постоянный блок анонимности и предпросмотра тех-пакета
        LinearLayout privacyBox = new LinearLayout(activity);
        privacyBox.setOrientation(LinearLayout.VERTICAL);
        privacyBox.setBackground(makeBoxDrawable(
                Color.WHITE, Color.BLACK,
                Math.max(2, Math.round(2 * density)), Math.round(3 * density)));
        int pPad = (int) (9 * density);
        privacyBox.setPadding(pPad, pPad, pPad, pPad);

        TextView tvPrivTitle = new TextView(activity);
        tvPrivTitle.setText("Анонимность и состав отчёта:");
        tvPrivTitle.setTextSize(13);
        tvPrivTitle.setTypeface(null, Typeface.BOLD);
        tvPrivTitle.setTextColor(Color.BLACK);
        privacyBox.addView(tvPrivTitle);

        TextView tvPrivText = new TextView(activity);
        tvPrivText.setText("Никакие личные данные не отправляются (без логина Яндекса, паролей, списка ваших книг и цитат). Передаётся только обезличенный технический лог, чтобы найти и исправить ошибку:");
        tvPrivText.setTextSize(12.5f);
        tvPrivText.setTextColor(Color.BLACK);
        tvPrivText.setLineSpacing(0f, 1.2f);
        LinearLayout.LayoutParams privTxtLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        privTxtLp.setMargins(0, (int) (4 * density), 0, (int) (6 * density));
        tvPrivText.setLayoutParams(privTxtLp);
        privacyBox.addView(tvPrivText);

        final TextView tvSpecLine = new TextView(activity);
        tvSpecLine.setText("Подготовка технических сведений...");
        tvSpecLine.setTextSize(11.5f);
        tvSpecLine.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvSpecLine.setTextColor(Color.BLACK);
        tvSpecLine.setBackground(makeBoxDrawable(
                Color.WHITE, Color.BLACK, Math.max(2, Math.round(1.5f * density)), 0));
        tvSpecLine.setPadding((int) (6 * density), (int) (5 * density), (int) (6 * density), (int) (5 * density));
        privacyBox.addView(tvSpecLine, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
            @Override
            public void run() {
                final BugReportPayload preview = BugReportPayload.collect(activity.getApplicationContext(), categories[0], "");
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isActivityAlive(activity) && dialog.isShowing() && preview != null) {
                            tvSpecLine.setText(preview.previewLine1 + "\n" + preview.previewLine2);
                        }
                    }
                });
            }
        });

        formContainer.addView(privacyBox);
        scrollView.addView(formContainer);
        root.addView(scrollView);

        // Экран подтверждения отправки (изначально скрыт)
        final LinearLayout sentContainer = new LinearLayout(activity);
        sentContainer.setOrientation(LinearLayout.VERTICAL);
        sentContainer.setGravity(Gravity.CENTER);
        sentContainer.setVisibility(View.GONE);
        LinearLayout.LayoutParams sentWrapLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        sentWrapLp.setMargins(0, (int) (10 * density), 0, (int) (10 * density));
        sentContainer.setLayoutParams(sentWrapLp);

        LinearLayout sentCard = new LinearLayout(activity);
        sentCard.setOrientation(LinearLayout.VERTICAL);
        sentCard.setGravity(Gravity.CENTER);
        sentCard.setBackground(makeBoxDrawable(
                Color.WHITE, Color.BLACK,
                Math.max(2, Math.round(2 * density)), Math.round(3 * density)));
        sentCard.setPadding((int) (14 * density), (int) (14 * density), (int) (14 * density), (int) (14 * density));

        TextView tvSentTitle = new TextView(activity);
        tvSentTitle.setText("Спасибо, отчёт отправлен");
        tvSentTitle.setTextSize(15);
        tvSentTitle.setTypeface(null, Typeface.BOLD);
        tvSentTitle.setTextColor(Color.BLACK);
        tvSentTitle.setGravity(Gravity.CENTER);
        sentCard.addView(tvSentTitle);

        final TextView tvSentId = new TextView(activity);
        tvSentId.setText("#RPT-0000");
        tvSentId.setTextSize(15);
        tvSentId.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvSentId.setTextColor(Color.BLACK);
        tvSentId.setGravity(Gravity.CENTER);
        tvSentId.setBackground(makeBoxDrawable(
                Color.WHITE, Color.BLACK, Math.max(2, Math.round(2 * density)), 0));
        tvSentId.setPadding((int) (12 * density), (int) (5 * density), (int) (12 * density), (int) (5 * density));
        LinearLayout.LayoutParams idLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        idLp.setMargins(0, (int) (8 * density), 0, (int) (8 * density));
        sentCard.addView(tvSentId, idLp);

        TextView tvSentHint = new TextView(activity);
        tvSentHint.setText("Технический отчёт доставлен разработчику анонимно. Личные данные не передавались.");
        tvSentHint.setTextSize(13f);
        tvSentHint.setTextColor(Color.BLACK);
        tvSentHint.setGravity(Gravity.CENTER);
        sentCard.addView(tvSentHint);

        sentContainer.addView(sentCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sentContainer);

        root.addView(createDivider(activity, density));

        final LinearLayout bottomFormRow = new LinearLayout(activity);
        bottomFormRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bFormLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bFormLp.setMargins(0, (int) (8 * density), 0, 0);
        bottomFormRow.setLayoutParams(bFormLp);

        final Button btnCancel = new Button(activity);
        btnCancel.setText("Отмена");
        btnCancel.setTextSize(12);
        btnCancel.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnCancel, false);
        btnCancel.setMinHeight((int) (38 * density));
        LinearLayout.LayoutParams lpCancel = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        lpCancel.setMargins(0, 0, (int) (4 * density), 0);
        btnCancel.setLayoutParams(lpCancel);
        btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        bottomFormRow.addView(btnCancel);

        final Button btnSend = new Button(activity);
        btnSend.setText("Отправить");
        btnSend.setTextSize(12);
        btnSend.setTypeface(null, Typeface.BOLD);
        btnSend.setTextColor(Color.WHITE);
        btnSend.setBackground(makeBoxDrawable(
                Color.BLACK, Color.BLACK, Math.max(2, Math.round(2 * density)), Math.round(2 * density)));
        btnSend.setMinHeight((int) (38 * density));
        LinearLayout.LayoutParams lpSend = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 2.0f);
        lpSend.setMargins((int) (4 * density), 0, 0, 0);
        btnSend.setLayoutParams(lpSend);
        bottomFormRow.addView(btnSend);
        root.addView(bottomFormRow);

        final Button btnDoneClose = new Button(activity);
        btnDoneClose.setText("Закрыть");
        btnDoneClose.setTextSize(12);
        btnDoneClose.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnDoneClose, false);
        btnDoneClose.setMinHeight((int) (38 * density));
        btnDoneClose.setVisibility(View.GONE);
        LinearLayout.LayoutParams bDoneLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bDoneLp.setMargins(0, (int) (8 * density), 0, 0);
        btnDoneClose.setLayoutParams(bDoneLp);
        btnDoneClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        root.addView(btnDoneClose);

        btnSend.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                btnSend.setEnabled(false);
                btnCancel.setEnabled(false);
                btnSend.setText("Сбор и отправка...");

                final String userComment = commentInput.getText() != null ? commentInput.getText().toString() : "";
                final String catSnap = selectedCategory[0];
                com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
                    @Override
                    public void run() {
                        final BugReportPayload payload = BugReportPayload.collect(
                                activity.getApplicationContext(), catSnap, userComment);
                        activity.runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (!isActivityAlive(activity) || !dialog.isShowing()) return;
                                btnSend.setText("Отправка...");
                                BugReportClient.sendReportAsync(activity, payload, new BugReportClient.SendCallback() {
                                    @Override
                                    public void onSuccess(String reportId) {
                                        if (!isActivityAlive(activity) || !dialog.isShowing()) return;
                                        CrashHandler.clearPendingCrash(activity);
                                        scrollView.setVisibility(View.GONE);
                                        bottomFormRow.setVisibility(View.GONE);
                                        tvSentId.setText(reportId);
                                        sentContainer.setVisibility(View.VISIBLE);
                                        btnDoneClose.setVisibility(View.VISIBLE);
                                        EpdController.requestFullRefresh(activity, root);
                                    }

                                    @Override
                                    public void onError(String message) {
                                        if (!isActivityAlive(activity) || !dialog.isShowing()) return;
                                        btnSend.setEnabled(true);
                                        btnCancel.setEnabled(true);
                                        btnSend.setText("Отправить");

                                        EinkNotice.showConfirm(
                                                activity,
                                                "Не удалось отправить",
                                                message + "\n\nСохранить тот же очищенный отчёт в файл (без личных данных)?",
                                                "В файл",
                                                "Закрыть",
                                                new Runnable() {
                                                    @Override
                                                    public void run() {
                                                        File saved = BugReportClient.saveReportToFile(activity, payload);
                                                        if (saved != null) {
                                                            CrashHandler.clearPendingCrash(activity);
                                                            EinkNotice.show(activity, "Отчёт сохранён",
                                                                    "Анонимный отчёт " + payload.reportId + " сохранён:\n" + saved.getAbsolutePath());
                                                        } else {
                                                            EinkNotice.show(activity, "Ошибка записи",
                                                                    "Не удалось записать файл отчёта в память устройства.");
                                                        }
                                                    }
                                                },
                                                null
                                        );
                                    }
                                });
                            }
                        });
                    }
                });
            }
        });

        dialog.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (keyCode == KeyEvent.KEYCODE_BACK && event != null) {
                    if (event.getAction() == KeyEvent.ACTION_UP) {
                        if (hideBugReportKeyboardIfActive(activity, focusSink, commentInput, density)) {
                            return true;
                        }
                    } else if (event.getAction() == KeyEvent.ACTION_DOWN) {
                        if (isBugReportKeyboardOrInputActive(activity, commentInput, density)) {
                            return true;
                        }
                    }
                    return false;
                }
                if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                        || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        boolean down = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN);
                        scrollView.pageScrollEink(down);
                    }
                    return true;
                }
                return false;
            }
        });

        final View activityDecor = (activity.getWindow() != null) ? activity.getWindow().getDecorView() : null;
        final int[] lastAppliedH = new int[]{targetH};
        final boolean[] imeWasOpen = new boolean[]{false};
        final ViewTreeObserver.OnGlobalLayoutListener imeResizeListener = new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                if (!dialog.isShowing() || dialog.getWindow() == null || activityDecor == null) return;
                Rect vis = new Rect();
                activityDecor.getWindowVisibleDisplayFrame(vis);
                int availH = vis.height() - (int) (16 * density);
                if (availH <= 0) return;
                boolean imeOpenNow = isImeVisiblyOpen(activity, density);
                if (imeWasOpen[0] && !imeOpenNow) {
                    // Клавиатура закрылась (например, системной кнопкой Назад): снимаем фокус с EditText,
                    // чтобы следующее нажатие Назад закрыло диалог с первого раза.
                    focusSink.requestFocus();
                    commentInput.clearFocus();
                }
                imeWasOpen[0] = imeOpenNow;
                int desiredH = Math.min(targetH, Math.max((int) (220 * density), availH));
                if (Math.abs(desiredH - lastAppliedH[0]) >= (int) (12 * density)) {
                    lastAppliedH[0] = desiredH;
                    dialog.getWindow().setLayout(targetW, desiredH);
                }
            }
        };
        if (activityDecor != null) {
            activityDecor.getViewTreeObserver().addOnGlobalLayoutListener(imeResizeListener);
        }

        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                focusSink.requestFocus();
                EpdController.requestFullRefresh(activity, root);
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (registry != null) registry.onDialogDismissed(dialog);
                hideBugReportKeyboardForce(activity, focusSink, commentInput);
                if (activityDecor != null) {
                    try {
                        ViewTreeObserver vto = activityDecor.getViewTreeObserver();
                        if (vto.isAlive()) {
                            vto.removeOnGlobalLayoutListener(imeResizeListener);
                        }
                    } catch (Throwable ignored) {}
                }
                EpdController.requestFullRefresh(activity, null);
            }
        });
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, targetH);
        }
    }

    private static boolean isImeVisiblyOpen(Activity activity, float density) {
        if (activity == null || activity.getWindow() == null) return false;
        View decor = activity.getWindow().getDecorView();
        if (decor == null || decor.getHeight() <= 0) return false;
        Rect vis = new Rect();
        decor.getWindowVisibleDisplayFrame(vis);
        return (decor.getHeight() - vis.bottom) > (int) (96 * density);
    }

    private static boolean isBugReportKeyboardOrInputActive(Activity activity, EditText input, float density) {
        if (input != null && input.hasFocus()) {
            return true;
        }
        return isImeVisiblyOpen(activity, density);
    }

    private static boolean hideBugReportKeyboardIfActive(Activity activity, View focusSink, EditText input, float density) {
        if (!isBugReportKeyboardOrInputActive(activity, input, density)) {
            return false;
        }
        hideBugReportKeyboardForce(activity, focusSink, input);
        return true;
    }

    private static void hideBugReportKeyboardForce(Activity activity, View focusSink, EditText input) {
        try {
            if (focusSink != null) {
                focusSink.requestFocus();
            }
            if (input != null) {
                input.clearFocus();
            }
            InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                if (input != null && input.getWindowToken() != null) {
                    imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
                } else if (focusSink != null && focusSink.getWindowToken() != null) {
                    imm.hideSoftInputFromWindow(focusSink.getWindowToken(), 0);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void updateCategoryChips(Button[] chips, int activeIdx, float density) {
        int strokeActive = Math.max(2, Math.round(2 * density));
        int strokeInactive = Math.max(1, Math.round(1.5f * density));
        int radius = Math.round(2 * density);
        for (int i = 0; i < chips.length; i++) {
            Button b = chips[i];
            if (b == null) continue;
            boolean active = (i == activeIdx);
            if (active) {
                b.setBackground(makeBoxDrawable(Color.BLACK, Color.BLACK, strokeActive, radius));
                b.setTextColor(Color.WHITE);
                b.setTypeface(null, Typeface.BOLD);
            } else {
                b.setBackground(makeBoxDrawable(Color.WHITE, Color.BLACK, strokeInactive, radius));
                b.setTextColor(Color.BLACK);
                b.setTypeface(null, Typeface.BOLD);
            }
        }
    }

    public static void showCrashRecoveryDialog(final Activity activity, final DialogRegistry registry) {
        if (!isActivityAlive(activity) || !CrashHandler.hasPendingCrash(activity)) {
            return;
        }
        final String crashText = CrashHandler.readPendingCrash(activity);
        if (crashText.trim().isEmpty()) {
            CrashHandler.clearPendingCrash(activity);
            return;
        }

        final Dialog dialog = createBaseEinkDialog(activity, registry);
        final DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        final float density = dm.density;
        final int targetW = (int) (dm.widthPixels * 0.90f);

        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (14 * density);
        root.setPadding(pad, pad, pad, pad);

        root.addView(createDialogHeader(dialog, null, null, "Ошибка в прошлом запуске", density));
        root.addView(createDivider(activity, density));

        TextView tvLead = new TextView(activity);
        tvLead.setText("В прошлый раз программа закрылась с ошибкой. Отправить разработчику анонимный отчёт?");
        tvLead.setTextSize(13.5f);
        tvLead.setTextColor(Color.BLACK);
        tvLead.setLineSpacing(0f, 1.2f);
        LinearLayout.LayoutParams leadLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        leadLp.setMargins(0, (int) (8 * density), 0, (int) (8 * density));
        root.addView(tvLead, leadLp);

        String verName = AppUpdateManager.getInstance().getCurrentVersionName(activity);
        String headerLine = DiagSanitizer.sanitize(Build.MANUFACTURER + " " + Build.MODEL
                + " · Android " + Build.VERSION.RELEASE + " · Lite v" + verName);
        String exLine = DiagSanitizer.extractFirstExceptionLine(crashText);

        TextView tvCrashBox = new TextView(activity);
        tvCrashBox.setText(headerLine + "\n" + exLine);
        tvCrashBox.setTextSize(11.5f);
        tvCrashBox.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvCrashBox.setTextColor(Color.BLACK);
        tvCrashBox.setBackground(makeBoxDrawable(
                Color.WHITE, Color.BLACK, Math.max(2, Math.round(1.5f * density)), 0));
        tvCrashBox.setPadding((int) (8 * density), (int) (7 * density), (int) (8 * density), (int) (7 * density));
        root.addView(tvCrashBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView tvNote = new TextView(activity);
        tvNote.setText("Без логина Яндекса и списка ваших книг.");
        tvNote.setTextSize(12.5f);
        tvNote.setTextColor(Color.BLACK);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteLp.setMargins(0, (int) (6 * density), 0, (int) (10 * density));
        root.addView(tvNote, noteLp);

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        final Button btnSkip = new Button(activity);
        btnSkip.setText("Не отправлять");
        btnSkip.setTextSize(12);
        btnSkip.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnSkip, false);
        btnSkip.setMinHeight((int) (38 * density));
        btnSkip.setSingleLine(false);
        btnSkip.setMaxLines(2);
        LinearLayout.LayoutParams lpSkip = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        lpSkip.setMargins(0, 0, (int) (4 * density), 0);
        btnSkip.setLayoutParams(lpSkip);
        btnSkip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                CrashHandler.clearPendingCrash(activity);
                dialog.dismiss();
            }
        });
        btnRow.addView(btnSkip);

        final Button btnSendCrash = new Button(activity);
        btnSendCrash.setText("Отправить");
        btnSendCrash.setTextSize(12);
        btnSendCrash.setTypeface(null, Typeface.BOLD);
        btnSendCrash.setTextColor(Color.WHITE);
        btnSendCrash.setBackground(makeBoxDrawable(
                Color.BLACK, Color.BLACK, Math.max(2, Math.round(2 * density)), Math.round(2 * density)));
        btnSendCrash.setMinHeight((int) (38 * density));
        btnSendCrash.setSingleLine(false);
        btnSendCrash.setMaxLines(2);
        LinearLayout.LayoutParams lpSend = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        lpSend.setMargins((int) (4 * density), 0, 0, 0);
        btnSendCrash.setLayoutParams(lpSend);
        btnSendCrash.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                btnSendCrash.setEnabled(false);
                btnSkip.setEnabled(false);
                btnSendCrash.setText("Сбор и отправка...");

                com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
                    @Override
                    public void run() {
                        final BugReportPayload payload = BugReportPayload.collect(
                                activity.getApplicationContext(), "Вылет / зависание", "");
                        activity.runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (!isActivityAlive(activity) || !dialog.isShowing()) return;
                                btnSendCrash.setText("Отправка...");
                                BugReportClient.sendReportAsync(activity, payload, new BugReportClient.SendCallback() {
                                    @Override
                                    public void onSuccess(String reportId) {
                                        CrashHandler.clearPendingCrash(activity);
                                        if (!isActivityAlive(activity)) return;
                                        com.onyx.yandexbooks.core.util.IoQuietly.dismiss(dialog);
                                        EinkNotice.show(activity, "Спасибо, отчёт отправлен",
                                                "Анонимный отчёт о сбое " + reportId + " доставлен разработчику.\nЛичные данные не передавались.");
                                    }

                                    @Override
                                    public void onError(String message) {
                                        if (!isActivityAlive(activity) || !dialog.isShowing()) return;
                                        btnSendCrash.setEnabled(true);
                                        btnSkip.setEnabled(true);
                                        btnSendCrash.setText("Отправить");

                                        EinkNotice.showConfirm(
                                                activity,
                                                "Не удалось отправить",
                                                message + "\n\nСохранить отчёт в файл или оставить до следующего запуска?",
                                                "В файл",
                                                "Позже",
                                                new Runnable() {
                                                    @Override
                                                    public void run() {
                                                        File saved = BugReportClient.saveReportToFile(activity, payload);
                                                        if (saved != null) {
                                                            CrashHandler.clearPendingCrash(activity);
                                                            com.onyx.yandexbooks.core.util.IoQuietly.dismiss(dialog);
                                                            EinkNotice.show(activity, "Отчёт сохранён",
                                                                    "Анонимный отчёт " + payload.reportId + " сохранён:\n" + saved.getAbsolutePath());
                                                        } else {
                                                            EinkNotice.show(activity, "Ошибка записи",
                                                                    "Не удалось записать файл отчёта в память устройства.");
                                                        }
                                                    }
                                                },
                                                null
                                        );
                                    }
                                });
                            }
                        });
                    }
                });
            }
        });
        btnRow.addView(btnSendCrash);
        root.addView(btnRow);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);

        dialog.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        installDialogKeyAndRefresh(activity, dialog, registry, root, null);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private static void openUserGuideEpub(Activity activity) {
        if (!isActivityAlive(activity) || !canOpenDialogNow()) return;
        File epubFile = extractAssetEpubToReaderCache(activity);
        if (epubFile == null || !epubFile.exists() || epubFile.length() == 0L) {
            showGuideOpenFallbackNotice(activity);
            return;
        }
        String verName = AppUpdateManager.getInstance().getCurrentVersionName(activity);
        Intent intent = new Intent(activity, ReaderActivity.class);
        intent.putExtra("book_uuid", ReaderActivity.LOCAL_USER_GUIDE_UUID);
        intent.putExtra("book_title", "Руководство читателя Lite v" + verName);
        intent.putExtra(ReaderActivity.EXTRA_LOCAL_ONLY_BOOK, true);
        try {
            activity.startActivity(intent);
        } catch (Throwable t) {
            showGuideOpenFallbackNotice(activity);
        }
    }

    private static void showGuideOpenFallbackNotice(Activity activity) {
        EinkNotice.show(
                activity,
                "Руководство читателя (EPUB)",
                "Не удалось подготовить встроенный EPUB-файл руководства.\n\n"
                        + "Руководство (EPUB и PDF) доступно на странице GitHub (QR-код «Отзывы и GitHub»):\n"
                        + URL_USER_GUIDE_GITHUB
        );
    }

    private static File extractAssetEpubToReaderCache(Activity activity) {
        InputStream in = null;
        FileOutputStream out = null;
        try {
            in = activity.getAssets().open(ASSET_USER_GUIDE);
            ByteArrayOutputStream baos = new ByteArrayOutputStream(49152);
            byte[] buf = new byte[16384];
            int len;
            while ((len = in.read(buf)) != -1) {
                baos.write(buf, 0, len);
            }
            byte[] data = baos.toByteArray();
            if (data.length == 0) return null;

            CRC32 crc = new CRC32();
            crc.update(data);
            String sig = crc.getValue() + ":" + data.length;

            CacheManager cm = new CacheManager(activity, null);
            File epubFile = cm.getEpubFile(ReaderActivity.LOCAL_USER_GUIDE_UUID);
            File guideDir = epubFile.getParentFile();
            if (guideDir != null && !guideDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                guideDir.mkdirs();
            }

            File sigFile = (guideDir != null) ? new File(guideDir, GUIDE_CRC_FILE) : null;
            String savedSig = readShortTextFile(sigFile);
            if (epubFile.exists() && epubFile.length() == data.length && sig.equals(savedSig)) {
                return epubFile;
            }

            // При обновлении версии руководства очищаем старые распарсенные главы и кеш оглавления
            if (guideDir != null && guideDir.isDirectory()) {
                File[] oldFiles = guideDir.listFiles();
                if (oldFiles != null) {
                    for (File f : oldFiles) {
                        String n = f.getName();
                        if ((n.startsWith("ch_") && n.endsWith(".txt"))
                                || "toc.json".equals(n)
                                || "footnotes.json".equals(n)
                                || "page_counts.json".equals(n)
                                || "format_version.txt".equals(n)) {
                            //noinspection ResultOfMethodCallIgnored
                            f.delete();
                        }
                    }
                }
            }

            out = new FileOutputStream(epubFile, false);
            out.write(data);
            out.flush();
            writeShortTextFile(sigFile, sig);
            return epubFile;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (in != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(in);
            }
            if (out != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(out);
            }
        }
    }

    private static String readShortTextFile(File f) {
        if (f == null || !f.exists() || f.length() == 0L || f.length() > 1024L) return "";
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(f);
            byte[] buf = new byte[(int) f.length()];
            int n = fis.read(buf);
            return (n > 0) ? new String(buf, 0, n, "UTF-8").trim() : "";
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (fis != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(fis);
            }
        }
    }

    private static void writeShortTextFile(File f, String content) {
        if (f == null || content == null) return;
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(f, false);
            fos.write(content.getBytes("UTF-8"));
            fos.flush();
        } catch (Throwable ignored) {
        } finally {
            if (fos != null) {
                com.onyx.yandexbooks.core.util.IoQuietly.close(fos);
            }
        }
    }
}
