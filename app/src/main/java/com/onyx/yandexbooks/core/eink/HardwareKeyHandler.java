package com.onyx.yandexbooks.core.eink;

import android.view.KeyEvent;

/**
 * Обработчик физических кнопок корпуса Onyx Boox (Darwin 1, 3, 5, 6, Livingstone, Poke, Page, Leaf, Palma и др.).
 * Перехватывает боковые клавиши листания, регулировки громкости и навигации.
 */
public class HardwareKeyHandler {

    public interface OnKeyActionListener {
        void onPageForward();
        void onPageBackward();
        void onLongPressRefresh();
    }

    private final OnKeyActionListener listener;
    private boolean longPressRefreshFired = false;
    private boolean inverted = false;

    public HardwareKeyHandler(OnKeyActionListener listener) {
        this.listener = listener;
    }

    public boolean isInverted() {
        return inverted;
    }

    public void setInverted(boolean inverted) {
        this.inverted = inverted;
    }

    private void dispatchForward() {
        if (inverted) {
            listener.onPageBackward();
        } else {
            listener.onPageForward();
        }
    }

    private void dispatchBackward() {
        if (inverted) {
            listener.onPageForward();
        } else {
            listener.onPageBackward();
        }
    }

    public boolean handleKeyDown(int keyCode, KeyEvent event) {
        if (listener == null) return false;

        if (event != null && event.getRepeatCount() == 0) {
            longPressRefreshFired = false;
        }

        // Долгое нажатие клавиши листания -> принудительное полное обновление E-Ink
        if (event != null && isPageKey(keyCode, event)
                && (event.isLongPress() || event.getRepeatCount() >= 3)) {
            if (!longPressRefreshFired) {
                longPressRefreshFired = true;
                listener.onLongPressRefresh();
            }
            return true;
        }

        // Подавление аппаратного автоповтора при удерживании кнопки (защита от пролистывания пачками на E-Ink)
        if (event != null && event.getRepeatCount() > 0) {
            return true;
        }

        switch (keyCode) {
            // Листание вперед (правая / нижняя боковая клавиша)
            case KeyEvent.KEYCODE_PAGE_DOWN: // 93
            case KeyEvent.KEYCODE_VOLUME_DOWN: // 25
            case KeyEvent.KEYCODE_DPAD_RIGHT: // 22
            case KeyEvent.KEYCODE_DPAD_DOWN: // 20
            case 167: // KEYCODE_CHANNEL_DOWN
            case 261: // KEYCODE_NAVIGATE_NEXT
                dispatchForward();
                return true;

            // Листание назад (левая / верхняя боковая клавиша)
            case KeyEvent.KEYCODE_PAGE_UP: // 92
            case KeyEvent.KEYCODE_VOLUME_UP: // 24
            case KeyEvent.KEYCODE_DPAD_LEFT: // 21
            case KeyEvent.KEYCODE_DPAD_UP: // 19
            case 166: // KEYCODE_CHANNEL_UP
            case 260: // KEYCODE_NAVIGATE_PREVIOUS
                dispatchBackward();
                return true;
        }

        // Безопасная проверка скан-кода только для немаппированных аппаратных клавиш (keyCode == 0 / vendor)
        if (event != null && (keyCode == KeyEvent.KEYCODE_UNKNOWN || keyCode <= 0 || keyCode > 280)) {
            int scanCode = 0;
            try {
                scanCode = event.getScanCode();
            } catch (Throwable ignored) {}
            if (scanCode == 93 || scanCode == 109) {
                dispatchForward();
                return true;
            } else if (scanCode == 92 || scanCode == 104) {
                dispatchBackward();
                return true;
            }
        }

        return false;
    }

    public boolean handleKeyUp(int keyCode, KeyEvent event) {
        longPressRefreshFired = false;
        return isPageKey(keyCode, event);
    }

    public static boolean isPageKey(int keyCode) {
        return isPageKey(keyCode, null);
    }

    public static boolean isPageKey(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN ||
               keyCode == KeyEvent.KEYCODE_PAGE_UP ||
               keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
               keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
               keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
               keyCode == KeyEvent.KEYCODE_DPAD_UP ||
               keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
               keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
               keyCode == 92 ||
               keyCode == 93 ||
               keyCode == 166 ||
               keyCode == 167 ||
               keyCode == 260 ||
               keyCode == 261) {
            return true;
        }
        if (event != null && (keyCode == KeyEvent.KEYCODE_UNKNOWN || keyCode <= 0 || keyCode > 280)) {
            int scanCode = 0;
            try {
                scanCode = event.getScanCode();
            } catch (Throwable ignored) {}
            return scanCode == 92 || scanCode == 93 || scanCode == 104 || scanCode == 109;
        }
        return false;
    }
}
