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

import java.util.ArrayList;
import java.util.List;

/**
 * База данных SQLite для хранения локальных полок, глав, аннотаций, прогресса и очереди офлайн-синхронизации.
 */
public class DatabaseHelper extends SQLiteOpenHelper {

    private static final String DATABASE_NAME = "yandex_books_lite.db";
    private static final int DATABASE_VERSION = 12;

    private static DatabaseHelper instance;

    public static synchronized DatabaseHelper getInstance(Context context) {
        if (instance == null) {
            instance = new DatabaseHelper(context.getApplicationContext());
        }
        return instance;
    }

    private DatabaseHelper(Context context) {
        super(context, DATABASE_NAME, null, DATABASE_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        createTables(db);
        ensureBookmarksTable(db);
        ensureSchemaMigration(db);
    }

    @Override
    public void onOpen(SQLiteDatabase db) {
        super.onOpen(db);
        createTables(db);
        ensureSchemaMigration(db);
    }

    public void ensureSchemaMigration(SQLiteDatabase db) {
        if (db == null || db.isReadOnly()) return;
        String[] migrations = {
                "ALTER TABLE books ADD COLUMN card_id TEXT",
                "ALTER TABLE books ADD COLUMN annotation TEXT",
                "ALTER TABLE books ADD COLUMN document_uuid TEXT",
                "ALTER TABLE books ADD COLUMN cfi TEXT",
                "ALTER TABLE progress ADD COLUMN document_uuid TEXT",
                "ALTER TABLE progress ADD COLUMN cfi TEXT",
                "ALTER TABLE sync_queue ADD COLUMN document_uuid TEXT",
                "ALTER TABLE sync_queue ADD COLUMN cfi TEXT",
                "ALTER TABLE bookmarks ADD COLUMN timestamp INTEGER",
                "ALTER TABLE bookmarks ADD COLUMN created_at INTEGER",
                "ALTER TABLE chapters ADD COLUMN original_opf_spine_index INTEGER DEFAULT -1",
                "ALTER TABLE chapters ADD COLUMN opf_item_id TEXT",
                "ALTER TABLE chapters ADD COLUMN char_count INTEGER DEFAULT 0",
                "ALTER TABLE books ADD COLUMN file_url TEXT",
                "ALTER TABLE books ADD COLUMN is_user_book INTEGER DEFAULT 0",
                "ALTER TABLE books ADD COLUMN linked_audio_uuid TEXT",
                "ALTER TABLE books ADD COLUMN audio_percent REAL DEFAULT 0",
                "ALTER TABLE books ADD COLUMN audio_updated_at INTEGER DEFAULT 0",
                "ALTER TABLE books ADD COLUMN series_uuid TEXT",
                "ALTER TABLE books ADD COLUMN series_title TEXT",
                "ALTER TABLE books ADD COLUMN series_order INTEGER DEFAULT 0",
                "ALTER TABLE books ADD COLUMN series_order_label TEXT",
                "ALTER TABLE books ADD COLUMN series_total INTEGER DEFAULT 0",
                "ALTER TABLE books ADD COLUMN author_uuids TEXT",
                "ALTER TABLE progress ADD COLUMN linked_audio_uuid TEXT",
                "ALTER TABLE progress ADD COLUMN audio_percent REAL DEFAULT 0",
                "ALTER TABLE progress ADD COLUMN audio_updated_at INTEGER DEFAULT 0"
        };
        for (String sql : migrations) {
            try {
                db.execSQL(sql);
            } catch (Throwable ignored) {}
        }
        ensureV12Tables(db);
        try {
            db.execSQL("UPDATE books SET is_user_book = 1 WHERE is_user_book = 0 AND (shelf_type = 'user_books' OR (file_url IS NOT NULL AND file_url != ''))");
        } catch (Throwable ignored) {}
        // Автовосстановление таблицы chapters, если осталась устаревшая схема с одиночным id TEXT PRIMARY KEY
        Cursor schemaCur = null;
        try {
            schemaCur = db.rawQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='chapters'", null);
            if (schemaCur != null && schemaCur.moveToFirst()) {
                String ddl = schemaCur.getString(0);
                if (ddl != null && !ddl.contains("PRIMARY KEY (book_uuid, chapter_index)")) {
                    db.execSQL("DROP TABLE IF EXISTS chapters");
                    db.execSQL("CREATE TABLE IF NOT EXISTS chapters (" +
                            "id TEXT," +
                            "book_uuid TEXT," +
                            "chapter_index INTEGER," +
                            "title TEXT," +
                            "content TEXT," +
                            "is_downloaded INTEGER," +
                            "original_opf_spine_index INTEGER DEFAULT -1," +
                            "opf_item_id TEXT," +
                            "char_count INTEGER DEFAULT 0," +
                            "PRIMARY KEY (book_uuid, chapter_index)" +
                            ")");
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (schemaCur != null) {
                try { schemaCur.close(); } catch (Throwable ignored) {}
            }
        }
        ensureHiddenBooksTable(db);
        ensureBookResetOverridesTable(db);
    }

    private void createTables(SQLiteDatabase db) {
        // Таблица книг
        db.execSQL("CREATE TABLE IF NOT EXISTS books (" +
                "uuid TEXT PRIMARY KEY," +
                "card_id TEXT," +
                "title TEXT," +
                "author TEXT," +
                "annotation TEXT," +
                "cover_url TEXT," +
                "local_cover_path TEXT," +
                "percent REAL," +
                "total_chapters INTEGER," +
                "current_chapter INTEGER," +
                "current_paragraph INTEGER," +
                "shelf_type TEXT," +
                "is_downloaded INTEGER," +
                "last_read_timestamp INTEGER," +
                "document_uuid TEXT," +
                "cfi TEXT," +
                "file_url TEXT," +
                "is_user_book INTEGER DEFAULT 0," +
                "linked_audio_uuid TEXT," +
                "audio_percent REAL DEFAULT 0," +
                "audio_updated_at INTEGER DEFAULT 0," +
                "series_uuid TEXT," +
                "series_title TEXT," +
                "series_order INTEGER DEFAULT 0," +
                "series_order_label TEXT," +
                "series_total INTEGER DEFAULT 0," +
                "author_uuids TEXT" +
                ")");
        ensureV12Tables(db);

        // Таблица глав (составной ключ исключает перезапись глав при открытии нескольких книг)
        db.execSQL("CREATE TABLE IF NOT EXISTS chapters (" +
                "id TEXT," +
                "book_uuid TEXT," +
                "chapter_index INTEGER," +
                "title TEXT," +
                "content TEXT," +
                "is_downloaded INTEGER," +
                "original_opf_spine_index INTEGER DEFAULT -1," +
                "opf_item_id TEXT," +
                "char_count INTEGER DEFAULT 0," +
                "PRIMARY KEY (book_uuid, chapter_index)" +
                ")");

        // Таблица прогресса
        db.execSQL("CREATE TABLE IF NOT EXISTS progress (" +
                "book_uuid TEXT PRIMARY KEY," +
                "percent REAL," +
                "chapter_index INTEGER," +
                "paragraph_index INTEGER," +
                "page_index INTEGER," +
                "timestamp INTEGER," +
                "is_synced INTEGER," +
                "document_uuid TEXT," +
                "cfi TEXT," +
                "linked_audio_uuid TEXT," +
                "audio_percent REAL DEFAULT 0," +
                "audio_updated_at INTEGER DEFAULT 0," +
                "series_uuid TEXT," +
                "series_title TEXT," +
                "series_order INTEGER DEFAULT 0," +
                "series_order_label TEXT," +
                "series_total INTEGER DEFAULT 0," +
                "author_uuids TEXT" +
                ")");
        ensureV12Tables(db);

        // Очередь офлайн-синхронизации прогресса
        db.execSQL("CREATE TABLE IF NOT EXISTS sync_queue (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "book_uuid TEXT," +
                "percent REAL," +
                "chapter_index INTEGER," +
                "paragraph_index INTEGER," +
                "timestamp INTEGER," +
                "document_uuid TEXT," +
                "cfi TEXT" +
                ")");

        // Закладки и цитаты пользователя
        ensureBookmarksTable(db);
        ensureQuotesTable(db);
        ensureHiddenBooksTable(db);
        ensurePendingShelfMovesTable(db);

        // Гарантируем наличие всех колонок для баз, обновленных с предыдущих версий
        ensureSchemaMigration(db);
    }

    private void ensureBookmarksTable(SQLiteDatabase db) {
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS bookmarks (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "book_uuid TEXT," +
                    "chapter_index INTEGER," +
                    "page_index INTEGER," +
                    "title TEXT," +
                    "snippet TEXT," +
                    "timestamp INTEGER," +
                    "created_at INTEGER" +
                    ")");
        } catch (Exception ignored) {}
    }

    private volatile boolean pendingShelfMovesSchemaChecked = false;

    private void ensurePendingShelfMovesTable(SQLiteDatabase db) {
        if (pendingShelfMovesSchemaChecked) return;
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS pending_shelf_moves (" +
                    "uuid TEXT PRIMARY KEY," +
                    "card_id TEXT," +
                    "target_shelf TEXT," +
                    "updated_at INTEGER DEFAULT 0" +
                    ")");
            pendingShelfMovesSchemaChecked = true;
        } catch (Exception ignored) {}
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
        } catch (Exception ignored) {}
    }

