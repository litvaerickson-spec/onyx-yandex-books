package com.onyx.yandexbooks.core.sync;

import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.api.models.ReadingProgress;

import java.util.List;

/**
 * Чисто Java-контракт хранилища для дельта-синхронизации, отложенных мутаций и прогресса.
 * Реализуется SQLite {@code DatabaseHelper} на устройстве и легковесной моделью в JVM-тестах.
 */
public interface SyncLibraryStore {

    Book getBookByUuid(String uuid);

    void saveProgress(ReadingProgress progress);

    ReadingProgress getProgress(String bookUuid);

    void enqueueOfflineProgress(ReadingProgress progress);

    void markProgressSynced(String bookUuid, long timestamp);

    void removeFromSyncQueue(String bookUuid);

    void updateBookCardId(String uuid, String cardId);

    void updateBookDocumentUuid(String uuid, String documentUuid);

    void deleteBookSafely(String uuid);

    boolean deleteBookIfStillRemoved(String uuid);

    boolean applyRemoteLibraryCardWithConflictRulesTracked(Book remoteBook, boolean isRemoved);

    void applyPushResponseWith3WayMerge(Book oldSnapshot, Book serverResponse);

    String getSyncMeta(String key, String defaultValue);

    void setSyncMeta(String key, String value);

    long getMaxLibraryChangesCount();

    void updateMaxLibraryChangesCount(long changesCount);

    void markBookLocalStatus(String bookUuid, String shelfType, String localStatus, long updatedAtMs);

    void clearPendingShelfMoveIfMatches(String uuid, String targetShelf);

    void markCloudResetSynced(String uuid);

    List<ReadingProgress> getUnsyncedProgressList();

    List<Book> getBooksNeedingCloudReset();

    List<Book> getPendingShelfMoves();

    List<String> pruneCatalogBooksAbsentFromSnapshot(java.util.Set<String> activeSnapshotUuids);

    boolean applyRemoteProgressV3(String bookUuid, String docUuid, String cfiStart, String cfiEnd,
                                  double progressRatioOrPercent, long remoteReadAtMs, String source,
                                  boolean inLibrary, boolean finished);
}
