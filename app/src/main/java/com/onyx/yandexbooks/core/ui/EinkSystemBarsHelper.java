package com.onyx.yandexbooks.core.ui;

import android.app.Activity;
import android.graphics.Color;
import android.os.Build;
import android.view.View;
import android.view.Window;

import com.onyx.yandexbooks.core.diag.DiagLogger;

import java.lang.reflect.Method;

/**
 * Единая настройка цвета строки состояния (Status Bar) и контрастности системных иконок
 * для Android 5.0 – 14+ с безопасным пропуском на API 17–19 (Android 4.2–4.4).
 */
public final class EinkSystemBarsHelper {

    private static final String TAG = "EinkSystemBarsHelper";
    private static final int FLAG_TRANSLUCENT_STATUS = 0x04000000;
    private static final int FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS = 0x80000000;
    private static final int SYSTEM_UI_FLAG_LIGHT_STATUS_BAR = 0x00002000;
    private static final int APPEARANCE_LIGHT_STATUS_BARS = 0x00000008;

    private EinkSystemBarsHelper() {}

    @SuppressWarnings("deprecation")
    public static void applyStatusBarTheme(Activity activity, boolean isNightMode) {
        if (activity == null || Build.VERSION.SDK_INT < 21) {
            return;
        }
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        try {
            window.clearFlags(FLAG_TRANSLUCENT_STATUS);
            window.addFlags(FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);

            Method setStatusBarColor = Window.class.getMethod("setStatusBarColor", int.class);
            setStatusBarColor.invoke(window, isNightMode ? Color.BLACK : Color.WHITE);
        } catch (Throwable t) {
            DiagLogger.w(TAG, "setStatusBarColor failed: " + t.getMessage());
        }

        if (Build.VERSION.SDK_INT >= 23) {
            try {
                View decor = window.getDecorView();
                if (decor != null) {
                    int flags = decor.getSystemUiVisibility();
                    if (isNightMode) {
                        flags &= ~SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    } else {
                        flags |= SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    }
                    decor.setSystemUiVisibility(flags);
                }
            } catch (Throwable t) {
                DiagLogger.w(TAG, "SYSTEM_UI_FLAG_LIGHT_STATUS_BAR failed: " + t.getMessage());
            }
        }

        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Method getInsetsController = Window.class.getMethod("getInsetsController");
                Object controller = getInsetsController.invoke(window);
                if (controller != null) {
                    Method setAppearance = controller.getClass().getMethod(
                            "setSystemBarsAppearance", int.class, int.class);
                    setAppearance.invoke(controller,
                            isNightMode ? 0 : APPEARANCE_LIGHT_STATUS_BARS,
                            APPEARANCE_LIGHT_STATUS_BARS);
                }
            } catch (Throwable t) {
                DiagLogger.w(TAG, "WindowInsetsController appearance failed: " + t.getMessage());
            }
        }
    }
}
