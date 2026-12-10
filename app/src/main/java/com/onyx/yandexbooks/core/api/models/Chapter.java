package com.onyx.yandexbooks.core.api.models;

import org.jspecify.annotations.Nullable;

import java.io.Serializable;

/**
 * Модель отдельной главы книги.
 */
public class Chapter implements Serializable {
    private static final long serialVersionUID = 1L;
    private @Nullable String id;
    private @Nullable String bookUuid;
    private int chapterIndex;
    private @Nullable String title;
    private @Nullable String content; // Распарсенный текст или разметка
    private boolean isDownloaded;
    private int originalOpfSpineIndex = -1;
    private String opfItemId = "";
    private int charCount = 0;

    public Chapter() {}

    public Chapter(@Nullable String id, @Nullable String bookUuid, int chapterIndex, @Nullable String title) {
        this.id = id;
        this.bookUuid = bookUuid;
        this.chapterIndex = chapterIndex;
        this.title = title;
        this.isDownloaded = false;
    }

    public @Nullable String getId() { return id; }
    public void setId(@Nullable String id) { this.id = id; }

    public @Nullable String getBookUuid() { return bookUuid; }
    public void setBookUuid(@Nullable String bookUuid) { this.bookUuid = bookUuid; }

    public int getChapterIndex() { return chapterIndex; }
    public void setChapterIndex(int chapterIndex) { this.chapterIndex = chapterIndex; }

    public @Nullable String getTitle() { return title; }
    public void setTitle(@Nullable String title) { this.title = title; }

    public @Nullable String getContent() { return content; }
    public void setContent(@Nullable String content) { this.content = content; }

    public boolean isDownloaded() { return isDownloaded; }
    public void setDownloaded(boolean downloaded) { isDownloaded = downloaded; }

    public int getOriginalOpfSpineIndex() { return originalOpfSpineIndex; }
    public void setOriginalOpfSpineIndex(int originalOpfSpineIndex) { this.originalOpfSpineIndex = originalOpfSpineIndex; }

    public String getOpfItemId() { return opfItemId != null ? opfItemId : ""; }
    public void setOpfItemId(@Nullable String opfItemId) { this.opfItemId = opfItemId != null ? opfItemId : ""; }

    public int getCharCount() { return Math.max(0, charCount); }
    public void setCharCount(int charCount) { this.charCount = Math.max(0, charCount); }
}
