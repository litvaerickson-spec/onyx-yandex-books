package com.onyx.yandexbooks.core.ui;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.storage.AppSettings;

/**
 * Единая логика ориентации экрана (включая безопасный переворот на 180° без ухода в ландшафт)
 * и инверсии физических боковых кнопок при перевороте корпуса.
 */
public final class OrientationHelper {

    private static final String TAG = "OrientationHelper";

    private OrientationHelper() {}

    public static int resolveReaderActivityInfoOrientation(String mode, int sdkInt) {
        if (AppSettings.ORIENTATION_REVERSE_PORTRAIT.equalsIgnoreCase(mode)) {
            return ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT;
        }
        if (AppSettings.ORIENTATION_AUTO_PORTRAIT_180.equalsIgnoreCase(mode)) {
            return ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
        }
        if (AppSettings.ORIENTATION_SYSTEM.equalsIgnoreCase(mode)) {
            return sdkInt >= 18
                    ? ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                    : ActivityInfo.SCREEN_ORIENTATION_USER;
        }
        if (AppSettings.ORIENTATION_REVERSE_LANDSCAPE.equalsIgnoreCase(mode)) {
            return ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE;
        }
        if (AppSettings.ORIENTATION_LANDSCAPE.equalsIgnoreCase(mode)) {
            return ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
        }
        return ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
    }

    public static int resolveLibraryActivityInfoOrientation(String mode, int sdkInt) {
        if (AppSettings.ORIENTATION_REVERSE_PORTRAIT.equalsIgnoreCase(mode)) {
            return ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT;
        }
        if (AppSettings.ORIENTATION_AUTO_PORTRAIT_180.equalsIgnoreCase(mode)) {
            return ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
        }
        if (AppSettings.ORIENTATION_SYSTEM.equalsIgnoreCase(mode)) {
            return sdkInt >= 18
                    ? ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
                    : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
        }
        // Для обычного портрета и альбомных режимов чтения библиотека остаётся вертикальной
        return ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
    }

    public static boolean shouldInvertSideButtons(String sideButtonsMode, int displayRotation) {
        if (AppSettings.SIDE_BUTTONS_ALWAYS_INVERT.equalsIgnoreCase(sideButtonsMode)) {
            return true;
        }
        if (AppSettings.SIDE_BUTTONS_INVERT_180.equalsIgnoreCase(sideButtonsMode)) {
            return displayRotation == Surface.ROTATION_180;
        }
        return false;
    }

    public static String getOrientationLabel(String mode) {
        if (AppSettings.ORIENTATION_REVERSE_PORTRAIT.equalsIgnoreCase(mode)) {
            return "Обр. портрет 180°";
        }
        if (AppSettings.ORIENTATION_AUTO_PORTRAIT_180.equalsIgnoreCase(mode)) {
            return "Авто (0°↔180°)";
        }
        if (AppSettings.ORIENTATION_SYSTEM.equalsIgnoreCase(mode)) {
            return "Как в системе";
        }
        if (AppSettings.ORIENTATION_REVERSE_LANDSCAPE.equalsIgnoreCase(mode)) {
            return "Обр. ландшафт";
        }
        if (AppSettings.ORIENTATION_LANDSCAPE.equalsIgnoreCase(mode)) {
            return "Ландшафт";
        }
        return "Портрет";
    }

    public static String getSideButtonsLabel(String mode) {
        if (AppSettings.SIDE_BUTTONS_INVERT_180.equalsIgnoreCase(mode)) {
            return "Менять при 180°";
        }
        if (AppSettings.SIDE_BUTTONS_ALWAYS_INVERT.equalsIgnoreCase(mode)) {
            return "Всегда наоборот";
        }
        return "Стандарт";
    }

    public static void applyReaderOrientation(Activity activity, AppSettings settings) {
        if (activity == null || settings == null) return;
        applyOrientationSafe(activity,
                resolveReaderActivityInfoOrientation(settings.getReaderOrientation(), android.os.Build.VERSION.SDK_INT));
    }

    public static void applyLibraryOrientation(Activity activity, AppSettings settings) {
        if (activity == null || settings == null) return;
        applyOrientationSafe(activity,
                resolveLibraryActivityInfoOrientation(settings.getReaderOrientation(), android.os.Build.VERSION.SDK_INT));
    }

    private static void applyOrientationSafe(Activity activity, int targetOrientation) {
        try {
            if (activity.getRequestedOrientation() != targetOrientation) {
                activity.setRequestedOrientation(targetOrientation);
            }
        } catch (Throwable t) {
            DiagLogger.w(TAG, "setRequestedOrientation(" + targetOrientation + ") failed: " + t.getMessage());
        }
    }

    public static int getDisplayRotation(Activity activity) {
        if (activity == null) return Surface.ROTATION_0;
        try {
            WindowManager wm = activity.getWindowManager();
            if (wm == null) return Surface.ROTATION_0;
            Display d = wm.getDefaultDisplay();
            return d != null ? d.getRotation() : Surface.ROTATION_0;
        } catch (Throwable t) {
            DiagLogger.w(TAG, "getDisplayRotation failed: " + t.getMessage());
            return Surface.ROTATION_0;
        }
    }
}
