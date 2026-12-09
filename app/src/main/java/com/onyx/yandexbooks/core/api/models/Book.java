package com.onyx.yandexbooks.core.api.models;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * Модель данных книги.
 */
public class Book implements Serializable {
    private static final long serialVersionUID = 1L;
    private String uuid;
    private String title;
    private String author;
    private String coverUrl;
    private String localCoverPath;
    private double percent;
    private int totalChapters;
    private int currentChapterIndex;
    private int currentParagraphIndex;
    private String shelfType; // reading, to_read, done
    private boolean isDownloaded;
    private long lastReadTimestamp;
    private String libraryCardId;
    private String fileUrl;
    private boolean isUserBook;

    public Book() {
    }

    public Book(String uuid, String title, String author, String coverUrl) {
        this.uuid = uuid;
        this.title = title;
        this.author = author;
        this.coverUrl = coverUrl;
        this.percent = 0.0;
        this.isDownloaded = false;
        this.lastReadTimestamp = System.currentTimeMillis();
    }

    public String getUuid() { return uuid; }
    public void setUuid(String uuid) { this.uuid = uuid; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getAuthor() { return author; }
    public void setAuthor(String author) { this.author = author; }

    public String getCoverUrl() { return coverUrl; }
    public void setCoverUrl(String coverUrl) { this.coverUrl = coverUrl; }

    public String getLocalCoverPath() { return localCoverPath; }
    public void setLocalCoverPath(String localCoverPath) { this.localCoverPath = localCoverPath; }

    public double getPercent() { return percent; }
    public void setPercent(double percent) { this.percent = percent; }

    public int getTotalChapters() { return totalChapters; }
    public void setTotalChapters(int totalChapters) { this.totalChapters = totalChapters; }

    public int getCurrentChapterIndex() { return currentChapterIndex; }
    public void setCurrentChapterIndex(int currentChapterIndex) { this.currentChapterIndex = currentChapterIndex; }

    public int getCurrentParagraphIndex() { return currentParagraphIndex; }
    public void setCurrentParagraphIndex(int currentParagraphIndex) { this.currentParagraphIndex = currentParagraphIndex; }

    public String getShelfType() { return shelfType; }
    public void setShelfType(String shelfType) { this.shelfType = shelfType; }

    public boolean isDownloaded() { return isDownloaded; }
    public void setDownloaded(boolean downloaded) { isDownloaded = downloaded; }

    private String annotation;

    public String getAnnotation() { return annotation; }
    public void setAnnotation(String annotation) { this.annotation = annotation; }

    public long getLastReadTimestamp() { return lastReadTimestamp; }
    public void setLastReadTimestamp(long lastReadTimestamp) { this.lastReadTimestamp = lastReadTimestamp; }

    public String getLibraryCardId() { return libraryCardId; }
    public void setLibraryCardId(String libraryCardId) { this.libraryCardId = libraryCardId; }

    private String documentUuid;
    private String cfi;
    private String linkedAudioUuid;
    private double audioPercent;
    private long audioUpdatedAt;

    public String getDocumentUuid() { return documentUuid; }
    public void setDocumentUuid(String documentUuid) { this.documentUuid = documentUuid; }

    public String getCfi() { return cfi; }
    public void setCfi(String cfi) { this.cfi = cfi; }

    public String getLinkedAudioUuid() { return linkedAudioUuid; }
    public void setLinkedAudioUuid(String linkedAudioUuid) { this.linkedAudioUuid = linkedAudioUuid; }

    public double getAudioPercent() { return audioPercent; }
    public void setAudioPercent(double audioPercent) { this.audioPercent = audioPercent; }

    public long getAudioUpdatedAt() { return audioUpdatedAt; }
    public void setAudioUpdatedAt(long audioUpdatedAt) { this.audioUpdatedAt = audioUpdatedAt; }

    public String getFileUrl() { return fileUrl; }
    public void setFileUrl(String fileUrl) { this.fileUrl = fileUrl; }

    public boolean isUserBook() { return isUserBook; }
    public void setUserBook(boolean userBook) { isUserBook = userBook; }

    private String seriesUuid;
    private String seriesTitle;
    private int seriesOrder;
    private String seriesOrderLabel;
    private int seriesTotal;
    private String authorUuids;
    private String entryType; // "book" (по умолчанию), "series", "person"
    private long changesCount;
    private String localStatus = "updated"; // "updated" | "pending"
    private long updatedAtMs;
    private long addedAtMs;
    private boolean manuallyRemovedDownload;
    private boolean removed;

    public String getSeriesUuid() { return seriesUuid; }
    public void setSeriesUuid(String seriesUuid) { this.seriesUuid = seriesUuid; }

    public String getSeriesTitle() { return seriesTitle; }
    public void setSeriesTitle(String seriesTitle) { this.seriesTitle = seriesTitle; }

    public int getSeriesOrder() { return seriesOrder; }
    public void setSeriesOrder(int seriesOrder) { this.seriesOrder = seriesOrder; }

    public String getSeriesOrderLabel() { return seriesOrderLabel; }
    public void setSeriesOrderLabel(String seriesOrderLabel) { this.seriesOrderLabel = seriesOrderLabel; }

    public int getSeriesTotal() { return seriesTotal; }
    public void setSeriesTotal(int seriesTotal) { this.seriesTotal = seriesTotal; }

    public String getAuthorUuids() { return authorUuids; }
    public void setAuthorUuids(String authorUuids) { this.authorUuids = authorUuids; }

    public String getEntryType() { return entryType; }
    public void setEntryType(String entryType) { this.entryType = entryType; }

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