    public synchronized void clearPendingShelfMove(String uuid) {
        if (uuid == null || uuid.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensurePendingShelfMovesTable(db);
            db.delete("pending_shelf_moves", "uuid = ?", new String[]{uuid});
        } catch (Exception ignored) {}
    }

    public synchronized void clearPendingShelfMoveIfMatches(String uuid, String targetShelf) {
        if (uuid == null || uuid.isEmpty() || targetShelf == null || targetShelf.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensurePendingShelfMovesTable(db);
            db.delete("pending_shelf_moves", "uuid = ? AND target_shelf = ?", new String[]{uuid, targetShelf});
        } catch (Exception ignored) {}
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
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return result;
    }

    private void ensureHiddenBooksTable(SQLiteDatabase db) {
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS hidden_books (" +
                    "uuid TEXT PRIMARY KEY," +
                    "removed_at INTEGER" +
                    ")");
        } catch (Exception ignored) {}
    }

    private volatile boolean resetOverridesSchemaChecked = false;

    private void ensureBookResetOverridesTable(SQLiteDatabase db) {
        if (resetOverridesSchemaChecked) return;
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS book_reset_overrides (" +
                    "uuid TEXT PRIMARY KEY," +
                    "reset_ts INTEGER," +
                    "target_shelf TEXT," +
                    "needs_cloud_reset INTEGER DEFAULT 0" +
                    ")");
            boolean hasNeedsCloudReset = false;
            Cursor c = null;
            try {
                c = db.rawQuery("PRAGMA table_info(book_reset_overrides)", null);
                if (c != null) {
                    int nameIdx = c.getColumnIndex("name");
                    while (c.moveToNext()) {
                        if (nameIdx >= 0 && "needs_cloud_reset".equalsIgnoreCase(c.getString(nameIdx))) {
                            hasNeedsCloudReset = true;
                            break;
                        }
                    }
                }
            } finally {
                if (c != null) c.close();
            }
            if (!hasNeedsCloudReset) {
                db.execSQL("ALTER TABLE book_reset_overrides ADD COLUMN needs_cloud_reset INTEGER DEFAULT 0");
            }
            resetOverridesSchemaChecked = true;
        } catch (Exception ignored) {}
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
        } catch (Exception ignored) {}
    }

    private void setNeedsCloudResetInternal(SQLiteDatabase db, String uuid, boolean needsReset) {
        if (db == null || uuid == null || uuid.isEmpty()) return;
        try {
            ensureBookResetOverridesTable(db);
            ContentValues cv = new ContentValues();
            cv.put("needs_cloud_reset", needsReset ? 1 : 0);
            db.update("book_reset_overrides", cv, "uuid = ?", new String[]{uuid});
        } catch (Exception ignored) {}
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
        } catch (Exception ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return result;
    }

    private void clearBookResetOverrideInternal(SQLiteDatabase db, String uuid) {
        if (db == null || uuid == null || uuid.isEmpty()) return;
        try {
            ensureBookResetOverridesTable(db);
            db.delete("book_reset_overrides", "uuid = ?", new String[]{uuid});
        } catch (Exception ignored) {}
    }

    private long getBookResetOverrideTimestampInternal(SQLiteDatabase db, String uuid) {
        if (db == null || uuid == null || uuid.isEmpty()) return 0L;
        Cursor c = null;
        try {
            if (!db.isReadOnly()) {
                ensureBookResetOverridesTable(db);
            }
            c = db.rawQuery("SELECT reset_ts FROM book_reset_overrides WHERE uuid = ?", new String[]{uuid});
            if (c != null && c.moveToFirst()) {
                return c.getLong(0);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return 0L;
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
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS quotes (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "book_uuid TEXT," +
                    "quote_uuid TEXT," +
                    "chapter_index INTEGER," +
                    "start_offset INTEGER," +
                    "end_offset INTEGER," +
                    "cfi TEXT," +
                    "text TEXT," +
                    "note TEXT," +
                    "created_at INTEGER," +
                    "synced INTEGER DEFAULT 0" +
                    ")");
        } catch (Exception ignored) {}
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        createTables(db);
        ensureBookmarksTable(db);
        try {
            // Очищаем искаженный багом progress:1 прогресс (100% при 0 главе или на полках "reading"/"to_read")
            db.execSQL("UPDATE books SET percent = 0.0, current_chapter = 0, current_paragraph = 0 " +
                    "WHERE percent >= 99.0 AND (shelf_type = 'reading' OR shelf_type = 'to_read' OR current_chapter = 0)");
            db.execSQL("UPDATE progress SET percent = 0.0, chapter_index = 0, paragraph_index = 0, page_index = 0 " +
                    "WHERE percent >= 99.0 AND chapter_index = 0");
        } catch (Exception ignored) {}

        if (oldVersion < 5) {
            try {
                // Очищаем старые фрагментированные главы для автоматического перепарсинга по подлинному оглавлению TOC
                db.execSQL("DELETE FROM chapters");
                // Сбрасываем старые индексы фрагментов, сохраняя процент прочитанного для корректного пересчета
                db.execSQL("UPDATE progress SET chapter_index = -1, page_index = 0");
                db.execSQL("UPDATE books SET current_chapter = -1");
            } catch (Exception ignored) {}
        }

        if (oldVersion < 6) {
            try {
                // Сбрасываем ложный прогресс, ранее ошибочно записанный для книг каталога и поиска
                db.execSQL("UPDATE books SET percent = 0.0, current_chapter = 0, current_paragraph = 0 " +
                        "WHERE shelf_type = 'catalog' OR shelf_type = 'search'");
            } catch (Exception ignored) {}
        }

        if (oldVersion < 7) {
            try {
                // Очищаем кэшированные главы без изображений для автоматического перепарсинга с поддержкой графики
                db.execSQL("DELETE FROM chapters");
            } catch (Exception ignored) {}
        }

        if (oldVersion < 10) {
            try {
                db.execSQL("DROP TABLE IF EXISTS chapters");
                createTables(db);
            } catch (Exception ignored) {}
            ensureSchemaMigration(db);
        } else if (oldVersion < 12) {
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

    /**
     * Сверка локальных личных загрузок (is_user_book=1 / shelf_type='user_books') с актуальным
     * ответом /profile/uploads: удаляет файлы, убранные пользователем на другом устройстве,
     * и сохраняет актуальные записи.
     */
    public synchronized int reconcileUserUploadedBooks(List<Book> cloudUserBooks) {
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
                if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
            if (cloudUserBooks != null) {
                for (Book book : cloudUserBooks) {
                    if (book != null && book.getUuid() != null && !book.getUuid().isEmpty()) {
                        // Если пользователь повторно загрузил ранее скрытый EPUB, восстанавливаем видимость
                        db.delete("hidden_books", "uuid = ?", new String[]{book.getUuid()});
                    }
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
                    if (qc != null) try { qc.close(); } catch (Throwable ignored) {}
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
                if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
            // Очищаем скрытые записи для книг, уже удалённых с сервера (чтобы повторное добавление позже на смартфоне не блокировалось)
            java.util.List<String> staleHidden = new java.util.ArrayList<>();
            Cursor hc = null;
            try {
                hc = db.rawQuery("SELECT uuid FROM hidden_books", null);
                while (hc != null && hc.moveToNext()) {
                    String hu = hc.getString(0);
                    if (hu != null && !serverUuids.contains(hu)) {
                        staleHidden.add(hu);
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (hc != null) try { hc.close(); } catch (Throwable ignored) {}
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
        if (overrideShelfType == null) {
            long hiddenRemovedAt = getHiddenRemovedAtInternal(db, book.getUuid());
            if (hiddenRemovedAt >= 0L) {
                if (cloudTimestamp > 0L && cloudTimestamp > hiddenRemovedAt) {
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
        int bestLocalPage = 0;

        try {
            // 1. Проверяем локальную запись в таблице books
            Cursor c = null;
            try {
                c = db.rawQuery("SELECT percent, is_downloaded, last_read_timestamp, current_chapter, current_paragraph, shelf_type, card_id, file_url, document_uuid, cfi, linked_audio_uuid, audio_percent, audio_updated_at, is_user_book, series_uuid, series_title, series_order, series_order_label, series_total, author_uuids FROM books WHERE uuid = ?", new String[]{book.getUuid()});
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

                    if (localDown == 1) {
                        effectiveDownloaded = true;
                    }

                    boolean localCorrupted = (localPercent >= 99.0 && localCh == 0);
                    if (!localCorrupted) {
                        bestLocalPercent = localPercent;
                        bestLocalTs = localTs;
                        bestLocalCh = localCh;
                        bestLocalPar = localPar;
                    }
                }
            } finally {
                if (c != null) try { c.close(); } catch (Throwable ignored) {}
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

                    boolean progCorrupted = (progPercent >= 99.0 && progCh == 0);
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
                if (pc != null) try { pc.close(); } catch (Throwable ignored) {}
            }

            Cursor qc = null;
            try {
                qc = db.rawQuery("SELECT 1 FROM sync_queue WHERE book_uuid = ?", new String[]{book.getUuid()});
                if (qc != null) {
                    hasUnsyncedQueue = qc.moveToFirst();
                }
            } finally {
                if (qc != null) try { qc.close(); } catch (Throwable ignored) {}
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

            boolean savedInRecentSession = com.onyx.yandexbooks.core.sync.SyncManager.wasBookSavedRecently(book.getUuid(), 15000L);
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
                // Локального прогресса нет - защита от ложного 100% при 0 главе и после локального сброса
                if (cloudDoneBlockedByReset || (effectivePercent >= 99.0 && effectiveChapter == 0)) {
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

            cv.put("title", book.getTitle());
            cv.put("author", book.getAuthor());
            cv.put("annotation", book.getAnnotation());
            cv.put("cover_url", book.getCoverUrl());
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

            db.insertWithOnConflict("books", null, cv, SQLiteDatabase.CONFLICT_REPLACE);

            if (effectivePercent > 0) {
                book.setPercent(effectivePercent);
                book.setCurrentChapterIndex(effectiveChapter);
                book.setCurrentParagraphIndex(effectiveParagraph);
                book.setCfi(effectiveCfi);
                book.setLastReadTimestamp(effectiveTimestamp);
                syncInitialCloudProgress(db, book, serverIsNewerAndFurther);
            }
        } catch (Exception ignored) {}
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
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
            if (bc != null) try { bc.close(); } catch (Throwable ignored) {}
        }
    }

    public synchronized void updateBookDownloaded(String uuid, boolean isDownloaded) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("is_downloaded", isDownloaded ? 1 : 0);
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
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
                recordBookResetOverrideInternal(db, uuid, shelfType, now);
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
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return docUuid;
    }

    public synchronized void resetReadingProgress(String uuid) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ensureHiddenBooksTable(db);
            ensureBookResetOverridesTable(db);
            db.delete("hidden_books", "uuid = ?", new String[]{uuid});
            long now = System.currentTimeMillis();
            ContentValues cv = new ContentValues();
            cv.put("percent", 0.0);
            cv.put("current_chapter", 0);
            cv.put("current_paragraph", 0);
            cv.put("cfi", "");
            cv.put("last_read_timestamp", now);
            cv.put("shelf_type", "to_read");
            db.update("books", cv, "uuid = ?", new String[]{uuid});
            db.delete("progress", "book_uuid = ?", new String[]{uuid});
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
            ensureHiddenBooksTable(db);
            ensureQuotesTable(db);
            ContentValues cv = new ContentValues();
            cv.put("uuid", uuid);
            cv.put("removed_at", System.currentTimeMillis());
            db.insertWithOnConflict("hidden_books", null, cv, SQLiteDatabase.CONFLICT_REPLACE);

            db.delete("books", "uuid = ?", new String[]{uuid});
            db.delete("chapters", "book_uuid = ?", new String[]{uuid});
            db.delete("progress", "book_uuid = ?", new String[]{uuid});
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
        if (db == null) return;
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS user_bookshelves (" +
                    "uuid TEXT PRIMARY KEY," +
                    "title TEXT," +
                    "kind TEXT," +
                    "books_count INTEGER DEFAULT 0," +
                    "creator_name TEXT," +
                    "following INTEGER DEFAULT 0," +
                    "updated_at INTEGER DEFAULT 0" +
                    ")");
            db.execSQL("CREATE TABLE IF NOT EXISTS bookshelf_items (" +
                    "shelf_uuid TEXT," +
                    "book_uuid TEXT," +
                    "position INTEGER DEFAULT 0," +
                    "PRIMARY KEY (shelf_uuid, book_uuid)" +
                    ")");
            db.execSQL("CREATE TABLE IF NOT EXISTS series_cache (" +
                    "series_uuid TEXT PRIMARY KEY," +
                    "title TEXT," +
                    "authors TEXT," +
                    "description TEXT," +
                    "total_books INTEGER DEFAULT 0," +
                    "following INTEGER DEFAULT 0," +
                    "next_book_uuid TEXT," +
                    "items_json TEXT," +
                    "updated_at INTEGER DEFAULT 0" +
                    ")");
        } catch (Throwable ignored) {}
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
        } catch (Throwable ignored) {}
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
        } catch (Throwable ignored) {}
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
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
            if (sc != null) try { sc.close(); } catch (Throwable ignored) {}
        }
        return new ArrayList<>(map.values());
    }

    public synchronized int getBooksCountByShelf(String shelfType) {
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = null;
        int count = 0;
        try {
            if ("all".equals(shelfType)) {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE uuid != 'local_only_book'", null);
            } else if ("downloaded".equals(shelfType)) {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE is_downloaded = 1 AND uuid != 'local_only_book'", null);
            } else if ("user_books".equals(shelfType)) {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE is_user_book = 1 OR shelf_type = 'user_books'", null);
            } else if ("series_count".equals(shelfType)) {
                ensureV12Tables(db);
                c = db.rawQuery(
                        "SELECT COUNT(DISTINCT su) FROM (" +
                                "SELECT series_uuid AS su FROM books WHERE series_uuid IS NOT NULL AND series_uuid != '' AND uuid != 'local_only_book' " +
                                "UNION SELECT series_uuid AS su FROM series_cache WHERE following = 1" +
                                ")", null);
            } else {
                c = db.rawQuery("SELECT COUNT(*) FROM books WHERE shelf_type = ?", new String[]{shelfType});
            }
            if (c != null && c.moveToFirst()) {
                count = c.getInt(0);
            }
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return b;
    }

    public synchronized List<Book> getBooksByShelf(String shelfType) {
        List<Book> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        Cursor c = null;
        try {
            if ("all".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE uuid != 'local_only_book' ORDER BY last_read_timestamp DESC", null);
            } else if ("all_reading".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE shelf_type = 'reading' AND uuid != 'local_only_book' ORDER BY last_read_timestamp DESC", null);
            } else if ("all_to_read".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE shelf_type = 'to_read' AND uuid != 'local_only_book' ORDER BY last_read_timestamp DESC", null);
            } else if ("all_done".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE shelf_type = 'done' AND uuid != 'local_only_book' ORDER BY last_read_timestamp DESC", null);
            } else if ("downloaded".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE is_downloaded = 1 AND uuid != 'local_only_book' ORDER BY last_read_timestamp DESC", null);
            } else if ("user_books".equals(shelfType)) {
                c = db.rawQuery("SELECT * FROM books WHERE is_user_book = 1 OR shelf_type = 'user_books' ORDER BY last_read_timestamp DESC", null);
            } else if (shelfType != null && shelfType.startsWith("series:")) {
                String su = shelfType.substring("series:".length());
                c = db.rawQuery("SELECT * FROM books WHERE series_uuid = ? ORDER BY series_order ASC, last_read_timestamp DESC", new String[]{su});
            } else {
                c = db.rawQuery("SELECT * FROM books WHERE shelf_type = ? ORDER BY last_read_timestamp DESC", new String[]{shelfType});
            }
            if (c != null) {
                while (c.moveToNext()) {
                    list.add(parseBookFromCursor(c));
                }
            }
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
        db.insertWithOnConflict("progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE);

        String existingShelf = null;
        Cursor sc = null;
        try {
            sc = db.rawQuery("SELECT shelf_type FROM books WHERE uuid = ?", new String[]{progress.getBookUuid()});
            if (sc != null && sc.moveToFirst()) {
                existingShelf = sc.getString(0);
            }
        } finally {
            if (sc != null) try { sc.close(); } catch (Throwable ignored) {}
        }

        // Также обновляем процент, главы, полку и таймштамп в таблице books
        ContentValues bookCv = new ContentValues();
        bookCv.put("percent", progress.getPercent());
        bookCv.put("current_chapter", progress.getChapterIndex());
        bookCv.put("current_paragraph", progress.getParagraphIndex());
        if (progress.getTimestamp() > 0L) {
            bookCv.put("last_read_timestamp", progress.getTimestamp());
        } else if (!progress.isSyncedWithServer()) {
            bookCv.put("last_read_timestamp", System.currentTimeMillis());
        }
        if ("user_books".equals(existingShelf)) {
            bookCv.put("is_user_book", 1);
        }
        if (progress.getPercent() >= 99.0 && (progress.getChapterIndex() > 0 || progress.getPercent() >= 99.9)) {
            bookCv.put("shelf_type", "done");
            clearBookResetOverrideInternal(db, progress.getBookUuid());
        } else {
            bookCv.put("shelf_type", "reading");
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
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
                if (bc != null) try { bc.close(); } catch (Throwable ignored) {}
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
        List<ReadingProgress> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        java.util.Set<String> seenUuids = new java.util.HashSet<>();

        // 1. Очередь sync_queue
        List<ReadingProgress> queue = getPendingSyncQueue();
        for (ReadingProgress qp : queue) {
            list.add(qp);
            seenUuids.add(qp.getBookUuid());
        }

        // 2. Несинхронизированные записи из таблицы progress (is_synced == 0)
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT * FROM progress WHERE is_synced = 0", null);
            if (c != null) {
                while (c.moveToNext()) {
                    String uuid = c.getString(c.getColumnIndex("book_uuid"));
                    if (uuid != null && !uuid.startsWith("__local_") && !seenUuids.contains(uuid)) {
                        ReadingProgress p = new ReadingProgress();
                        p.setBookUuid(uuid);
                        p.setPercent(c.getDouble(c.getColumnIndex("percent")));
                        p.setChapterIndex(c.getInt(c.getColumnIndex("chapter_index")));
                        p.setParagraphIndex(c.getInt(c.getColumnIndex("paragraph_index")));
                        p.setPageIndex(c.getInt(c.getColumnIndex("page_index")));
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
                            if (bc != null) try { bc.close(); } catch (Throwable ignored) {}
                        }

                        list.add(p);
                        seenUuids.add(uuid);
                    }
                }
            }
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return list;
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
                        if (bc != null) try { bc.close(); } catch (Throwable ignored) {}
                    }
                    list.add(p);
                }
            }
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureBookmarksTable(db);
            ContentValues cv = new ContentValues();
            cv.put("book_uuid", bookUuid);
            cv.put("chapter_index", chapterIndex);
            cv.put("page_index", pageIndex);
            cv.put("title", title);
            cv.put("snippet", snippet);
            cv.put("timestamp", System.currentTimeMillis());
            return db.insert("bookmarks", null, cv);
        } catch (Exception e) {
            android.util.Log.e("DatabaseHelper", "Failed to add bookmark", e);
            return -1;
        }
    }

    public synchronized List<Bookmark> getBookmarks(String bookUuid) {
        List<Bookmark> list = new ArrayList<>();
        Cursor c = null;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureBookmarksTable(db);
            c = db.rawQuery("SELECT * FROM bookmarks WHERE book_uuid = ? ORDER BY timestamp DESC", new String[]{bookUuid});
            if (c != null) {
                while (c.moveToNext()) {
                    Bookmark b = new Bookmark();
                    b.id = c.getLong(c.getColumnIndex("id"));
                    b.bookUuid = c.getString(c.getColumnIndex("book_uuid"));
                    b.chapterIndex = c.getInt(c.getColumnIndex("chapter_index"));
                    b.pageIndex = c.getInt(c.getColumnIndex("page_index"));
                    b.title = c.getString(c.getColumnIndex("title"));
                    b.snippet = c.getString(c.getColumnIndex("snippet"));
                    b.timestamp = c.getLong(c.getColumnIndex("timestamp"));
                    list.add(b);
                }
            }
        } catch (Exception e) {
            android.util.Log.e("DatabaseHelper", "Failed to get bookmarks", e);
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return list;
    }

    public synchronized void deleteBookmark(long id) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureBookmarksTable(db);
            db.delete("bookmarks", "id = ?", new String[]{String.valueOf(id)});
        } catch (Exception e) {
            android.util.Log.e("DatabaseHelper", "Failed to delete bookmark", e);
        }
    }

    public synchronized long insertQuote(Quote quote) {
        if (quote == null || quote.bookUuid == null) return -1;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureQuotesTable(db);
            ContentValues cv = new ContentValues();
            cv.put("book_uuid", quote.bookUuid);
            cv.put("quote_uuid", quote.quoteUuid != null ? quote.quoteUuid : "");
            cv.put("chapter_index", quote.chapterIndex);
            cv.put("start_offset", quote.startOffset);
            cv.put("end_offset", quote.endOffset);
            cv.put("cfi", quote.cfi != null ? quote.cfi : "");
            cv.put("text", quote.text != null ? quote.text : "");
            cv.put("note", quote.note != null ? quote.note : "");
            long now = quote.createdAt > 0 ? quote.createdAt : System.currentTimeMillis();
            cv.put("created_at", now);
            cv.put("synced", quote.synced ? 1 : 0);
            long id = db.insert("quotes", null, cv);
            quote.id = id;
            quote.createdAt = now;
            return id;
        } catch (Exception e) {
            android.util.Log.e("DatabaseHelper", "Failed to insert quote", e);
            return -1;
        }
    }

    public synchronized List<Quote> getQuotesForBook(String bookUuid) {
        List<Quote> list = new ArrayList<>();
        if (bookUuid == null) return list;
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            ensureQuotesTable(db);
            c = db.rawQuery("SELECT * FROM quotes WHERE book_uuid = ? ORDER BY created_at DESC", new String[]{bookUuid});
            if (c != null) {
                while (c.moveToNext()) {
                    list.add(readQuoteFromCursor(c));
                }
            }
        } catch (Exception e) {
            android.util.Log.e("DatabaseHelper", "Failed to get quotes", e);
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return list;
    }

    public synchronized List<Quote> getQuotesForChapter(String bookUuid, int chapterIndex) {
        List<Quote> list = new ArrayList<>();
        if (bookUuid == null) return list;
        Cursor c = null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            ensureQuotesTable(db);
            c = db.rawQuery(
                    "SELECT * FROM quotes WHERE book_uuid = ? AND chapter_index = ? ORDER BY start_offset ASC",
                    new String[]{bookUuid, String.valueOf(chapterIndex)}
            );
            if (c != null) {
                while (c.moveToNext()) {
                    list.add(readQuoteFromCursor(c));
                }
            }
        } catch (Exception e) {
            android.util.Log.e("DatabaseHelper", "Failed to get chapter quotes", e);
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return list;
    }

    private Quote readQuoteFromCursor(Cursor c) {
        Quote q = new Quote();
        q.id = c.getLong(c.getColumnIndex("id"));
        q.bookUuid = c.getString(c.getColumnIndex("book_uuid"));
        q.quoteUuid = c.getString(c.getColumnIndex("quote_uuid"));
        q.chapterIndex = c.getInt(c.getColumnIndex("chapter_index"));
        q.startOffset = c.getInt(c.getColumnIndex("start_offset"));
        q.endOffset = c.getInt(c.getColumnIndex("end_offset"));
        q.cfi = c.getString(c.getColumnIndex("cfi"));
        q.text = c.getString(c.getColumnIndex("text"));
        q.note = c.getString(c.getColumnIndex("note"));
        q.createdAt = c.getLong(c.getColumnIndex("created_at"));
        q.synced = c.getInt(c.getColumnIndex("synced")) == 1;
        return q;
    }

    public synchronized void deleteQuote(long id) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureQuotesTable(db);
            db.delete("quotes", "id = ?", new String[]{String.valueOf(id)});
        } catch (Exception e) {
            android.util.Log.e("DatabaseHelper", "Failed to delete quote", e);
        }
    }

    public synchronized void markQuoteSynced(long id, String remoteQuoteUuid) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureQuotesTable(db);
            ContentValues cv = new ContentValues();
            cv.put("synced", 1);
            if (remoteQuoteUuid != null && !remoteQuoteUuid.isEmpty()) {
                cv.put("quote_uuid", remoteQuoteUuid);
            }
            db.update("quotes", cv, "id = ?", new String[]{String.valueOf(id)});
        } catch (Exception e) {
            android.util.Log.e("DatabaseHelper", "Failed to mark quote synced", e);
        }
    }

    public synchronized void upsertCloudQuotes(String bookUuid, List<Quote> cloudQuotes) {
        if (bookUuid == null || cloudQuotes == null || cloudQuotes.isEmpty()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureQuotesTable(db);
            List<Quote> existing = getQuotesForBook(bookUuid);
            for (Quote cq : cloudQuotes) {
                if (cq == null || cq.text == null || cq.text.trim().isEmpty()) continue;
                boolean found = false;
                for (Quote loc : existing) {
                    if (cq.quoteUuid != null && !cq.quoteUuid.isEmpty() && cq.quoteUuid.equals(loc.quoteUuid)) {
                        found = true;
                        break;
                    }
                    if (loc.text != null && loc.text.trim().equals(cq.text.trim()) && loc.chapterIndex == cq.chapterIndex) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    cq.bookUuid = bookUuid;
                    cq.synced = true;
                    insertQuote(cq);
                }
            }
        } catch (Exception e) {
            android.util.Log.e("DatabaseHelper", "Failed to upsert cloud quotes", e);
        }
    }

    /**
     * Заменяет синхронизированные облачные цитаты (synced = 1) только личными цитатами пользователя,
     * сохраняя локальные несинхронизированные цитаты (synced = 0).
     */
    public synchronized void replaceSyncedCloudQuotes(String bookUuid, List<Quote> personalCloudQuotes) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        SQLiteDatabase db = null;
        try {
            db = getWritableDatabase();
            db.beginTransaction();
            ensureQuotesTable(db);
            db.delete("quotes", "book_uuid = ? AND synced = 1", new String[]{bookUuid});
            if (personalCloudQuotes != null && !personalCloudQuotes.isEmpty()) {
                upsertCloudQuotes(bookUuid, personalCloudQuotes);
            }
            db.setTransactionSuccessful();
        } catch (Exception e) {
            android.util.Log.e("DatabaseHelper", "Failed to replace synced cloud quotes", e);
        } finally {
            if (db != null) {
                try { db.endTransaction(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Однократная очистка облачных цитат (synced = 1) после обновления с 2.0.0,
     * куда могли попасть чужие публичные цитаты из /books/{uuid}/quotes.
     */
    public synchronized void purgeLegacyCloudQuotesIfNeeded(AppSettings settings) {
        if (settings == null || settings.isQuotesPurgedV201()) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ensureQuotesTable(db);
            db.delete("quotes", "synced = 1", null);
            settings.setQuotesPurgedV201(true);
        } catch (Exception e) {
            android.util.Log.w("DatabaseHelper", "Failed to purge legacy cloud quotes", e);
        }
    }

    /**
     * Полная очистка пользовательских данных и внешнего бэкапа при выходе из аккаунта,
     * чтобы при повторном входе или переустановке не восстанавливался прежний аккаунт.
     */
    public synchronized void clearUserAccountDataOnLogout(Context context) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            for (String tbl : new String[]{"books", "chapters", "progress", "bookmarks", "quotes", "sync_queue", "hidden_books", "book_reset_overrides", "pending_shelf_moves", "user_bookshelves", "bookshelf_items", "series_cache"}) {
                try {
                    db.delete(tbl, null, null);
                } catch (Throwable ignored) {}
            }
            try {
                Cursor wc = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null);
                if (wc != null) wc.close();
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            android.util.Log.w("DatabaseHelper", "Failed to clear DB on logout", t);
        }

        if (context == null) return;
        try {
            new com.onyx.yandexbooks.core.auth.TokenStorage(context).clear();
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

    /**
     * Экспортирует полную резервную копию базы данных SQLite, токена авторизации и настроек
     * в общую папку /sdcard/Books/YandexBooks/backup/ и возвращает проверенную сводку (Zero Data Loss).
     */
    public synchronized BackupSummary exportBackupWithSummary(Context context) {
        BackupSummary summary = new BackupSummary();
        if (context == null) return summary;
        try {
            java.io.File extDir = android.os.Environment.getExternalStorageDirectory();
            if (extDir == null || !extDir.canWrite()) return summary;
            java.io.File backupDir = new java.io.File(extDir, "Books/YandexBooks/backup");
            if (!backupDir.exists()) {
                backupDir.mkdirs();
            }
            summary.backupPath = backupDir.getAbsolutePath();

            // 1. Сбрасываем WAL/журнал SQLite, считаем статистику и копируем файл БД
            try {
                SQLiteDatabase wdb = getWritableDatabase();
                android.database.Cursor c = wdb.rawQuery("PRAGMA wal_checkpoint(FULL)", null);
                if (c != null) c.close();
                summary.booksCount = countTableRows(wdb, "books");
                summary.bookmarksCount = countTableRows(wdb, "bookmarks");
                summary.quotesCount = countTableRows(wdb, "quotes");
            } catch (Throwable ignored) {}
            java.io.File dbFile = context.getDatabasePath(DATABASE_NAME);
            java.io.File dstDb = new java.io.File(backupDir, DATABASE_NAME);
            if (dbFile != null && dbFile.exists() && dbFile.length() > 0) {
                copyFileSafe(dbFile, dstDb);
                summary.dbBytes = dstDb.length();
            }

            // 2. Сохраняем токен и настройки в backup_meta.json
            org.json.JSONObject meta = new org.json.JSONObject();
            com.onyx.yandexbooks.core.auth.TokenStorage ts = new com.onyx.yandexbooks.core.auth.TokenStorage(context);
            if (ts.isAuthorized()) {
                meta.put("access_token", ts.getAccessToken());
                if (ts.getRefreshToken() != null) meta.put("refresh_token", ts.getRefreshToken());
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
                if (fos != null) try { fos.close(); } catch (Throwable ignored) {}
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
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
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
        if (context == null) return false;
        try {
            com.onyx.yandexbooks.core.auth.TokenStorage ts = new com.onyx.yandexbooks.core.auth.TokenStorage(context);
            int totalLocalBooks = getBooksCountByShelf("reading")
                    + getBooksCountByShelf("to_read")
                    + getBooksCountByShelf("done")
                    + getBooksCountByShelf("user_books");
            if (ts.isAuthorized() && totalLocalBooks > 0) {
                return false; // Данные уже на месте
            }

            java.io.File extDir = android.os.Environment.getExternalStorageDirectory();
            if (extDir == null || !extDir.exists()) return false;
            java.io.File backupDir = new java.io.File(extDir, "Books/YandexBooks/backup");
            if (!backupDir.exists()) return false;

            boolean restoredAny = false;
            boolean allowDbRestore = (totalLocalBooks == 0);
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
                    if (br != null) try { br.close(); } catch (Throwable ignored) {}
                    if (fis != null) try { fis.close(); } catch (Throwable ignored) {}
                }

                if (meta.optBoolean("logged_out", false)) {
                    return false;
                }

                String metaLogin = meta.optString("user_login", "");
                String currentLogin = ts.getUserLogin();
                boolean sameAccount = (currentLogin == null || currentLogin.isEmpty()
                        || metaLogin.isEmpty() || currentLogin.equalsIgnoreCase(metaLogin));

                if (!ts.isAuthorized()) {
                    String token = meta.optString("access_token", "");
                    if (token.isEmpty()) {
                        return false;
                    }
                    ts.saveTokens(token, meta.optString("refresh_token", ""), 31536000L);
                    ts.setUserLogin(metaLogin);
                    restoredAny = true;
                }

                if (!sameAccount) {
                    allowDbRestore = false;
                }

                if (allowDbRestore) {
                    AppSettings settings = new AppSettings(context);
                    if (meta.has("ui_scale")) settings.setUiScale((float) meta.optDouble("ui_scale", 1.0));
                    if (meta.has("reader_mode")) settings.setReaderMode(meta.optString("reader_mode", AppSettings.READER_MODE_ONYX));
                    if (meta.has("tap_zone_mode")) settings.setTapZoneMode(meta.optString("tap_zone_mode", AppSettings.TAP_ZONE_STANDARD));
                    if (meta.has("custom_tap_zones")) settings.setCustomTapZonesRaw(meta.optString("custom_tap_zones", AppSettings.DEFAULT_CUSTOM_TAP_ZONES));
                    if (meta.has("fullscreen_reader")) settings.setFullscreenReader(meta.optBoolean("fullscreen_reader", false));
                    if (meta.has("margin_mode")) settings.setMarginMode(meta.optString("margin_mode", AppSettings.MARGIN_NARROW));
                    if (meta.has("reader_orientation")) settings.setReaderOrientation(meta.optString("reader_orientation", AppSettings.ORIENTATION_PORTRAIT));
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
                    restoredAny = true;
                }
            }

            java.io.File backupDb = new java.io.File(backupDir, DATABASE_NAME);
            if (allowDbRestore && (restoredAny || ts.isAuthorized()) && backupDb.exists() && backupDb.length() > 0 && totalLocalBooks == 0) {
                try {
                    close();
                } catch (Throwable ignored) {}
                java.io.File dstDb = context.getDatabasePath(DATABASE_NAME);
                if (dstDb != null) {
                    if (dstDb.getParentFile() != null && !dstDb.getParentFile().exists()) {
                        dstDb.getParentFile().mkdirs();
                    }
                    // Удаляем остаточные WAL/SHM/Journal файлы от пустой инициализации
                    for (String suffix : new String[]{"-wal", "-shm", "-journal"}) {
                        java.io.File aux = new java.io.File(dstDb.getAbsolutePath() + suffix);
                        if (aux.exists()) aux.delete();
                    }
                    copyFileSafe(backupDb, dstDb);
                    try {
                        ensureSchemaMigration(getWritableDatabase());
                    } catch (Throwable ignored) {}
                    restoredAny = true;
                }
            }
            return restoredAny;
        } catch (Throwable t) {
            android.util.Log.w("DatabaseHelper", "Backup restore skipped: " + t.getMessage());
            return false;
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
            if (out != null) try { out.close(); } catch (Throwable ignored) {}
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
        }
    }
}
