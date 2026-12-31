package com.onyx.yandexbooks.core.api.models;

import org.jspecify.annotations.Nullable;

import java.io.Serializable;

/**
 * Модель выделенной цитаты и заметки к ней.
 */
public class Quote implements Serializable {
    private static final long serialVersionUID = 1L;
    public long id;
    public @Nullable String bookUuid;
    public @Nullable String quoteUuid;
    public int chapterIndex;
    public int startOffset;
    public int endOffset;
    public @Nullable String cfi;
    public @Nullable String text;
    public @Nullable String note;
    public long createdAt;
    public boolean synced;
    public double percent; // Процент позиции в книге (0.0..100.0) для совместимости с официальным приложением

    public Quote() {
    }
}
