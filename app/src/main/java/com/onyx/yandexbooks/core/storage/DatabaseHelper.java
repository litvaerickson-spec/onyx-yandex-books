package com.onyx.yandexbooks.core.storage;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.api.models.Chapter;
import com.onyx.yandexbooks.core.api.models.Quote;
import com.onyx.yandexbooks.core.api.models.ReadingProgress;
import com.onyx.yandexbooks.core.storage.dao.BookmarkQuoteDao;
import com.onyx.yandexbooks.core.storage.dao.DatabaseSchemaManager;

import java.util.ArrayList;
import java.util.List;

/**
 * База данных SQLite для хранения локальных полок, глав, аннотаций, прогресса и очереди офлайн-синхронизации.
 */
public class DatabaseHelper extends SQLiteOpenHelper implements com.onyx.yandexbooks.core.sync.SyncLibraryStore {

    private static final String DATABASE_NAME = "yandex_books_lite.db";
    private static final int DATABASE_VERSION = 13;

    public static class ReadingOutboxRow {
        public long id;
        public String bookUuid;
        public String documentUuid;
        public String cfiStart;
        public String cfiEnd;
        public long readAtMs;
        public String timezoneId;
        public long timespentMs;
        public String sessionId;
        public String consumptionType;
    }

    public static class BookProgressV3 {
        public String bookUuid;
        public String documentUuid;
        public String cfiStart;
        public String cfiEnd;
        public double progress;
        public long readAtMs;
        public String source;
    }

    public static class AuthorInfo {
        public String uuid;
        public String name;
        public String avatarUrl;
        public int worksCount;
        public String roles;
        public boolean muted;
        public long updatedAtMs;
    }

    private static DatabaseHelper instance;
    private final DatabaseSchemaManager schemaManager = new DatabaseSchemaManager();
    private final BookmarkQuoteDao bookmarkQuoteDao = new BookmarkQuoteDao(this);

    public static synchronized DatabaseHelper getInstance(Context context) {
        if (instance == null) {
            instance = new DatabaseHelper(context.getApplicationContext());
        }
        return instance;
    }

