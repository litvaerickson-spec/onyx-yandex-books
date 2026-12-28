package com.onyx.yandexbooks.core.ui;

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
import android.widget.LinearLayout;
import android.widget.TextView;

import com.onyx.yandexbooks.R;
import com.onyx.yandexbooks.core.eink.EinkScrollView;
import com.onyx.yandexbooks.core.eink.EpdController;
import com.onyx.yandexbooks.core.eink.HardwareKeyHandler;

import java.util.ArrayList;
import java.util.List;

/**
 * Единое контрастное E-Ink окно выбора параметра из списка (вместо циклических кнопок).
 * Поддерживает маркеры ● / ○, аппаратные клавиши корпуса и мгновенное закрытие по выбору.
 */
public final class EinkOptionPickerDialog {

    public static final class OptionItem {
        public final String value;
        public final String title;
        public final String subtitle;

        public OptionItem(String value, String title, String subtitle) {
            this.value = value != null ? value : "";
            this.title = title != null ? title : "";
            this.subtitle = subtitle != null ? subtitle : "";
        }

        public OptionItem(String value, String title) {
            this(value, title, "");
        }
    }

    public interface OnOptionSelectedListener {
        void onOptionSelected(int index, OptionItem item);
    }

    public interface DialogHooks {
        void applyWindowFlags(Dialog dialog);
        void onDialogCreated(Dialog dialog);
        void onDialogDismissed(Dialog dialog);
    }

    private EinkOptionPickerDialog() {}

    public static void show(
            final Activity activity,
            final String title,
            final String hint,
            final List<OptionItem> items,
            final String selectedValue,
            final boolean invertSideButtons,
            final OnOptionSelectedListener listener,
            final DialogHooks hooks) {
        if (activity == null || activity.isFinishing() || items == null || items.isEmpty()) {
            return;
        }

        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (hooks != null) {
            hooks.applyWindowFlags(dialog);
        } else if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setWindowAnimations(0);
        }

        final float density = activity.getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        final int targetW = Math.min((int) (dm.widthPixels * 0.90), (int) (540 * density));
        final int maxH = (int) (dm.heightPixels * 0.82);

        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int padH = (int) (12 * density);
        int padV = (int) (10 * density);
        root.setPadding(padH, padV, padH, padV);

        TextView titleView = new TextView(activity);
        titleView.setText(title != null ? title : "Выбор");
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(0, 0, 0, (int) (2 * density));
        root.addView(titleView);

        if (hint != null && !hint.trim().isEmpty()) {
            TextView hintView = new TextView(activity);
            hintView.setText(hint);
            hintView.setTextSize(11.5f);
            hintView.setTextColor(Color.BLACK);
            hintView.setGravity(Gravity.CENTER);
            hintView.setPadding(0, 0, 0, (int) (4 * density));
            root.addView(hintView);
        }

