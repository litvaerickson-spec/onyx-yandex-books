package com.onyx.yandexbooks.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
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
import android.view.Window;
import android.view.WindowManager;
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
import com.onyx.yandexbooks.core.ui.EinkNotice;
import com.onyx.yandexbooks.core.update.AppUpdateManager;
import com.onyx.yandexbooks.core.update.LocalFileProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.List;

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

    private static final String ASSET_USER_GUIDE = "user_guide.pdf";
    private static final String CACHE_PDF_NAME = "YandexBooksLite_UserGuide.pdf";

    private AboutSupportDialogs() {}

    public interface DialogRegistry {
        void onDialogCreated(Dialog dialog);
    }

    private static boolean isActivityAlive(Activity activity) {
        if (activity == null || activity.isFinishing()) return false;
        if (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed()) return false;
        return true;
    }

    private static Dialog createBaseEinkDialog(Activity activity, DialogRegistry registry) {
        Dialog dialog = new Dialog(activity);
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

    private static void installDialogKeyAndRefresh(final Activity activity, final Dialog dialog,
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
        if (!isActivityAlive(activity)) return;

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

        // 1. Верхний блок «О программе» + «Руководство читателя (PDF)»
        LinearLayout infoCard = new LinearLayout(activity);
        infoCard.setOrientation(LinearLayout.VERTICAL);
        infoCard.setBackgroundDrawable(makeBoxDrawable(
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

        Button btnOpenPdf = new Button(activity);
        btnOpenPdf.setText("Руководство читателя (PDF)");
        btnOpenPdf.setTextSize(13.5f);
        btnOpenPdf.setTypeface(null, Typeface.BOLD);
        btnOpenPdf.setTextColor(Color.BLACK);
        btnOpenPdf.setBackgroundResource(R.drawable.btn_eink);
        btnOpenPdf.setSingleLine(false);
        btnOpenPdf.setMaxLines(2);
        btnOpenPdf.setMinHeight((int) (38 * density));
        btnOpenPdf.setPadding((int) (8 * density), (int) (6 * density), (int) (8 * density), (int) (6 * density));
        btnOpenPdf.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openUserGuidePdf(activity);
            }
        });
        infoCard.addView(btnOpenPdf, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams infoCardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        infoCardLp.setMargins(0, 0, 0, (int) (8 * density));
        content.addView(infoCard, infoCardLp);

        // 2. Блок «Поделиться и поддержать»: QR слева + 3 полнотекстовые кнопки справа
        LinearLayout qrCard = new LinearLayout(activity);
        qrCard.setOrientation(LinearLayout.VERTICAL);
        qrCard.setBackgroundDrawable(makeBoxDrawable(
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
        qrImageView.setBackgroundDrawable(makeBoxDrawable(Color.WHITE, Color.BLACK, 1, 0));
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
        tvUrl.setBackgroundDrawable(makeBoxDrawable(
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
        btnClose.setTextColor(Color.BLACK);
        btnClose.setBackgroundResource(R.drawable.btn_eink);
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
        installDialogKeyAndRefresh(activity, dialog, root, scrollView);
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
        if (!isActivityAlive(activity)) return;

        final Dialog dialog = createBaseEinkDialog(activity, registry);
        final DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        final float density = dm.density;
        final int targetW = (int) (dm.widthPixels * 0.90f);
        final int targetH = Math.min((int) (dm.heightPixels * 0.90f), (int) (580 * density));

        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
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

        TextView tvCommentLabel = new TextView(activity);
        tvCommentLabel.setText("Комментарий (по желанию):");
        tvCommentLabel.setTextSize(12);
        tvCommentLabel.setTypeface(null, Typeface.BOLD);
        tvCommentLabel.setTextColor(Color.BLACK);
        tvCommentLabel.setPadding(0, (int) (4 * density), 0, (int) (4 * density));
        formContainer.addView(tvCommentLabel);

        final EditText commentInput = new EditText(activity);
        commentInput.setHint("Коротко: что делали перед ошибкой...");
        commentInput.setHintTextColor(Color.parseColor("#333333"));
        commentInput.setTextColor(Color.BLACK);
        commentInput.setTextSize(13);
        commentInput.setMinLines(2);
        commentInput.setMaxLines(4);
        commentInput.setGravity(Gravity.TOP | Gravity.LEFT);
        commentInput.setBackgroundDrawable(makeBoxDrawable(
                Color.WHITE, Color.BLACK, Math.max(2, Math.round(2 * density)), Math.round(2 * density)));
        commentInput.setPadding((int) (8 * density), (int) (6 * density), (int) (8 * density), (int) (6 * density));
        LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        editLp.setMargins(0, 0, 0, (int) (8 * density));
        formContainer.addView(commentInput, editLp);

        // Постоянный блок анонимности и предпросмотра тех-пакета
        BugReportPayload preview = BugReportPayload.collect(activity, categories[0], "");
        LinearLayout privacyBox = new LinearLayout(activity);
        privacyBox.setOrientation(LinearLayout.VERTICAL);
        privacyBox.setBackgroundDrawable(makeBoxDrawable(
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

        TextView tvSpecLine = new TextView(activity);
        tvSpecLine.setText(preview.previewLine1 + "\n" + preview.previewLine2);
        tvSpecLine.setTextSize(11.5f);
        tvSpecLine.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvSpecLine.setTextColor(Color.BLACK);
        tvSpecLine.setBackgroundDrawable(makeBoxDrawable(
                Color.WHITE, Color.BLACK, Math.max(2, Math.round(1.5f * density)), 0));
        tvSpecLine.setPadding((int) (6 * density), (int) (5 * density), (int) (6 * density), (int) (5 * density));
        privacyBox.addView(tvSpecLine, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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
        sentCard.setBackgroundDrawable(makeBoxDrawable(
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
        tvSentId.setBackgroundDrawable(makeBoxDrawable(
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
        btnCancel.setTextColor(Color.BLACK);
        btnCancel.setBackgroundResource(R.drawable.btn_eink);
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
        btnSend.setBackgroundDrawable(makeBoxDrawable(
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
        btnDoneClose.setTextColor(Color.BLACK);
        btnDoneClose.setBackgroundResource(R.drawable.btn_eink);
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
                btnSend.setText("Отправка...");

                String userComment = commentInput.getText() != null ? commentInput.getText().toString() : "";
                final BugReportPayload payload = BugReportPayload.collect(activity, selectedCategory[0], userComment);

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

        dialog.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        installDialogKeyAndRefresh(activity, dialog, root, scrollView);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, targetH);
        }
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
                b.setBackgroundDrawable(makeBoxDrawable(Color.BLACK, Color.BLACK, strokeActive, radius));
                b.setTextColor(Color.WHITE);
                b.setTypeface(null, Typeface.BOLD);
            } else {
                b.setBackgroundDrawable(makeBoxDrawable(Color.WHITE, Color.BLACK, strokeInactive, radius));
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
        tvCrashBox.setBackgroundDrawable(makeBoxDrawable(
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
        btnSkip.setTextColor(Color.BLACK);
        btnSkip.setBackgroundResource(R.drawable.btn_eink);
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
        btnSendCrash.setBackgroundDrawable(makeBoxDrawable(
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
                btnSendCrash.setText("Отправка...");

                final BugReportPayload payload = BugReportPayload.collect(activity, "Вылет / зависание", "");
                BugReportClient.sendReportAsync(activity, payload, new BugReportClient.SendCallback() {
                    @Override
                    public void onSuccess(String reportId) {
                        CrashHandler.clearPendingCrash(activity);
                        if (!isActivityAlive(activity)) return;
                        try { dialog.dismiss(); } catch (Throwable ignored) {}
                        EinkNotice.show(activity, "Спасибо, отчёт отправлен",
                                "Анонимный отчёт о сбое " + reportId + " доставлен разработчику.\nЛичные данные не передавались.");
                    }

                    @Override
                    public void onError(String message) {
                        if (!isActivityAlive(activity)) return;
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
                                        CrashHandler.clearPendingCrash(activity);
                                        try { dialog.dismiss(); } catch (Throwable ignored) {}
                                        if (saved != null) {
                                            EinkNotice.show(activity, "Отчёт сохранён",
                                                    "Анонимный отчёт " + payload.reportId + " сохранён:\n" + saved.getAbsolutePath());
                                        }
                                    }
                                },
                                null
                        );
                    }
                });
            }
        });
        btnRow.addView(btnSendCrash);
        root.addView(btnRow);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);

        dialog.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        installDialogKeyAndRefresh(activity, dialog, root, null);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private static void openUserGuidePdf(Activity activity) {
        if (!isActivityAlive(activity)) return;
        File pdfFile = extractAssetPdfToCache(activity);
        if (pdfFile == null || !pdfFile.exists() || pdfFile.length() == 0L) {
            showNoPdfViewerNotice(activity);
            return;
        }

        Uri contentUri = LocalFileProvider.getUriForFile(pdfFile);
        Intent viewIntent = new Intent(Intent.ACTION_VIEW);
        viewIntent.setDataAndType(contentUri, "application/pdf");
        viewIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);

        PackageManager pm = activity.getPackageManager();
        List<ResolveInfo> handlers = pm.queryIntentActivities(viewIntent, PackageManager.MATCH_DEFAULT_ONLY);
        if (handlers != null && !handlers.isEmpty()) {
            for (ResolveInfo ri : handlers) {
                if (ri != null && ri.activityInfo != null && ri.activityInfo.packageName != null) {
                    try {
                        activity.grantUriPermission(ri.activityInfo.packageName, contentUri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Throwable ignored) {}
                }
            }
            try {
                activity.startActivity(viewIntent);
                return;
            } catch (ActivityNotFoundException ignored) {
            } catch (Throwable ignored) {}
        }

        // Fallback на file:// для старых Android 4.2–4.4 просмотрщиков без поддержки content://
        if (Build.VERSION.SDK_INT < 24) {
            File extPdf = exportPdfForLegacyViewer(activity, pdfFile);
            if (extPdf != null && extPdf.exists()) {
                Intent legacyIntent = new Intent(Intent.ACTION_VIEW);
                legacyIntent.setDataAndType(Uri.fromFile(extPdf), "application/pdf");
                legacyIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                List<ResolveInfo> legacyHandlers = pm.queryIntentActivities(
                        legacyIntent, PackageManager.MATCH_DEFAULT_ONLY);
                if (legacyHandlers != null && !legacyHandlers.isEmpty()) {
                    try {
                        activity.startActivity(legacyIntent);
                        return;
                    } catch (Throwable ignored) {}
                }
            }
        }

        showNoPdfViewerNotice(activity);
    }

    private static void showNoPdfViewerNotice(Activity activity) {
        EinkNotice.show(
                activity,
                "Руководство читателя (PDF)",
                "На устройстве не найдено приложение для просмотра PDF.\n\n"
                        + "Руководство можно открыть в браузере или на странице GitHub (QR-код «Отзывы и GitHub»):\n"
                        + URL_USER_GUIDE_GITHUB
        );
    }

    private static File extractAssetPdfToCache(Activity activity) {
        File outFile = new File(activity.getCacheDir(), CACHE_PDF_NAME);
        InputStream in = null;
        FileOutputStream out = null;
        try {
            in = activity.getAssets().open(ASSET_USER_GUIDE);
            int expectedSize = -1;
            try {
                expectedSize = in.available();
            } catch (Throwable ignored) {}
            if (outFile.exists() && outFile.length() > 1024L && (expectedSize <= 0 || outFile.length() == expectedSize)) {
                return outFile;
            }
            out = new FileOutputStream(outFile, false);
            byte[] buf = new byte[16384];
            int len;
            while ((len = in.read(buf)) != -1) {
                out.write(buf, 0, len);
            }
            out.flush();
            //noinspection ResultOfMethodCallIgnored
            outFile.setReadable(true, false);
            return outFile;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) {}
            }
            if (out != null) {
                try { out.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static File exportPdfForLegacyViewer(Activity activity, File sourcePdf) {
        File[] dirs = new File[] {
                activity.getExternalCacheDir(),
                new File(Environment.getExternalStorageDirectory(), "Books/YandexBooks")
        };
        for (File d : dirs) {
            if (d == null) continue;
            java.io.FileInputStream fis = null;
            FileOutputStream fos = null;
            try {
                if (!d.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    d.mkdirs();
                }
                File dst = new File(d, CACHE_PDF_NAME);
                if (dst.exists() && dst.length() == sourcePdf.length()) {
                    return dst;
                }
                fis = new java.io.FileInputStream(sourcePdf);
                fos = new FileOutputStream(dst, false);
                byte[] buf = new byte[16384];
                int n;
                while ((n = fis.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                }
                fos.flush();
                //noinspection ResultOfMethodCallIgnored
                dst.setReadable(true, false);
                return dst;
            } catch (Throwable ignored) {
            } finally {
                if (fis != null) {
                    try { fis.close(); } catch (Throwable ignored) {}
                }
                if (fos != null) {
                    try { fos.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }
}