    private DatabaseHelper(Context context) {
        super(context, DATABASE_NAME, null, DATABASE_VERSION, new SafeDatabaseErrorHandler(context));
        try {
            setWriteAheadLoggingEnabled(true);
        } catch (Throwable walErr) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "WAL setup skipped: " + walErr.getMessage());
        }
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        if (db == null || db.isReadOnly()) return;
        DatabaseSchemaManager.applySafePragmas(db);
    }

    public synchronized boolean runQuickIntegrityCheck() {
        try {
            return schemaManager.runQuickIntegrityCheck(getReadableDatabase());
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.e("DatabaseHelper", "runQuickIntegrityCheck failed", t);
            return false;
        }
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        schemaManager.resetEnsuredFlags();
        createTables(db);
        ensureBookmarksTable(db);
        ensureSchemaMigration(db);
    }

    @Override
    public void onOpen(SQLiteDatabase db) {
        super.onOpen(db);
        if (db == null || db.isReadOnly()) return;
        createTables(db);
        ensureSchemaMigration(db);
    }

    public static final List<String> COLUMN_MIGRATIONS = DatabaseSchemaManager.COLUMN_MIGRATIONS;

    public static final String CHAPTERS_COMPOSITE_DDL = DatabaseSchemaManager.CHAPTERS_COMPOSITE_DDL;

    public void ensureSchemaMigration(SQLiteDatabase db) {
        schemaManager.ensureSchemaMigration(db);
    }

    private void createTables(SQLiteDatabase db) {
        schemaManager.createTables(db);
    }

    private void ensureBookmarksTable(SQLiteDatabase db) {
        BookmarkQuoteDao.ensureBookmarksTable(db);
    }

    private void ensurePendingShelfMovesTable(SQLiteDatabase db) {
        schemaManager.ensurePendingShelfMovesTable(db);
    }

    public synchronized void enqueuePendingShelfMove(String uuid, String cardId, String targetShelf) {
        if (uuid == null || uuid.isEmpty() || targetShelf == null || targetShelf.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensurePendingShelfMovesTable(db);
            ContentValues cv = new ContentValues();
            cv.put("uuid", uuid);
            cv.put("card_id", cardId != null ? cardId : "");
            cv.put("target_shelf", targetShelf);
            cv.put("updated_at", System.currentTimeMillis());
            db.insertWithOnConflict("pending_shelf_moves", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Exception e) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "enqueuePendingShelfMove failed: " + e.getMessage());
        }
    }

    public synchronized void clearPendingShelfMove(String uuid) {
        if (uuid == null || uuid.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensurePendingShelfMovesTable(db);
            db.delete("pending_shelf_moves", "uuid = ?", new String[]{uuid});
        } catch (Exception e) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "clearPendingShelfMove failed: " + e.getMessage());
        }
    }

    public synchronized void clearPendingShelfMoveIfMatches(String uuid, String targetShelf) {
        if (uuid == null || uuid.isEmpty() || targetShelf == null || targetShelf.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensurePendingShelfMovesTable(db);
            db.delete("pending_shelf_moves", "uuid = ? AND target_shelf = ?", new String[]{uuid, targetShelf});
        } catch (Exception e) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "clearPendingShelfMoveIfMatches failed: " + e.getMessage());
        }
    }

    private String getPendingShelfMoveInternal(SQLiteDatabase db, String uuid) {
        if (db == null || uuid == null || uuid.isEmpty()) return null;
        ensurePendingShelfMovesTable(db);
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT target_shelf FROM pending_shelf_moves WHERE uuid = ?", new String[]{uuid});
            if (c != null && c.moveToFirst()) {
                return c.getString(0);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return null;
    }

    public synchronized List<Book> getPendingShelfMoves() {
        List<Book> result = new ArrayList<>();
        Cursor c = null;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensurePendingShelfMovesTable(db);
            c = db.rawQuery(
                    "SELECT p.uuid, COALESCE(NULLIF(p.card_id, ''), b.card_id), p.target_shelf " +
                            "FROM pending_shelf_moves p LEFT JOIN books b ON p.uuid = b.uuid " +
                            "ORDER BY p.updated_at ASC",
                    null
            );
            if (c != null) {
                while (c.moveToNext()) {
                    Book b = new Book();
                    b.setUuid(c.getString(0));
                    String cid = c.getString(1);
                    if (cid != null && !cid.isEmpty()) b.setLibraryCardId(cid);
                    b.setShelfType(c.getString(2));
                    result.add(b);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return result;
    }

    private void ensureHiddenBooksTable(SQLiteDatabase db) {
        schemaManager.ensureHiddenBooksTable(db);
    }

    private void ensureBookResetOverridesTable(SQLiteDatabase db) {
        schemaManager.ensureBookResetOverridesTable(db);
    }

    private void recordBookResetOverrideInternal(SQLiteDatabase db, String uuid, String targetShelf, long ts) {
        recordBookResetOverrideInternal(db, uuid, targetShelf, ts, true);
    }

    private void recordBookResetOverrideInternal(SQLiteDatabase db, String uuid, String targetShelf, long ts, boolean needsCloudReset) {
        if (db == null || uuid == null || uuid.isEmpty()) return;
        try {
            ensureBookResetOverridesTable(db);
            ContentValues ov = new ContentValues();
            ov.put("uuid", uuid);
            ov.put("reset_ts", ts > 0L ? ts : System.currentTimeMillis());
            ov.put("target_shelf", targetShelf != null ? targetShelf : "to_read");
            ov.put("needs_cloud_reset", needsCloudReset ? 1 : 0);
            db.insertWithOnConflict("book_reset_overrides", null, ov, SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Exception e) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "recordBookResetOverride failed: " + e.getMessage());
        }
    }

    private void setNeedsCloudResetInternal(SQLiteDatabase db, String uuid, boolean needsReset) {
        if (db == null || uuid == null || uuid.isEmpty()) return;
        try {
            ensureBookResetOverridesTable(db);
            ContentValues cv = new ContentValues();
            cv.put("needs_cloud_reset", needsReset ? 1 : 0);
            db.update("book_reset_overrides", cv, "uuid = ?", new String[]{uuid});
        } catch (Exception e) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "setNeedsCloudReset failed: " + e.getMessage());
        }
    }

    public synchronized void markCloudResetSynced(String uuid) {
        if (uuid == null || uuid.isEmpty()) return;
        setNeedsCloudResetInternal(getWritableDatabase(), uuid, false);
    }

    public synchronized List<Book> getBooksNeedingCloudReset() {
        List<Book> result = new ArrayList<>();
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery(
                    "SELECT b.* FROM books b INNER JOIN book_reset_overrides o ON b.uuid = o.uuid " +
                    "WHERE o.needs_cloud_reset = 1 AND b.shelf_type = 'to_read' AND b.percent <= 0.01",
                    null
            );
            if (c != null) {
                while (c.moveToNext()) {
                    result.add(parseBookFromCursor(c));
                }
            }
        } catch (Exception e) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "getBooksNeedingCloudReset failed: " + e.getMessage());
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return result;
    }

    private void clearBookResetOverrideInternal(SQLiteDatabase db, String uuid) {
        if (db == null || uuid == null || uuid.isEmpty()) return;
        try {
            ensureBookResetOverridesTable(db);
            db.delete("book_reset_overrides", "uuid = ?", new String[]{uuid});
        } catch (Exception e) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "clearBookResetOverride failed: " + e.getMessage());
        }
    }

    private long[] getBookResetOverrideStateInternal(SQLiteDatabase db, String uuid) {
        if (db == null || uuid == null || uuid.isEmpty()) return new long[]{0L, 0L};
        Cursor c = null;
        try {
            if (!db.isReadOnly()) {
                ensureBookResetOverridesTable(db);
            }
            c = db.rawQuery("SELECT reset_ts, needs_cloud_reset FROM book_reset_overrides WHERE uuid = ?", new String[]{uuid});
            if (c != null && c.moveToFirst()) {
                return new long[]{c.getLong(0), c.getInt(1)};
            }
        } catch (Exception e) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "getBookResetOverrideState failed: " + e.getMessage());
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return new long[]{0L, 0L};
    }

    private long getBookResetOverrideTimestampInternal(SQLiteDatabase db, String uuid) {
        return getBookResetOverrideStateInternal(db, uuid)[0];
    }

    public synchronized long getBookResetOverrideTimestamp(String uuid) {
        if (uuid == null || uuid.isEmpty()) return 0L;
        SQLiteDatabase db = getReadableDatabase();
        return getBookResetOverrideTimestampInternal(db, uuid);
    }

    public synchronized void clearBookResetOverride(String uuid) {
        if (uuid == null || uuid.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        clearBookResetOverrideInternal(db, uuid);
    }

    private void ensureQuotesTable(SQLiteDatabase db) {
        BookmarkQuoteDao.ensureQuotesTable(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        schemaManager.resetEnsuredFlags();
        createTables(db);
        ensureBookmarksTable(db);
        if (oldVersion < 4) {
            try {
                // Очищаем искаженный багом progress:1 прогресс (100% при 0 главе или на полках "reading"/"to_read")
                db.execSQL("UPDATE books SET percent = 0.0, current_chapter = 0, current_paragraph = 0 " +
                        "WHERE percent >= 99.0 AND (shelf_type = 'reading' OR shelf_type = 'to_read' OR current_chapter = 0)");
                db.execSQL("UPDATE progress SET percent = 0.0, chapter_index = 0, paragraph_index = 0, page_index = 0 " +
                        "WHERE percent >= 99.0 AND chapter_index = 0");
            } catch (Exception e) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "onUpgrade v4 fix failed: " + e.getMessage());
            }
        }

        if (oldVersion < 5) {
            try {
                // Очищаем старые фрагментированные главы для автоматического перепарсинга по подлинному оглавлению TOC
                db.execSQL("DELETE FROM chapters");
                // Сбрасываем старые индексы фрагментов, сохраняя процент прочитанного для корректного пересчета
                db.execSQL("UPDATE progress SET chapter_index = -1, page_index = 0");
                db.execSQL("UPDATE books SET current_chapter = -1");
            } catch (Exception e) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "onUpgrade v5 fix failed: " + e.getMessage());
            }
        }

        if (oldVersion < 6) {
            try {
                // Сбрасываем ложный прогресс, ранее ошибочно записанный для книг каталога и поиска
                db.execSQL("UPDATE books SET percent = 0.0, current_chapter = 0, current_paragraph = 0 " +
                        "WHERE shelf_type = 'catalog' OR shelf_type = 'search'");
            } catch (Exception e) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "onUpgrade v6 fix failed: " + e.getMessage());
            }
        }

        if (oldVersion < 7) {
            try {
                // Очищаем кэшированные главы без изображений для автоматического перепарсинга с поддержкой графики
                db.execSQL("DELETE FROM chapters");
            } catch (Exception e) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "onUpgrade v7 fix failed: " + e.getMessage());
            }
        }

        if (oldVersion < 10) {
            try {
                db.execSQL("DROP TABLE IF EXISTS chapters");
                createTables(db);
            } catch (Exception ignored) {}
            ensureSchemaMigration(db);
        } else if (oldVersion < 13) {
            ensureSchemaMigration(db);
        }
        if (oldVersion < 12) {
            try {
                db.execSQL("UPDATE books SET is_user_book = 0 WHERE is_user_book = 1 AND shelf_type != 'user_books' AND (file_url IS NULL OR file_url = '')");
            } catch (Throwable ignored) {}
        }
    }

    @Override
    public void onDowngrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        schemaManager.resetEnsuredFlags();
        ensureSchemaMigration(db);
    }

    public synchronized void saveBooks(List<Book> books, String shelfType) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (Book book : books) {
                saveOrUpdateBookInternal(db, book, shelfType);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized void saveAllBooks(List<Book> books) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (Book book : books) {
                saveOrUpdateBookInternal(db, book, null);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private static boolean isValidCoverUrl(String url) {
        if (url == null) return false;
        String trimmed = url.trim();
        return !trimmed.isEmpty() && !"null".equalsIgnoreCase(trimmed) && !trimmed.startsWith("{");
    }

    /**
     * Сверка локальных личных загрузок (is_user_book=1 / shelf_type='user_books') с актуальным
     * ответом /profile/uploads: удаляет файлы, убранные пользователем на другом устройстве,
     * и сохраняет актуальные записи.
     */
    public synchronized int reconcileUserUploadedBooks(List<Book> cloudUserBooks) {
        return reconcileUserUploadedBooks(cloudUserBooks, true);
    }

    public synchronized int reconcileUserUploadedBooks(List<Book> cloudUserBooks, boolean allowPrune) {
        int removedCount = 0;
        java.util.Set<String> serverUuids = new java.util.HashSet<>();
        if (cloudUserBooks != null) {
            for (Book b : cloudUserBooks) {
                if (b != null && b.getUuid() != null && !b.getUuid().isEmpty()) {
                    serverUuids.add(b.getUuid());
                }
            }
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureHiddenBooksTable(db);
            ensurePendingShelfMovesTable(db);
            ensureBookResetOverridesTable(db);
            ensureQuotesTable(db);
            if (allowPrune) {
                Cursor c = null;
                java.util.List<String[]> localUserMarked = new java.util.ArrayList<>();
                try {
                    c = db.rawQuery(
                            "SELECT uuid, shelf_type, file_url FROM books WHERE (is_user_book = 1 OR shelf_type = 'user_books') AND uuid != 'local_only_book'",
                            null
                    );
                    while (c != null && c.moveToNext()) {
                        String u = c.getString(0);
                        String st = c.getString(1);
                        String fu = c.getString(2);
                        if (u != null && !serverUuids.contains(u)) {
                            localUserMarked.add(new String[]{u, st != null ? st : "", fu != null ? fu : ""});
                        }
                    }
                } finally {
                    if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
                }
                for (String[] row : localUserMarked) {
                    String staleUuid = row[0];
                    String st = row[1];
                    String fu = row[2];
                    // Ошибочно помеченные в старой версии каталожные книги (пустой file_url и не 'user_books')
                    // исцеляем снятием флага is_user_book=0 вместо удаления из библиотеки.
                    if (!"user_books".equals(st) && fu.isEmpty()) {
                        ContentValues heal = new ContentValues();
                        heal.put("is_user_book", 0);
                        db.update("books", heal, "uuid = ?", new String[]{staleUuid});
                        continue;
                    }
                    removedCount += db.delete("books", "uuid = ?", new String[]{staleUuid});
                    db.delete("chapters", "book_uuid = ?", new String[]{staleUuid});
                    db.delete("progress", "book_uuid = ?", new String[]{staleUuid});
                    db.delete("bookmarks", "book_uuid = ?", new String[]{staleUuid});
                    db.delete("quotes", "book_uuid = ?", new String[]{staleUuid});
                    db.delete("sync_queue", "book_uuid = ?", new String[]{staleUuid});
                    db.delete("pending_shelf_moves", "uuid = ?", new String[]{staleUuid});
                    db.delete("book_reset_overrides", "uuid = ?", new String[]{staleUuid});
                }
                java.util.Set<String> hiddenUserUuids = loadSyncMetaSetInternal("hidden_user_book_uuids");
                if (!hiddenUserUuids.isEmpty()) {
                    boolean hiddenUserChanged = false;
                    java.util.Iterator<String> hit = hiddenUserUuids.iterator();
                    while (hit.hasNext()) {
                        String hu = hit.next();
                        if (!serverUuids.contains(hu)) {
                            db.delete("hidden_books", "uuid = ?", new String[]{hu});
                            hit.remove();
                            hiddenUserChanged = true;
                        }
                    }
                    if (hiddenUserChanged) {
                        saveSyncMetaSetInternal("hidden_user_book_uuids", hiddenUserUuids);
                    }
                }
            }
            if (cloudUserBooks != null) {
                for (Book book : cloudUserBooks) {
                    saveOrUpdateBookInternal(db, book, null);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return removedCount;
    }

    /**
     * Полная сверка каталожных книг с завершённым снимком /profile/library_cards:
     * сохраняет актуальные книги и удаляет каталожные книги, убранные пользователем на другом устройстве,
     * не затрагивая личные загрузки (user_books), local_only_book и несинхронизированные локальные очереди.
     */
    public synchronized java.util.List<String[]> reconcileCloudCatalogBooks(List<Book> cloudBooks) {
        java.util.List<String[]> removed = new java.util.ArrayList<>();
        java.util.Set<String> serverUuids = new java.util.HashSet<>();
        if (cloudBooks != null) {
            for (Book b : cloudBooks) {
                if (b != null && b.getUuid() != null && !b.getUuid().isEmpty()) {
                    serverUuids.add(b.getUuid());
                }
            }
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensurePendingShelfMovesTable(db);
            ensureBookResetOverridesTable(db);
            ensureHiddenBooksTable(db);
            ensureQuotesTable(db);

            if (cloudBooks != null) {
                for (Book book : cloudBooks) {
                    saveOrUpdateBookInternal(db, book, null);
                }
            }

            java.util.Set<String> protectedUuids = new java.util.HashSet<>();
            for (String q : new String[]{
                    "SELECT DISTINCT book_uuid FROM sync_queue",
                    "SELECT DISTINCT uuid FROM pending_shelf_moves",
                    "SELECT DISTINCT uuid FROM books WHERE local_status = 'pending'",
                    "SELECT DISTINCT book_uuid FROM books_reading",
                    "SELECT DISTINCT book_uuid FROM progress WHERE is_synced = 0",
                    "SELECT DISTINCT uuid FROM book_reset_overrides WHERE needs_cloud_reset = 1"
            }) {
                Cursor qc = null;
                try {
                    qc = db.rawQuery(q, null);
                    while (qc != null && qc.moveToNext()) {
                        String pu = qc.getString(0);
                        if (pu != null && !pu.isEmpty()) {
                            protectedUuids.add(pu);
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (qc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(qc);
                }
            }

            java.util.List<String[]> staleCatalog = new java.util.ArrayList<>();
            Cursor c = null;
            try {
                c = db.rawQuery(
                        "SELECT uuid, title FROM books WHERE is_user_book = 0 AND shelf_type != 'user_books' AND uuid != 'local_only_book'",
                        null
                );
                while (c != null && c.moveToNext()) {
                    String u = c.getString(0);
                    String t = c.getString(1);
                    if (u != null && !serverUuids.contains(u) && !protectedUuids.contains(u)) {
                        staleCatalog.add(new String[]{u, t != null ? t : ""});
                    }
                }
            } finally {
                if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
            }

            for (String[] item : staleCatalog) {
                String staleUuid = item[0];
                int del = db.delete("books", "uuid = ?", new String[]{staleUuid});
                db.delete("chapters", "book_uuid = ?", new String[]{staleUuid});
                db.delete("progress", "book_uuid = ?", new String[]{staleUuid});
                db.delete("bookmarks", "book_uuid = ?", new String[]{staleUuid});
                db.delete("quotes", "book_uuid = ?", new String[]{staleUuid});
                db.delete("hidden_books", "uuid = ?", new String[]{staleUuid});
                db.delete("book_reset_overrides", "uuid = ?", new String[]{staleUuid});
                if (del > 0) {
                    removed.add(item);
                }
            }
            // Очищаем скрытые записи для каталожных книг, уже удалённых с сервера (не затрагивая пользовательские загрузки)
            java.util.Set<String> hiddenUserUuids = loadSyncMetaSetInternal("hidden_user_book_uuids");
            java.util.List<String> staleHidden = new java.util.ArrayList<>();
            Cursor hc = null;
            try {
                hc = db.rawQuery("SELECT uuid FROM hidden_books", null);
                while (hc != null && hc.moveToNext()) {
                    String hu = hc.getString(0);
                    if (hu != null && !serverUuids.contains(hu) && !hiddenUserUuids.contains(hu)) {
                        staleHidden.add(hu);
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (hc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(hc);
            }
            for (String hu : staleHidden) {
                db.delete("hidden_books", "uuid = ?", new String[]{hu});
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return removed;
    }

    private void saveOrUpdateBookInternal(SQLiteDatabase db, Book book, String overrideShelfType) {
        ensureHiddenBooksTable(db);
        final long cloudTimestamp = book.getLastReadTimestamp();
        final long cloudActivityTimestamp = Math.max(cloudTimestamp, Math.max(book.getUpdatedAtMs(), book.getAddedAtMs()));
        if (overrideShelfType == null) {
            long hiddenRemovedAt = getHiddenRemovedAtInternal(db, book.getUuid());
            if (hiddenRemovedAt >= 0L) {
                if (cloudActivityTimestamp > 0L && cloudActivityTimestamp > hiddenRemovedAt) {
                    // На сервере появилась более свежая активность по книге после удаления — автоматически снимаем скрытие
                    db.delete("hidden_books", "uuid = ?", new String[]{book.getUuid()});
                } else {
                    // Книга была явно убрана пользователем с полки на этом устройстве
                    return;
                }
            }
        }
        if (overrideShelfType != null) {
            db.delete("hidden_books", "uuid = ?", new String[]{book.getUuid()});
        }

        double effectivePercent = book.getPercent();
        boolean effectiveDownloaded = book.isDownloaded();
        long effectiveTimestamp = cloudTimestamp;
        int effectiveChapter = book.getCurrentChapterIndex();
        int effectiveParagraph = book.getCurrentParagraphIndex();

        double bestLocalPercent = 0.0;
        long bestLocalTs = 0L;
        int bestLocalCh = 0;
        int bestLocalPar = 0;
        boolean hasLocalRecord = false;
        String localShelfType = null;
        String localCardId = null;
        String localFileUrl = null;
        boolean localIsUserBook = false;
        String localDocUuid = null;
        String bestLocalCfi = null;
        String localLinkedAudioUuid = null;
        double localAudioPercent = 0.0;
        long localAudioUpdatedAt = 0L;
        String localSeriesUuid = null;
        String localSeriesTitle = null;
        int localSeriesOrder = 0;
        String localSeriesOrderLabel = null;
        int localSeriesTotal = 0;
        String localAuthorUuids = null;
        String localCoverPath = null;
        int localManuallyRemoved = 0;
        String localStatus = null;
        long localChangesCount = 0L;
        long localUpdatedAt = 0L;
        long localAddedAt = 0L;
        String localTitle = null;
        String localAuthor = null;
        String localAnnotation = null;
        String localCoverUrl = null;
        int localTotalChapters = 0;
        int bestLocalPage = 0;

        try {
            // 1. Проверяем локальную запись в таблице books
            Cursor c = null;
            try {
                c = db.rawQuery("SELECT percent, is_downloaded, last_read_timestamp, current_chapter, current_paragraph, shelf_type, card_id, file_url, document_uuid, cfi, linked_audio_uuid, audio_percent, audio_updated_at, is_user_book, series_uuid, series_title, series_order, series_order_label, series_total, author_uuids, local_cover_path, manually_removed_download, local_status, changes_count, updated_at, added_at, title, author, annotation, cover_url, total_chapters FROM books WHERE uuid = ?", new String[]{book.getUuid()});
                if (c != null && c.moveToFirst()) {
                    hasLocalRecord = true;
                    double localPercent = c.getDouble(0);
                    int localDown = c.getInt(1);
                    long localTs = c.getLong(2);
                    int localCh = c.getInt(3);
                    int localPar = c.getInt(4);
                    localShelfType = c.getString(5);
                    int cardIdx = c.getColumnIndex("card_id");
                    if (cardIdx >= 0) localCardId = c.getString(cardIdx);
                    int fileUrlIdx = c.getColumnIndex("file_url");
                    if (fileUrlIdx >= 0) localFileUrl = c.getString(fileUrlIdx);
                    int userBookIdx = c.getColumnIndex("is_user_book");
                    if (userBookIdx >= 0) localIsUserBook = (c.getInt(userBookIdx) == 1);
                    int docIdx = c.getColumnIndex("document_uuid");
                    if (docIdx >= 0) localDocUuid = c.getString(docIdx);
                    int cfiIdx = c.getColumnIndex("cfi");
                    if (cfiIdx >= 0) bestLocalCfi = c.getString(cfiIdx);
                    int audioUuidIdx = c.getColumnIndex("linked_audio_uuid");
                    if (audioUuidIdx >= 0) localLinkedAudioUuid = c.getString(audioUuidIdx);
                    int audioPctIdx = c.getColumnIndex("audio_percent");
                    if (audioPctIdx >= 0) localAudioPercent = c.getDouble(audioPctIdx);
                    int audioUpdIdx = c.getColumnIndex("audio_updated_at");
                    if (audioUpdIdx >= 0) localAudioUpdatedAt = c.getLong(audioUpdIdx);
                    int sUuidIdx = c.getColumnIndex("series_uuid");
                    if (sUuidIdx >= 0) localSeriesUuid = c.getString(sUuidIdx);
                    int sTitleIdx = c.getColumnIndex("series_title");
                    if (sTitleIdx >= 0) localSeriesTitle = c.getString(sTitleIdx);
                    int sOrdIdx = c.getColumnIndex("series_order");
                    if (sOrdIdx >= 0) localSeriesOrder = c.getInt(sOrdIdx);
                    int sOrdLblIdx = c.getColumnIndex("series_order_label");
                    if (sOrdLblIdx >= 0) localSeriesOrderLabel = c.getString(sOrdLblIdx);
                    int sTotIdx = c.getColumnIndex("series_total");
                    if (sTotIdx >= 0) localSeriesTotal = c.getInt(sTotIdx);
                    int authUIdx = c.getColumnIndex("author_uuids");
                    if (authUIdx >= 0) localAuthorUuids = c.getString(authUIdx);
                    int lcpIdx = c.getColumnIndex("local_cover_path");
                    if (lcpIdx >= 0) localCoverPath = c.getString(lcpIdx);
                    int mrdIdx = c.getColumnIndex("manually_removed_download");
                    if (mrdIdx >= 0) localManuallyRemoved = c.getInt(mrdIdx);
                    int lsIdx = c.getColumnIndex("local_status");
                    if (lsIdx >= 0) localStatus = c.getString(lsIdx);
                    int ccIdx = c.getColumnIndex("changes_count");
                    if (ccIdx >= 0) localChangesCount = c.getLong(ccIdx);
                    int updIdx = c.getColumnIndex("updated_at");
                    if (updIdx >= 0) localUpdatedAt = c.getLong(updIdx);
                    int addIdx = c.getColumnIndex("added_at");
                    if (addIdx >= 0) localAddedAt = c.getLong(addIdx);
                    int titIdx = c.getColumnIndex("title");
                    if (titIdx >= 0) localTitle = c.getString(titIdx);
                    int autIdx = c.getColumnIndex("author");
                    if (autIdx >= 0) localAuthor = c.getString(autIdx);
                    int annIdx = c.getColumnIndex("annotation");
                    if (annIdx >= 0) localAnnotation = c.getString(annIdx);
                    int covIdx = c.getColumnIndex("cover_url");
                    if (covIdx >= 0) localCoverUrl = c.getString(covIdx);
                    int totChIdx = c.getColumnIndex("total_chapters");
                    if (totChIdx >= 0 && !c.isNull(totChIdx)) localTotalChapters = c.getInt(totChIdx);

                    if (localDown == 1) {
                        effectiveDownloaded = true;
                    }

                    boolean localCorrupted = (localPercent >= 99.0 && localCh == 0 && !"done".equals(localShelfType));
                    if (!localCorrupted) {
                        bestLocalPercent = localPercent;
                        bestLocalTs = localTs;
                        bestLocalCh = localCh;
                        bestLocalPar = localPar;
                    }
                }
            } finally {
                if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
            }

            // 2. Дополнительно сверяем с таблицей progress и очередью sync_queue
            long bestProgressTs = (bestLocalPercent > 0.0 || bestLocalCh > 0) ? bestLocalTs : 0L;
            boolean isLocalProgressSynced = true;
            boolean hasUnsyncedQueue = false;
            Cursor pc = null;
            try {
                pc = db.rawQuery("SELECT percent, timestamp, chapter_index, paragraph_index, is_synced, page_index, cfi, document_uuid, linked_audio_uuid, audio_percent, audio_updated_at FROM progress WHERE book_uuid = ?", new String[]{book.getUuid()});
                if (pc != null && pc.moveToFirst()) {
                    hasLocalRecord = true;
                    double progPercent = pc.getDouble(0);
                    long progTs = pc.getLong(1);
                    int progCh = pc.getInt(2);
                    int progPar = pc.getInt(3);
                    isLocalProgressSynced = (pc.getInt(4) == 1);
                    int progPage = pc.getInt(5);
                    String progCfi = pc.getString(6);
                    String progDoc = pc.getString(7);
                    String progAudioUuid = pc.getString(8);
                    double progAudioPct = pc.getDouble(9);
                    long progAudioUpd = pc.getLong(10);
                    if ((localDocUuid == null || localDocUuid.isEmpty()) && progDoc != null && !progDoc.isEmpty()) {
                        localDocUuid = progDoc;
                    }
                    if ((localLinkedAudioUuid == null || localLinkedAudioUuid.isEmpty()) && progAudioUuid != null && !progAudioUuid.isEmpty()) {
                        localLinkedAudioUuid = progAudioUuid;
                    }
                    if (progAudioUpd > localAudioUpdatedAt && progAudioPct > 0.0) {
                        localAudioPercent = progAudioPct;
                        localAudioUpdatedAt = progAudioUpd;
                    }

                    boolean progCorrupted = (progPercent >= 99.0 && progCh == 0
                            && !"done".equals(localShelfType)
                            && !"done".equals(book.getShelfType())
                            && !"done".equals(overrideShelfType));
                    if (!progCorrupted) {
                        if (progTs > bestProgressTs || progPercent > bestLocalPercent) {
                            bestLocalPercent = Math.max(bestLocalPercent, progPercent);
                            bestLocalTs = Math.max(bestLocalTs, progTs);
                            if (progTs >= bestProgressTs) {
                                bestLocalCh = progCh;
                                bestLocalPar = progPar;
                                bestLocalPage = progPage;
                                if (progCfi != null && !progCfi.isEmpty()) {
                                    bestLocalCfi = progCfi;
                                }
                            }
                            bestProgressTs = Math.max(bestProgressTs, progTs);
                        } else if ((bestLocalCfi == null || bestLocalCfi.isEmpty()) && progCfi != null && !progCfi.isEmpty()) {
                            bestLocalCfi = progCfi;
                        }
                    }
                }
            } finally {
                if (pc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(pc);
            }

            Cursor qc = null;
            try {
                qc = db.rawQuery("SELECT 1 FROM sync_queue WHERE book_uuid = ?", new String[]{book.getUuid()});
                if (qc != null) {
                    hasUnsyncedQueue = qc.moveToFirst();
                }
            } finally {
                if (qc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(qc);
            }

            boolean hasLocalProgress = hasLocalRecord && (bestLocalPercent > 0.0 || bestLocalCh > 0 || bestLocalTs > 0);
            long resetOverrideTs = getBookResetOverrideTimestampInternal(db, book.getUuid());
            boolean cloudIsFinishedOrFull = "done".equals(book.getShelfType()) || book.getPercent() >= 99.0;
            boolean localReadAfterReset = (resetOverrideTs > 0L)
                    && "reading".equals(localShelfType)
                    && bestLocalPercent > 0.0 && bestLocalPercent < 99.0
                    && bestLocalTs > resetOverrideTs;
            // Защита от возврата в «Прочитано» (100%) после ручного сброса или переноса книги пользователем:
            // старый облачный статус 100%/done или устаревшая позиция игнорируются, но если пользователь позже
            // продолжил чтение на смартфоне дальше локальной позиции, свежий облачный прогресс не теряется.
            boolean cloudDoneBlockedByReset = (resetOverrideTs > 0L)
                    && (cloudIsFinishedOrFull
                    || (!localReadAfterReset && (cloudTimestamp <= 0L || cloudTimestamp <= (resetOverrideTs + 60000L)))
                    || (localReadAfterReset && (cloudTimestamp <= 0L || cloudTimestamp <= bestLocalTs)));
            boolean wasJustResetLocally = ("to_read".equals(localShelfType) && bestLocalPercent <= 0.0 && bestLocalTs > 0 && (cloudTimestamp <= 0 || bestLocalTs > cloudTimestamp))
                    || cloudDoneBlockedByReset;
            boolean cloudPercentValid = book.getPercent() > 0.0
                    && !(book.getPercent() >= 99.0 && book.getCurrentChapterIndex() == 0 && !"done".equals(book.getShelfType()))
                    && !(cloudDoneBlockedByReset && book.getPercent() >= 99.0);
            boolean localFullySynced = isLocalProgressSynced && !hasUnsyncedQueue;
            boolean serverIsNewerAndFurther = false;

            boolean savedInRecentSession = com.onyx.yandexbooks.core.sync.SyncOrchestrator.wasBookSavedRecently(book.getUuid(), 15000L);
            boolean cloudStrictlyNewerThanRecent = savedInRecentSession && cloudTimestamp > 0 && bestProgressTs > 0 && cloudTimestamp > (bestProgressTs + 2000L);
            if (hasLocalProgress) {
                // Серверный прогресс новее, если книга не была только что сброшена локально, и:
                // 1) таймштамп сервера новее прогресса — пользователь читал на смартфоне позже, чем на ридере, ИЛИ
                // 2) локальный прогресс равен 0 (книга открыта впервые на ридере), а в облаке есть прогресс, ИЛИ
                // 3) локальный прогресс уже был синхронизирован с сервером (нет офлайн-очереди), а в облаке прогресс продвинулся вперед (процент, глава или абзац)
                boolean percentAdvanced = book.getPercent() > bestLocalPercent + 0.01;
                boolean chapterAdvanced = book.getCurrentChapterIndex() > bestLocalCh;
                boolean paragraphAdvanced = (book.getCurrentChapterIndex() == bestLocalCh && book.getCurrentParagraphIndex() > bestLocalPar);
                boolean hasAnyCloudProgress = book.getPercent() > 0.01 || book.getCurrentChapterIndex() > 0 || (book.getCfi() != null && !book.getCfi().isEmpty());
                boolean cloudHasExactAnchor = (book.getCfi() != null && !book.getCfi().isEmpty())
                        || book.getCurrentChapterIndex() > 0 || book.getCurrentParagraphIndex() > 0;
                boolean localHasExactAnchor = (bestLocalCfi != null && !bestLocalCfi.isEmpty())
                        || bestLocalCh > 0 || bestLocalPage > 0;
                boolean cloudProbablyEchoOfLocal = !cloudHasExactAnchor && localHasExactAnchor && localFullySynced
                        && (Math.abs(book.getPercent() - bestLocalPercent) <= 3.5
                        || (cloudTimestamp > 0 && bestProgressTs > 0 && cloudTimestamp <= (bestProgressTs + 120000L)
                            && Math.abs(book.getPercent() - bestLocalPercent) <= 6.0));
                // Не позволяем облачному 100% без свежей метки времени затирать активное локальное чтение или «В планах»
                boolean cloudStaleFullOverLocal = book.getPercent() >= 99.0
                        && ("reading".equals(localShelfType) || "to_read".equals(localShelfType))
                        && (cloudTimestamp <= 0L || cloudTimestamp <= bestLocalTs);
                // Защита от скрытого отката на полке: если книга уже читается локально, не затираем её
                // ни «первой страницей» (/6/2, <=1.5%) со смартфона, ни несинхронизированным откатом,
                // а осознанный откат назад (например 44% -> 18%) оставляем на подтверждение в ReaderActivity.
                String cloudCfiStr = book.getCfi() != null ? book.getCfi() : "";
                boolean cloudIsAtBookStart = (book.getPercent() <= 1.5)
                        && (book.getCurrentChapterIndex() <= 0)
                        && (book.getCurrentParagraphIndex() <= 0)
                        && (cloudCfiStr.isEmpty() || cloudCfiStr.contains("/6/2!") || cloudCfiStr.contains("/6/2["));
                boolean localHasSubstantialProgress = (bestLocalPercent >= 2.5 || bestLocalCh > 0);
                boolean cloudIsBackwardFromLocal = localHasSubstantialProgress
                        && (book.getPercent() + 1.5 < bestLocalPercent
                        || (book.getCurrentChapterIndex() >= 0 && bestLocalCh > 0
                            && book.getCurrentChapterIndex() < bestLocalCh
                            && book.getPercent() < bestLocalPercent));

                serverIsNewerAndFurther = !wasJustResetLocally && !cloudProbablyEchoOfLocal && !cloudStaleFullOverLocal
                        && !(cloudIsAtBookStart && localHasSubstantialProgress)
                        && !cloudIsBackwardFromLocal
                        && (!savedInRecentSession || cloudStrictlyNewerThanRecent) && cloudPercentValid && (
                        (cloudTimestamp > bestProgressTs && cloudTimestamp > 0)
                        || (bestLocalPercent <= 0.0 && bestLocalCh == 0 && hasAnyCloudProgress)
                        || (localFullySynced && (percentAdvanced || chapterAdvanced || paragraphAdvanced) && (cloudTimestamp <= 0 || cloudTimestamp >= bestProgressTs))
                );

                if (serverIsNewerAndFurther) {
                    effectivePercent = book.getPercent();
                    effectiveTimestamp = Math.max(bestProgressTs, effectiveTimestamp);
                    if (book.getCurrentChapterIndex() > 0) {
                        effectiveChapter = book.getCurrentChapterIndex();
                        effectiveParagraph = book.getCurrentParagraphIndex();
                    } else if (Math.abs(book.getPercent() - bestLocalPercent) <= 1.5 && (book.getCfi() == null || book.getCfi().isEmpty())) {
                        effectiveChapter = bestLocalCh;
                        effectiveParagraph = bestLocalPar;
                    } else {
                        // Прогресс пришел со смартфона/веба только в виде глобального процента —
                        // сбрасываем старый индекс главы, чтобы ридер рассчитал главу точно по новому проценту!
                        effectiveChapter = 0;
                        effectiveParagraph = 0;
                    }
                    if (localReadAfterReset && !cloudIsFinishedOrFull) {
                        clearBookResetOverrideInternal(db, book.getUuid());
                    }
                } else {
                    // Локальный прогресс ридера сохраняется и не затирается!
                    effectivePercent = bestLocalPercent;
                    effectiveChapter = bestLocalCh;
                    effectiveParagraph = bestLocalPar;
                    if (!localFullySynced || cloudTimestamp <= 0L) {
                        effectiveTimestamp = Math.max(bestLocalTs, bestProgressTs);
                    } else if (!localReadAfterReset && !cloudDoneBlockedByReset
                            && Math.abs(book.getPercent() - bestLocalPercent) <= 3.5) {
                        effectiveTimestamp = Math.max(bestLocalTs, cloudTimestamp);
                    } else {
                        effectiveTimestamp = Math.max(bestLocalTs, bestProgressTs);
                    }

                    // Ставим книгу в sync_queue ТОЛЬКО если есть несинхронизированные локальные изменения
                    // (или подтверждённый отказ от старого облачного конца/откат).
                    // Это полностью исключает повторную отправку нетронутых книг и сдвиг порядка на полке «Прочитано»!
                    boolean shelfPromotedLocally = (!localFullySynced
                            && "reading".equals(localShelfType)
                            && "to_read".equals(book.getShelfType())
                            && (bestLocalTs >= cloudTimestamp || cloudTimestamp <= 0));
                    boolean localRollbackOverCloudEnd = (resetOverrideTs > 0L)
                            && "reading".equals(localShelfType)
                            && bestLocalPercent > 0.0 && bestLocalPercent < 99.0
                            && ("done".equals(book.getShelfType()) || book.getPercent() >= 99.0);
                    boolean localStrictlyNewerRollback = (!localFullySynced
                            && bestProgressTs > 0L && cloudTimestamp > 0L
                            && bestProgressTs > (cloudTimestamp + 5000L)
                            && !"done".equals(localShelfType)
                            && bestLocalPercent > 0.0
                            && Math.abs(bestLocalPercent - book.getPercent()) > 5.0);
                    if ((!localFullySynced && !"done".equals(localShelfType)
                            && bestProgressTs > 0 && bestLocalPercent > 0.0 && bestLocalPercent > (book.getPercent() + 0.01))
                            || shelfPromotedLocally
                            || localRollbackOverCloudEnd
                            || localStrictlyNewerRollback) {
                        double syncPct = Math.max(bestLocalPercent, 0.01);
                        long syncTs = bestProgressTs > 0 ? bestProgressTs : (bestLocalTs > 0 ? bestLocalTs : System.currentTimeMillis());
                        ReadingProgress unsynced = new ReadingProgress(book.getUuid(), syncPct, bestLocalCh, bestLocalPar, bestLocalPage, syncTs);
                        unsynced.setSyncedWithServer(false);
                        unsynced.setLibraryCardId((localCardId != null && !localCardId.isEmpty()) ? localCardId : book.getLibraryCardId());
                        String queueDoc = (localDocUuid != null && !localDocUuid.isEmpty()) ? localDocUuid : book.getDocumentUuid();
                        if (queueDoc != null && !queueDoc.isEmpty()) {
                            unsynced.setDocumentUuid(queueDoc);
                        }
                        if (bestLocalCfi != null && !bestLocalCfi.isEmpty()) {
                            unsynced.setCfi(bestLocalCfi);
                        }
                        enqueueOfflineProgress(unsynced);
                    } else if (resetOverrideTs > 0L && "to_read".equals(localShelfType) && bestLocalPercent <= 0.0) {
                        if ("done".equals(book.getShelfType()) || book.getPercent() >= 99.0) {
                            setNeedsCloudResetInternal(db, book.getUuid(), true);
                        } else if ("to_read".equals(book.getShelfType()) && book.getPercent() < 1.0) {
                            setNeedsCloudResetInternal(db, book.getUuid(), false);
                        }
                    } else if (localReadAfterReset && localFullySynced && !"done".equals(book.getShelfType()) && book.getPercent() < 99.0
                            && Math.abs(book.getPercent() - bestLocalPercent) <= 6.0) {
                        clearBookResetOverrideInternal(db, book.getUuid());
                    }
                }
            } else {
                // Локального прогресса нет - защита от ложного 100% при 0 главе (кроме завершённых одноглавных книг) и после локального сброса
                boolean isExplicitDone = "done".equals(book.getShelfType()) || "done".equals(localShelfType) || "done".equals(overrideShelfType);
                if (cloudDoneBlockedByReset || (effectivePercent >= 99.0 && effectiveChapter == 0 && !isExplicitDone)) {
                    effectivePercent = 0.0;
                    effectiveChapter = 0;
                    effectiveParagraph = 0;
                }
            }

            boolean effectiveIsUserBook = book.isUserBook() || localIsUserBook
                    || "user_books".equals(book.getShelfType()) || "user_books".equals(localShelfType)
                    || (book.getFileUrl() != null && !book.getFileUrl().isEmpty())
                    || (localFileUrl != null && !localFileUrl.isEmpty());

            // Определение актуальной полки (Читаю / В планах / Прочитано / Мои файлы):
            // Личные файлы (is_user_book = 1) всегда видны на вкладке «Файлы», а если читаются — одновременно и в «Читаю».
            String pendingShelfMove = getPendingShelfMoveInternal(db, book.getUuid());
            String targetShelf;
            if (overrideShelfType != null) {
                targetShelf = overrideShelfType;
            } else if (pendingShelfMove != null && ("reading".equals(pendingShelfMove) || "to_read".equals(pendingShelfMove) || "done".equals(pendingShelfMove))) {
                targetShelf = pendingShelfMove;
            } else if (book.getShelfType() != null && ("reading".equals(book.getShelfType()) || "to_read".equals(book.getShelfType()) || "done".equals(book.getShelfType()))) {
                boolean localReadingIsNewer = "reading".equals(localShelfType) && (hasLocalProgress || bestLocalTs > 0) && (cloudTimestamp <= 0 || bestLocalTs >= cloudTimestamp);
                boolean localToReadIsNewer = "to_read".equals(localShelfType) && bestLocalTs > 0 && (cloudTimestamp <= 0 || bestLocalTs > cloudTimestamp);
                boolean localDoneIsNewer = "done".equals(localShelfType) && bestLocalTs > 0 && (cloudTimestamp <= 0 || bestLocalTs > cloudTimestamp);
                boolean cloudDoneAllowed = "done".equals(book.getShelfType()) && !cloudDoneBlockedByReset && !localToReadIsNewer && !localReadingIsNewer;
                boolean cloudExplicitNonDoneNewer = ("reading".equals(book.getShelfType()) || "to_read".equals(book.getShelfType()))
                        && localFullySynced
                        && (bestLocalTs <= 0 || cloudTimestamp > bestLocalTs)
                        && (bestProgressTs <= 0 || cloudTimestamp <= 0 || cloudTimestamp >= bestProgressTs);
                if (cloudDoneAllowed || localDoneIsNewer
                        || (effectivePercent >= 99.0 && effectiveChapter > 0 && !cloudDoneBlockedByReset && !cloudExplicitNonDoneNewer)) {
                    targetShelf = "done";
                } else if (cloudDoneBlockedByReset) {
                    if ("reading".equals(localShelfType) || (effectivePercent > 0.0 && effectivePercent < 99.0)) {
                        targetShelf = "reading";
                    } else {
                        targetShelf = effectiveIsUserBook ? "user_books" : "to_read";
                    }
                } else if ("to_read".equals(book.getShelfType()) && ("reading".equals(localShelfType) && (localReadingIsNewer || !localFullySynced))) {
                    targetShelf = "reading";
                } else if ("reading".equals(book.getShelfType()) && localToReadIsNewer) {
                    targetShelf = "to_read";
                } else if ("done".equals(book.getShelfType()) && localReadingIsNewer) {
                    targetShelf = "reading";
                } else if ("done".equals(book.getShelfType()) && localToReadIsNewer) {
                    targetShelf = "to_read";
                } else if ("to_read".equals(book.getShelfType())) {
                    // Явное состояние "to_read" с сервера не должно принудительно перезаписываться в "reading"
                    // только из-за сохранённого прогресса (27% и т.д.), если локально книга не читалась позже.
                    targetShelf = "to_read";
                } else if (effectivePercent > 0.0 && effectivePercent < 99.0 && !localToReadIsNewer) {
                    targetShelf = "reading";
                } else {
                    targetShelf = book.getShelfType();
                }
            } else if ("reading".equals(localShelfType) || (effectivePercent > 0.0 && effectivePercent < 99.0)) {
                targetShelf = "reading";
            } else if ("done".equals(localShelfType) || (effectivePercent >= 99.0 && effectiveChapter > 0 && !cloudDoneBlockedByReset)) {
                targetShelf = "done";
            } else if (effectiveIsUserBook) {
                targetShelf = "user_books";
            } else if (localShelfType != null) {
                targetShelf = localShelfType;
            } else {
                targetShelf = "to_read";
            }

            ContentValues cv = new ContentValues();
            cv.put("uuid", book.getUuid());

            String effectiveCardId = book.getLibraryCardId();
            if ((effectiveCardId == null || effectiveCardId.isEmpty()) && localCardId != null && !localCardId.isEmpty()) {
                effectiveCardId = localCardId;
                book.setLibraryCardId(effectiveCardId);
            }
            if (effectiveCardId != null && !effectiveCardId.isEmpty()) {
                cv.put("card_id", effectiveCardId);
            }
            String effectiveDocUuid = book.getDocumentUuid();
            if ((effectiveDocUuid == null || effectiveDocUuid.isEmpty()) && localDocUuid != null && !localDocUuid.isEmpty()) {
                effectiveDocUuid = localDocUuid;
                book.setDocumentUuid(effectiveDocUuid);
            }
            if (effectiveDocUuid != null && !effectiveDocUuid.isEmpty()) {
                cv.put("document_uuid", effectiveDocUuid);
            }
            String effectiveCfi = "";
            if (serverIsNewerAndFurther) {
                if (book.getCfi() != null && !book.getCfi().isEmpty()) {
                    effectiveCfi = book.getCfi();
                } else if (bestLocalCfi != null && !bestLocalCfi.isEmpty() && effectiveChapter == bestLocalCh) {
                    effectiveCfi = bestLocalCfi;
                }
            } else {
                // Локальный прогресс приоритетнее: категорически не затираем books.cfi облачным "/6/2" (1-я страница)!
                if (bestLocalCfi != null && !bestLocalCfi.isEmpty()) {
                    effectiveCfi = bestLocalCfi;
                } else if (book.getCfi() != null && !book.getCfi().isEmpty()
                        && !wasJustResetLocally && (book.getPercent() > 0.05 || effectivePercent <= 0.05)) {
                    effectiveCfi = book.getCfi();
                }
            }
            if (!effectiveCfi.isEmpty()) {
                cv.put("cfi", effectiveCfi);
            }
            String effectiveFileUrl = book.getFileUrl();
            if ((effectiveFileUrl == null || effectiveFileUrl.isEmpty()) && localFileUrl != null && !localFileUrl.isEmpty()) {
                effectiveFileUrl = localFileUrl;
                book.setFileUrl(effectiveFileUrl);
            }
            if (effectiveFileUrl != null && !effectiveFileUrl.isEmpty()) {
                cv.put("file_url", effectiveFileUrl);
            }
            book.setUserBook(effectiveIsUserBook);
            cv.put("is_user_book", effectiveIsUserBook ? 1 : 0);

            String effectiveAudioUuid = book.getLinkedAudioUuid();
            if ((effectiveAudioUuid == null || effectiveAudioUuid.isEmpty()) && localLinkedAudioUuid != null && !localLinkedAudioUuid.isEmpty()) {
                effectiveAudioUuid = localLinkedAudioUuid;
                book.setLinkedAudioUuid(effectiveAudioUuid);
            }
            if (effectiveAudioUuid != null && !effectiveAudioUuid.isEmpty()) {
                cv.put("linked_audio_uuid", effectiveAudioUuid);
            }
            double effectiveAudioPercent = book.getAudioPercent();
            long effectiveAudioUpdatedAt = book.getAudioUpdatedAt();
            if (localAudioUpdatedAt > effectiveAudioUpdatedAt && localAudioPercent > 0.0) {
                effectiveAudioPercent = localAudioPercent;
                effectiveAudioUpdatedAt = localAudioUpdatedAt;
                book.setAudioPercent(effectiveAudioPercent);
                book.setAudioUpdatedAt(effectiveAudioUpdatedAt);
            }
            cv.put("audio_percent", effectiveAudioPercent);
            cv.put("audio_updated_at", effectiveAudioUpdatedAt);

            String effTitle = (book.getTitle() != null && !book.getTitle().trim().isEmpty() && !"Без названия".equals(book.getTitle().trim()))
                    ? book.getTitle()
                    : ((localTitle != null && !localTitle.trim().isEmpty()) ? localTitle : book.getTitle());
            String effAuthor = (book.getAuthor() != null && !book.getAuthor().trim().isEmpty())
                    ? book.getAuthor()
                    : (localAuthor != null ? localAuthor : book.getAuthor());
            String effAnnotation = (book.getAnnotation() != null && !book.getAnnotation().trim().isEmpty())
                    ? book.getAnnotation()
                    : (localAnnotation != null ? localAnnotation : book.getAnnotation());
            String effCoverUrl = isValidCoverUrl(book.getCoverUrl())
                    ? book.getCoverUrl().trim()
                    : (isValidCoverUrl(localCoverUrl) ? localCoverUrl.trim() : null);
            cv.put("title", effTitle);
            cv.put("author", effAuthor);
            cv.put("annotation", effAnnotation);
            if (effCoverUrl != null) {
                cv.put("cover_url", effCoverUrl);
            }
            if (localTotalChapters > 0) {
                cv.put("total_chapters", localTotalChapters);
            }
            if (effTitle != null) book.setTitle(effTitle);
            if (effAuthor != null) book.setAuthor(effAuthor);
            if (effAnnotation != null) book.setAnnotation(effAnnotation);
            if (effCoverUrl != null) book.setCoverUrl(effCoverUrl);
            cv.put("percent", effectivePercent);
            cv.put("current_chapter", effectiveChapter);
            cv.put("current_paragraph", effectiveParagraph);
            cv.put("shelf_type", targetShelf);
            cv.put("is_downloaded", effectiveDownloaded ? 1 : 0);
            cv.put("last_read_timestamp", effectiveTimestamp);

            String effSeriesUuid = (book.getSeriesUuid() != null && !book.getSeriesUuid().isEmpty()) ? book.getSeriesUuid() : localSeriesUuid;
            String effSeriesTitle = (book.getSeriesTitle() != null && !book.getSeriesTitle().isEmpty()) ? book.getSeriesTitle() : localSeriesTitle;
            int effSeriesOrder = book.getSeriesOrder() > 0 ? book.getSeriesOrder() : localSeriesOrder;
            String effSeriesOrderLabel = (book.getSeriesOrderLabel() != null && !book.getSeriesOrderLabel().isEmpty()) ? book.getSeriesOrderLabel() : localSeriesOrderLabel;
            int effSeriesTotal = book.getSeriesTotal() > 0 ? book.getSeriesTotal() : localSeriesTotal;
            String effAuthorUuids = (book.getAuthorUuids() != null && !book.getAuthorUuids().isEmpty()) ? book.getAuthorUuids() : localAuthorUuids;

            if (effSeriesUuid != null && !effSeriesUuid.isEmpty()) {
                cv.put("series_uuid", effSeriesUuid);
                book.setSeriesUuid(effSeriesUuid);
            }
            if (effSeriesTitle != null && !effSeriesTitle.isEmpty()) {
                cv.put("series_title", effSeriesTitle);
                book.setSeriesTitle(effSeriesTitle);
            }
            if (effSeriesOrder > 0) {
                cv.put("series_order", effSeriesOrder);
                book.setSeriesOrder(effSeriesOrder);
            }
            if (effSeriesOrderLabel != null && !effSeriesOrderLabel.isEmpty()) {
                cv.put("series_order_label", effSeriesOrderLabel);
                book.setSeriesOrderLabel(effSeriesOrderLabel);
            }
            if (effSeriesTotal > 0) {
                cv.put("series_total", effSeriesTotal);
                book.setSeriesTotal(effSeriesTotal);
            }
            if (effAuthorUuids != null && !effAuthorUuids.isEmpty()) {
                cv.put("author_uuids", effAuthorUuids);
                book.setAuthorUuids(effAuthorUuids);
            }
            if (localCoverPath != null && !localCoverPath.isEmpty()) {
                cv.put("local_cover_path", localCoverPath);
            }
            int effManuallyRemoved = book.isManuallyRemovedDownload() ? 1 : localManuallyRemoved;
            if (effManuallyRemoved == 1 && !effectiveDownloaded) {
                cv.put("manually_removed_download", 1);
            } else {
                cv.put("manually_removed_download", 0);
            }
            long effChanges = Math.max(book.getChangesCount(), localChangesCount);
            if (effChanges > 0) {
                cv.put("changes_count", effChanges);
            }
            boolean hasPendingMove = pendingShelfMove != null && !pendingShelfMove.isEmpty();
            if ("pending".equals(localStatus) && "removed".equals(localShelfType) && overrideShelfType == null) {
                cv.put("local_status", "pending");
                cv.put("shelf_type", "removed");
            } else if ("pending".equals(localStatus) && !serverIsNewerAndFurther && overrideShelfType == null) {
                cv.put("local_status", "pending");
                if (!hasPendingMove && localShelfType != null && !localShelfType.isEmpty()) {
                    cv.put("shelf_type", localShelfType);
                }
            } else if (book.getLocalStatus() != null && !book.getLocalStatus().isEmpty()) {
                cv.put("local_status", book.getLocalStatus());
            } else if (localStatus != null && !localStatus.isEmpty()) {
                cv.put("local_status", localStatus);
            }
            if (book.getUpdatedAtMs() > 0) {
                cv.put("updated_at", Math.max(book.getUpdatedAtMs(), localUpdatedAt));
            } else if (localUpdatedAt > 0) {
                cv.put("updated_at", localUpdatedAt);
            } else if (effectiveTimestamp > 0) {
                cv.put("updated_at", effectiveTimestamp);
            }
            long effAddedAt = book.getAddedAtMs() > 0 ? book.getAddedAtMs() : localAddedAt;
            if (effAddedAt > 0) {
                cv.put("added_at", effAddedAt);
            }

            db.insertWithOnConflict("books", null, cv, SQLiteDatabase.CONFLICT_REPLACE);

            if (effectivePercent > 0) {
                book.setPercent(effectivePercent);
                book.setCurrentChapterIndex(effectiveChapter);
                book.setCurrentParagraphIndex(effectiveParagraph);
                book.setCfi(effectiveCfi);
                book.setLastReadTimestamp(effectiveTimestamp);
                syncInitialCloudProgress(db, book, serverIsNewerAndFurther);
            }
        } catch (Exception e) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "saveOrUpdateBookInternal failed: " + e.getMessage());
        }
    }

    private void syncInitialCloudProgress(SQLiteDatabase db, Book book, boolean forceCloudUpdate) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT percent, timestamp, chapter_index, page_index, cfi, document_uuid FROM progress WHERE book_uuid = ?", new String[]{book.getUuid()});
            boolean shouldUpdate = true;
            double existingPercent = 0.0;
            int existingChapter = 0;
            int existingPage = 0;
            String existingCfi = null;
            String existingDocUuid = null;
            if (c != null && c.moveToFirst()) {
                existingPercent = c.getDouble(0);
                long existingTs = c.getLong(1);
                existingChapter = c.getInt(2);
                existingPage = c.getInt(3);
                existingCfi = c.getString(4);
                existingDocUuid = c.getString(5);

                boolean existingCorrupted = (existingPercent >= 99.0 && existingChapter == 0);
                if (existingCorrupted || forceCloudUpdate) {
                    shouldUpdate = true;
                } else {
                    // Локальный прогресс приоритетнее (forceCloudUpdate == false):
                    // сохраняем точный page_index, cfi и флаг is_synced локальной записи progress.
                    shouldUpdate = false;
                }
            }

            if (shouldUpdate) {
                ContentValues pCv = new ContentValues();
                pCv.put("book_uuid", book.getUuid());
                pCv.put("percent", book.getPercent());
                pCv.put("chapter_index", book.getCurrentChapterIndex());
                pCv.put("paragraph_index", book.getCurrentParagraphIndex());
                boolean keepExistingAnchor = (book.getCfi() == null || book.getCfi().isEmpty())
                        && existingCfi != null && !existingCfi.isEmpty()
                        && (book.getCurrentChapterIndex() == existingChapter
                        || (book.getCurrentChapterIndex() == 0 && Math.abs(book.getPercent() - existingPercent) <= 3.5));
                pCv.put("page_index", keepExistingAnchor ? existingPage : 0);
                if (book.getCfi() != null && !book.getCfi().isEmpty()) {
                    pCv.put("cfi", book.getCfi());
                } else if (keepExistingAnchor) {
                    pCv.put("cfi", existingCfi);
                } else if (forceCloudUpdate && book.getCurrentChapterIndex() == 0) {
                    pCv.putNull("cfi");
                }
                String docUuid = (book.getDocumentUuid() != null && !book.getDocumentUuid().isEmpty())
                        ? book.getDocumentUuid() : existingDocUuid;
                if (docUuid != null && !docUuid.isEmpty()) {
                    pCv.put("document_uuid", docUuid);
                }
                if (book.getLinkedAudioUuid() != null && !book.getLinkedAudioUuid().isEmpty()) {
                    pCv.put("linked_audio_uuid", book.getLinkedAudioUuid());
                }
                pCv.put("audio_percent", book.getAudioPercent());
                pCv.put("audio_updated_at", book.getAudioUpdatedAt());
                pCv.put("timestamp", book.getLastReadTimestamp() > 0 ? book.getLastReadTimestamp() : 0L);
                pCv.put("is_synced", 1);
                db.insertWithOnConflict("progress", null, pCv, SQLiteDatabase.CONFLICT_REPLACE);

                if (book.getPercent() > 0.0 && book.getPercent() < 99.0) {
                    ensureCloudSyncBookmarkInternal(db, book.getUuid(), book.getCurrentChapterIndex(), 0, book.getPercent());
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
    }

    public synchronized void ensureCloudSyncBookmark(String bookUuid, int chapterIndex, int pageIndex, double percent) {
        SQLiteDatabase db = getWritableDatabase();
        ensureCloudSyncBookmarkInternal(db, bookUuid, chapterIndex, pageIndex, percent);
    }

    private void ensureCloudSyncBookmarkInternal(SQLiteDatabase db, String bookUuid, int chapterIndex, int pageIndex, double percent) {
        Cursor bc = null;
        try {
            ensureBookmarksTable(db);
            bc = db.rawQuery("SELECT id FROM bookmarks WHERE book_uuid = ? AND title LIKE 'Облако%'", new String[]{bookUuid});
            boolean exists = (bc != null && bc.moveToFirst());
            long existingId = exists ? bc.getLong(0) : -1L;

            ContentValues bCv = new ContentValues();
            bCv.put("book_uuid", bookUuid);
            bCv.put("chapter_index", Math.max(0, chapterIndex));
            bCv.put("page_index", Math.max(0, pageIndex));
            String pctStr = String.format(java.util.Locale.getDefault(), "%.0f%%", percent);
            bCv.put("title", "Облако (" + pctStr + ")");
            bCv.put("snippet", "Место с другого устройства: Гл. " + (Math.max(0, chapterIndex) + 1) + ", " + pctStr);
            long now = System.currentTimeMillis();
            bCv.put("timestamp", now);
            bCv.put("created_at", now);

            if (exists && existingId > 0) {
                db.update("bookmarks", bCv, "id = ?", new String[]{String.valueOf(existingId)});
            } else {
                db.insert("bookmarks", null, bCv);
            }
        } catch (Exception ignored) {
        } finally {
            if (bc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(bc);
        }
    }

    public synchronized void updateBookDownloaded(String uuid, boolean isDownloaded) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("is_downloaded", isDownloaded ? 1 : 0);
        if (isDownloaded) {
            cv.put("manually_removed_download", 0);
        }
        db.update("books", cv, "uuid = ?", new String[]{uuid});

        if (isDownloaded) {
            Book b = getBookByUuid(uuid);
            if (b != null && b.getPercent() > 0.0 && b.getPercent() < 99.0) {
                ensureCloudSyncBookmarkInternal(db, uuid, b.getCurrentChapterIndex(), b.getCurrentParagraphIndex(), b.getPercent());
            }
        }
    }

    /**
     * Полностью сбрасывает статус локального скачивания книги в БД (books.is_downloaded = 0)
     * и удаляет осиротевшие строки из таблицы chapters, сохраняя полку, прогресс, закладки и цитаты.
     */
    public synchronized void clearBookDownloadedState(String uuid) {
        if (uuid == null || uuid.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ContentValues cv = new ContentValues();
            cv.put("is_downloaded", 0);
            db.update("books", cv, "uuid = ?", new String[]{uuid});
            db.delete("chapters", "book_uuid = ?", new String[]{uuid});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized void updateBookShelf(String uuid, String shelfType) {
        SQLiteDatabase db = getWritableDatabase();
        ensureHiddenBooksTable(db);
        ensureBookResetOverridesTable(db);
        db.delete("hidden_books", "uuid = ?", new String[]{uuid});
        String prevShelf = null;
        double prevPercent = 0.0;
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT shelf_type, percent FROM books WHERE uuid = ?", new String[]{uuid});
            if (c != null && c.moveToFirst()) {
                prevShelf = c.getString(0);
                prevPercent = c.getDouble(1);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("shelf_type", shelfType);
        if ("user_books".equals(prevShelf)) {
            cv.put("is_user_book", 1);
        }
        cv.put("last_read_timestamp", System.currentTimeMillis());
        if ("done".equals(shelfType)) {
            clearBookResetOverrideInternal(db, uuid);
        } else if ("to_read".equals(shelfType) || "reading".equals(shelfType)) {
            if ("done".equals(prevShelf) || prevPercent >= 99.0) {
                recordBookResetOverrideInternal(db, uuid, shelfType, now, "to_read".equals(shelfType));
                if ("to_read".equals(shelfType) && prevPercent >= 99.0) {
                    cv.put("percent", 0.0);
                    cv.put("current_chapter", 0);
                    cv.put("current_paragraph", 0);
                }
            }
        }
        db.update("books", cv, "uuid = ?", new String[]{uuid});
    }

    public synchronized void updateBookCardId(String uuid, String cardId) {
        if (uuid == null || uuid.isEmpty() || cardId == null || cardId.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("card_id", cardId);
        db.update("books", cv, "uuid = ?", new String[]{uuid});
    }

    public synchronized void updateBookDocumentUuid(String uuid, String docUuid) {
        if (uuid == null || uuid.isEmpty() || docUuid == null || docUuid.isEmpty() || docUuid.equals(uuid)) return;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("document_uuid", docUuid);
        db.update("books", cv, "uuid = ?", new String[]{uuid});
    }

    public synchronized String getBookDocumentUuid(String uuid) {
        if (uuid == null || uuid.isEmpty()) return null;
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = null;
        String docUuid = null;
        try {
            c = db.rawQuery("SELECT document_uuid FROM books WHERE uuid = ?", new String[]{uuid});
            if (c != null && c.moveToFirst()) {
                docUuid = c.getString(0);
            }
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return docUuid;
    }

    public synchronized void resetReadingProgress(String uuid) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureV13Tables(db);
            ensureHiddenBooksTable(db);
            ensureBookResetOverridesTable(db);
            db.delete("hidden_books", "uuid = ?", new String[]{uuid});
            long now = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
            ContentValues cv = new ContentValues();
            cv.put("percent", 0.0);
            cv.put("current_chapter", 0);
            cv.put("current_paragraph", 0);
            cv.put("cfi", "");
            cv.put("last_read_timestamp", now);
            cv.put("updated_at", now);
            cv.put("local_status", "pending");
            cv.put("shelf_type", "to_read");
            db.update("books", cv, "uuid = ?", new String[]{uuid});
            db.delete("progress", "book_uuid = ?", new String[]{uuid});
            db.delete("books_progress", "book_uuid = ?", new String[]{uuid});
            db.delete("books_reading", "book_uuid = ?", new String[]{uuid});
            db.delete("sync_queue", "book_uuid = ?", new String[]{uuid});
            ensurePendingShelfMovesTable(db);
            db.delete("pending_shelf_moves", "uuid = ?", new String[]{uuid});
            db.delete("bookmarks", "book_uuid = ? AND title LIKE 'Облако%'", new String[]{uuid});
            recordBookResetOverrideInternal(db, uuid, "to_read", now);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized void hideBook(String uuid) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureV13Tables(db);
            ensureHiddenBooksTable(db);
            ensureQuotesTable(db);
            boolean isUserUploaded = false;
            Cursor uc = null;
            try {
                uc = db.rawQuery("SELECT is_user_book, shelf_type FROM books WHERE uuid = ? LIMIT 1", new String[]{uuid});
                if (uc != null && uc.moveToFirst()) {
                    isUserUploaded = (uc.getInt(0) == 1) || "user_books".equals(uc.getString(1));
                }
            } finally {
                if (uc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(uc);
            }
            ContentValues cv = new ContentValues();
            cv.put("uuid", uuid);
            cv.put("removed_at", com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs());
            db.insertWithOnConflict("hidden_books", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            if (isUserUploaded) {
                java.util.Set<String> hiddenUserUuids = loadSyncMetaSetInternal("hidden_user_book_uuids");
                if (hiddenUserUuids.add(uuid)) {
                    saveSyncMetaSetInternal("hidden_user_book_uuids", hiddenUserUuids);
                }
            }

            db.delete("books", "uuid = ?", new String[]{uuid});
            db.delete("chapters", "book_uuid = ?", new String[]{uuid});
            db.delete("progress", "book_uuid = ?", new String[]{uuid});
            db.delete("books_progress", "book_uuid = ?", new String[]{uuid});
            db.delete("books_reading", "book_uuid = ?", new String[]{uuid});
            db.delete("bookmarks", "book_uuid = ?", new String[]{uuid});
            db.delete("quotes", "book_uuid = ?", new String[]{uuid});
            db.delete("sync_queue", "book_uuid = ?", new String[]{uuid});
            ensurePendingShelfMovesTable(db);
            db.delete("pending_shelf_moves", "uuid = ?", new String[]{uuid});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized void unhideBook(String uuid) {
        SQLiteDatabase db = getWritableDatabase();
        ensureHiddenBooksTable(db);
        db.delete("hidden_books", "uuid = ?", new String[]{uuid});
    }

    public synchronized boolean isBookHidden(String uuid) {
        SQLiteDatabase db = getReadableDatabase();
        ensureHiddenBooksTable(db);
        return isBookHiddenInternal(db, uuid);
    }

    private long getHiddenRemovedAtInternal(SQLiteDatabase db, String uuid) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT removed_at FROM hidden_books WHERE uuid = ?", new String[]{uuid});
            if (c != null && c.moveToFirst()) {
                return c.isNull(0) ? 0L : c.getLong(0);
            }
            return -1L;
        } catch (Exception e) {
            return -1L;
        } finally {
            if (c != null) c.close();
        }
    }

    private boolean isBookHiddenInternal(SQLiteDatabase db, String uuid) {
        return getHiddenRemovedAtInternal(db, uuid) >= 0L;
    }

    public synchronized void removeBook(String uuid) {
        hideBook(uuid);
    }

    private void ensureV12Tables(SQLiteDatabase db) {
        schemaManager.ensureV12Tables(db);
    }

    public synchronized void updateBookSeriesAndAuthorMeta(String bookUuid, String seriesUuid, String seriesTitle,
                                                           int seriesOrder, String seriesOrderLabel,
                                                           int seriesTotal, String authorUuids) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            if (seriesUuid != null && !seriesUuid.isEmpty()) cv.put("series_uuid", seriesUuid);
            if (seriesTitle != null && !seriesTitle.isEmpty()) cv.put("series_title", seriesTitle);
            if (seriesOrder > 0) cv.put("series_order", seriesOrder);
            if (seriesOrderLabel != null && !seriesOrderLabel.isEmpty()) cv.put("series_order_label", seriesOrderLabel);
            if (seriesTotal > 0) cv.put("series_total", seriesTotal);
            if (authorUuids != null && !authorUuids.isEmpty()) cv.put("author_uuids", authorUuids);
            if (cv.size() > 0) {
                db.update("books", cv, "uuid = ?", new String[]{bookUuid});
            }
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "updateBookSeriesAndAuthorMeta failed: " + t.getMessage());
        }
    }

    public synchronized void saveSeriesCache(com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails details) {
        if (details == null || details.uuid == null || details.uuid.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureV12Tables(db);
            ContentValues cv = new ContentValues();
            cv.put("series_uuid", details.uuid);
            cv.put("title", details.title != null ? details.title : "Серия");
            cv.put("authors", details.authors != null ? details.authors : "");
            cv.put("description", details.description != null ? details.description : "");
            cv.put("total_books", details.partsCount > 0 ? details.partsCount : details.parts.size());
            cv.put("following", details.following ? 1 : 0);
            cv.put("next_book_uuid", details.nextBookUuid != null ? details.nextBookUuid : "");
            cv.put("items_json", details.toItemsJson());
            cv.put("updated_at", System.currentTimeMillis());
            db.insertWithOnConflict("series_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "saveSeriesCache failed: " + t.getMessage());
        }
    }

    public synchronized com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails getSeriesCache(String seriesUuid) {
        if (seriesUuid == null || seriesUuid.isEmpty()) return null;
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            ensureV12Tables(db);
            c = db.rawQuery("SELECT series_uuid, title, authors, description, total_books, following, next_book_uuid, items_json FROM series_cache WHERE series_uuid = ?",
                    new String[]{seriesUuid});
            if (c != null && c.moveToFirst()) {
                com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails d = new com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails();
                d.uuid = c.getString(0);
                d.title = c.getString(1);
                d.authors = c.getString(2);
                d.description = c.getString(3);
                d.partsCount = c.getInt(4);
                d.following = (c.getInt(5) == 1);
                d.nextBookUuid = c.getString(6);
                String itemsJson = c.getString(7);
                d.parts = com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails.parseItemsJson(
                        itemsJson, d.uuid, d.title, d.partsCount);
                return d;
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return null;
    }

    public synchronized void saveBookshelvesByKind(String kind, List<com.onyx.yandexbooks.core.api.YandexBooksApiClient.BookshelfInfo> shelves) {
        if (kind == null) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureV12Tables(db);
            db.delete("user_bookshelves", "kind = ?", new String[]{kind});
            long now = System.currentTimeMillis();
            if (shelves != null) {
                for (com.onyx.yandexbooks.core.api.YandexBooksApiClient.BookshelfInfo s : shelves) {
                    if (s == null || s.uuid == null || s.uuid.isEmpty()) continue;
                    ContentValues cv = new ContentValues();
                    cv.put("uuid", s.uuid);
                    cv.put("title", s.title != null ? s.title : "Полка");
                    cv.put("kind", kind);
                    cv.put("books_count", s.booksCount);
                    cv.put("creator_name", s.creatorName != null ? s.creatorName : "");
                    cv.put("following", s.following ? 1 : 0);
                    cv.put("updated_at", now);
                    db.insertWithOnConflict("user_bookshelves", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized List<com.onyx.yandexbooks.core.api.YandexBooksApiClient.BookshelfInfo> getBookshelvesByKind(String kind) {
        List<com.onyx.yandexbooks.core.api.YandexBooksApiClient.BookshelfInfo> out = new ArrayList<>();
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            ensureV12Tables(db);
            c = db.rawQuery("SELECT uuid, title, kind, books_count, creator_name, following FROM user_bookshelves WHERE kind = ? ORDER BY title COLLATE NOCASE ASC",
                    new String[]{kind});
            while (c != null && c.moveToNext()) {
                com.onyx.yandexbooks.core.api.YandexBooksApiClient.BookshelfInfo s = new com.onyx.yandexbooks.core.api.YandexBooksApiClient.BookshelfInfo();
                s.uuid = c.getString(0);
                s.title = c.getString(1);
                s.kind = c.getString(2);
                s.booksCount = c.getInt(3);
                s.creatorName = c.getString(4);
                s.following = (c.getInt(5) == 1);
                s.editable = "own".equals(kind);
                out.add(s);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return out;
    }

    public synchronized List<com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails> getLibrarySeriesSummaries() {
        java.util.LinkedHashMap<String, com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails> map = new java.util.LinkedHashMap<>();
        SQLiteDatabase db = getReadableDatabase();
        ensureV12Tables(db);
        Cursor c = null;
        try {
            c = db.rawQuery(
                    "SELECT series_uuid, MAX(series_title), MAX(author), MAX(series_total), COUNT(*) " +
                            "FROM books WHERE series_uuid IS NOT NULL AND series_uuid != '' AND uuid != 'local_only_book' " +
                            "GROUP BY series_uuid ORDER BY MAX(last_read_timestamp) DESC",
                    null
            );
            while (c != null && c.moveToNext()) {
                com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails sd = new com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails();
                sd.uuid = c.getString(0);
                sd.title = c.getString(1);
                sd.authors = c.getString(2);
                int tot = c.getInt(3);
                int inLib = c.getInt(4);
                sd.partsCount = tot > 0 ? tot : inLib;
                map.put(sd.uuid, sd);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        Cursor sc = null;
        try {
            sc = db.rawQuery("SELECT series_uuid, title, authors, total_books, following FROM series_cache WHERE following = 1 ORDER BY updated_at DESC", null);
            while (sc != null && sc.moveToNext()) {
                String u = sc.getString(0);
                if (u == null || u.isEmpty()) continue;
                com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails existing = map.get(u);
                if (existing == null) {
                    com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails sd = new com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails();
                    sd.uuid = u;
                    sd.title = sc.getString(1);
                    sd.authors = sc.getString(2);
                    sd.partsCount = sc.getInt(3);
                    sd.following = true;
                    map.put(u, sd);
                } else {
                    existing.following = true;
                    if (existing.partsCount <= 0) existing.partsCount = sc.getInt(3);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (sc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(sc);
        }
        return new ArrayList<>(map.values());
    }

    public synchronized int getBooksCountByShelf(String shelfType) {
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = null;
        int count = 0;
        try {
            if ("all".equals(shelfType)) {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE uuid != 'local_only_book' AND (shelf_type IS NULL OR shelf_type != 'removed')", null);
            } else if ("downloaded".equals(shelfType)) {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE is_downloaded = 1 AND uuid != 'local_only_book' AND (shelf_type IS NULL OR shelf_type != 'removed')", null);
            } else if ("user_books".equals(shelfType)) {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE (is_user_book = 1 OR shelf_type = 'user_books') AND (shelf_type IS NULL OR shelf_type != 'removed')", null);
            } else if ("user_books_to_read".equals(shelfType)) {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE (is_user_book = 1 OR shelf_type = 'user_books') AND (shelf_type = 'to_read' OR shelf_type = 'user_books')", null);
            } else if ("user_books_reading".equals(shelfType)) {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE (is_user_book = 1 OR shelf_type = 'user_books') AND shelf_type = 'reading'", null);
            } else if ("user_books_done".equals(shelfType)) {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE (is_user_book = 1 OR shelf_type = 'user_books') AND shelf_type = 'done'", null);
            } else if ("series_count".equals(shelfType)) {
                ensureV12Tables(db);
                c = db.rawQuery(
                        "SELECT COUNT(DISTINCT su) FROM (" +
                                "SELECT series_uuid AS su FROM books WHERE series_uuid IS NOT NULL AND series_uuid != '' AND uuid != 'local_only_book' AND (shelf_type IS NULL OR shelf_type != 'removed') " +
                                "UNION SELECT series_uuid AS su FROM series_cache WHERE following = 1" +
                                ")", null);
            } else if ("followed_authors".equals(shelfType)) {
                if (!schemaManager.isV13TablesEnsured()) {
                    ensureV13Tables(getWritableDatabase());
                }
                try {
                    c = db.rawQuery("SELECT COUNT(*) FROM followed_authors", null);
                } catch (Throwable missingTbl) {
                    schemaManager.invalidateV13TablesEnsured();
                    ensureV13Tables(getWritableDatabase());
                    c = db.rawQuery("SELECT COUNT(*) FROM followed_authors", null);
                }
            } else if ("to_read".equals(shelfType)) {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE (shelf_type = 'to_read' OR (shelf_type = 'user_books' AND (percent IS NULL OR percent < 1.0))) AND uuid != 'local_only_book'", null);
            } else if ("reading".equals(shelfType) || "done".equals(shelfType)) {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE shelf_type = ? AND uuid != 'local_only_book'", new String[]{shelfType});
            } else {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE shelf_type = ?", new String[]{shelfType});
            }
            if (c != null && c.moveToFirst()) {
                count = c.getInt(0);
            }
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return count;
    }

    public synchronized Book getBookByUuid(String uuid) {
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = null;
        Book b = null;
        try {
            c = db.rawQuery("SELECT * FROM books WHERE uuid = ?", new String[]{uuid});
            if (c != null && c.moveToFirst()) {
                b = parseBookFromCursor(c);
            }
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return b;
    }

    public synchronized List<Book> getBooksByShelf(String shelfType) {
        return getBooksByShelf(shelfType, AppSettings.LIBRARY_SORT_UPDATED_AT);
    }

    public synchronized List<Book> getBooksByShelf(String shelfType, String sortMode) {
        List<Book> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String orderClause;
        if (AppSettings.LIBRARY_SORT_ADDED_AT.equals(sortMode)) {
            orderClause = "ORDER BY added_at DESC, updated_at DESC, last_read_timestamp DESC";
        } else if (AppSettings.LIBRARY_SORT_TITLE.equals(sortMode)) {
            orderClause = "ORDER BY title COLLATE NOCASE ASC, updated_at DESC";
        } else {
            orderClause = "ORDER BY updated_at DESC, last_read_timestamp DESC";
        }
        Cursor c = null;
        try {
            if ("all".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE uuid != 'local_only_book' AND (shelf_type IS NULL OR shelf_type != 'removed') " + orderClause, null);
            } else if ("all_reading".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE shelf_type = 'reading' AND uuid != 'local_only_book' " + orderClause, null);
            } else if ("all_to_read".equals(shelfType) || "to_read".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE (shelf_type = 'to_read' OR (shelf_type = 'user_books' AND (percent IS NULL OR percent < 1.0))) AND uuid != 'local_only_book' " + orderClause, null);
            } else if ("all_done".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE shelf_type = 'done' AND uuid != 'local_only_book' " + orderClause, null);
            } else if ("downloaded".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE is_downloaded = 1 AND uuid != 'local_only_book' AND (shelf_type IS NULL OR shelf_type != 'removed') " + orderClause, null);
            } else if ("user_books".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE (is_user_book = 1 OR shelf_type = 'user_books') AND (shelf_type IS NULL OR shelf_type != 'removed') " + orderClause, null);
            } else if ("user_books_to_read".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE (is_user_book = 1 OR shelf_type = 'user_books') AND (shelf_type = 'to_read' OR shelf_type = 'user_books') " + orderClause, null);
            } else if ("user_books_reading".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE (is_user_book = 1 OR shelf_type = 'user_books') AND shelf_type = 'reading' " + orderClause, null);
            } else if ("user_books_done".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE (is_user_book = 1 OR shelf_type = 'user_books') AND shelf_type = 'done' " + orderClause, null);
            } else if ("series:".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE series_uuid IS NOT NULL AND series_uuid != '' AND (shelf_type IS NULL OR shelf_type != 'removed') ORDER BY series_order ASC, last_read_timestamp DESC", null);
            } else if (shelfType != null && shelfType.startsWith("series:")) {
                String su = shelfType.substring("series:".length());
                c = db.rawQuery("SELECT * FROM books WHERE series_uuid = ? AND (shelf_type IS NULL OR shelf_type != 'removed') ORDER BY series_order ASC, last_read_timestamp DESC", new String[]{su});
            } else {
                c = db.rawQuery("SELECT * FROM books WHERE shelf_type = ? AND uuid != 'local_only_book' " + orderClause, new String[]{shelfType});
            }
            if (c != null) {
                while (c.moveToNext()) {
                    list.add(parseBookFromCursor(c));
                }
            }
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return list;
    }

    private Book parseBookFromCursor(Cursor c) {
        Book b = new Book();
        b.setUuid(c.getString(c.getColumnIndex("uuid")));
        b.setTitle(c.getString(c.getColumnIndex("title")));
        b.setAuthor(c.getString(c.getColumnIndex("author")));

        int annIdx = c.getColumnIndex("annotation");
        if (annIdx >= 0) {
            b.setAnnotation(c.getString(annIdx));
        }

        b.setCoverUrl(c.getString(c.getColumnIndex("cover_url")));
        b.setPercent(c.getDouble(c.getColumnIndex("percent")));

        int chIdx = c.getColumnIndex("current_chapter");
        if (chIdx >= 0) {
            b.setCurrentChapterIndex(c.getInt(chIdx));
        }
        int parIdx = c.getColumnIndex("current_paragraph");
        if (parIdx >= 0) {
            b.setCurrentParagraphIndex(c.getInt(parIdx));
        }

        b.setShelfType(c.getString(c.getColumnIndex("shelf_type")));
        b.setDownloaded(c.getInt(c.getColumnIndex("is_downloaded")) == 1);
        b.setLastReadTimestamp(c.getLong(c.getColumnIndex("last_read_timestamp")));

        int cardIdx = c.getColumnIndex("card_id");
        if (cardIdx >= 0) {
            b.setLibraryCardId(c.getString(cardIdx));
        }

        int docIdx = c.getColumnIndex("document_uuid");
        if (docIdx >= 0) {
            b.setDocumentUuid(c.getString(docIdx));
        }

        int cfiIdx = c.getColumnIndex("cfi");
        if (cfiIdx >= 0) {
            b.setCfi(c.getString(cfiIdx));
        }

        int fileUrlIdx = c.getColumnIndex("file_url");
        if (fileUrlIdx >= 0) {
            b.setFileUrl(c.getString(fileUrlIdx));
        }

        int userBookIdx = c.getColumnIndex("is_user_book");
        if (userBookIdx >= 0) {
            b.setUserBook(c.getInt(userBookIdx) == 1 || "user_books".equals(b.getShelfType()));
        } else {
            b.setUserBook("user_books".equals(b.getShelfType()) || (b.getFileUrl() != null && !b.getFileUrl().isEmpty()));
        }

        int audioUuidIdx = c.getColumnIndex("linked_audio_uuid");
        if (audioUuidIdx >= 0) {
            b.setLinkedAudioUuid(c.getString(audioUuidIdx));
        }

        int audioPctIdx = c.getColumnIndex("audio_percent");
        if (audioPctIdx >= 0) {
            b.setAudioPercent(c.getDouble(audioPctIdx));
        }

        int audioUpdIdx = c.getColumnIndex("audio_updated_at");
        if (audioUpdIdx >= 0) {
            b.setAudioUpdatedAt(c.getLong(audioUpdIdx));
        }

        int sUuidIdx = c.getColumnIndex("series_uuid");
        if (sUuidIdx >= 0) b.setSeriesUuid(c.getString(sUuidIdx));
        int sTitleIdx = c.getColumnIndex("series_title");
        if (sTitleIdx >= 0) b.setSeriesTitle(c.getString(sTitleIdx));
        int sOrderIdx = c.getColumnIndex("series_order");
        if (sOrderIdx >= 0) b.setSeriesOrder(c.getInt(sOrderIdx));
        int sOrderLblIdx = c.getColumnIndex("series_order_label");
        if (sOrderLblIdx >= 0) b.setSeriesOrderLabel(c.getString(sOrderLblIdx));
        int sTotIdx = c.getColumnIndex("series_total");
        if (sTotIdx >= 0) b.setSeriesTotal(c.getInt(sTotIdx));
        int authUuidsIdx = c.getColumnIndex("author_uuids");
        if (authUuidsIdx >= 0) b.setAuthorUuids(c.getString(authUuidsIdx));
        int ccIdx = c.getColumnIndex("changes_count");
        if (ccIdx >= 0) b.setChangesCount(c.getLong(ccIdx));
        int lsIdx = c.getColumnIndex("local_status");
        if (lsIdx >= 0) b.setLocalStatus(c.getString(lsIdx));
        int updIdx = c.getColumnIndex("updated_at");
        if (updIdx >= 0) b.setUpdatedAtMs(c.getLong(updIdx));
        int addIdx = c.getColumnIndex("added_at");
        if (addIdx >= 0) b.setAddedAtMs(c.getLong(addIdx));
        int mrdIdx = c.getColumnIndex("manually_removed_download");
        if (mrdIdx >= 0) b.setManuallyRemovedDownload(c.getInt(mrdIdx) == 1);

        return b;
    }

    public synchronized void saveChapters(String bookUuid, List<Chapter> chapters) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("chapters", "book_uuid = ?", new String[]{bookUuid});
            for (Chapter ch : chapters) {
                ContentValues cv = new ContentValues();
                cv.put("id", ch.getId());
                cv.put("book_uuid", bookUuid);
                cv.put("chapter_index", ch.getChapterIndex());
                cv.put("title", ch.getTitle());
                cv.put("is_downloaded", 1);
                cv.put("original_opf_spine_index", ch.getOriginalOpfSpineIndex());
                cv.put("opf_item_id", ch.getOpfItemId());
                cv.put("char_count", ch.getCharCount());
                db.insertWithOnConflict("chapters", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized List<Chapter> getChapters(String bookUuid) {
        List<Chapter> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT * FROM chapters WHERE book_uuid = ? ORDER BY chapter_index ASC", new String[]{bookUuid});
            if (c != null) {
                while (c.moveToNext()) {
                    Chapter ch = new Chapter();
                    ch.setId(c.getString(c.getColumnIndex("id")));
                    ch.setBookUuid(c.getString(c.getColumnIndex("book_uuid")));
                    ch.setChapterIndex(c.getInt(c.getColumnIndex("chapter_index")));
                    ch.setTitle(c.getString(c.getColumnIndex("title")));
                    int opfIdxCol = c.getColumnIndex("original_opf_spine_index");
                    if (opfIdxCol >= 0) ch.setOriginalOpfSpineIndex(c.getInt(opfIdxCol));
                    int opfIdCol = c.getColumnIndex("opf_item_id");
                    if (opfIdCol >= 0) ch.setOpfItemId(c.getString(opfIdCol));
                    int charCountCol = c.getColumnIndex("char_count");
                    if (charCountCol >= 0) ch.setCharCount(c.getInt(charCountCol));
                    list.add(ch);
                }
            }
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return list;
    }

    public synchronized void saveProgress(ReadingProgress progress) {
        if (progress == null || progress.getBookUuid() == null || progress.getBookUuid().isEmpty()) return;
        try {
            internalSaveProgress(progress);
        } catch (Throwable t) {
            android.util.Log.e("DatabaseHelper", "Failed to save progress, applying schema auto-heal", t);
            com.onyx.yandexbooks.core.diag.DiagLogger.e("DatabaseHelper", "saveProgress auto-heal", t);
            try {
                SQLiteDatabase db = getWritableDatabase();
                ensureSchemaMigration(db);
                internalSaveProgress(progress);
            } catch (Throwable fallbackErr) {
                android.util.Log.e("DatabaseHelper", "Critical: saveProgress fallback failed", fallbackErr);
                com.onyx.yandexbooks.core.diag.DiagLogger.e("DatabaseHelper", "saveProgress fallback failed", fallbackErr);
            }
        }
    }

    private void internalSaveProgress(ReadingProgress progress) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("book_uuid", progress.getBookUuid());
        cv.put("percent", progress.getPercent());
        cv.put("chapter_index", progress.getChapterIndex());
        cv.put("paragraph_index", progress.getParagraphIndex());
        cv.put("page_index", progress.getPageIndex());
        cv.put("timestamp", progress.getTimestamp());
        cv.put("is_synced", progress.isSyncedWithServer() ? 1 : 0);
        if (progress.getCfi() != null && !progress.getCfi().isEmpty()) {
            cv.put("cfi", progress.getCfi());
        }
        if (progress.getDocumentUuid() != null && !progress.getDocumentUuid().isEmpty()) {
            cv.put("document_uuid", progress.getDocumentUuid());
        }
        if (progress.getLinkedAudioUuid() != null && !progress.getLinkedAudioUuid().isEmpty()) {
            cv.put("linked_audio_uuid", progress.getLinkedAudioUuid());
        }
        if (progress.getAudioPercent() > 0.0 || progress.getAudioUpdatedAt() > 0L) {
            cv.put("audio_percent", progress.getAudioPercent());
            cv.put("audio_updated_at", progress.getAudioUpdatedAt());
        }
        int updatedRows = db.update("progress", cv, "book_uuid = ?", new String[]{progress.getBookUuid()});
        if (updatedRows == 0) {
            db.insertWithOnConflict("progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        }

        String existingShelf = null;
        Cursor sc = null;
        try {
            sc = db.rawQuery("SELECT shelf_type FROM books WHERE uuid = ?", new String[]{progress.getBookUuid()});
            if (sc != null && sc.moveToFirst()) {
                existingShelf = sc.getString(0);
            }
        } finally {
            if (sc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(sc);
        }

        // Также обновляем процент, главы и таймштамп в таблице books (не перетираем статус полок to_read/done/removed/user_books)
        ContentValues bookCv = new ContentValues();
        bookCv.put("percent", progress.getPercent());
        bookCv.put("current_chapter", progress.getChapterIndex());
        bookCv.put("current_paragraph", progress.getParagraphIndex());
        long effTs = progress.getTimestamp() > 0L
                ? progress.getTimestamp()
                : (!progress.isSyncedWithServer() ? System.currentTimeMillis() : 0L);
        if (effTs > 0L) {
            bookCv.put("last_read_timestamp", effTs);
            bookCv.put("updated_at", effTs);
        }
        if ("user_books".equals(existingShelf)) {
            bookCv.put("is_user_book", 1);
        }
        if (existingShelf == null || existingShelf.isEmpty()
                || "catalog".equals(existingShelf) || "search".equals(existingShelf)) {
            if (progress.getPercent() >= 99.0 && (progress.getChapterIndex() > 0 || progress.getPercent() >= 99.9)) {
                bookCv.put("shelf_type", "done");
                clearBookResetOverrideInternal(db, progress.getBookUuid());
            } else {
                bookCv.put("shelf_type", "reading");
            }
        }
        if (progress.getLibraryCardId() != null && !progress.getLibraryCardId().isEmpty()) {
            bookCv.put("card_id", progress.getLibraryCardId());
        }
        if (progress.getCfi() != null && !progress.getCfi().isEmpty()) {
            bookCv.put("cfi", progress.getCfi());
        }
        if (progress.getDocumentUuid() != null && !progress.getDocumentUuid().isEmpty()) {
            bookCv.put("document_uuid", progress.getDocumentUuid());
        }
        if (progress.getLinkedAudioUuid() != null && !progress.getLinkedAudioUuid().isEmpty()) {
            bookCv.put("linked_audio_uuid", progress.getLinkedAudioUuid());
        }
        if (progress.getAudioPercent() > 0.0 || progress.getAudioUpdatedAt() > 0L) {
            bookCv.put("audio_percent", progress.getAudioPercent());
            bookCv.put("audio_updated_at", progress.getAudioUpdatedAt());
        }
        db.update("books", bookCv, "uuid = ?", new String[]{progress.getBookUuid()});
    }

    public synchronized ReadingProgress getProgress(String bookUuid) {
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = null;
        ReadingProgress p = null;
        try {
            c = db.rawQuery("SELECT * FROM progress WHERE book_uuid = ?", new String[]{bookUuid});
            if (c != null && c.moveToFirst()) {
                p = new ReadingProgress();
                p.setBookUuid(c.getString(c.getColumnIndex("book_uuid")));
                p.setPercent(c.getDouble(c.getColumnIndex("percent")));
                p.setChapterIndex(c.getInt(c.getColumnIndex("chapter_index")));
                p.setParagraphIndex(c.getInt(c.getColumnIndex("paragraph_index")));
                p.setPageIndex(c.getInt(c.getColumnIndex("page_index")));
                p.setTimestamp(c.getLong(c.getColumnIndex("timestamp")));
                p.setSyncedWithServer(c.getInt(c.getColumnIndex("is_synced")) == 1);
                int cfiIdx = c.getColumnIndex("cfi");
                if (cfiIdx >= 0) p.setCfi(c.getString(cfiIdx));
                int docIdx = c.getColumnIndex("document_uuid");
                if (docIdx >= 0) p.setDocumentUuid(c.getString(docIdx));
                int auUuidIdx = c.getColumnIndex("linked_audio_uuid");
                if (auUuidIdx >= 0) p.setLinkedAudioUuid(c.getString(auUuidIdx));
                int auPctIdx = c.getColumnIndex("audio_percent");
                if (auPctIdx >= 0) p.setAudioPercent(c.getDouble(auPctIdx));
                int auUpdIdx = c.getColumnIndex("audio_updated_at");
                if (auUpdIdx >= 0) p.setAudioUpdatedAt(c.getLong(auUpdIdx));
            }
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        if (p != null) {
            Cursor bc = null;
            try {
                bc = db.rawQuery("SELECT card_id, document_uuid, cfi, linked_audio_uuid, audio_percent, audio_updated_at FROM books WHERE uuid = ?", new String[]{bookUuid});
                if (bc != null && bc.moveToFirst()) {
                    String cardId = bc.getString(0);
                    if (cardId != null && !cardId.isEmpty()) p.setLibraryCardId(cardId);
                    if (p.getDocumentUuid() == null || p.getDocumentUuid().isEmpty()) {
                        String dUuid = bc.getString(1);
                        if (dUuid != null && !dUuid.isEmpty()) p.setDocumentUuid(dUuid);
                    }
                    if (p.getCfi() == null || p.getCfi().isEmpty()) {
                        String savedCfi = bc.getString(2);
                        if (savedCfi != null && !savedCfi.isEmpty()) p.setCfi(savedCfi);
                    }
                    if (p.getLinkedAudioUuid() == null || p.getLinkedAudioUuid().isEmpty()) {
                        String bAudio = bc.getString(3);
                        if (bAudio != null && !bAudio.isEmpty()) p.setLinkedAudioUuid(bAudio);
                    }
                    if (p.getAudioPercent() <= 0.0) p.setAudioPercent(bc.getDouble(4));
                    if (p.getAudioUpdatedAt() <= 0L) p.setAudioUpdatedAt(bc.getLong(5));
                }
            } catch (Exception ignored) {
            } finally {
                if (bc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(bc);
            }
        }
        return p;
    }

    public synchronized void enqueueOfflineProgress(ReadingProgress p) {
        if (p == null || p.getBookUuid() == null || p.getBookUuid().isEmpty()
                || p.getBookUuid().startsWith("__local_")) return;
        try {
            internalEnqueueOfflineProgress(p);
        } catch (Throwable t) {
            android.util.Log.e("DatabaseHelper", "Failed to enqueue offline progress, applying schema auto-heal", t);
            try {
                SQLiteDatabase db = getWritableDatabase();
                ensureSchemaMigration(db);
                internalEnqueueOfflineProgress(p);
            } catch (Throwable fallbackErr) {
                android.util.Log.e("DatabaseHelper", "Critical: enqueueOfflineProgress fallback failed", fallbackErr);
            }
        }
    }

    private void internalEnqueueOfflineProgress(ReadingProgress p) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("book_uuid", p.getBookUuid());
        cv.put("percent", p.getPercent());
        cv.put("chapter_index", p.getChapterIndex());
        cv.put("paragraph_index", p.getParagraphIndex());
        cv.put("timestamp", p.getTimestamp());
        if (p.getCfi() != null && !p.getCfi().isEmpty()) {
            cv.put("cfi", p.getCfi());
        }
        if (p.getDocumentUuid() != null && !p.getDocumentUuid().isEmpty()) {
            cv.put("document_uuid", p.getDocumentUuid());
        }
        // Заменяем старую запись в очереди, сохраняя только свежую позицию
        db.delete("sync_queue", "book_uuid = ?", new String[]{p.getBookUuid()});
        db.insert("sync_queue", null, cv);
    }

    public synchronized void removeFromSyncQueue(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        db.delete("sync_queue", "book_uuid = ?", new String[]{bookUuid});
    }

    public synchronized void markProgressSynced(String bookUuid, long timestamp) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("is_synced", 1);
        db.update("progress", cv, "book_uuid = ? AND timestamp <= ?", new String[]{bookUuid, String.valueOf(timestamp)});
    }

    public synchronized List<ReadingProgress> getUnsyncedProgressList() {
        java.util.Map<String, ReadingProgress> byBook = new java.util.LinkedHashMap<>();
        SQLiteDatabase db = getReadableDatabase();

        // 1. Очередь sync_queue
        List<ReadingProgress> queue = getPendingSyncQueue();
        for (ReadingProgress qp : queue) {
            if (qp != null && qp.getBookUuid() != null && !qp.getBookUuid().isEmpty()) {
                byBook.put(qp.getBookUuid(), qp);
            }
        }

        // 2. Несинхронизированные записи из таблицы progress (is_synced == 0):
        //    если в progress запись новее, чем в sync_queue, отправляем и подтверждаем свежую метку,
        //    чтобы устаревшая строка sync_queue не зацикливалась.
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT * FROM progress WHERE is_synced = 0", null);
            if (c != null) {
                while (c.moveToNext()) {
                    String uuid = c.getString(c.getColumnIndex("book_uuid"));
                    if (uuid != null && !uuid.startsWith("__local_")) {
                        long ts = c.getLong(c.getColumnIndex("timestamp"));
                        ReadingProgress existing = byBook.get(uuid);
                        if (existing != null && existing.getTimestamp() >= ts) {
                            continue;
                        }
                        ReadingProgress p = new ReadingProgress();
                        p.setBookUuid(uuid);
                        p.setPercent(c.getDouble(c.getColumnIndex("percent")));
                        p.setChapterIndex(c.getInt(c.getColumnIndex("chapter_index")));
                        p.setParagraphIndex(c.getInt(c.getColumnIndex("paragraph_index")));
                        p.setPageIndex(c.getInt(c.getColumnIndex("page_index")));
                        p.setTimestamp(ts);
                        int cfiCol = c.getColumnIndex("cfi");
                        if (cfiCol >= 0) {
                            String cfiVal = c.getString(cfiCol);
                            if (cfiVal != null && !cfiVal.isEmpty()) p.setCfi(cfiVal);
                        }
                        int docCol = c.getColumnIndex("document_uuid");
                        if (docCol >= 0) {
                            String docVal = c.getString(docCol);
                            if (docVal != null && !docVal.isEmpty()) p.setDocumentUuid(docVal);
                        }
                        p.setSyncedWithServer(false);

                        Cursor bc = null;
                        try {
                            bc = db.rawQuery("SELECT card_id, document_uuid, cfi FROM books WHERE uuid = ?", new String[]{uuid});
                            if (bc != null && bc.moveToFirst()) {
                                String cardId = bc.getString(0);
                                if (cardId != null && !cardId.isEmpty()) {
                                    p.setLibraryCardId(cardId);
                                }
                                if (p.getDocumentUuid() == null || p.getDocumentUuid().isEmpty()) {
                                    String bDoc = bc.getString(1);
                                    if (bDoc != null && !bDoc.isEmpty()) p.setDocumentUuid(bDoc);
                                }
                                if (p.getCfi() == null || p.getCfi().isEmpty()) {
                                    String bCfi = bc.getString(2);
                                    if (bCfi != null && !bCfi.isEmpty()) p.setCfi(bCfi);
                                }
                            }
                        } catch (Exception ignored) {
                        } finally {
                            if (bc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(bc);
                        }

                        byBook.put(uuid, p);
                    }
                }
            }
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return new ArrayList<>(byBook.values());
    }

    public synchronized List<ReadingProgress> getPendingSyncQueue() {
        List<ReadingProgress> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT * FROM sync_queue ORDER BY timestamp ASC", null);
            if (c != null) {
                while (c.moveToNext()) {
                    ReadingProgress p = new ReadingProgress();
                    p.setBookUuid(c.getString(c.getColumnIndex("book_uuid")));
                    p.setPercent(c.getDouble(c.getColumnIndex("percent")));
                    p.setChapterIndex(c.getInt(c.getColumnIndex("chapter_index")));
                    p.setParagraphIndex(c.getInt(c.getColumnIndex("paragraph_index")));
                    p.setTimestamp(c.getLong(c.getColumnIndex("timestamp")));
                    int cfiCol = c.getColumnIndex("cfi");
                    if (cfiCol >= 0) {
                        String cfiVal = c.getString(cfiCol);
                        if (cfiVal != null && !cfiVal.isEmpty()) p.setCfi(cfiVal);
                    }
                    int docCol = c.getColumnIndex("document_uuid");
                    if (docCol >= 0) {
                        String docVal = c.getString(docCol);
                        if (docVal != null && !docVal.isEmpty()) p.setDocumentUuid(docVal);
                    }
                    Cursor bc = null;
                    try {
                        bc = db.rawQuery("SELECT card_id, document_uuid, cfi FROM books WHERE uuid = ?", new String[]{p.getBookUuid()});
                        if (bc != null && bc.moveToFirst()) {
                            String cardId = bc.getString(0);
                            if (cardId != null && !cardId.isEmpty()) {
                                p.setLibraryCardId(cardId);
                            }
                            if (p.getDocumentUuid() == null || p.getDocumentUuid().isEmpty()) {
                                String bDoc = bc.getString(1);
                                if (bDoc != null && !bDoc.isEmpty()) p.setDocumentUuid(bDoc);
                            }
                            if (p.getCfi() == null || p.getCfi().isEmpty()) {
                                String bCfi = bc.getString(2);
                                if (bCfi != null && !bCfi.isEmpty()) p.setCfi(bCfi);
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (bc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(bc);
                    }
                    list.add(p);
                }
            }
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return list;
    }

    public synchronized void clearSyncQueue() {
        SQLiteDatabase db = getWritableDatabase();
        db.delete("sync_queue", null, null);
    }

    public static class Bookmark {
        public long id;
        public String bookUuid;
        public int chapterIndex;
        public int pageIndex;
        public String title;
        public String snippet;
        public long timestamp;
    }

    public synchronized long addBookmark(String bookUuid, int chapterIndex, int pageIndex, String title, String snippet) {
        return bookmarkQuoteDao.addBookmark(bookUuid, chapterIndex, pageIndex, title, snippet);
    }

    public synchronized List<Bookmark> getBookmarks(String bookUuid) {
        return bookmarkQuoteDao.getBookmarks(bookUuid);
    }

    public synchronized void deleteBookmark(long id) {
        bookmarkQuoteDao.deleteBookmark(id);
    }

    public synchronized long insertQuote(Quote quote) {
        return bookmarkQuoteDao.insertQuote(quote);
    }

    public synchronized List<Quote> getQuotesForBook(String bookUuid) {
        return bookmarkQuoteDao.getQuotesForBook(bookUuid);
    }

    public synchronized List<Quote> getQuotesForChapter(String bookUuid, int chapterIndex) {
        return bookmarkQuoteDao.getQuotesForChapter(bookUuid, chapterIndex);
    }

    public synchronized void deleteQuote(long id) {
        bookmarkQuoteDao.deleteQuote(id);
    }

    public synchronized void markQuoteSynced(long id, String remoteQuoteUuid) {
        bookmarkQuoteDao.markQuoteSynced(id, remoteQuoteUuid);
    }

    public synchronized void upsertCloudQuotes(String bookUuid, List<Quote> cloudQuotes) {
        bookmarkQuoteDao.upsertCloudQuotes(bookUuid, cloudQuotes);
    }

    public synchronized void replaceSyncedCloudQuotes(String bookUuid, List<Quote> personalCloudQuotes) {
        bookmarkQuoteDao.replaceSyncedCloudQuotes(bookUuid, personalCloudQuotes);
    }

    public synchronized void updateQuoteLocation(long id, int chapterIndex, int startOffset, int endOffset) {
        bookmarkQuoteDao.updateQuoteLocation(id, chapterIndex, startOffset, endOffset);
    }

    public synchronized void purgeLegacyCloudQuotesIfNeeded(AppSettings settings) {
        bookmarkQuoteDao.purgeLegacyCloudQuotesIfNeeded(settings);
    }

    private void ensureV13Tables(SQLiteDatabase db) {
        schemaManager.ensureV13Tables(db);
    }

    public synchronized String getSyncMeta(String key, String defaultVal) {
        if (key == null || key.isEmpty()) return defaultVal;
        Cursor c = null;
        try {
            if (!schemaManager.isV13TablesEnsured()) {
                ensureV13Tables(getWritableDatabase());
            }
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT meta_value FROM sync_meta WHERE meta_key = ?", new String[]{key});
            if (c != null && c.moveToFirst()) {
                String v = c.getString(0);
                return v != null ? v : defaultVal;
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return defaultVal;
    }

    public synchronized void setSyncMeta(String key, String value) {
        if (key == null || key.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureV13Tables(db);
            ContentValues cv = new ContentValues();
            cv.put("meta_key", key);
            cv.put("meta_value", value != null ? value : "");
            db.insertWithOnConflict("sync_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "setSyncMeta failed: " + t.getMessage());
        }
    }

    public synchronized void updateMaxLibraryChangesCount(long changesCount) {
        if (changesCount <= 0L) return;
        long currentMeta = 0L;
        try {
            currentMeta = Long.parseLong(getSyncMeta("rest_max_changes_count", "0"));
        } catch (NumberFormatException nfe) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "Invalid rest_max_changes_count: " + nfe.getMessage());
        }
        if (changesCount > currentMeta) {
            setSyncMeta("rest_max_changes_count", String.valueOf(changesCount));
        }
    }

    public synchronized long getMaxLibraryChangesCount() {
        long maxMeta = 0L;
        try {
            maxMeta = Long.parseLong(getSyncMeta("rest_max_changes_count", "0"));
        } catch (NumberFormatException nfe) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "Invalid rest_max_changes_count: " + nfe.getMessage());
        }
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT MAX(changes_count) FROM books WHERE changes_count IS NOT NULL", null);
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                return Math.max(maxMeta, c.getLong(0));
            }
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "getMaxLibraryChangesCount failed: " + t.getMessage());
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return maxMeta;
    }

    public synchronized List<Book> getPendingBooksForPush() {
        List<Book> out = new ArrayList<>();
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT * FROM books WHERE local_status = 'pending' AND uuid != 'local_only_book' AND uuid NOT LIKE '__local_%' AND (is_user_book = 0 OR (card_id IS NOT NULL AND card_id != ''))", null);
            if (c != null) {
                while (c.moveToNext()) {
                    out.add(parseBookFromCursor(c));
                }
            }
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "getPendingBooksForPush failed: " + t.getMessage());
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return out;
    }

    public synchronized void markBookLocalStatus(String bookUuid, String shelfType, String localStatus, long updatedAtMs) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureBookResetOverridesTable(db);
            String prevShelf = null;
            Cursor c = null;
            try {
                c = db.rawQuery("SELECT shelf_type FROM books WHERE uuid = ?", new String[]{bookUuid});
                if (c != null && c.moveToFirst()) prevShelf = c.getString(0);
            } finally {
                if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
            }
            ContentValues cv = new ContentValues();
            if (shelfType != null && !shelfType.isEmpty()) cv.put("shelf_type", shelfType);
            if (localStatus != null && !localStatus.isEmpty()) cv.put("local_status", localStatus);
            if (updatedAtMs > 0) {
                cv.put("updated_at", updatedAtMs);
                cv.put("last_read_timestamp", updatedAtMs);
            }
            db.update("books", cv, "uuid = ?", new String[]{bookUuid});
            if ("done".equals(shelfType)) {
                clearBookResetOverrideInternal(db, bookUuid);
            } else if (("reading".equals(shelfType) || "to_read".equals(shelfType)) && "done".equals(prevShelf)) {
                long ts = updatedAtMs > 0 ? updatedAtMs : com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
                recordBookResetOverrideInternal(db, bookUuid, shelfType, ts, "to_read".equals(shelfType));
            }
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "markBookLocalStatus failed: " + t.getMessage());
        }
    }

    public synchronized void markBookPendingDelete(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        Book existing = getBookByUuid(bookUuid);
        String cid = (existing != null) ? existing.getLibraryCardId() : null;
        boolean hasServerCard = (existing != null) && (existing.getChangesCount() > 0L
                || (cid != null && !cid.isEmpty() && !cid.equals(bookUuid)));
        if (!hasServerCard) {
            hideBook(bookUuid);
            return;
        }
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("shelf_type", "removed");
            cv.put("local_status", "pending");
            cv.put("updated_at", com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs());
            db.update("books", cv, "uuid = ?", new String[]{bookUuid});
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "markBookPendingDelete failed: " + t.getMessage());
        }
    }

    public synchronized void upsertPendingBookToLibrary(Book book, String shelfType) {
        if (book == null || book.getUuid() == null || book.getUuid().isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureHiddenBooksTable(db);
            db.delete("hidden_books", "uuid = ?", new String[]{book.getUuid()});
            long nowMs = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
            Book existing = getBookByUuid(book.getUuid());
            if (existing == null) {
                ContentValues cv = new ContentValues();
                cv.put("uuid", book.getUuid());
                cv.put("title", book.getTitle() != null ? book.getTitle() : "Без названия");
                cv.put("author", book.getAuthor() != null ? book.getAuthor() : "");
                cv.put("annotation", book.getAnnotation() != null ? book.getAnnotation() : "");
                cv.put("cover_url", book.getCoverUrl() != null ? book.getCoverUrl() : "");
                cv.put("percent", book.getPercent());
                cv.put("current_chapter", book.getCurrentChapterIndex());
                cv.put("current_paragraph", book.getCurrentParagraphIndex());
                cv.put("shelf_type", shelfType != null ? shelfType : "reading");
                cv.put("is_downloaded", book.isDownloaded() ? 1 : 0);
                cv.put("last_read_timestamp", nowMs);
                cv.put("updated_at", nowMs);
                cv.put("added_at", nowMs);
                cv.put("changes_count", 0L);
                cv.put("local_status", "pending");
                if (book.getDocumentUuid() != null) cv.put("document_uuid", book.getDocumentUuid());
                if (book.getLibraryCardId() != null) cv.put("card_id", book.getLibraryCardId());
                if (book.getFileUrl() != null) cv.put("file_url", book.getFileUrl());
                if (book.isUserBook()) cv.put("is_user_book", 1);
                if (book.getCfi() != null) cv.put("cfi", book.getCfi());
                if (book.getSeriesUuid() != null) cv.put("series_uuid", book.getSeriesUuid());
                if (book.getSeriesTitle() != null) cv.put("series_title", book.getSeriesTitle());
                if (book.getSeriesOrder() > 0) cv.put("series_order", book.getSeriesOrder());
                if (book.getSeriesOrderLabel() != null) cv.put("series_order_label", book.getSeriesOrderLabel());
                if (book.getSeriesTotal() > 0) cv.put("series_total", book.getSeriesTotal());
                if (book.getAuthorUuids() != null) cv.put("author_uuids", book.getAuthorUuids());
                db.insertWithOnConflict("books", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            } else {
                String effShelf = shelfType != null ? shelfType : existing.getShelfType();
                markBookLocalStatus(book.getUuid(), effShelf, "pending", nowMs);
                ContentValues extra = new ContentValues();
                if (book.isDownloaded() && !existing.isDownloaded()) {
                    extra.put("is_downloaded", 1);
                    extra.put("manually_removed_download", 0);
                }
                if (book.getDocumentUuid() != null && !book.getDocumentUuid().isEmpty()) {
                    extra.put("document_uuid", book.getDocumentUuid());
                }
                if (book.getCfi() != null && !book.getCfi().isEmpty()) {
                    extra.put("cfi", book.getCfi());
                }
                if (book.getPercent() > existing.getPercent()) {
                    extra.put("percent", book.getPercent());
                }
                if (extra.size() > 0) {
                    db.update("books", extra, "uuid = ?", new String[]{book.getUuid()});
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Применение карточки из REST incremental_sync/full_sync по правилам v6.89:
     * - локальный "pending" при удалении с сервера ВСЕГДА удаляется;
     * - локальный "pending" при обновлении перезаписывается состоянием/прогрессом только если remote.percent > local.percent,
     *   а метаданные самой книги (обложка, название, автор, серия) обновляются всегда.
     */
    public synchronized void applyRemoteLibraryCardWithConflictRules(Book remoteBook, boolean isRemoved) {
        applyRemoteLibraryCardWithConflictRulesTracked(remoteBook, isRemoved);
    }

    public synchronized boolean applyRemoteLibraryCardWithConflictRulesTracked(Book remoteBook, boolean isRemoved) {
        if (remoteBook == null || remoteBook.getUuid() == null || remoteBook.getUuid().isEmpty()) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        boolean changed = false;
        try {
            ensureV13Tables(db);
            ensurePendingShelfMovesTable(db);
            ensureBookResetOverridesTable(db);
            ensureHiddenBooksTable(db);
            Book local = getBookByUuid(remoteBook.getUuid());
            if (isRemoved || remoteBook.isRemoved() || "removed".equals(remoteBook.getShelfType())) {
                deleteBookCascadeInternal(db, remoteBook.getUuid());
                db.setTransactionSuccessful();
                return local != null;
            }
            if (local == null) {
                remoteBook.setLocalStatus("updated");
                saveOrUpdateBookInternal(db, remoteBook, null);
                changed = (getBookByUuid(remoteBook.getUuid()) != null);
                db.setTransactionSuccessful();
                return changed;
            }
            if ("pending".equals(local.getLocalStatus())) {
                long remoteActMs = Math.max(remoteBook.getUpdatedAtMs(), remoteBook.getLastReadTimestamp());
                long localUpdMs = local.getUpdatedAtMs();
                long[] resetState = getBookResetOverrideStateInternal(db, remoteBook.getUuid());
                boolean resetProtected = resetState[0] > 0L
                        && ("done".equals(remoteBook.getShelfType()) || remoteBook.getPercent() >= 95.0)
                        && (resetState[1] == 1L || remoteActMs <= resetState[0] + 60_000L);
                boolean notDeletedLocally = !"removed".equals(local.getShelfType());
                boolean explicitDoneProtected = "done".equals(local.getShelfType()) && !"done".equals(remoteBook.getShelfType());
                boolean timestampAllows = (localUpdMs <= 0L || remoteActMs <= 0L || remoteActMs >= localUpdMs);
                boolean remoteFurther = notDeletedLocally && !explicitDoneProtected && !resetProtected
                        && timestampAllows && (remoteBook.getPercent() > local.getPercent());
                ContentValues cv = new ContentValues();
                if (remoteBook.getLibraryCardId() != null && !remoteBook.getLibraryCardId().isEmpty()) {
                    cv.put("card_id", remoteBook.getLibraryCardId());
                }
                if (remoteBook.getChangesCount() > 0 && remoteBook.getChangesCount() > local.getChangesCount()) {
                    cv.put("changes_count", remoteBook.getChangesCount());
                }
                if (remoteBook.getTitle() != null && !remoteBook.getTitle().isEmpty()) cv.put("title", remoteBook.getTitle());
                if (remoteBook.getAuthor() != null && !remoteBook.getAuthor().isEmpty()) cv.put("author", remoteBook.getAuthor());
                if (remoteBook.getCoverUrl() != null && isValidCoverUrl(remoteBook.getCoverUrl())) cv.put("cover_url", remoteBook.getCoverUrl().trim());
                if (remoteBook.getDocumentUuid() != null && !remoteBook.getDocumentUuid().isEmpty()) cv.put("document_uuid", remoteBook.getDocumentUuid());
                if (remoteBook.getSeriesUuid() != null && !remoteBook.getSeriesUuid().isEmpty()) cv.put("series_uuid", remoteBook.getSeriesUuid());
                if (remoteBook.getSeriesTitle() != null && !remoteBook.getSeriesTitle().isEmpty()) cv.put("series_title", remoteBook.getSeriesTitle());
                if (remoteBook.getSeriesOrder() > 0) cv.put("series_order", remoteBook.getSeriesOrder());
                if (remoteBook.getSeriesOrderLabel() != null && !remoteBook.getSeriesOrderLabel().isEmpty()) cv.put("series_order_label", remoteBook.getSeriesOrderLabel());
                if (remoteBook.getSeriesTotal() > 0) cv.put("series_total", remoteBook.getSeriesTotal());
                if (remoteBook.getAuthorUuids() != null && !remoteBook.getAuthorUuids().isEmpty()) cv.put("author_uuids", remoteBook.getAuthorUuids());
                if (remoteBook.getAddedAtMs() > 0) cv.put("added_at", remoteBook.getAddedAtMs());
                if (remoteBook.getLinkedAudioUuid() != null && !remoteBook.getLinkedAudioUuid().isEmpty()) {
                    cv.put("linked_audio_uuid", remoteBook.getLinkedAudioUuid());
                }
                if (remoteBook.getAudioUpdatedAt() > local.getAudioUpdatedAt()
                        || (remoteBook.getAudioPercent() > local.getAudioPercent()
                            && remoteBook.getAudioUpdatedAt() >= local.getAudioUpdatedAt())) {
                    cv.put("audio_percent", remoteBook.getAudioPercent());
                    cv.put("audio_updated_at", Math.max(remoteBook.getAudioUpdatedAt(), local.getAudioUpdatedAt()));
                }
                if (remoteFurther) {
                    long winTs = Math.max(remoteBook.getUpdatedAtMs(), remoteBook.getLastReadTimestamp());
                    cv.put("shelf_type", remoteBook.getShelfType());
                    cv.put("percent", remoteBook.getPercent());
                    if (remoteBook.getCurrentChapterIndex() >= 0) cv.put("current_chapter", remoteBook.getCurrentChapterIndex());
                    if (remoteBook.getCurrentParagraphIndex() >= 0) cv.put("current_paragraph", remoteBook.getCurrentParagraphIndex());
                    if (winTs > 0) cv.put("last_read_timestamp", winTs);
                    if (remoteBook.getCfi() != null && !remoteBook.getCfi().isEmpty()) cv.put("cfi", remoteBook.getCfi());
                    cv.put("updated_at", winTs);
                    cv.put("local_status", "updated");
                    db.delete("pending_shelf_moves", "uuid = ?", new String[]{remoteBook.getUuid()});
                    db.delete("sync_queue", "book_uuid = ?", new String[]{remoteBook.getUuid()});
                    ReadingProgress winRp = new ReadingProgress(
                            remoteBook.getUuid(),
                            remoteBook.getPercent(),
                            Math.max(0, remoteBook.getCurrentChapterIndex()),
                            Math.max(0, remoteBook.getCurrentParagraphIndex()),
                            0,
                            winTs > 0 ? winTs : com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs()
                    );
                    winRp.setCfi(remoteBook.getCfi());
                    winRp.setDocumentUuid(remoteBook.getDocumentUuid());
                    winRp.setLibraryCardId(remoteBook.getLibraryCardId());
                    winRp.setSyncedWithServer(true);
                    internalSaveProgress(winRp);

                    ContentValues bpCv = new ContentValues();
                    bpCv.put("book_uuid", remoteBook.getUuid());
                    bpCv.put("document_uuid", remoteBook.getDocumentUuid() != null ? remoteBook.getDocumentUuid() : "");
                    bpCv.put("cfi_start", remoteBook.getCfi() != null ? remoteBook.getCfi() : "");
                    bpCv.put("cfi_end", remoteBook.getCfi() != null ? remoteBook.getCfi() : "");
                    bpCv.put("progress", remoteBook.getPercent());
                    bpCv.put("read_at_ms", winTs);
                    bpCv.put("source", "REMOTE_REST");
                    db.insertWithOnConflict("books_progress", null, bpCv, SQLiteDatabase.CONFLICT_REPLACE);
                }
                if (cv.size() > 0) {
                    db.update("books", cv, "uuid = ?", new String[]{remoteBook.getUuid()});
                    changed = true;
                }
            } else {
                boolean hasUnsyncedLocal = false;
                for (String uq : new String[]{
                        "SELECT 1 FROM sync_queue WHERE book_uuid = ? LIMIT 1",
                        "SELECT 1 FROM progress WHERE book_uuid = ? AND is_synced = 0 LIMIT 1",
                        "SELECT 1 FROM books_reading WHERE book_uuid = ? LIMIT 1",
                        "SELECT 1 FROM pending_shelf_moves WHERE uuid = ? LIMIT 1",
                        "SELECT 1 FROM hidden_books WHERE uuid = ? LIMIT 1"
                }) {
                    Cursor uc = null;
                    try {
                        uc = db.rawQuery(uq, new String[]{remoteBook.getUuid()});
                        if (uc != null && uc.moveToFirst()) {
                            hasUnsyncedLocal = true;
                            break;
                        }
                    } finally {
                        if (uc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(uc);
                    }
                }
                boolean shelfMismatch = hasRemoteShelfMismatchRequiringReconcile(
                        local.getShelfType(), remoteBook.getShelfType());
                boolean audioMetaUpdated = (remoteBook.getLinkedAudioUuid() != null && !remoteBook.getLinkedAudioUuid().isEmpty()
                        && (local.getLinkedAudioUuid() == null || local.getLinkedAudioUuid().isEmpty()))
                        || (remoteBook.getAudioUpdatedAt() > local.getAudioUpdatedAt())
                        || (remoteBook.getAudioPercent() > local.getAudioPercent()
                            && remoteBook.getAudioUpdatedAt() >= local.getAudioUpdatedAt());
                if (hasUnsyncedLocal) {
                    saveOrUpdateBookInternal(db, remoteBook, null);
                    changed = true;
                } else if (local.getChangesCount() != remoteBook.getChangesCount()
                        || remoteBook.getChangesCount() == 0L
                        || shelfMismatch
                        || audioMetaUpdated) {
                    remoteBook.setLocalStatus("updated");
                    long[] resetState = getBookResetOverrideStateInternal(db, remoteBook.getUuid());
                    long resetTs = resetState[0];
                    boolean resetPending = resetTs > 0L
                            && (remoteBook.getUpdatedAtMs() <= resetTs + 60_000L
                            || (resetState[1] == 1L && ("done".equals(remoteBook.getShelfType()) || remoteBook.getPercent() >= 95.0)));
                    if (!resetPending && remoteBook.getChangesCount() > 0L
                            && (remoteBook.getChangesCount() != local.getChangesCount() || shelfMismatch)
                            && remoteBook.getShelfType() != null && !remoteBook.getShelfType().isEmpty()) {
                        // При updated-статусе на клиенте изменение server changes_count (или расхождение полки при совпавшем changes_count)
                        // авторитетно (в т.ч. done -> reading / откат), но прогресс не должен откатываться назад
                        // относительно более свежего GraphQL/локального progress/books_progress или терять суб-абзацную страницу.
                        long effTs = Math.max(remoteBook.getUpdatedAtMs(), remoteBook.getLastReadTimestamp());
                        long localBpTs = 0L;
                        Cursor lbc = null;
                        try {
                            lbc = db.rawQuery("SELECT read_at_ms FROM books_progress WHERE book_uuid = ?", new String[]{remoteBook.getUuid()});
                            if (lbc != null && lbc.moveToFirst()) localBpTs = lbc.getLong(0);
                        } finally {
                            if (lbc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(lbc);
                        }
                        ReadingProgress locProg = getProgress(remoteBook.getUuid());
                        long localProgTs = Math.max(localBpTs, locProg != null ? locProg.getTimestamp() : 0L);
                        boolean remoteTsFresherOrEqual = (effTs <= 0L || localProgTs <= 0L || effTs >= localProgTs);

                        int parsedCh = Math.max(0, remoteBook.getCurrentChapterIndex());
                        int parsedPar = Math.max(0, remoteBook.getCurrentParagraphIndex());
                        if (remoteBook.getCfi() != null && !remoteBook.getCfi().isEmpty()) {
                            com.onyx.yandexbooks.core.api.YandexBooksApiClient.CfiPosition pos =
                                    com.onyx.yandexbooks.core.api.YandexBooksApiClient.parseCfiPosition(remoteBook.getCfi());
                            parsedCh = pos.chapterIndex;
                            parsedPar = pos.paragraphIndex;
                        }
                        boolean preserveExactPage = shouldPreserveLocalExactPage(
                                locProg, parsedCh, parsedPar, remoteBook.getShelfType());
                        boolean corruptedPercent = (remoteBook.getPercent() >= 99.0
                                && parsedCh == 0
                                && !"done".equals(remoteBook.getShelfType()));
                        boolean remoteHasNoProgressOverLocal = "reading".equals(remoteBook.getShelfType())
                                && !"done".equals(local.getShelfType())
                                && remoteBook.getPercent() <= 0.01
                                && (remoteBook.getCfi() == null || remoteBook.getCfi().isEmpty())
                                && (local.getPercent() > 0.01 || (local.getCfi() != null && !local.getCfi().isEmpty()));
                        boolean applyProgressFields = !corruptedPercent && remoteTsFresherOrEqual && !remoteHasNoProgressOverLocal;
                        ContentValues cv = new ContentValues();
                        boolean isProtectedUserBook = local.isUserBook() || "user_books".equals(local.getShelfType());
                        if (!corruptedPercent) {
                            if (!isProtectedUserBook) {
                                cv.put("shelf_type", remoteBook.getShelfType());
                            }
                            if (applyProgressFields) {
                                int saveCh = preserveExactPage ? locProg.getChapterIndex() : parsedCh;
                                int savePar = preserveExactPage ? locProg.getParagraphIndex() : parsedPar;
                                double savePct = preserveExactPage ? locProg.getPercent() : remoteBook.getPercent();
                                cv.put("percent", savePct);
                                if (remoteBook.getCfi() != null && !remoteBook.getCfi().isEmpty()) {
                                    cv.put("cfi", remoteBook.getCfi());
                                }
                                cv.put("current_chapter", saveCh);
                                cv.put("current_paragraph", savePar);
                                if (effTs > 0) {
                                    cv.put("updated_at", effTs);
                                    cv.put("last_read_timestamp", effTs);
                                }
                            } else if (effTs > 0) {
                                cv.put("updated_at", Math.max(effTs, localProgTs));
                            }
                        }
                        if (remoteBook.getLibraryCardId() != null && !remoteBook.getLibraryCardId().isEmpty()) {
                            cv.put("card_id", remoteBook.getLibraryCardId());
                        }
                        cv.put("changes_count", remoteBook.getChangesCount());
                        if (remoteBook.getTitle() != null && !remoteBook.getTitle().isEmpty()) cv.put("title", remoteBook.getTitle());
                        if (remoteBook.getAuthor() != null && !remoteBook.getAuthor().isEmpty()) cv.put("author", remoteBook.getAuthor());
                        if (remoteBook.getCoverUrl() != null && isValidCoverUrl(remoteBook.getCoverUrl())) cv.put("cover_url", remoteBook.getCoverUrl().trim());
                        if (remoteBook.getDocumentUuid() != null && !remoteBook.getDocumentUuid().isEmpty()) cv.put("document_uuid", remoteBook.getDocumentUuid());
                        if (remoteBook.getSeriesUuid() != null && !remoteBook.getSeriesUuid().isEmpty()) cv.put("series_uuid", remoteBook.getSeriesUuid());
                        if (remoteBook.getSeriesTitle() != null && !remoteBook.getSeriesTitle().isEmpty()) cv.put("series_title", remoteBook.getSeriesTitle());
                        if (remoteBook.getSeriesOrder() > 0) cv.put("series_order", remoteBook.getSeriesOrder());
                        if (remoteBook.getSeriesOrderLabel() != null && !remoteBook.getSeriesOrderLabel().isEmpty()) cv.put("series_order_label", remoteBook.getSeriesOrderLabel());
                        if (remoteBook.getSeriesTotal() > 0) cv.put("series_total", remoteBook.getSeriesTotal());
                        if (remoteBook.getAuthorUuids() != null && !remoteBook.getAuthorUuids().isEmpty()) cv.put("author_uuids", remoteBook.getAuthorUuids());
                        if (remoteBook.getAddedAtMs() > 0) cv.put("added_at", remoteBook.getAddedAtMs());
                        if (remoteBook.getLinkedAudioUuid() != null && !remoteBook.getLinkedAudioUuid().isEmpty()) {
                            cv.put("linked_audio_uuid", remoteBook.getLinkedAudioUuid());
                        }
                        if (audioMetaUpdated) {
                            cv.put("audio_percent", remoteBook.getAudioPercent());
                            cv.put("audio_updated_at", Math.max(remoteBook.getAudioUpdatedAt(), local.getAudioUpdatedAt()));
                        }
                        cv.put("local_status", "updated");
                        db.update("books", cv, "uuid = ?", new String[]{remoteBook.getUuid()});

                        if (applyProgressFields) {
                            long progTs = effTs > 0
                                    ? effTs
                                    : com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
                            int saveCh = preserveExactPage ? locProg.getChapterIndex() : parsedCh;
                            int savePar = preserveExactPage ? locProg.getParagraphIndex() : parsedPar;
                            int savePg = preserveExactPage ? locProg.getPageIndex() : 0;
                            double savePct = preserveExactPage ? locProg.getPercent() : remoteBook.getPercent();
                            ReadingProgress syncRp = new ReadingProgress(
                                    remoteBook.getUuid(),
                                    savePct,
                                    saveCh,
                                    savePar,
                                    savePg,
                                    progTs
                            );
                            syncRp.setCfi(remoteBook.getCfi());
                            syncRp.setDocumentUuid(remoteBook.getDocumentUuid());
                            syncRp.setLibraryCardId(remoteBook.getLibraryCardId());
                            syncRp.setSyncedWithServer(true);
                            internalSaveProgress(syncRp);

                            ContentValues bpCv = new ContentValues();
                            bpCv.put("book_uuid", remoteBook.getUuid());
                            bpCv.put("document_uuid", remoteBook.getDocumentUuid() != null ? remoteBook.getDocumentUuid() : "");
                            bpCv.put("cfi_start", remoteBook.getCfi() != null ? remoteBook.getCfi() : "");
                            bpCv.put("cfi_end", remoteBook.getCfi() != null ? remoteBook.getCfi() : "");
                            bpCv.put("progress", remoteBook.getPercent());
                            bpCv.put("read_at_ms", progTs);
                            bpCv.put("source", "REMOTE_REST");
                            db.insertWithOnConflict("books_progress", null, bpCv, SQLiteDatabase.CONFLICT_REPLACE);
                        } else if (audioMetaUpdated) {
                            ContentValues aProgCv = new ContentValues();
                            if (remoteBook.getLinkedAudioUuid() != null && !remoteBook.getLinkedAudioUuid().isEmpty()) {
                                aProgCv.put("linked_audio_uuid", remoteBook.getLinkedAudioUuid());
                            }
                            aProgCv.put("audio_percent", remoteBook.getAudioPercent());
                            aProgCv.put("audio_updated_at", Math.max(remoteBook.getAudioUpdatedAt(), local.getAudioUpdatedAt()));
                            db.update("progress", aProgCv, "book_uuid = ?", new String[]{remoteBook.getUuid()});
                        }
                    } else if (!resetPending && audioMetaUpdated && local.getChangesCount() > 0L
                            && local.getChangesCount() == remoteBook.getChangesCount() && !shelfMismatch) {
                        ContentValues aCv = new ContentValues();
                        if (remoteBook.getLinkedAudioUuid() != null && !remoteBook.getLinkedAudioUuid().isEmpty()) {
                            aCv.put("linked_audio_uuid", remoteBook.getLinkedAudioUuid());
                        }
                        aCv.put("audio_percent", remoteBook.getAudioPercent());
                        aCv.put("audio_updated_at", Math.max(remoteBook.getAudioUpdatedAt(), local.getAudioUpdatedAt()));
                        if (remoteBook.getUpdatedAtMs() > local.getUpdatedAtMs()) {
                            aCv.put("updated_at", remoteBook.getUpdatedAtMs());
                        }
                        db.update("books", aCv, "uuid = ?", new String[]{remoteBook.getUuid()});
                        ContentValues aProgCv = new ContentValues();
                        if (remoteBook.getLinkedAudioUuid() != null && !remoteBook.getLinkedAudioUuid().isEmpty()) {
                            aProgCv.put("linked_audio_uuid", remoteBook.getLinkedAudioUuid());
                        }
                        aProgCv.put("audio_percent", remoteBook.getAudioPercent());
                        aProgCv.put("audio_updated_at", Math.max(remoteBook.getAudioUpdatedAt(), local.getAudioUpdatedAt()));
                        db.update("progress", aProgCv, "book_uuid = ?", new String[]{remoteBook.getUuid()});
                    } else {
                        saveOrUpdateBookInternal(db, remoteBook, null);
                    }
                    changed = true;
                }
            }
            db.setTransactionSuccessful();
            return changed;
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.e("DatabaseHelper", "applyRemoteLibraryCardWithConflictRules failed", t);
            return false;
        } finally {
            db.endTransaction();
        }
    }

    /**
     * 3-стороннее слияние (DiffSynchronizer) после успешного POST/PUT карточки:
     * если пользователь изменил полку/прогресс во время сетевого запроса, локальная правка сохраняется со статусом "pending".
     */
    public synchronized void applyPushResponseWith3WayMerge(Book oldSnapshot, Book serverResponse) {
        if (oldSnapshot == null || oldSnapshot.getUuid() == null || oldSnapshot.getUuid().isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Book currentDb = getBookByUuid(oldSnapshot.getUuid());
            if (currentDb == null) {
                db.setTransactionSuccessful();
                return;
            }
            com.onyx.yandexbooks.core.sync.SyncEngineFSM.MergeOutcome merged =
                    com.onyx.yandexbooks.core.sync.SyncEngineFSM.resolvePushResponse3WayMerge(
                            oldSnapshot, currentDb, serverResponse);
            if (merged == null) {
                db.setTransactionSuccessful();
                return;
            }

            ContentValues cv = new ContentValues();
            if (merged.cardId != null) {
                cv.put("card_id", merged.cardId);
            }
            if (merged.changesCount > 0L) {
                cv.put("changes_count", merged.changesCount);
            }
            if (merged.updatedAtMs > 0L) {
                cv.put("updated_at", merged.updatedAtMs);
            }
            if (merged.shelfType != null) {
                cv.put("shelf_type", merged.shelfType);
            }
            if (merged.applyPercent) {
                cv.put("percent", merged.percent);
            }
            cv.put("local_status", merged.localStatus);
            db.update("books", cv, "uuid = ?", new String[]{oldSnapshot.getUuid()});
            if (merged.applyPercent && merged.percent > currentDb.getPercent()) {
                ContentValues pCv = new ContentValues();
                pCv.put("percent", merged.percent);
                db.update("progress", pCv, "book_uuid = ? AND percent < ?",
                        new String[]{oldSnapshot.getUuid(), String.valueOf(merged.percent)});
            }
            if (!merged.localChangedInFlight && oldSnapshot.getShelfType() != null) {
                clearPendingShelfMoveIfMatches(oldSnapshot.getUuid(), oldSnapshot.getShelfType());
            }
            db.setTransactionSuccessful();
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.e("DatabaseHelper", "applyPushResponseWith3WayMerge failed", t);
        } finally {
            db.endTransaction();
        }
    }

    public synchronized List<String> pruneCatalogBooksAbsentFromSnapshot(java.util.Set<String> activeSnapshotUuids) {
        List<String> removedUuids = new ArrayList<>();
        if (activeSnapshotUuids == null || activeSnapshotUuids.isEmpty()) return removedUuids;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        Cursor c = null;
        try {
            ensureV13Tables(db);
            ensurePendingShelfMovesTable(db);
            ensureBookResetOverridesTable(db);
            ensureHiddenBooksTable(db);
            ensureQuotesTable(db);
            java.util.Set<String> protectedUuids = new java.util.HashSet<>();
            for (String q : new String[]{
                    "SELECT DISTINCT book_uuid FROM sync_queue",
                    "SELECT DISTINCT uuid FROM pending_shelf_moves",
                    "SELECT DISTINCT book_uuid FROM books_reading",
                    "SELECT DISTINCT book_uuid FROM progress WHERE is_synced = 0",
                    "SELECT DISTINCT uuid FROM book_reset_overrides WHERE needs_cloud_reset = 1"
            }) {
                Cursor qc = null;
                try {
                    qc = db.rawQuery(q, null);
                    while (qc != null && qc.moveToNext()) {
                        String pu = qc.getString(0);
                        if (pu != null && !pu.isEmpty()) {
                            protectedUuids.add(pu);
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (qc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(qc);
                }
            }
            c = db.rawQuery("SELECT uuid FROM books WHERE local_status != 'pending' AND is_user_book = 0 AND uuid != 'local_only_book'", null);
            while (c != null && c.moveToNext()) {
                String u = c.getString(0);
                if (u != null && !u.isEmpty() && !activeSnapshotUuids.contains(u) && !protectedUuids.contains(u)) {
                    removedUuids.add(u);
                }
            }
            if (c != null) { c.close(); c = null; }
            for (int i = 0; i < removedUuids.size(); i++) {
                deleteBookCascadeInternal(db, removedUuids.get(i));
            }
            db.setTransactionSuccessful();
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.e("DatabaseHelper", "pruneCatalogBooksAbsentFromSnapshot failed", t);
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
            db.endTransaction();
        }
        return removedUuids;
    }

    public synchronized void replaceFollowedSeries(List<com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails> seriesList) {
        if (seriesList == null) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureV12Tables(db);
            ContentValues clearCv = new ContentValues();
            clearCv.put("following", 0);
            db.update("series_cache", clearCv, "following = 1", null);
            long now = System.currentTimeMillis();
            for (int i = 0; i < seriesList.size(); i++) {
                com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails d = seriesList.get(i);
                if (d == null || d.uuid == null || d.uuid.isEmpty()) continue;
                com.onyx.yandexbooks.core.api.YandexBooksApiClient.SeriesDetails existing = getSeriesCache(d.uuid);
                if (existing != null && d.parts.isEmpty() && !existing.parts.isEmpty()) {
                    d.parts = existing.parts;
                }
                if ((d.authors == null || d.authors.isEmpty()) && existing != null && existing.authors != null) {
                    d.authors = existing.authors;
                }
                ContentValues cv = new ContentValues();
                cv.put("series_uuid", d.uuid);
                cv.put("title", d.title != null ? d.title : "Серия");
                cv.put("authors", d.authors != null ? d.authors : "");
                cv.put("description", d.description != null ? d.description : "");
                cv.put("total_books", d.partsCount > 0 ? d.partsCount : d.parts.size());
                cv.put("following", 1);
                cv.put("next_book_uuid", d.nextBookUuid != null ? d.nextBookUuid : "");
                cv.put("items_json", d.toItemsJson());
                cv.put("updated_at", now);
                db.insertWithOnConflict("series_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.e("DatabaseHelper", "replaceFollowedSeries failed", t);
        } finally {
            db.endTransaction();
        }
    }

    public synchronized void deleteBookSafely(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            deleteBookCascadeInternal(db, bookUuid);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    @Override
    public synchronized boolean deleteBookIfStillRemoved(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT shelf_type FROM books WHERE uuid = ?", new String[]{bookUuid});
            if (c != null && c.moveToFirst()) {
                String shelf = c.getString(0);
                if (!"removed".equals(shelf)) {
                    db.setTransactionSuccessful();
                    return false;
                }
            }
            deleteBookCascadeInternal(db, bookUuid);
            db.setTransactionSuccessful();
            return true;
        } finally {
            if (c != null) c.close();
            db.endTransaction();
        }
    }

    private void deleteBookCascadeInternal(SQLiteDatabase db, String uuid) {
        ensureV13Tables(db);
        ensurePendingShelfMovesTable(db);
        ensureBookResetOverridesTable(db);
        ensureHiddenBooksTable(db);
        ensureQuotesTable(db);
        db.delete("books", "uuid = ?", new String[]{uuid});
        db.delete("chapters", "book_uuid = ?", new String[]{uuid});
        db.delete("progress", "book_uuid = ?", new String[]{uuid});
        db.delete("books_progress", "book_uuid = ?", new String[]{uuid});
        db.delete("books_reading", "book_uuid = ?", new String[]{uuid});
        db.delete("bookmarks", "book_uuid = ?", new String[]{uuid});
        db.delete("quotes", "book_uuid = ?", new String[]{uuid});
        db.delete("sync_queue", "book_uuid = ?", new String[]{uuid});
        db.delete("pending_shelf_moves", "uuid = ?", new String[]{uuid});
        db.delete("hidden_books", "uuid = ?", new String[]{uuid});
        db.delete("book_reset_overrides", "uuid = ?", new String[]{uuid});
    }

    public synchronized void insertReadingOutboxAndUpdateProgress(ReadingOutboxRow row, ReadingProgress progress) {
        insertReadingOutboxAndUpdateProgressChecked(row, progress);
    }

    public synchronized boolean insertReadingOutboxAndUpdateProgressChecked(ReadingOutboxRow row, ReadingProgress progress) {
        if (row == null || row.bookUuid == null || row.bookUuid.isEmpty()) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureV13Tables(db);
            ContentValues outCv = new ContentValues();
            outCv.put("book_uuid", row.bookUuid);
            outCv.put("document_uuid", row.documentUuid != null ? row.documentUuid : "");
            outCv.put("cfi_start", row.cfiStart != null ? row.cfiStart : "");
            outCv.put("cfi_end", row.cfiEnd != null ? row.cfiEnd : "");
            outCv.put("read_at_ms", row.readAtMs);
            outCv.put("timezone_id", row.timezoneId != null ? row.timezoneId : java.util.TimeZone.getDefault().getID());
            outCv.put("timespent_ms", Math.max(0L, row.timespentMs));
            outCv.put("session_id", row.sessionId != null ? row.sessionId : "");
            outCv.put("consumption_type", row.consumptionType != null ? row.consumptionType : "CONSUMPTION");
            db.insert("books_reading", null, outCv);

            ContentValues bpCv = new ContentValues();
            bpCv.put("book_uuid", row.bookUuid);
            bpCv.put("document_uuid", row.documentUuid != null ? row.documentUuid : "");
            bpCv.put("cfi_start", row.cfiStart != null ? row.cfiStart : "");
            bpCv.put("cfi_end", row.cfiEnd != null ? row.cfiEnd : "");
            bpCv.put("progress", progress != null ? progress.getPercent() : 0.0);
            bpCv.put("read_at_ms", row.readAtMs);
            bpCv.put("source", "LOCAL_CONSUMPTION");
            db.insertWithOnConflict("books_progress", null, bpCv, SQLiteDatabase.CONFLICT_REPLACE);

            if (progress != null) {
                internalSaveProgress(progress);
            }
            recordReadingStatsSliceInternal(db, row.bookUuid, null, null, row.sessionId, row.readAtMs, row.timespentMs);
            db.setTransactionSuccessful();
            return true;
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.e("DatabaseHelper", "insertReadingOutboxAndUpdateProgress failed", t);
            return false;
        } finally {
            db.endTransaction();
        }
    }

    public synchronized List<ReadingOutboxRow> getReadingOutboxBatch(int limit) {
        List<ReadingOutboxRow> out = new ArrayList<>();
        Cursor c = null;
        try {
            if (!schemaManager.isV13TablesEnsured()) {
                ensureV13Tables(getWritableDatabase());
            }
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT id, book_uuid, document_uuid, cfi_start, cfi_end, read_at_ms, timezone_id, timespent_ms, session_id, consumption_type FROM books_reading ORDER BY id ASC LIMIT ?", new String[]{String.valueOf(Math.max(1, limit))});
            while (c != null && c.moveToNext()) {
                ReadingOutboxRow r = new ReadingOutboxRow();
                r.id = c.getLong(0);
                r.bookUuid = c.getString(1);
                r.documentUuid = c.getString(2);
                r.cfiStart = c.getString(3);
                r.cfiEnd = c.getString(4);
                r.readAtMs = c.getLong(5);
                r.timezoneId = c.getString(6);
                r.timespentMs = c.getLong(7);
                r.sessionId = c.getString(8);
                r.consumptionType = c.getString(9);
                out.add(r);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return out;
    }

    public synchronized int getReadingOutboxCount() {
        Cursor c = null;
        try {
            if (!schemaManager.isV13TablesEnsured()) {
                ensureV13Tables(getWritableDatabase());
            }
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT COUNT(*) FROM books_reading", null);
            if (c != null && c.moveToFirst()) return c.getInt(0);
        } catch (Throwable ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return 0;
    }

    public synchronized void deleteReadingOutboxByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (Long id : ids) {
                if (id != null && id > 0) {
                    db.delete("books_reading", "id = ?", new String[]{String.valueOf(id)});
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized BookProgressV3 getBookProgressV3(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return null;
        Cursor c = null;
        try {
            if (!schemaManager.isV13TablesEnsured()) {
                ensureV13Tables(getWritableDatabase());
            }
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT book_uuid, document_uuid, cfi_start, cfi_end, progress, read_at_ms, source FROM books_progress WHERE book_uuid = ?", new String[]{bookUuid});
            if (c != null && c.moveToFirst()) {
                BookProgressV3 bp = new BookProgressV3();
                bp.bookUuid = c.getString(0);
                bp.documentUuid = c.getString(1);
                bp.cfiStart = c.getString(2);
                bp.cfiEnd = c.getString(3);
                bp.progress = c.getDouble(4);
                bp.readAtMs = c.getLong(5);
                bp.source = c.getString(6);
                return bp;
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return null;
    }

    /**
     * Арбитраж позиций V3: сервер побеждает при remoteReadAtMs >= localReadAtMs; локальная позиция при localReadAtMs > remoteReadAtMs.
     */
    public synchronized boolean applyRemoteProgressV3(String bookUuid, String docUuid, String cfiStart, String cfiEnd,
                                                      double progressRatioOrPercent, long remoteReadAtMs, String source,
                                                      boolean inLibrary, boolean finished) {
        if (bookUuid == null || bookUuid.isEmpty()) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureV13Tables(db);
            ensureBookResetOverridesTable(db);
            ensureHiddenBooksTable(db);
            long bpReadAtMs = 0L;
            Cursor bc = null;
            try {
                bc = db.rawQuery("SELECT read_at_ms FROM books_progress WHERE book_uuid = ?", new String[]{bookUuid});
                if (bc != null && bc.moveToFirst()) {
                    bpReadAtMs = bc.getLong(0);
                }
            } finally {
                if (bc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(bc);
            }
            ReadingProgress legacyP = getProgress(bookUuid);
            long legacyTs = (legacyP != null) ? legacyP.getTimestamp() : 0L;
            long localReadAtMs = Math.max(bpReadAtMs, legacyTs);
            if (localReadAtMs > 0L && (remoteReadAtMs <= 0L || localReadAtMs > remoteReadAtMs)) {
                db.setTransactionSuccessful();
                return false;
            }
            long hiddenAt = getHiddenRemovedAtInternal(db, bookUuid);
            if (hiddenAt >= 0L && (remoteReadAtMs <= 0L || remoteReadAtMs <= hiddenAt)) {
                db.setTransactionSuccessful();
                return false;
            }
            long resetOverrideTs = getBookResetOverrideTimestampInternal(db, bookUuid);
            if (resetOverrideTs > 0L && (finished || progressRatioOrPercent >= 95.0 || remoteReadAtMs <= 0L || remoteReadAtMs <= resetOverrideTs + 60_000L)) {
                db.setTransactionSuccessful();
                return false;
            }

            Book curBook = getBookByUuid(bookUuid);
            boolean blockShelfOrBookMutation = curBook != null
                    && ("pending".equals(curBook.getLocalStatus()) || "removed".equals(curBook.getShelfType()));
            if (blockShelfOrBookMutation) {
                db.setTransactionSuccessful();
                return false;
            }

            double pct = Math.max(0.0, Math.min(100.0, progressRatioOrPercent));

            com.onyx.yandexbooks.core.api.YandexBooksApiClient.CfiPosition parsed =
                    com.onyx.yandexbooks.core.api.YandexBooksApiClient.parseCfiPosition(cfiStart);
            boolean sameCfiAsLocal = legacyP != null
                    && cfiStart != null && !cfiStart.isEmpty()
                    && legacyP.getCfi() != null && !legacyP.getCfi().isEmpty()
                    && com.onyx.yandexbooks.core.api.YandexBooksApiClient.stripEpubCfiWrapper(cfiStart)
                            .equals(com.onyx.yandexbooks.core.api.YandexBooksApiClient.stripEpubCfiWrapper(legacyP.getCfi()));
            boolean preserveLocalExactPage = legacyP != null && legacyP.getPageIndex() > 0 && (
                    sameCfiAsLocal
                    || (Math.abs(pct - legacyP.getPercent()) <= 0.15
                            && parsed.chapterIndex == legacyP.getChapterIndex()
                            && Math.abs(parsed.paragraphIndex - legacyP.getParagraphIndex()) <= 1)
            );
            // Если на другом устройстве книгу лишь открыли с более ранней позиции (напр. -1..2% без завершения)
            // при уже сохранённом более дальнем локальном прогрессе с точной страницей — сохраняем локальную позицию
            // и не перезаписываем books_progress устаревшей более ранней позицией (исключаем split-brain).
            boolean cloudStrictlyBehindLocalPage = !finished && legacyP != null && legacyP.getPageIndex() > 0
                    && pct < legacyP.getPercent() - 0.1
                    && (parsed.chapterIndex <= legacyP.getChapterIndex());

            if (!cloudStrictlyBehindLocalPage) {
                ContentValues bpCv = new ContentValues();
                bpCv.put("book_uuid", bookUuid);
                bpCv.put("document_uuid", docUuid != null ? docUuid : "");
                bpCv.put("cfi_start", cfiStart != null ? cfiStart : "");
                bpCv.put("cfi_end", cfiEnd != null ? cfiEnd : "");
                bpCv.put("progress", pct);
                bpCv.put("read_at_ms", remoteReadAtMs);
                bpCv.put("source", source != null ? source : "REMOTE_GQL");
                db.insertWithOnConflict("books_progress", null, bpCv, SQLiteDatabase.CONFLICT_REPLACE);

                int targetCh = preserveLocalExactPage ? legacyP.getChapterIndex() : parsed.chapterIndex;
                int targetPar = preserveLocalExactPage ? legacyP.getParagraphIndex() : parsed.paragraphIndex;
                int targetPage = preserveLocalExactPage ? legacyP.getPageIndex() : 0;
                double targetPct = preserveLocalExactPage ? legacyP.getPercent() : pct;
                String targetCfi = (cfiStart != null && !cfiStart.isEmpty())
                        ? cfiStart : (legacyP != null ? legacyP.getCfi() : null);
                ReadingProgress rp = new ReadingProgress(bookUuid, targetPct, targetCh, targetPar, targetPage, remoteReadAtMs);
                rp.setCfi(targetCfi);
                rp.setDocumentUuid(docUuid);
                rp.setSyncedWithServer(true);
                internalSaveProgress(rp);
            }

            if (inLibrary && curBook != null) {
                ContentValues bCv = new ContentValues();
                if (finished && !"to_read".equals(curBook.getShelfType())) {
                    bCv.put("shelf_type", "done");
                } else if (!finished && pct > 0.01
                        && "to_read".equals(curBook.getShelfType())
                        && !curBook.isUserBook()
                        && resetOverrideTs <= 0L
                        && (curBook.getUpdatedAtMs() <= 0L || remoteReadAtMs >= curBook.getUpdatedAtMs())) {
                    bCv.put("shelf_type", "reading");
                }
                if (remoteReadAtMs > 0) bCv.put("updated_at", remoteReadAtMs);
                if (bCv.size() > 0) db.update("books", bCv, "uuid = ?", new String[]{bookUuid});
            }
            db.setTransactionSuccessful();
            return true;
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.e("DatabaseHelper", "applyRemoteProgressV3 failed", t);
            return false;
        } finally {
            db.endTransaction();
        }
    }

    public synchronized void replaceFollowedAuthors(List<AuthorInfo> authors) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureV13Tables(db);
            db.delete("followed_authors", null, null);
            if (authors != null) {
                long now = System.currentTimeMillis();
                for (AuthorInfo a : authors) {
                    if (a == null || a.uuid == null || a.uuid.isEmpty()) continue;
                    ContentValues cv = new ContentValues();
                    cv.put("uuid", a.uuid);
                    cv.put("name", a.name != null ? a.name : "Автор");
                    cv.put("avatar_url", a.avatarUrl != null ? a.avatarUrl : "");
                    cv.put("works_count", a.worksCount);
                    cv.put("roles", a.roles != null ? a.roles : "");
                    cv.put("muted", a.muted ? 1 : 0);
                    cv.put("updated_at", a.updatedAtMs > 0 ? a.updatedAtMs : now);
                    db.insertWithOnConflict("followed_authors", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public synchronized List<AuthorInfo> getFollowedAuthors() {
        List<AuthorInfo> out = new ArrayList<>();
        Cursor c = null;
        try {
            if (!schemaManager.isV13TablesEnsured()) {
                ensureV13Tables(getWritableDatabase());
            }
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT uuid, name, avatar_url, works_count, roles, muted, updated_at FROM followed_authors ORDER BY name COLLATE NOCASE ASC", null);
            while (c != null && c.moveToNext()) {
                AuthorInfo a = new AuthorInfo();
                a.uuid = c.getString(0);
                a.name = c.getString(1);
                a.avatarUrl = c.getString(2);
                a.worksCount = c.getInt(3);
                a.roles = c.getString(4);
                a.muted = (c.getInt(5) == 1);
                a.updatedAtMs = c.getLong(6);
                out.add(a);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return out;
    }

    public synchronized void upsertFollowedAuthor(AuthorInfo a) {
        if (a == null || a.uuid == null || a.uuid.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureV13Tables(db);
            ContentValues cv = new ContentValues();
            cv.put("uuid", a.uuid);
            cv.put("name", a.name != null ? a.name : "Автор");
            cv.put("avatar_url", a.avatarUrl != null ? a.avatarUrl : "");
            cv.put("works_count", a.worksCount);
            cv.put("roles", a.roles != null ? a.roles : "");
            cv.put("muted", a.muted ? 1 : 0);
            cv.put("updated_at", System.currentTimeMillis());
            db.insertWithOnConflict("followed_authors", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "upsertFollowedAuthor failed: " + t.getMessage());
        }
    }

    public synchronized void deleteFollowedAuthor(String authorUuid) {
        if (authorUuid == null || authorUuid.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureV13Tables(db);
            db.delete("followed_authors", "uuid = ?", new String[]{authorUuid});
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "deleteFollowedAuthor failed: " + t.getMessage());
        }
    }

    public synchronized void setManuallyRemovedDownload(String bookUuid, boolean removed) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("manually_removed_download", removed ? 1 : 0);
            db.update("books", cv, "uuid = ?", new String[]{bookUuid});
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "setManuallyRemovedDownload failed: " + t.getMessage());
        }
    }

    public synchronized boolean isManuallyRemovedDownload(String bookUuid) {
        if (bookUuid == null || bookUuid.isEmpty()) return false;
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT manually_removed_download FROM books WHERE uuid = ?", new String[]{bookUuid});
            if (c != null && c.moveToFirst()) return c.getInt(0) == 1;
        } catch (Throwable ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return false;
    }

    /**
     * Полная очистка пользовательских данных и внешнего бэкапа при выходе из аккаунта,
     * чтобы при повторном входе или переустановке не восстанавливался прежний аккаунт.
     */
    private static void deleteDirQuiet(java.io.File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            java.io.File[] children = file.listFiles();
            if (children != null) {
                for (java.io.File ch : children) {
                    deleteDirQuiet(ch);
                }
            }
        }
        com.onyx.yandexbooks.core.util.IoQuietly.delete(file);
    }

    public synchronized void clearUserAccountDataOnLogout(Context context) {
        // 1. Сначала инкрементируем authEpoch и очищаем токен, чтобы фоновые потоки немедленно прекратили запись в БД
        if (context != null) {
            try {
                new com.onyx.yandexbooks.core.auth.TokenStorage(context).clear();
            } catch (Throwable ignored) {}
            try {
                new AppSettings(context).setSubscriptionExpiresAtMs(0L);
            } catch (Throwable ignored) {}
            try {
                com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(context).resetForLogout();
            } catch (Throwable ignored) {}
        }
        try {
            CacheManager.cancelAllForLogout(context);
        } catch (Throwable ignored) {}
        try {
            com.onyx.yandexbooks.core.ui.CoverLoader.clearAllCaches(context);
        } catch (Throwable ignored) {}
        try {
            com.onyx.yandexbooks.core.diag.DiagLogger.clear();
            if (context != null) {
                com.onyx.yandexbooks.core.diag.CrashHandler.clearPendingCrash(context);
                java.io.File diagTail = new java.io.File(context.getFilesDir(), "diag_tail.txt");
                if (diagTail.exists()) diagTail.delete();
            }
        } catch (Throwable ignored) {}
        try {
            com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().resetForLogout();
        } catch (Throwable ignored) {}
        try {
            com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance().resetForLogout();
        } catch (Throwable ignored) {}
        try {
            com.onyx.yandexbooks.core.sync.SyncOrchestrator.resetRecentSavesForLogout();
        } catch (Throwable ignored) {}

        // 2. Очищаем таблицы SQLite в единой транзакции
        try {
            SQLiteDatabase db = getWritableDatabase();
            db.beginTransaction();
            try {
                for (String tbl : new String[]{"books", "chapters", "progress", "books_progress", "books_reading", "reading_stats_log", "sync_meta", "followed_authors", "bookmarks", "quotes", "sync_queue", "hidden_books", "book_reset_overrides", "pending_shelf_moves", "user_bookshelves", "bookshelf_items", "series_cache"}) {
                    try {
                        db.delete(tbl, null, null);
                    } catch (Throwable ignored) {}
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            Cursor wc = null;
            try {
                wc = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null);
                if (wc != null) wc.moveToFirst();
            } catch (Throwable ignored) {
            } finally {
                if (wc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(wc);
            }
        } catch (Throwable t) {
            android.util.Log.w("DatabaseHelper", "Failed to clear DB on logout", t);
        }

        if (context == null) return;
        // 3. Удаляем закэшированные книги во внутренней памяти и на microSD
        try {
            java.util.List<java.io.File> allRoots = StorageVolumeHelper.getAllBookRoots(context);
            for (int r = 0; r < allRoots.size(); r++) {
                java.io.File cachedBooksDir = allRoots.get(r);
                if (cachedBooksDir != null && cachedBooksDir.exists()) {
                    java.io.File[] sub = cachedBooksDir.listFiles();
                    if (sub != null) {
                        for (java.io.File f : sub) {
                            deleteDirQuiet(f);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        try {
            java.io.File extDir = android.os.Environment.getExternalStorageDirectory();
            if (extDir != null && extDir.exists()) {
                java.io.File backupDir = new java.io.File(extDir, "Books/YandexBooks/backup");
                if (backupDir.exists()) {
                    for (String name : new String[]{
                            "backup_meta.json",
                            DATABASE_NAME,
                            DATABASE_NAME + "-wal",
                            DATABASE_NAME + "-shm",
                            DATABASE_NAME + "-journal"
                    }) {
                        java.io.File f = new java.io.File(backupDir, name);
                        if (f.exists()) f.delete();
                    }
                    java.io.File metaAfter = new java.io.File(backupDir, "backup_meta.json");
                    if (metaAfter.exists()) {
                        // Если ОС не дала удалить файл бэкапа, перезаписываем маркером logged_out без токенов
                        java.io.FileOutputStream fos = null;
                        try {
                            fos = new java.io.FileOutputStream(metaAfter, false);
                            fos.write("{\"logged_out\":true}".getBytes("UTF-8"));
                            fos.flush();
                        } catch (Throwable ignored) {
                        } finally {
                            if (fos != null) com.onyx.yandexbooks.core.util.IoQuietly.close(fos);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("DatabaseHelper", "Failed to remove backup files on logout", t);
        }
    }

    public static class BackupSummary {
        public boolean success;
        public int booksCount;
        public int bookmarksCount;
        public int quotesCount;
        public String userLogin;
        public long dbBytes;
        public String backupPath;
    }

    public static boolean shouldSkipEmptyDbBackupOverwrite(int localBooksCount, java.io.File existingBackupDb) {
        if (localBooksCount > 0 || existingBackupDb == null || !existingBackupDb.exists() || existingBackupDb.length() <= 16L) {
            return false;
        }
        java.io.File parent = existingBackupDb.getParentFile();
        java.io.File metaFile = (parent != null) ? new java.io.File(parent, "backup_meta.json") : null;
        if (metaFile != null && metaFile.exists() && metaFile.length() > 0L) {
            java.io.FileInputStream fis = null;
            try {
                byte[] buf = new byte[(int) Math.min(metaFile.length(), 65536L)];
                fis = new java.io.FileInputStream(metaFile);
                int read = 0;
                while (read < buf.length) {
                    int r = fis.read(buf, read, buf.length - read);
                    if (r <= 0) break;
                    read += r;
                }
                if (read > 0) {
                    org.json.JSONObject oldMeta = new org.json.JSONObject(new String(buf, 0, read, "UTF-8"));
                    int oldBooks = oldMeta.optInt("books_count", 0);
                    int oldQuotes = oldMeta.optInt("quotes_count", 0);
                    return (oldBooks > 0 || oldQuotes > 0);
                }
            } catch (Throwable ignored) {
                return true;
            } finally {
                if (fis != null) com.onyx.yandexbooks.core.util.IoQuietly.close(fis);
            }
        }
        return true;
    }

    /**
     * Экспортирует полную резервную копию базы данных SQLite, токена авторизации и настроек
     * в общую папку /sdcard/Books/YandexBooks/backup/ и возвращает проверенную сводку (Zero Data Loss).
     */
    public synchronized BackupSummary exportBackupWithSummary(Context context) {
        BackupSummary summary = new BackupSummary();
        if (context == null) return summary;
        try {
            java.io.File extDir = android.os.Environment.getExternalStorageDirectory();
            if (extDir == null) return summary;
            java.io.File backupDir = new java.io.File(extDir, "Books/YandexBooks/backup");
            if (!backupDir.exists() && !backupDir.mkdirs()) return summary;
            if (!backupDir.canWrite()) return summary;
            summary.backupPath = backupDir.getAbsolutePath();

            // 1. Сбрасываем WAL/журнал SQLite через TRUNCATE, считаем статистику и защищаем непустой бэкап от затирания пустой БД
            boolean checkpointOk = false;
            try {
                SQLiteDatabase wdb = getWritableDatabase();
                android.database.Cursor tc = null;
                try {
                    tc = wdb.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null);
                    if (tc != null && tc.moveToFirst() && tc.getColumnCount() >= 1) {
                        checkpointOk = (tc.getInt(0) == 0);
                    } else {
                        checkpointOk = true;
                    }
                } finally {
                    if (tc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(tc);
                }
                summary.booksCount = countTableRows(wdb, "books");
                summary.bookmarksCount = countTableRows(wdb, "bookmarks");
                summary.quotesCount = countTableRows(wdb, "quotes");
            } catch (Throwable t) {
                android.util.Log.w("DatabaseHelper", "exportBackup checkpoint failed: " + t.getMessage());
                com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "exportBackup checkpoint failed: " + t.getMessage());
                return summary;
            }
            if (!checkpointOk) {
                android.util.Log.w("DatabaseHelper", "exportBackup aborted: WAL checkpoint busy");
                com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "exportBackup aborted: WAL checkpoint busy");
                return summary;
            }
            java.io.File dbFile = context.getDatabasePath(DATABASE_NAME);
            java.io.File dstDb = new java.io.File(backupDir, DATABASE_NAME);
            java.io.File dstDbTmp = new java.io.File(backupDir, DATABASE_NAME + ".tmp");
            if (shouldSkipEmptyDbBackupOverwrite(summary.booksCount + summary.quotesCount, dstDb)) {
                android.util.Log.w("DatabaseHelper", "exportBackup skipped: local DB is empty while non-empty backup exists");
                com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "exportBackup skipped: local DB is empty while non-empty backup exists");
                return summary;
            }
            if (dbFile != null && dbFile.exists() && dbFile.length() > 0) {
                copyFileSafe(dbFile, dstDbTmp);
                if (dstDbTmp.exists() && dstDbTmp.length() > 0) {
                    if (dstDb.exists() && !dstDb.delete()) {
                        com.onyx.yandexbooks.core.util.IoQuietly.delete(dstDbTmp);
                        return summary;
                    }
                    if (!dstDbTmp.renameTo(dstDb)) {
                        copyFileSafe(dstDbTmp, dstDb);
                        com.onyx.yandexbooks.core.util.IoQuietly.delete(dstDbTmp);
                    }
                }
                summary.dbBytes = dstDb.exists() ? dstDb.length() : 0L;
            }

            // 2. Сохраняем зашифрованную сессию (без открытого plaintext-токена) и настройки в backup_meta.json
            org.json.JSONObject meta = new org.json.JSONObject();
            com.onyx.yandexbooks.core.auth.TokenStorage ts = new com.onyx.yandexbooks.core.auth.TokenStorage(context);
            if (ts.isAuthorized()) {
                String encAccess = encryptBackupSecret(context, ts.getAccessToken());
                if (encAccess != null) meta.put("enc_access_token", encAccess);
                if (ts.getRefreshToken() != null && !ts.getRefreshToken().isEmpty()) {
                    String encRefresh = encryptBackupSecret(context, ts.getRefreshToken());
                    if (encRefresh != null) meta.put("enc_refresh_token", encRefresh);
                }
                if (ts.getUserLogin() != null) {
                    meta.put("user_login", ts.getUserLogin());
                    summary.userLogin = ts.getUserLogin();
                }
            }
            AppSettings settings = new AppSettings(context);
            meta.put("ui_scale", (double) settings.getUiScale());
            meta.put("reader_mode", settings.getReaderMode());
            meta.put("tap_zone_mode", settings.getTapZoneMode());
            meta.put("custom_tap_zones", settings.getCustomTapZonesRaw());
            meta.put("fullscreen_reader", settings.isFullscreenReader());
            meta.put("margin_mode", settings.getMarginMode());
            meta.put("reader_orientation", settings.getReaderOrientation());
            meta.put("side_buttons_mode", settings.getSideButtonsMode());
            meta.put("chapter_remaining_mode", settings.getChapterRemainingMode());
            meta.put("chapter_remaining_position", settings.getChapterRemainingPosition());
            meta.put("median_ms_per_page", settings.getMedianMsPerPage());
            meta.put("book_storage_mode", settings.getBookStorageMode());
            meta.put("book_storage_sd_path", settings.getBookStorageSdPath());
            meta.put("font_size_sp", settings.getFontSizeSp());
            meta.put("font_family", settings.getFontFamily());
            meta.put("line_spacing_mult", (double) settings.getLineSpacingMultiplier());
            meta.put("paragraph_indent_px", settings.getParagraphIndentPx());
            meta.put("hyphenation_enabled", settings.isHyphenationEnabled());
            meta.put("bold_text_enabled", settings.isBoldText());
            meta.put("bionic_reading_enabled", settings.isBionicReading());
            meta.put("contrast_mode", settings.getContrastMode());
            meta.put("vertical_margin_mode", settings.getVerticalMarginMode());
            meta.put("night_mode_enabled", settings.isNightMode());
            meta.put("dither_covers_enabled", settings.isDitherCoversEnabled());
            meta.put("edge_brightness_swipe", settings.isEdgeBrightnessSwipeEnabled());
            meta.put("edge_frontlight_cold", settings.getEdgeFrontlightCold());
            meta.put("edge_frontlight_warm", settings.getEdgeFrontlightWarm());
            meta.put("audio_sync_enabled", settings.isAudioSyncEnabled());
            meta.put("use_epub_fonts", settings.isUseEpubFonts());
            meta.put("text_align_mode", settings.getTextAlignMode());
            meta.put("panel_size_mode", settings.getPanelSizeMode());
            meta.put("card_density_mode", settings.getCardDensityMode());
            meta.put("reader_footer_offset_dp", settings.getReaderFooterOffsetDp());
            meta.put("epd_full_refresh_interval", settings.getEpdFullRefreshInterval());
            meta.put("include_prerelease_updates", settings.isIncludePrereleasesEnabled());
            meta.put("library_sort", settings.getLibrarySort());
            meta.put("subscription_expires_at_ms", settings.getSubscriptionExpiresAtMs());
            meta.put("books_count", summary.booksCount);
            meta.put("quotes_count", summary.quotesCount);
            meta.put("backup_timestamp", System.currentTimeMillis());

            java.io.File metaFile = new java.io.File(backupDir, "backup_meta.json");
            java.io.File metaTmp = new java.io.File(backupDir, "backup_meta.json.tmp");
            java.io.FileOutputStream fos = null;
            try {
                fos = new java.io.FileOutputStream(metaTmp);
                fos.write(meta.toString().getBytes("UTF-8"));
                fos.flush();
            } finally {
                if (fos != null) com.onyx.yandexbooks.core.util.IoQuietly.close(fos);
            }
            if (metaTmp.exists() && metaTmp.length() > 0) {
                if (metaFile.exists()) metaFile.delete();
                metaTmp.renameTo(metaFile);
            }

            summary.success = metaFile.exists() && metaFile.length() > 0
                    && ((dbFile == null || !dbFile.exists()) || (dstDb.exists() && dstDb.length() > 0));
            return summary;
        } catch (Throwable t) {
            android.util.Log.w("DatabaseHelper", "Backup export skipped: " + t.getMessage());
            return summary;
        }
    }

    private int countTableRows(SQLiteDatabase db, String table) {
        android.database.Cursor c = null;
        try {
            c = db.rawQuery("SELECT COUNT(*) FROM " + table, null);
            if (c != null && c.moveToFirst()) return c.getInt(0);
        } catch (Throwable ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return 0;
    }

    public synchronized boolean exportBackupToPublicStorage(Context context) {
        return exportBackupWithSummary(context).success;
    }

    /**
     * Автоматически восстанавливает токен авторизации, настройки и базу данных SQLite
     * из /sdcard/Books/YandexBooks/backup/, если приложение было переустановлено с нуля (например, при откате версии).
     */
    public synchronized boolean restoreBackupFromPublicStorageIfNeeded(Context context) {
        return restoreBackupFromPublicStorageIfNeeded(context, false);
    }

    public synchronized boolean restoreBackupFromPublicStorageIfNeeded(Context context, boolean forceFromSafeMode) {
        if (context == null) return false;
        try {
            com.onyx.yandexbooks.core.auth.TokenStorage ts = new com.onyx.yandexbooks.core.auth.TokenStorage(context);
            final boolean wasAuthorizedOnEntry = ts.isAuthorized();
            int totalLocalBooks = 0;
            if (!forceFromSafeMode) {
                totalLocalBooks = getBooksCountByShelf("reading")
                        + getBooksCountByShelf("to_read")
                        + getBooksCountByShelf("done")
                        + getBooksCountByShelf("user_books");
                if (wasAuthorizedOnEntry && totalLocalBooks > 0) {
                    return false; // Данные уже на месте
                }
            }

            java.io.File extDir = android.os.Environment.getExternalStorageDirectory();
            if (extDir == null || !extDir.exists()) return false;
            java.io.File backupDir = new java.io.File(extDir, "Books/YandexBooks/backup");
            if (!backupDir.exists()) return false;

            boolean restoredAny = false;
            boolean allowDbRestore = false;
            org.json.JSONObject meta = null;
            java.io.File metaFile = new java.io.File(backupDir, "backup_meta.json");
            if (metaFile.exists() && metaFile.length() > 0) {
                java.io.FileInputStream fis = null;
                java.io.BufferedReader br = null;
                try {
                    fis = new java.io.FileInputStream(metaFile);
                    br = new java.io.BufferedReader(new java.io.InputStreamReader(fis, "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    meta = new org.json.JSONObject(sb.toString());
                } finally {
                    if (br != null) com.onyx.yandexbooks.core.util.IoQuietly.close(br);
                    if (fis != null) com.onyx.yandexbooks.core.util.IoQuietly.close(fis);
                }

                if (meta.optBoolean("logged_out", false)) {
                    return false;
                }

                String metaLogin = meta.optString("user_login", "");
                String currentLogin = ts.getUserLogin();
                boolean sameAccount = (!wasAuthorizedOnEntry && (currentLogin == null || currentLogin.isEmpty()))
                        || (currentLogin != null && !currentLogin.isEmpty() && !metaLogin.isEmpty() && currentLogin.equalsIgnoreCase(metaLogin));

                if (!ts.isAuthorized()) {
                    String token = decryptBackupSecret(context, meta.optString("enc_access_token", ""));
                    String refresh = decryptBackupSecret(context, meta.optString("enc_refresh_token", ""));
                    if (token.isEmpty()) {
                        token = meta.optString("access_token", "");
                        refresh = meta.optString("refresh_token", "");
                    }
                    if (token.isEmpty()) {
                        return false;
                    }
                    ts.saveTokens(token, refresh, 31536000L);
                    ts.setUserLogin(metaLogin);
                    restoredAny = true;
                }

                allowDbRestore = (forceFromSafeMode || totalLocalBooks == 0) && sameAccount;

                if (allowDbRestore) {
                    AppSettings settings = new AppSettings(context);
                    if (meta.has("ui_scale")) settings.setUiScale((float) meta.optDouble("ui_scale", 1.0));
                    if (meta.has("reader_mode")) settings.setReaderMode(meta.optString("reader_mode", AppSettings.READER_MODE_ONYX));
                    if (meta.has("tap_zone_mode")) settings.setTapZoneMode(meta.optString("tap_zone_mode", AppSettings.TAP_ZONE_STANDARD));
                    if (meta.has("custom_tap_zones")) settings.setCustomTapZonesRaw(meta.optString("custom_tap_zones", AppSettings.DEFAULT_CUSTOM_TAP_ZONES));
                    if (meta.has("fullscreen_reader")) settings.setFullscreenReader(meta.optBoolean("fullscreen_reader", false));
                    if (meta.has("margin_mode")) settings.setMarginMode(meta.optString("margin_mode", AppSettings.MARGIN_NARROW));
                    if (meta.has("reader_orientation")) settings.setReaderOrientation(meta.optString("reader_orientation", AppSettings.ORIENTATION_PORTRAIT));
                    if (meta.has("side_buttons_mode")) settings.setSideButtonsMode(meta.optString("side_buttons_mode", AppSettings.SIDE_BUTTONS_STANDARD));
                    if (meta.has("chapter_remaining_mode")) settings.setChapterRemainingMode(meta.optString("chapter_remaining_mode", AppSettings.CHAPTER_REMAINING_OFF));
                    if (meta.has("chapter_remaining_position")) settings.setChapterRemainingPosition(meta.optString("chapter_remaining_position", AppSettings.REMAINING_POS_BOTTOM_RIGHT));
                    if (meta.has("median_ms_per_page")) settings.setMedianMsPerPage(meta.optLong("median_ms_per_page", 0L));
                    if (meta.has("book_storage_mode")) settings.setBookStorageMode(meta.optString("book_storage_mode", AppSettings.STORAGE_INTERNAL));
                    if (meta.has("book_storage_sd_path")) settings.setBookStorageSdPath(meta.optString("book_storage_sd_path", ""));
                    if (meta.has("font_size_sp")) settings.setFontSizeSp(meta.optInt("font_size_sp", 18));
                    if (meta.has("font_family")) settings.setFontFamily(meta.optString("font_family", "literata"));
                    if (meta.has("line_spacing_mult")) settings.setLineSpacingMultiplier((float) meta.optDouble("line_spacing_mult", 1.25));
                    if (meta.has("paragraph_indent_px")) settings.setParagraphIndentPx(meta.optInt("paragraph_indent_px", 20));
                    if (meta.has("hyphenation_enabled")) settings.setHyphenationEnabled(meta.optBoolean("hyphenation_enabled", true));
                    if (meta.has("bold_text_enabled")) settings.setBoldText(meta.optBoolean("bold_text_enabled", false));
                    if (meta.has("bionic_reading_enabled")) settings.setBionicReading(meta.optBoolean("bionic_reading_enabled", false));
                    if (meta.has("contrast_mode")) settings.setContrastMode(meta.optString("contrast_mode", "normal"));
                    if (meta.has("vertical_margin_mode")) settings.setVerticalMarginMode(meta.optString("vertical_margin_mode", "normal"));
                    if (meta.has("night_mode_enabled")) settings.setNightMode(meta.optBoolean("night_mode_enabled", false));
                    if (meta.has("dither_covers_enabled")) settings.setDitherCoversEnabled(meta.optBoolean("dither_covers_enabled", false));
                    if (meta.has("edge_brightness_swipe")) settings.setEdgeBrightnessSwipeEnabled(meta.optBoolean("edge_brightness_swipe", true));
                    if (meta.has("edge_frontlight_cold")) settings.setEdgeFrontlightCold(meta.optInt("edge_frontlight_cold", 50));
                    if (meta.has("edge_frontlight_warm")) settings.setEdgeFrontlightWarm(meta.optInt("edge_frontlight_warm", 50));
                    if (meta.has("audio_sync_enabled")) settings.setAudioSyncEnabled(meta.optBoolean("audio_sync_enabled", true));
                    if (meta.has("use_epub_fonts")) settings.setUseEpubFonts(meta.optBoolean("use_epub_fonts", false));
                    if (meta.has("text_align_mode")) settings.setTextAlignMode(meta.optString("text_align_mode", AppSettings.TEXT_ALIGN_JUSTIFY));
                    if (meta.has("panel_size_mode")) settings.setPanelSizeMode(meta.optString("panel_size_mode", AppSettings.PANEL_SIZE_COMFORTABLE));
                    if (meta.has("card_density_mode")) settings.setCardDensityMode(meta.optString("card_density_mode", AppSettings.CARD_DENSITY_NORMAL));
                    if (meta.has("reader_footer_offset_dp")) settings.setReaderFooterOffsetDp(meta.optInt("reader_footer_offset_dp", AppSettings.DEFAULT_FOOTER_OFFSET_DP));
                    if (meta.has("epd_full_refresh_interval")) settings.setEpdFullRefreshInterval(meta.optInt("epd_full_refresh_interval", AppSettings.DEFAULT_EPD_REFRESH_INTERVAL));
                    if (meta.has("include_prerelease_updates")) settings.setIncludePrereleasesEnabled(meta.optBoolean("include_prerelease_updates", false));
                    if (meta.has("library_sort")) settings.setLibrarySort(meta.optString("library_sort", AppSettings.LIBRARY_SORT_UPDATED_AT));
                    if (meta.has("subscription_expires_at_ms")) settings.setSubscriptionExpiresAtMs(meta.optLong("subscription_expires_at_ms", 0L));
                    restoredAny = true;
                }
            }

            java.io.File backupDb = new java.io.File(backupDir, DATABASE_NAME);
            if (allowDbRestore && (restoredAny || ts.isAuthorized()) && backupDb.exists() && backupDb.length() > 16
                    && (forceFromSafeMode || totalLocalBooks == 0)) {
                java.io.File dstDb = context.getDatabasePath(DATABASE_NAME);
                if (dstDb != null) {
                    if (dstDb.getParentFile() != null && !dstDb.getParentFile().exists()) {
                        dstDb.getParentFile().mkdirs();
                    }
                    java.io.File stagingDb = new java.io.File(dstDb.getAbsolutePath() + ".restore.tmp");
                    for (String sfx : new String[]{"", "-wal", "-shm", "-journal"}) {
                        com.onyx.yandexbooks.core.util.IoQuietly.delete(new java.io.File(stagingDb.getAbsolutePath() + sfx));
                    }
                    copyFileSafe(backupDb, stagingDb);
                    boolean validStaging = isValidSqliteBackupFile(stagingDb);
                    for (String sfx : new String[]{"-wal", "-shm", "-journal"}) {
                        com.onyx.yandexbooks.core.util.IoQuietly.delete(new java.io.File(stagingDb.getAbsolutePath() + sfx));
                    }
                    if (validStaging) {
                        try {
                            close();
                        } catch (Throwable t) {
                            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "close before restore: " + t.getMessage());
                        }
                        // Удаляем остаточные WAL/SHM/Journal файлы и проверяем, что они реально удалены до замены
                        boolean auxCleared = true;
                        for (String suffix : new String[]{"-wal", "-shm", "-journal"}) {
                            java.io.File aux = new java.io.File(dstDb.getAbsolutePath() + suffix);
                            if (aux.exists() && !aux.delete()) {
                                auxCleared = false;
                            }
                        }
                        if (!auxCleared) {
                            com.onyx.yandexbooks.core.util.IoQuietly.delete(stagingDb);
                            return restoredAny;
                        }
                        if (dstDb.exists() && !dstDb.delete()) {
                            com.onyx.yandexbooks.core.util.IoQuietly.delete(stagingDb);
                            return restoredAny;
                        }
                        if (!stagingDb.renameTo(dstDb)) {
                            copyFileSafe(stagingDb, dstDb);
                            com.onyx.yandexbooks.core.util.IoQuietly.delete(stagingDb);
                        }
                        schemaManager.resetEnsuredFlags();
                        try {
                            SQLiteDatabase wdb = getWritableDatabase();
                            ensureSchemaMigration(wdb);
                            ensureV13Tables(wdb);
                            ensurePendingShelfMovesTable(wdb);
                            ensureBookResetOverridesTable(wdb);
                            reconcileDownloadedFlagsWithDisk(context, wdb);
                        } catch (Throwable t) {
                            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "post-restore schema reconcile failed: " + t.getMessage());
                        }
                        restoredAny = true;
                    } else {
                        com.onyx.yandexbooks.core.util.IoQuietly.delete(stagingDb);
                    }
                }
            }
            return restoredAny;
        } catch (Throwable t) {
            android.util.Log.w("DatabaseHelper", "Backup restore skipped: " + t.getMessage());
            return false;
        }
    }

    private void reconcileDownloadedFlagsWithDisk(Context context, SQLiteDatabase db) {
        if (context == null || db == null) return;
        Cursor c = null;
        try {
            java.util.List<java.io.File> allRoots = StorageVolumeHelper.getAllBookRoots(context);
            java.util.List<String> missing = new ArrayList<>();
            c = db.rawQuery("SELECT uuid FROM books WHERE is_downloaded = 1", null);
            while (c != null && c.moveToNext()) {
                String u = c.getString(0);
                if (u == null || u.isEmpty()) continue;
                String safeName = u.replaceAll("[^A-Za-z0-9._-]", "_");
                boolean existsAnywhere = false;
                for (int r = 0; r < allRoots.size(); r++) {
                    java.io.File bookDir = new java.io.File(allRoots.get(r), safeName);
                    java.io.File epub = new java.io.File(bookDir, "book.epub");
                    if ((epub.exists() && epub.length() >= 500L)
                            || StorageVolumeHelper.hasDownloadedContentInDir(bookDir)) {
                        existsAnywhere = true;
                        break;
                    }
                }
                if (!existsAnywhere) {
                    missing.add(u);
                }
            }
            if (c != null) { c.close(); c = null; }
            for (int i = 0; i < missing.size(); i++) {
                ContentValues cv = new ContentValues();
                cv.put("is_downloaded", 0);
                db.update("books", cv, "uuid = ?", new String[]{missing.get(i)});
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
    }

    private boolean isValidSqliteBackupFile(java.io.File candidate) {
        if (candidate == null || !candidate.exists() || candidate.length() < 100L) return false;
        java.io.FileInputStream fis = null;
        SQLiteDatabase testDb = null;
        Cursor c = null;
        try {
            fis = new java.io.FileInputStream(candidate);
            byte[] hdr = new byte[16];
            if (fis.read(hdr) != 16) return false;
            String magic = new String(hdr, "US-ASCII");
            if (!magic.startsWith("SQLite format 3")) return false;
            fis.close();
            fis = null;

            testDb = SQLiteDatabase.openDatabase(candidate.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            c = testDb.rawQuery("PRAGMA quick_check", null);
            if (c != null && c.moveToFirst()) {
                return "ok".equalsIgnoreCase(c.getString(0));
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (fis != null) com.onyx.yandexbooks.core.util.IoQuietly.close(fis);
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
            if (testDb != null) com.onyx.yandexbooks.core.util.IoQuietly.close(testDb);
        }
    }

    private static byte[] deriveBackupSeedKey(Context context, String domainPrefix) throws Exception {
        String androidId = "";
        try {
            androidId = android.provider.Settings.Secure.getString(context.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
        } catch (Throwable ignored) {}
        String seed = (domainPrefix != null ? domainPrefix : "") + "YBooksBackupKey-v1|"
                + context.getPackageName() + "|" + (androidId != null ? androidId : "");
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        return md.digest(seed.getBytes("UTF-8"));
    }

    private static byte[] deriveBackupAesKey(Context context) throws Exception {
        return deriveBackupSeedKey(context, "");
    }

    private static final java.security.SecureRandom BACKUP_RNG = new java.security.SecureRandom();

    private static String encryptBackupSecret(Context context, String plaintext) {
        if (context == null || plaintext == null || plaintext.isEmpty()) return null;
        try {
            if (android.os.Build.VERSION.SDK_INT >= 19) {
                byte[] keyBytes = deriveBackupAesKey(context);
                byte[] iv = new byte[12];
                BACKUP_RNG.nextBytes(iv);
                javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,
                        new javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                        new javax.crypto.spec.GCMParameterSpec(128, iv));
                byte[] ct = cipher.doFinal(plaintext.getBytes("UTF-8"));
                byte[] out = new byte[iv.length + ct.length];
                System.arraycopy(iv, 0, out, 0, iv.length);
                System.arraycopy(ct, 0, out, iv.length, ct.length);
                return "v2:" + android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP);
            }
            return encryptBackupSecretApi17(context, plaintext);
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "encryptBackupSecret failed: " + t.getMessage());
            return null;
        }
    }

    private static String encryptBackupSecretApi17(Context context, String plaintext) throws Exception {
        // Android 4.2-4.3 (API 17-18): AES/CTR/NoPadding + Encrypt-then-MAC (HmacSHA256)
        byte[] encKey = deriveBackupSeedKey(context, "enc|");
        byte[] macKey = deriveBackupSeedKey(context, "mac|");
        byte[] iv = new byte[16];
        BACKUP_RNG.nextBytes(iv);
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(encKey, "AES"),
                new javax.crypto.spec.IvParameterSpec(iv));
        byte[] ct = cipher.doFinal(plaintext.getBytes("UTF-8"));
        javax.crypto.Mac hmac = javax.crypto.Mac.getInstance("HmacSHA256");
        hmac.init(new javax.crypto.spec.SecretKeySpec(macKey, "HmacSHA256"));
        hmac.update(iv);
        hmac.update(ct);
        byte[] tag = hmac.doFinal();
        byte[] out = new byte[iv.length + ct.length + tag.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        System.arraycopy(tag, 0, out, iv.length + ct.length, tag.length);
        return "v2ctr:" + android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP);
    }

    private static String decryptBackupSecretApi17(Context context, String trimmed) {
        try {
            byte[] raw = android.util.Base64.decode(trimmed.substring(6), android.util.Base64.DEFAULT);
            if (raw == null || raw.length <= 48) return "";
            int ctLen = raw.length - 16 - 32;
            byte[] iv = new byte[16];
            byte[] ct = new byte[ctLen];
            byte[] tag = new byte[32];
            System.arraycopy(raw, 0, iv, 0, 16);
            System.arraycopy(raw, 16, ct, 0, ctLen);
            System.arraycopy(raw, 16 + ctLen, tag, 0, 32);
            byte[] macKey = deriveBackupSeedKey(context, "mac|");
            javax.crypto.Mac hmac = javax.crypto.Mac.getInstance("HmacSHA256");
            hmac.init(new javax.crypto.spec.SecretKeySpec(macKey, "HmacSHA256"));
            hmac.update(iv);
            hmac.update(ct);
            byte[] expectedTag = hmac.doFinal();
            if (!java.security.MessageDigest.isEqual(tag, expectedTag)) {
                return "";
            }
            byte[] encKey = deriveBackupSeedKey(context, "enc|");
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                    new javax.crypto.spec.SecretKeySpec(encKey, "AES"),
                    new javax.crypto.spec.IvParameterSpec(iv));
            byte[] pt = cipher.doFinal(ct);
            return new String(pt, "UTF-8");
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "decryptBackupSecret v2ctr failed: " + t.getMessage());
            return "";
        }
    }

    private static String decryptBackupSecret(Context context, String encoded) {
        if (context == null || encoded == null || encoded.trim().isEmpty()) return "";
        String trimmed = encoded.trim();
        if (trimmed.startsWith("v2:") && android.os.Build.VERSION.SDK_INT >= 19) {
            try {
                byte[] raw = android.util.Base64.decode(trimmed.substring(3), android.util.Base64.DEFAULT);
                if (raw == null || raw.length <= 12) return "";
                byte[] iv = new byte[12];
                byte[] ct = new byte[raw.length - 12];
                System.arraycopy(raw, 0, iv, 0, 12);
                System.arraycopy(raw, 12, ct, 0, ct.length);
                byte[] keyBytes = deriveBackupAesKey(context);
                javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                        new javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                        new javax.crypto.spec.GCMParameterSpec(128, iv));
                byte[] pt = cipher.doFinal(ct);
                return new String(pt, "UTF-8");
            } catch (Throwable t) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "decryptBackupSecret v2 failed: " + t.getMessage());
                return "";
            }
        }
        if (trimmed.startsWith("v2ctr:")) {
            return decryptBackupSecretApi17(context, trimmed);
        }
        return decryptLegacyBackupSecretV1(context, trimmed);
    }

    private static String decryptLegacyBackupSecretV1(Context context, String encoded) {
        try {
            byte[] raw = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT);
            if (raw == null || raw.length <= 16) return "";
            byte[] iv = new byte[16];
            byte[] ct = new byte[raw.length - 16];
            System.arraycopy(raw, 0, iv, 0, 16);
            System.arraycopy(raw, 16, ct, 0, ct.length);
            byte[] keyBytes = deriveBackupAesKey(context);
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE,
                    new javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                    new javax.crypto.spec.IvParameterSpec(iv));
            byte[] pt = cipher.doFinal(ct);
            return new String(pt, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private static void copyFileSafe(java.io.File src, java.io.File dst) throws Exception {
        java.io.FileInputStream in = null;
        java.io.FileOutputStream out = null;
        try {
            in = new java.io.FileInputStream(src);
            out = new java.io.FileOutputStream(dst);
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
            out.flush();
        } finally {
            if (out != null) com.onyx.yandexbooks.core.util.IoQuietly.close(out);
            if (in != null) com.onyx.yandexbooks.core.util.IoQuietly.close(in);
        }
    }

    // ==================== Постоянный офлайн-журнал статистики чтения ====================

    public synchronized void recordLocalReadingStatsSlice(
            String bookUuid,
            String bookTitle,
            String bookAuthor,
            String sessionId,
            long readAtMs,
            long durationMs) {
        long clamped = com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.clampDurationMs(durationMs);
        if (clamped <= 0L || bookUuid == null || bookUuid.trim().isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureV13Tables(db);
            recordReadingStatsSliceInternal(db, bookUuid, bookTitle, bookAuthor, sessionId, readAtMs, clamped);
            db.setTransactionSuccessful();
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "recordLocalReadingStatsSlice failed: " + t.getMessage());
        } finally {
            db.endTransaction();
        }
    }

    private java.util.Set<String> loadSyncMetaSetInternal(String key) {
        java.util.Set<String> out = new java.util.HashSet<>();
        String raw = getSyncMeta(key, "");
        if (raw == null || raw.trim().isEmpty()) return out;
        String[] parts = raw.split(",");
        for (String p : parts) {
            String trimmed = p.trim();
            if (!trimmed.isEmpty()) out.add(trimmed);
        }
        return out;
    }

    private void saveSyncMetaSetInternal(String key, java.util.Set<String> values) {
        if (values == null || values.isEmpty()) {
            setSyncMeta(key, "");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (String v : values) {
            if (v == null || v.trim().isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(v.trim());
        }
        setSyncMeta(key, sb.toString());
    }

    private void recordReadingStatsSliceInternal(
            SQLiteDatabase db,
            String bookUuid,
            String bookTitle,
            String bookAuthor,
            String sessionId,
            long readAtMs,
            long durationMs) {
        long clamped = com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.clampDurationMs(durationMs);
        if (clamped <= 0L || bookUuid == null || bookUuid.trim().isEmpty()) return;
        long ts = readAtMs > 0L
                ? readAtMs
                : com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
        String safeTitle = (bookTitle != null) ? bookTitle.trim() : "";
        String safeAuthor = (bookAuthor != null) ? bookAuthor.trim() : "";
        if (safeTitle.isEmpty() || safeAuthor.isEmpty()) {
            Cursor bc = null;
            try {
                bc = db.rawQuery("SELECT title, author FROM books WHERE uuid = ? LIMIT 1", new String[]{bookUuid});
                if (bc != null && bc.moveToFirst()) {
                    if (safeTitle.isEmpty() && !bc.isNull(0)) safeTitle = bc.getString(0);
                    if (safeAuthor.isEmpty() && !bc.isNull(1)) safeAuthor = bc.getString(1);
                }
            } catch (Throwable t) {
                com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "lookup title/author failed: " + t.getMessage());
            } finally {
                if (bc != null) com.onyx.yandexbooks.core.util.IoQuietly.close(bc);
            }
        }
        java.util.List<long[]> slices =
                com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.splitDurationAcrossHours(ts, clamped);
        String resolvedTitle = safeTitle != null ? safeTitle.trim() : "";
        String resolvedAuthor = safeAuthor != null ? safeAuthor.trim() : "";
        String resolvedSession = sessionId != null ? sessionId : "";
        for (long[] part : slices) {
            long partTs = part[0];
            long partDur = part[1];
            if (partDur <= 0L) continue;
            ContentValues cv = new ContentValues();
            cv.put("day_key", com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.formatDayKey(partTs));
            cv.put("hour_of_day", com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.hourOfDay(partTs));
            cv.put("book_uuid", bookUuid);
            cv.put("book_title", resolvedTitle);
            cv.put("book_author", resolvedAuthor);
            cv.put("session_id", resolvedSession);
            cv.put("read_at_ms", partTs);
            cv.put("duration_ms", partDur);
            db.insert("reading_stats_log", null, cv);
        }
    }

    private java.util.Set<String> queryAllActiveStatDaysInternal(SQLiteDatabase db) {
        java.util.Set<String> out = new java.util.HashSet<>();
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT day_key FROM reading_stats_log GROUP BY day_key HAVING SUM(duration_ms) > 0", null);
            while (c != null && c.moveToNext()) {
                String dk = c.getString(0);
                if (dk != null && !dk.isEmpty()) out.add(dk);
            }
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "queryAllActiveStatDays failed: " + t.getMessage());
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return out;
    }

    public synchronized com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.DaySummary getReadingDaySummary(String dayKey) {
        String safeDay = (dayKey != null && !dayKey.trim().isEmpty())
                ? dayKey.trim()
                : com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.formatDayKey(
                        com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs());
        List<com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.StatsSlice> slices = new ArrayList<>();
        java.util.Set<String> activeDays = new java.util.HashSet<>();
        Cursor c = null;
        try {
            if (!schemaManager.isV13TablesEnsured()) {
                ensureV13Tables(getWritableDatabase());
            }
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery(
                    "SELECT s.hour_of_day, s.book_uuid, COALESCE(NULLIF(NULLIF(s.book_title, ''), 'Книга'), b.title, 'Книга'), "
                            + "COALESCE(NULLIF(s.book_author, ''), b.author, ''), s.session_id, s.read_at_ms, s.duration_ms "
                            + "FROM reading_stats_log s LEFT JOIN books b ON b.uuid = s.book_uuid "
                            + "WHERE s.day_key = ? ORDER BY s.read_at_ms ASC",
                    new String[]{safeDay});
            while (c != null && c.moveToNext()) {
                slices.add(new com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.StatsSlice(
                        safeDay,
                        c.getInt(0),
                        c.getString(1),
                        c.getString(2),
                        c.getString(3),
                        c.getString(4),
                        c.getLong(5),
                        c.getLong(6)));
            }
            activeDays = queryAllActiveStatDaysInternal(db);
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "getReadingDaySummary failed: " + t.getMessage());
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.buildDaySummary(safeDay, slices, activeDays);
    }

    public synchronized com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.MonthCalendarSummary getReadingMonthSummary(
            int year, int month1Based, String todayKey) {
        String ymPrefix = String.format(java.util.Locale.US, "%04d-%02d-", year, month1Based);
        java.util.Map<Integer, Long> dayMs = new java.util.HashMap<>();
        java.util.Set<String> activeDays = new java.util.HashSet<>();
        Cursor c = null;
        try {
            if (!schemaManager.isV13TablesEnsured()) {
                ensureV13Tables(getWritableDatabase());
            }
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery(
                    "SELECT day_key, SUM(duration_ms) FROM reading_stats_log WHERE day_key LIKE ? GROUP BY day_key",
                    new String[]{ymPrefix + "%"});
            while (c != null && c.moveToNext()) {
                String dk = c.getString(0);
                long dur = c.getLong(1);
                if (dk != null && dk.length() == 10 && dur > 0L) {
                    try {
                        int dom = Integer.parseInt(dk.substring(8, 10));
                        dayMs.put(dom, dur);
                    } catch (NumberFormatException ignored) {
                        // Некорректная строка даты пропускается
                    }
                }
            }
            activeDays = queryAllActiveStatDaysInternal(db);
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "getReadingMonthSummary failed: " + t.getMessage());
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        return com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.buildMonthSummary(
                year, month1Based, dayMs, activeDays, todayKey);
    }

    public synchronized com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.OverallStatsSummary getOverallReadingStatsSummary(
            String todayKey) {
        String resolvedTodayKey = (todayKey != null && com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.parseDayKey(todayKey) != null)
                ? todayKey.trim()
                : com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.formatDayKey(
                        com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs());
        java.util.Map<String, Long> dailyTotals = new java.util.HashMap<>();
        int doneCnt = 0;
        int readingCnt = 0;
        int allCnt = 0;
        int engDays = 0;
        long engUpd = 0L;
        Cursor c = null;
        try {
            if (!schemaManager.isV13TablesEnsured()) {
                ensureV13Tables(getWritableDatabase());
            }
            SQLiteDatabase db = getReadableDatabase();
            c = db.rawQuery("SELECT day_key, SUM(duration_ms) FROM reading_stats_log GROUP BY day_key", null);
            while (c != null && c.moveToNext()) {
                String dk = c.getString(0);
                long dur = c.getLong(1);
                if (dk != null && !dk.isEmpty() && dur > 0L) {
                    dailyTotals.put(dk, dur);
                }
            }
            doneCnt = getBooksCountByShelf("done");
            readingCnt = getBooksCountByShelf("reading");
            allCnt = getBooksCountByShelf("all");
            try {
                engDays = Integer.parseInt(getSyncMeta("engagement_days_month", "0"));
            } catch (NumberFormatException ignored) {
                engDays = 0;
            }
            try {
                engUpd = Long.parseLong(getSyncMeta("engagement_updated_at", "0"));
            } catch (NumberFormatException ignored) {
                engUpd = 0L;
            }
        } catch (Throwable t) {
            com.onyx.yandexbooks.core.diag.DiagLogger.w("DatabaseHelper", "getOverallReadingStatsSummary failed: " + t.getMessage());
        } finally {
            if (c != null) com.onyx.yandexbooks.core.util.IoQuietly.close(c);
        }
        if (engDays > 0 && engUpd > 0L && resolvedTodayKey.length() >= 7) {
            String engYm = com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.formatDayKey(engUpd);
            if (!engYm.startsWith(resolvedTodayKey.substring(0, 7))) {
                engDays = 0;
            }
        }
        return com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator.buildOverallSummary(
                dailyTotals, doneCnt, readingCnt, allCnt, engDays, engUpd, resolvedTodayKey);
    }

    /** Проверяет, расходится ли локальная полка (кроме пользовательских книг) с серверной и требует выравнивания. */
    public static boolean hasRemoteShelfMismatchRequiringReconcile(String localShelf, String remoteShelf) {
        return remoteShelf != null && !remoteShelf.isEmpty()
                && !"user_books".equals(localShelf)
                && !remoteShelf.equals(localShelf);
    }

    /** Возвращает true, если серверный REST-снимок попал в тот же абзац (±1), что и точная локальная страница E-Ink. */
    public static boolean shouldPreserveLocalExactPage(
            ReadingProgress localProg, int parsedCh, int parsedPar, String remoteShelf) {
        return localProg != null && localProg.getPageIndex() > 0
                && "reading".equals(remoteShelf)
                && parsedCh == localProg.getChapterIndex()
                && Math.abs(parsedPar - localProg.getParagraphIndex()) <= 1;
    }
}