        View topDivider = new View(activity);
        topDivider.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams tdl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density));
        tdl.setMargins(0, (int) (4 * density), 0, (int) (4 * density));
        root.addView(topDivider, tdl);

        final LinearLayout listLayout = new LinearLayout(activity);
        listLayout.setOrientation(LinearLayout.VERTICAL);

        final int[] focusedIdx = new int[]{0};
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).value.equalsIgnoreCase(selectedValue != null ? selectedValue : "")) {
                focusedIdx[0] = i;
                break;
            }
        }

        final List<LinearLayout> rowViews = new ArrayList<>(items.size());
        final List<TextView> bulletViews = new ArrayList<>(items.size());
        final List<TextView> titleViews = new ArrayList<>(items.size());
        final List<TextView> subtitleViews = new ArrayList<>(items.size());

        for (int i = 0; i < items.size(); i++) {
            final int index = i;
            final OptionItem item = items.get(i);
            final boolean isSelected = (i == focusedIdx[0]);

            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackgroundResource(isSelected ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
            int rPadH = (int) (10 * density);
            int rPadV = (int) (6 * density);
            row.setPadding(rPadH, rPadV, rPadH, rPadV);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.setMargins(0, (int) (2 * density), 0, (int) (2 * density));
            row.setLayoutParams(rlp);
            row.setMinimumHeight((int) (40 * density));

            TextView bullet = new TextView(activity);
            bullet.setText(isSelected ? "● " : "○ ");
            bullet.setTextSize(13.5f);
            bullet.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            bullet.setTextColor(isSelected ? Color.WHITE : Color.BLACK);
            row.addView(bullet);

            LinearLayout textCol = new LinearLayout(activity);
            textCol.setOrientation(LinearLayout.VERTICAL);
            textCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

            TextView tvTitle = new TextView(activity);
            tvTitle.setText(item.title);
            tvTitle.setTextSize(13.5f);
            tvTitle.setTypeface(null, Typeface.BOLD);
            tvTitle.setTextColor(isSelected ? Color.WHITE : Color.BLACK);
            tvTitle.setSingleLine(true);
            tvTitle.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(tvTitle);

            TextView tvSub = null;
            if (!item.subtitle.isEmpty()) {
                tvSub = new TextView(activity);
                tvSub.setText(item.subtitle);
                tvSub.setTextSize(11f);
                tvSub.setTextColor(isSelected ? Color.WHITE : Color.BLACK);
                tvSub.setMaxLines(2);
                tvSub.setPadding(0, (int) (1 * density), 0, 0);
                textCol.addView(tvSub);
            }
            row.addView(textCol);

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    if (listener != null) {
                        listener.onOptionSelected(index, item);
                    }
                }
            });

            rowViews.add(row);
            bulletViews.add(bullet);
            titleViews.add(tvTitle);
            subtitleViews.add(tvSub);
            listLayout.addView(row);
        }

        final EinkScrollView scroll = new EinkScrollView(activity);
        scroll.addView(listLayout);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        root.addView(scroll, slp);

        View bottomDivider = new View(activity);
        bottomDivider.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams bdl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density));
        bdl.setMargins(0, (int) (6 * density), 0, (int) (6 * density));
        root.addView(bottomDivider, bdl);

        Button btnClose = new Button(activity);
        btnClose.setText("Закрыть");
        btnClose.setTextSize(12.5f);
        btnClose.setTypeface(null, Typeface.BOLD);
        btnClose.setTextColor(Color.BLACK);
        btnClose.setBackgroundResource(R.drawable.btn_eink);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        root.addView(btnClose, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (36 * density)));

        UiScaleHelper.enhanceEinkContrast(root);
        root.measure(
                View.MeasureSpec.makeMeasureSpec(targetW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        final boolean needsScroll = root.getMeasuredHeight() > maxH;
        if (needsScroll) {
            scroll.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        }
        final int dialogH = needsScroll ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT;

        dialog.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setCanceledOnTouchOutside(true);

        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (HardwareKeyHandler.isPageKey(keyCode, event)
                        || keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (event != null && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        int count = items.size();
                        boolean isFwd = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN
                                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                                || keyCode == 93 || keyCode == 167 || keyCode == 261);
                        boolean isBack = (keyCode == KeyEvent.KEYCODE_PAGE_UP
                                || keyCode == KeyEvent.KEYCODE_VOLUME_UP
                                || keyCode == KeyEvent.KEYCODE_DPAD_UP
                                || keyCode == 92 || keyCode == 166 || keyCode == 260);
                        if (isFwd || isBack) {
                            boolean moveDown = invertSideButtons ? isBack : isFwd;
                            focusedIdx[0] = moveDown
                                    ? (focusedIdx[0] + 1) % count
                                    : (focusedIdx[0] - 1 + count) % count;
                            updateRowHighlights(rowViews, bulletViews, titleViews, subtitleViews, focusedIdx[0]);
                            scroll.scrollTo(0, Math.max(0, rowViews.get(focusedIdx[0]).getTop() - (int) (24 * density)));
                            EpdController.requestFullRefresh(activity, root);
                        } else if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                            rowViews.get(focusedIdx[0]).performClick();
                        }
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
                    dialog.getWindow().setLayout(targetW, dialogH);
                }
                EpdController.requestFullRefresh(activity, root);
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (hooks != null) {
                    hooks.onDialogDismissed(dialog);
                }
                EpdController.requestFullRefresh(activity, null);
            }
        });

        if (hooks != null) {
            hooks.onDialogCreated(dialog);
        }
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, dialogH);
        }
    }

    private static void updateRowHighlights(
            List<LinearLayout> rows,
            List<TextView> bullets,
            List<TextView> titles,
            List<TextView> subtitles,
            int focusedIdx) {
        for (int i = 0; i < rows.size(); i++) {
            boolean active = (i == focusedIdx);
            rows.get(i).setBackgroundResource(active ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
            bullets.get(i).setText(active ? "● " : "○ ");
            bullets.get(i).setTextColor(active ? Color.WHITE : Color.BLACK);
            titles.get(i).setTextColor(active ? Color.WHITE : Color.BLACK);
            TextView sub = subtitles.get(i);
            if (sub != null) {
                sub.setTextColor(active ? Color.WHITE : Color.BLACK);
            }
        }
    }
}
