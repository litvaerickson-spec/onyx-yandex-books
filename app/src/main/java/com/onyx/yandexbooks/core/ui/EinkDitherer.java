package com.onyx.yandexbooks.core.ui;

import android.graphics.Bitmap;

/**
 * Алгоритм дизеринга Флойда — Стейнберга для 16-градационных E-Ink экранов (Carta / Pearl).
 * Устраняет грубые цветовые «ступеньки» (бандинг) на обложках и иллюстрациях без лишних
 * аллокаций памяти на старом Dalvik VM (Android 4.2–4.4).
 */
public final class EinkDitherer {

    private static final long MAX_PIXELS = 1_500_000L;
    private static final long HEAVY_GATE_THRESHOLD_PIXELS = 200_000L;
    private static final java.util.concurrent.Semaphore HEAVY_DITHER_SEMAPHORE =
            new java.util.concurrent.Semaphore(2, true);

    private EinkDitherer() {}

    /**
     * Применяет диффузию ошибки Флойда — Стейнберга с квантованием в 16 уровней серого (0..255 с шагом 17).
     * Использует построчный буфер O(width), чтобы минимизировать пик памяти на старом Dalvik VM (512 МБ RAM).
     */
    public static Bitmap applyFloydSteinbergDither(Bitmap source) {
        if (source == null || source.isRecycled()) {
            return source;
        }
        int width = source.getWidth();
        int height = source.getHeight();
        if (width <= 1 || height <= 1) {
            return source;
        }
        long totalPixels = (long) width * (long) height;
        if (totalPixels > MAX_PIXELS) {
            return source;
        }

        boolean acquiredPermit = false;
        try {
            if (totalPixels > HEAVY_GATE_THRESHOLD_PIXELS) {
                HEAVY_DITHER_SEMAPHORE.acquire();
                acquiredPermit = true;
            }
            Bitmap.Config outConfig = source.hasAlpha() ? Bitmap.Config.ARGB_8888 : Bitmap.Config.RGB_565;
            Bitmap outBitmap = Bitmap.createBitmap(width, height, outConfig);
            int[] rowPixels = new int[width];
            int[] curLuma = new int[width];
            int[] nextLuma = new int[width];

            source.getPixels(rowPixels, 0, width, 0, 0, width, 1);
            fillLumaRow(rowPixels, curLuma, width);

            for (int y = 0; y < height; y++) {
                if (y + 1 < height) {
                    source.getPixels(rowPixels, 0, width, 0, y + 1, width, 1);
                    fillLumaRow(rowPixels, nextLuma, width);
                    source.getPixels(rowPixels, 0, width, 0, y, width, 1);
                }

                for (int x = 0; x < width; x++) {
                    int oldVal = curLuma[x];
                    if (oldVal < 0) oldVal = 0;
                    else if (oldVal > 255) oldVal = 255;

                    int level = (oldVal + 8) / 17;
                    if (level < 0) level = 0;
                    else if (level > 15) level = 15;
                    int newVal = level * 17;

                    int alpha = rowPixels[x] & 0xFF000000;
                    rowPixels[x] = alpha | (newVal << 16) | (newVal << 8) | newVal;

                    int err = oldVal - newVal;
                    if (err == 0) continue;

                    if (x + 1 < width) {
                        curLuma[x + 1] += (err * 7) >> 4;
                    }
                    if (y + 1 < height) {
                        if (x > 0) {
                            nextLuma[x - 1] += (err * 3) >> 4;
                        }
                        nextLuma[x] += (err * 5) >> 4;
                        if (x + 1 < width) {
                            nextLuma[x + 1] += err >> 4;
                        }
                    }
                }
                outBitmap.setPixels(rowPixels, 0, width, 0, y, width, 1);
                int[] swap = curLuma;
                curLuma = nextLuma;
                nextLuma = swap;
            }
            return outBitmap;
        } catch (Throwable ignored) {
            return source;
        } finally {
            if (acquiredPermit) {
                HEAVY_DITHER_SEMAPHORE.release();
            }
        }
    }

    private static void fillLumaRow(int[] rowPixels, int[] lumaRow, int width) {
        for (int i = 0; i < width; i++) {
            int c = rowPixels[i];
            int r = (c >> 16) & 0xFF;
            int g = (c >> 8) & 0xFF;
            int b = c & 0xFF;
            lumaRow[i] = (77 * r + 150 * g + 29 * b) >> 8;
        }
    }
}
