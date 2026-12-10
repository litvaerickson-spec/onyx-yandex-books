package com.onyx.yandexbooks.core.reader;

import com.onyx.yandexbooks.core.sync.ProgressOutboxController;

import org.jspecify.annotations.Nullable;

/**
 * Чистый конечный автомат сессии чтения (без зависимостей от Android SDK).
 * Инкапсулирует:
 * - защиту от ложного сброса прочитанной книги при беглом просмотре (&lt; 120 с);
 * - решение об автопереходе карточки полки (to_read -> reading, каталог -> reading, done -> reading);
 * - порог простоя foreground-сверки (15 мин) и взвешенный расчёт процента по длине глав.
 */
public final class ReaderSessionFSM {

    public static final long FOREGROUND_RESUME_QUICK_SYNC_IDLE_MS = 900_000L; // 15 мин

    public enum CardTransitionAction {
        NONE,
        AUTO_ADD_TO_READING,
        MOVE_TO_IN_PROGRESS,
        REOPEN_FINISHED
    }

    private ReaderSessionFSM() {}

    public static boolean shouldQuickSyncOnResume(long elapsedNowMs, long lastBackgroundElapsedMs) {
        return lastBackgroundElapsedMs > 0L
                && elapsedNowMs > lastBackgroundElapsedMs
                && (elapsedNowMs - lastBackgroundElapsedMs) >= FOREGROUND_RESUME_QUICK_SYNC_IDLE_MS;
    }

    public static boolean isProtectedFinishedPreview(
            boolean isLocalOnlyBook,
            @Nullable String currentShelfType,
            double currentPercent,
            long cumulativeBookActiveMs) {
        if (isLocalOnlyBook) return false;
        if (currentPercent >= 99.0) return false;
        if (!"done".equalsIgnoreCase(currentShelfType)) return false;
        return cumulativeBookActiveMs < ProgressOutboxController.REOPEN_FINISHED_THRESHOLD_MS;
    }

    public static CardTransitionAction decideAutoCardTransition(
            boolean isLocalOnlyBook,
            boolean bookExistsInLibrary,
            @Nullable String currentShelfType,
            boolean userHasInteracted,
            double currentPercent,
            double sessionOpenPercent,
            long cumulativeBookActiveMs) {
        if (isLocalOnlyBook) {
            return CardTransitionAction.NONE;
        }
        if (!bookExistsInLibrary) {
            double progressDelta = Math.abs(currentPercent - sessionOpenPercent);
            if (currentPercent <= ProgressOutboxController.AUTO_ADD_MAX_PERCENT
                    && (cumulativeBookActiveMs > ProgressOutboxController.AUTO_ADD_ACTIVE_MS
                    || progressDelta > ProgressOutboxController.AUTO_ADD_PROGRESS_DELTA_PCT)) {
                return CardTransitionAction.AUTO_ADD_TO_READING;
            }
            return CardTransitionAction.NONE;
        }
        if ("to_read".equals(currentShelfType)) {
            return userHasInteracted ? CardTransitionAction.MOVE_TO_IN_PROGRESS : CardTransitionAction.NONE;
        }
        if ("done".equals(currentShelfType)
                && currentPercent < 99.5
                && cumulativeBookActiveMs >= ProgressOutboxController.REOPEN_FINISHED_THRESHOLD_MS) {
            return CardTransitionAction.REOPEN_FINISHED;
        }
        return CardTransitionAction.NONE;
    }

    public static double calculateStablePercent(
            int chapterIdx,
            int totalChapters,
            long @Nullable [] chapterLengths,
            long totalBookLength,
            int charOffsetInChapter,
            int chapterRawLen,
            int pageIdx,
            int pageCount,
            int globalPageIndex,
            int totalBookPages) {
        if (totalChapters > 0 && chapterIdx >= totalChapters - 1
                && pageCount > 0 && pageIdx >= pageCount - 1) {
            return 100.0;
        }
        if (totalBookLength > 0L && chapterLengths != null
                && chapterIdx >= 0 && chapterIdx < chapterLengths.length) {
            long preceding = 0L;
            for (int i = 0; i < chapterIdx; i++) {
                preceding += chapterLengths[i];
            }
            double chFrac;
            if (chapterRawLen > 0 && charOffsetInChapter > 0) {
                chFrac = Math.max(0.0, Math.min(1.0, (double) charOffsetInChapter / (double) chapterRawLen));
            } else if (pageCount > 0) {
                chFrac = Math.max(0.0, Math.min(1.0, (double) (pageIdx + 1) / (double) pageCount));
            } else {
                chFrac = 0.0;
            }
            double bytesPos = (double) preceding + chFrac * (double) chapterLengths[chapterIdx];
            double p = (bytesPos / (double) totalBookLength) * 100.0;
            return Math.min(100.0, Math.max(0.0, p));
        }
        if (totalBookPages <= 0) return 0.0;
        double p = ((double) globalPageIndex / (double) totalBookPages) * 100.0;
        return Math.min(100.0, Math.max(0.0, p));
    }

    public static double estimatePercentForChapter(
            int targetChapter,
            int totalChapters,
            long @Nullable [] chapterLengths,
            long totalBookLength) {
        if (totalChapters <= 0 || targetChapter <= 0) return 0.0;
        int clamped = Math.min(targetChapter, totalChapters - 1);
        if (chapterLengths != null && chapterLengths.length == totalChapters && totalBookLength > 0L) {
            long acc = 0L;
            for (int i = 0; i < clamped; i++) {
                acc += chapterLengths[i];
            }
            return Math.min(98.9, Math.max(0.1, ((double) acc * 100.0) / (double) totalBookLength));
        }
        return Math.min(98.9, Math.max(0.1, ((double) clamped * 100.0) / (double) totalChapters));
    }
}
