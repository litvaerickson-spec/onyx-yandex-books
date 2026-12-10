package com.onyx.yandexbooks.core.api.models;

import org.jspecify.annotations.Nullable;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * Модель данных книги.
 */
public class Book implements Serializable {
    private static final long serialVersionUID = 1L;
    private @Nullable String uuid;
    private @Nullable String title;
    private @Nullable String author;
    private @Nullable String coverUrl;
    private @Nullable String localCoverPath;
    private double percent;
    private int totalChapters;
    private int currentChapterIndex;
    private int currentParagraphIndex;
    private @Nullable String shelfType; // reading, to_read, done
    private boolean isDownloaded;
    private long lastReadTimestamp;
    private @Nullable String libraryCardId;
    private @Nullable String fileUrl;
    private boolean isUserBook;

    public Book() {
    }

    public Book(@Nullable String uuid, @Nullable String title, @Nullable String author, @Nullable String coverUrl) {
        this.uuid = uuid;
        this.title = title;
        this.author = author;
        this.coverUrl = coverUrl;
        this.percent = 0.0;
        this.isDownloaded = false;
        this.lastReadTimestamp = System.currentTimeMillis();
    }

    public @Nullable String getUuid() { return uuid; }
    public void setUuid(@Nullable String uuid) { this.uuid = uuid; }

    public @Nullable String getTitle() { return title; }
    public void setTitle(@Nullable String title) { this.title = title; }

    public @Nullable String getAuthor() { return author; }
    public void setAuthor(@Nullable String author) { this.author = author; }

    public @Nullable String getCoverUrl() { return coverUrl; }
    public void setCoverUrl(@Nullable String coverUrl) { this.coverUrl = coverUrl; }

    public @Nullable String getLocalCoverPath() { return localCoverPath; }
    public void setLocalCoverPath(@Nullable String localCoverPath) { this.localCoverPath = localCoverPath; }

    public double getPercent() { return percent; }
    public void setPercent(double percent) { this.percent = percent; }

    public int getTotalChapters() { return totalChapters; }
    public void setTotalChapters(int totalChapters) { this.totalChapters = totalChapters; }

    public int getCurrentChapterIndex() { return currentChapterIndex; }
    public void setCurrentChapterIndex(int currentChapterIndex) { this.currentChapterIndex = currentChapterIndex; }

    public int getCurrentParagraphIndex() { return currentParagraphIndex; }
    public void setCurrentParagraphIndex(int currentParagraphIndex) { this.currentParagraphIndex = currentParagraphIndex; }

    public @Nullable String getShelfType() { return shelfType; }
    public void setShelfType(@Nullable String shelfType) { this.shelfType = shelfType; }

    public boolean isDownloaded() { return isDownloaded; }
    public void setDownloaded(boolean downloaded) { isDownloaded = downloaded; }

    private @Nullable String annotation;

    public @Nullable String getAnnotation() { return annotation; }
    public void setAnnotation(@Nullable String annotation) { this.annotation = annotation; }

    public long getLastReadTimestamp() { return lastReadTimestamp; }
    public void setLastReadTimestamp(long lastReadTimestamp) { this.lastReadTimestamp = lastReadTimestamp; }

    public @Nullable String getLibraryCardId() { return libraryCardId; }
    public void setLibraryCardId(@Nullable String libraryCardId) { this.libraryCardId = libraryCardId; }

    private @Nullable String documentUuid;
    private @Nullable String cfi;
    private @Nullable String linkedAudioUuid;
    private double audioPercent;
    private long audioUpdatedAt;

    public @Nullable String getDocumentUuid() { return documentUuid; }
    public void setDocumentUuid(@Nullable String documentUuid) { this.documentUuid = documentUuid; }

    public @Nullable String getCfi() { return cfi; }
    public void setCfi(@Nullable String cfi) { this.cfi = cfi; }

    public @Nullable String getLinkedAudioUuid() { return linkedAudioUuid; }
    public void setLinkedAudioUuid(@Nullable String linkedAudioUuid) { this.linkedAudioUuid = linkedAudioUuid; }

    public double getAudioPercent() { return audioPercent; }
    public void setAudioPercent(double audioPercent) { this.audioPercent = audioPercent; }

    public long getAudioUpdatedAt() { return audioUpdatedAt; }
    public void setAudioUpdatedAt(long audioUpdatedAt) { this.audioUpdatedAt = audioUpdatedAt; }

    public @Nullable String getFileUrl() { return fileUrl; }
    public void setFileUrl(@Nullable String fileUrl) { this.fileUrl = fileUrl; }

    public boolean isUserBook() { return isUserBook; }
    public void setUserBook(boolean userBook) { isUserBook = userBook; }

    private @Nullable String seriesUuid;
    private @Nullable String seriesTitle;
    private int seriesOrder;
    private @Nullable String seriesOrderLabel;
    private int seriesTotal;
    private @Nullable String authorUuids;
    private @Nullable String entryType; // "book" (по умолчанию), "series", "person"
    private long changesCount;
    private String localStatus = "updated"; // "updated" | "pending"
    private long updatedAtMs;
    private long addedAtMs;
    private boolean manuallyRemovedDownload;
    private boolean removed;

    public @Nullable String getSeriesUuid() { return seriesUuid; }
    public void setSeriesUuid(@Nullable String seriesUuid) { this.seriesUuid = seriesUuid; }

    public @Nullable String getSeriesTitle() { return seriesTitle; }
    public void setSeriesTitle(@Nullable String seriesTitle) { this.seriesTitle = seriesTitle; }

    public int getSeriesOrder() { return seriesOrder; }
    public void setSeriesOrder(int seriesOrder) { this.seriesOrder = seriesOrder; }

    public @Nullable String getSeriesOrderLabel() { return seriesOrderLabel; }
    public void setSeriesOrderLabel(@Nullable String seriesOrderLabel) { this.seriesOrderLabel = seriesOrderLabel; }

    public int getSeriesTotal() { return seriesTotal; }
    public void setSeriesTotal(int seriesTotal) { this.seriesTotal = seriesTotal; }

    public @Nullable String getAuthorUuids() { return authorUuids; }
    public void setAuthorUuids(@Nullable String authorUuids) { this.authorUuids = authorUuids; }

    public @Nullable String getEntryType() { return entryType; }
    public void setEntryType(@Nullable String entryType) { this.entryType = entryType; }

    public long getChangesCount() { return changesCount; }
    public void setChangesCount(long changesCount) { this.changesCount = changesCount; }

    public String getLocalStatus() { return localStatus != null ? localStatus : "updated"; }
    public void setLocalStatus(String localStatus) { this.localStatus = (localStatus != null && !localStatus.isEmpty()) ? localStatus : "updated"; }

    public long getUpdatedAtMs() { return updatedAtMs; }
    public void setUpdatedAtMs(long updatedAtMs) { this.updatedAtMs = updatedAtMs; }

    public long getAddedAtMs() { return addedAtMs; }
    public void setAddedAtMs(long addedAtMs) { this.addedAtMs = addedAtMs; }

    public boolean isManuallyRemovedDownload() { return manuallyRemovedDownload; }
    public void setManuallyRemovedDownload(boolean manuallyRemovedDownload) { this.manuallyRemovedDownload = manuallyRemovedDownload; }

    public boolean isRemoved() { return removed; }
    public void setRemoved(boolean removed) { this.removed = removed; }

    public boolean isSeriesEntry() { return "series".equals(entryType); }
    public boolean isPersonEntry() { return "person".equals(entryType); }
}
