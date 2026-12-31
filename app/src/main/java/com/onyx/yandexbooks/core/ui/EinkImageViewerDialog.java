package com.onyx.yandexbooks.core.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;

import com.onyx.yandexbooks.R;
import com.onyx.yandexbooks.core.eink.EpdController;

/**
 * Полноэкранный E-Ink просмотрщик иллюстраций, схем и карт (без анимаций).
 * Поддерживает дискретный масштаб (1×, 1.5×, 2×), поворот на 90°, перетаскивание
 * при увеличении и строгое освобождение Bitmap (recycle) при закрытии.
 */
public final class EinkImageViewerDialog {

    private EinkImageViewerDialog() {}

    public static void show(final Activity activity, final Bitmap bitmap, final boolean isNightMode) {
        if (activity == null || activity.isFinishing() || bitmap == null || bitmap.isRecycled()) {
            return;
        }

        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window win = dialog.getWindow();
        if (win != null) {
            win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            win.setBackgroundDrawable(new ColorDrawable(isNightMode ? Color.BLACK : Color.WHITE));
            win.setWindowAnimations(0);
        }

        final float density = activity.getResources().getDisplayMetrics().density;
        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(isNightMode ? Color.BLACK : Color.WHITE);

        final ZoomRotateImageView imageView = new ZoomRotateImageView(activity, bitmap, isNightMode);
        root.addView(imageView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        View divider = new View(activity);
        divider.setBackgroundColor(isNightMode ? Color.WHITE : Color.BLACK);
        root.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(density))));

        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.WHITE);
        int pad = Math.round(6 * density);
        bar.setPadding(pad, pad, pad, pad);

        final Button btn1x = makeCtrlBtn(activity, "1×", density);
        final Button btn15x = makeCtrlBtn(activity, "1.5×", density);
        final Button btn2x = makeCtrlBtn(activity, "2×", density);
        final Button btnRot = makeCtrlBtn(activity, "Повернуть", density);
        final Button btnClose = makeCtrlBtn(activity, "Закрыть", density);

        final Runnable refreshZoomButtons = new Runnable() {
            @Override
            public void run() {
                float z = imageView.getZoom();
                UiScaleHelper.applyEinkButtonStyle(btn1x, Math.abs(z - 1.0f) < 0.05f);
                UiScaleHelper.applyEinkButtonStyle(btn15x, Math.abs(z - 1.5f) < 0.05f);
                UiScaleHelper.applyEinkButtonStyle(btn2x, Math.abs(z - 2.0f) < 0.05f);
            }
        };

        btn1x.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                imageView.setZoom(1.0f);
                refreshZoomButtons.run();
                EpdController.requestFullRefresh(activity, imageView);
            }
        });
        btn15x.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                imageView.setZoom(1.5f);
                refreshZoomButtons.run();
                EpdController.requestFullRefresh(activity, imageView);
            }
        });
        btn2x.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                imageView.setZoom(2.0f);
                refreshZoomButtons.run();
                EpdController.requestFullRefresh(activity, imageView);
            }
        });
        btnRot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                imageView.rotate90();
                EpdController.requestFullRefresh(activity, imageView);
            }
        });
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });

        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(0, Math.round(40 * density), 0.75f);
        bLp.setMargins(Math.round(2 * density), 0, Math.round(2 * density), 0);
        LinearLayout.LayoutParams wideLp = new LinearLayout.LayoutParams(0, Math.round(40 * density), 1.2f);
        wideLp.setMargins(Math.round(2 * density), 0, Math.round(2 * density), 0);

        bar.addView(btn1x, bLp);
        bar.addView(btn15x, bLp);
        bar.addView(btn2x, bLp);
        bar.addView(btnRot, wideLp);
        bar.addView(btnClose, wideLp);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        refreshZoomButtons.run();
        dialog.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        dialog.setCanceledOnTouchOutside(false);

        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                if (dialog.getWindow() != null) {
                    dialog.getWindow().setLayout(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT);
                }
                EpdController.requestFullRefresh(activity, root);
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                imageView.releaseBitmap();
                EpdController.requestFullRefresh(activity, null);
            }
        });

        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
        }
    }

    private static Button makeCtrlBtn(Activity activity, String label, float density) {
        Button b = new Button(activity);
        b.setText(label);
        b.setTextSize(11.5f);
        b.setTypeface(null, Typeface.BOLD);
        b.setTextColor(Color.BLACK);
        b.setSingleLine(true);
        b.setBackgroundResource(R.drawable.btn_eink);
        int p = Math.round(2 * density);
        b.setPadding(p, 0, p, 0);
        return b;
    }

    private static final class ZoomRotateImageView extends View {
        private Bitmap bitmap;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Matrix drawMatrix = new Matrix();
        private final boolean nightMode;
        private float zoom = 1.0f;
        private int rotationDeg = 0;
        private float panX = 0f;
        private float panY = 0f;
        private float lastX = 0f;
        private float lastY = 0f;

        ZoomRotateImageView(Activity ctx, Bitmap bmp, boolean nightMode) {
            super(ctx);
            this.bitmap = bmp;
            this.nightMode = nightMode;
            setLayerType(LAYER_TYPE_SOFTWARE, null);
        }

        float getZoom() {
            return zoom;
        }

        void setZoom(float z) {
            this.zoom = Math.max(1.0f, Math.min(2.5f, z));
            if (this.zoom <= 1.01f) {
                panX = 0f;
                panY = 0f;
            }
            clampPan();
            invalidate();
        }

        void rotate90() {
            rotationDeg = (rotationDeg + 90) % 360;
            panX = 0f;
            panY = 0f;
            invalidate();
        }

        void releaseBitmap() {
            Bitmap b = this.bitmap;
            this.bitmap = null;
            if (b != null && !b.isRecycled()) {
                b.recycle();
            }
        }

        private void clampPan() {
            if (bitmap == null || bitmap.isRecycled() || getWidth() <= 0 || getHeight() <= 0) return;
            float maxPanX = getWidth() * (zoom - 1.0f) * 0.65f;
            float maxPanY = getHeight() * (zoom - 1.0f) * 0.65f;
            if (panX < -maxPanX) panX = -maxPanX;
            if (panX > maxPanX) panX = maxPanX;
            if (panY < -maxPanY) panY = -maxPanY;
            if (panY > maxPanY) panY = maxPanY;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(nightMode ? Color.BLACK : Color.WHITE);
            if (bitmap == null || bitmap.isRecycled()) return;
            int vw = getWidth();
            int vh = getHeight();
            int bw = bitmap.getWidth();
            int bh = bitmap.getHeight();
            if (vw <= 0 || vh <= 0 || bw <= 0 || bh <= 0) return;

            boolean rotated = (rotationDeg == 90 || rotationDeg == 270);
            float effW = rotated ? bh : bw;
            float effH = rotated ? bw : bh;
            float baseScale = Math.min((vw - 12f) / effW, (vh - 12f) / effH);
            float totalScale = baseScale * zoom;

            drawMatrix.reset();
            drawMatrix.postTranslate(-bw / 2f, -bh / 2f);
            drawMatrix.postRotate(rotationDeg);
            drawMatrix.postScale(totalScale, totalScale);
            drawMatrix.postTranslate(vw / 2f + panX, vh / 2f + panY);
            canvas.drawBitmap(bitmap, drawMatrix, paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (zoom <= 1.01f) {
                return true;
            }
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    lastX = event.getX();
                    lastY = event.getY();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getX() - lastX;
                    float dy = event.getY() - lastY;
                    lastX = event.getX();
                    lastY = event.getY();
                    panX += dx;
                    panY += dy;
                    clampPan();
                    invalidate();
                    return true;
                default:
                    return true;
            }
        }
    }
}
