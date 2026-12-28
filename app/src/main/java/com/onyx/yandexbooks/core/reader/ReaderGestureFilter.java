package com.onyx.yandexbooks.core.reader;

import org.jspecify.annotations.NullMarked;

/**
 * Чистые геометрические фильтры жестов экрана чтения:
 * - отсечение смахивания системной шторки с верхней кромки;
 * - определение горизонтального перелистывания;
 * - строгий допуск короткого тапа (защита от случайных свайпов).
 */
@NullMarked
public final class ReaderGestureFilter {

    private ReaderGestureFilter() {}

    public static boolean isTopSystemShadeSwipe(
            float downX,
            float downY,
            float curX,
            float curY,
            float topEdgeGuardPx,
            float pullDownThresholdPx) {
        if (topEdgeGuardPx <= 0f || downY > topEdgeGuardPx) {
            return false;
        }
        float dy = curY - downY;
        float absDx = Math.abs(curX - downX);
        return dy >= pullDownThresholdPx && dy > absDx;
    }

    public static boolean isHorizontalPageSwipe(float deltaX, float deltaY, float minSwipePx) {
        return Math.abs(deltaX) >= minSwipePx && Math.abs(deltaX) > Math.abs(deltaY) * 1.2f;
    }

    public static boolean isTapWithinSlop(float deltaX, float deltaY, float tapSlopPx) {
        return Math.abs(deltaX) <= tapSlopPx && Math.abs(deltaY) <= tapSlopPx;
    }
}
