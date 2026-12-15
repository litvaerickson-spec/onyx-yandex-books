package com.onyx.yandexbooks.core.storage.dao;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.util.IoQuietly;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Управление DDL-схемой SQLite, безопасными PRAGMA, WAL и миграциями v1..v13.
 * Вынесен из монолита DatabaseHelper по паттерну Strangler Fig.
 */
public final class DatabaseSchemaManager {

    private static final String TAG = "DatabaseSchemaManager";

    public static final List<String> COLUMN_MIGRATIONS = Collections.unmodifiableList(Arrays.asList(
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
            "ALTER TABLE progress ADD COLUMN audio_updated_at INTEGER DEFAULT 0",
            "ALTER TABLE books ADD COLUMN changes_count INTEGER DEFAULT 0",
            "ALTER TABLE books ADD COLUMN local_status TEXT DEFAULT 'updated'",
            "ALTER TABLE books ADD COLUMN updated_at INTEGER DEFAULT 0",
            "ALTER TABLE books ADD COLUMN added_at INTEGER DEFAULT 0",
            "ALTER TABLE books ADD COLUMN manually_removed_download INTEGER DEFAULT 0"
    ));

    public static final String CHAPTERS_COMPOSITE_DDL =
            "CREATE TABLE IF NOT EXISTS chapters ("
                    + "id TEXT,"
                    + "book_uuid TEXT,"
                    + "chapter_index INTEGER,"
                    + "title TEXT,"
                    + "content TEXT,"
                    + "is_downloaded INTEGER,"
                    + "original_opf_spine_index INTEGER DEFAULT -1,"
                    + "opf_item_id TEXT,"
                    + "char_count INTEGER DEFAULT 0,"
                    + "PRIMARY KEY (book_uuid, chapter_index)"
                    + ")";

    private volatile boolean v12TablesEnsured = false;
    private volatile boolean v13TablesEnsured = false;
    private volatile boolean schemaMigrationEnsured = false;
    private volatile boolean pendingShelfMovesSchemaChecked = false;
    private volatile boolean resetOverridesSchemaChecked = false;

    public boolean isV13TablesEnsured() {
        return v13TablesEnsured;
    }

    public void invalidateV13TablesEnsured() {
        v13TablesEnsured = false;
    }

    public void resetEnsuredFlags() {
        v12TablesEnsured = false;
        v13TablesEnsured = false;
        schemaMigrationEnsured = false;
        pendingShelfMovesSchemaChecked = false;
        resetOverridesSchemaChecked = false;
    }

    public static void applySafePragmas(@Nullable SQLiteDatabase db) {
        if (db == null) return;
        String[] pragmas = new String[]{
                "PRAGMA busy_timeout=5000",
                "PRAGMA wal_autocheckpoint=1000"
        };
        for (int i = 0; i < pragmas.length; i++) {
            Cursor c = null;
            try {
                c = db.rawQuery(pragmas[i], null);
                if (c != null) {
                    c.moveToFirst();
                }
            } catch (Throwable pragmaErr) {
                DiagLogger.w(TAG, "PRAGMA skipped: " + pragmaErr.getMessage());
            } finally {
                IoQuietly.close(c);
            }
        }
    }

    public boolean runQuickIntegrityCheck(@Nullable SQLiteDatabase readableDb) {
        if (readableDb == null) return false;
        Cursor c = null;
        try {
            c = readableDb.rawQuery("PRAGMA quick_check", null);
            if (c != null && c.moveToFirst()) {
                String res = c.getString(0);
                return "ok".equalsIgnoreCase(res != null ? res.trim() : "");
            }
            return false;
        } catch (Throwable t) {
            DiagLogger.e(TAG, "runQuickIntegrityCheck failed", t);
            return false;
        } finally {
            IoQuietly.close(c);
        }
    }

    public void createTables(@Nullable SQLiteDatabase db) {
        if (db == null) return;
        db.execSQL("CREATE TABLE IF NOT EXISTS books ("
                + "uuid TEXT PRIMARY KEY,"
                + "card_id TEXT,"
                + "title TEXT,"
                + "author TEXT,"
                + "annotation TEXT,"
                + "cover_url TEXT,"
                + "local_cover_path TEXT,"
                + "percent REAL,"
                + "total_chapters INTEGER,"
                + "current_chapter INTEGER,"
                + "current_paragraph INTEGER,"
                + "shelf_type TEXT,"
                + "is_downloaded INTEGER,"
                + "last_read_timestamp INTEGER,"
                + "document_uuid TEXT,"
                + "cfi TEXT,"
                + "file_url TEXT,"
                + "is_user_book INTEGER DEFAULT 0,"
                + "linked_audio_uuid TEXT,"
                + "audio_percent REAL DEFAULT 0,"
                + "audio_updated_at INTEGER DEFAULT 0,"
                + "series_uuid TEXT,"
                + "series_title TEXT,"
                + "series_order INTEGER DEFAULT 0,"
                + "series_order_label TEXT,"
                + "series_total INTEGER DEFAULT 0,"
                + "author_uuids TEXT,"
                + "changes_count INTEGER DEFAULT 0,"
                + "local_status TEXT DEFAULT 'updated',"
                + "updated_at INTEGER DEFAULT 0,"
                + "added_at INTEGER DEFAULT 0,"
                + "manually_removed_download INTEGER DEFAULT 0"
                + ")");

        db.execSQL(CHAPTERS_COMPOSITE_DDL);

        db.execSQL("CREATE TABLE IF NOT EXISTS progress ("
                + "book_uuid TEXT PRIMARY KEY,"
                + "percent REAL,"
                + "chapter_index INTEGER,"
                + "paragraph_index INTEGER,"
                + "page_index INTEGER,"
                + "timestamp INTEGER,"
                + "is_synced INTEGER,"
                + "document_uuid TEXT,"
                + "cfi TEXT,"
                + "linked_audio_uuid TEXT,"
                + "audio_percent REAL DEFAULT 0,"
                + "audio_updated_at INTEGER DEFAULT 0,"
                + "series_uuid TEXT,"
                + "series_title TEXT,"
                + "series_order INTEGER DEFAULT 0,"
                + "series_order_label TEXT,"
                + "series_total INTEGER DEFAULT 0,"
                + "author_uuids TEXT,"
                + "changes_count INTEGER DEFAULT 0,"
                + "local_status TEXT DEFAULT 'updated',"
                + "updated_at INTEGER DEFAULT 0,"
                + "added_at INTEGER DEFAULT 0,"
                + "manually_removed_download INTEGER DEFAULT 0"
                + ")");

        db.execSQL("CREATE TABLE IF NOT EXISTS sync_queue ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "book_uuid TEXT,"
                + "percent REAL,"
                + "chapter_index INTEGER,"
                + "paragraph_index INTEGER,"
                + "timestamp INTEGER,"
                + "document_uuid TEXT,"
                + "cfi TEXT"
                + ")");

        BookmarkQuoteDao.ensureBookmarksTable(db);
        BookmarkQuoteDao.ensureQuotesTable(db);
        ensureHiddenBooksTable(db);
        ensurePendingShelfMovesTable(db);
        ensureSchemaMigration(db);
    }

    public void ensureSchemaMigration(@Nullable SQLiteDatabase db) {
        if (schemaMigrationEnsured || db == null || db.isReadOnly()) return;
        java.util.Map<String, java.util.Set<String>> tableCols = new java.util.HashMap<>();
        db.beginTransaction();
        try {
            for (String sql : COLUMN_MIGRATIONS) {
                String[] parts = sql.trim().split("\\s+");
                if (parts.length >= 6 && "TABLE".equalsIgnoreCase(parts[1]) && "ADD".equalsIgnoreCase(parts[3])) {
                    String tbl = parts[2].toLowerCase(java.util.Locale.US);
                    String col = parts[5].toLowerCase(java.util.Locale.US);
                    java.util.Set<String> cols = tableCols.get(tbl);
                    if (cols == null) {
                        cols = loadTableColumnNames(db, tbl);
                        tableCols.put(tbl, cols);
                    }
                    if (cols.contains(col)) {
                        continue;
                    }
                    try {
                        db.execSQL(sql);
                        cols.add(col);
                    } catch (Throwable t) {
                        DiagLogger.w(TAG, "column migration skipped (" + tbl + "." + col + "): " + t.getMessage());
                    }
                }
            }
            ensureV12Tables(db);
            ensureV13Tables(db);
            try {
                db.execSQL("UPDATE books SET is_user_book = 1 WHERE is_user_book = 0 AND (shelf_type = 'user_books' OR (file_url IS NOT NULL AND file_url != ''))");
            } catch (Throwable t) {
                DiagLogger.w(TAG, "backfill is_user_book skipped: " + t.getMessage());
            }
            Cursor schemaCur = null;
            try {
                schemaCur = db.rawQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='chapters'", null);
                if (schemaCur != null && schemaCur.moveToFirst()) {
                    String ddl = schemaCur.getString(0);
                    if (ddl != null && !ddl.contains("PRIMARY KEY (book_uuid, chapter_index)")) {
                        db.execSQL("DROP TABLE IF EXISTS chapters");
                        db.execSQL(CHAPTERS_COMPOSITE_DDL);
                    }
                }
            } catch (Throwable t) {
                DiagLogger.w(TAG, "chapters composite key migration skipped: " + t.getMessage());
            } finally {
                IoQuietly.close(schemaCur);
            }
            ensureHiddenBooksTable(db);
            ensureBookResetOverridesTable(db);
            ensurePendingShelfMovesTable(db);
            db.setTransactionSuccessful();
            schemaMigrationEnsured = true;
        } finally {
            IoQuietly.endTransaction(db);
        }
    }

    private static java.util.Set<String> loadTableColumnNames(SQLiteDatabase db, String tableName) {
        java.util.Set<String> cols = new java.util.HashSet<>();
        Cursor c = null;
        try {
            c = db.rawQuery("PRAGMA table_info(" + tableName + ")", null);
            if (c != null) {
                int nameIdx = c.getColumnIndex("name");
                while (c.moveToNext()) {
                    if (nameIdx >= 0) {
                        String name = c.getString(nameIdx);
                        if (name != null) cols.add(name.toLowerCase(java.util.Locale.US));
                    }
                }
            }
        } catch (Throwable t) {
            DiagLogger.w(TAG, "loadTableColumnNames(" + tableName + ") failed: " + t.getMessage());
        } finally {
            IoQuietly.close(c);
        }
        return cols;
    }

    public void ensurePendingShelfMovesTable(@Nullable SQLiteDatabase db) {
        if (pendingShelfMovesSchemaChecked || db == null || db.isReadOnly()) return;
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS pending_shelf_moves ("
                    + "uuid TEXT PRIMARY KEY,"
                    + "card_id TEXT,"
                    + "target_shelf TEXT,"
                    + "updated_at INTEGER DEFAULT 0"
                    + ")");
            pendingShelfMovesSchemaChecked = true;
        } catch (Exception e) {
            DiagLogger.w(TAG, "ensurePendingShelfMovesTable failed: " + e.getMessage());
        }
    }

    public void ensureHiddenBooksTable(@Nullable SQLiteDatabase db) {
        if (db == null || db.isReadOnly()) return;
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS hidden_books ("
                    + "uuid TEXT PRIMARY KEY,"
                    + "removed_at INTEGER"
                    + ")");
        } catch (Exception e) {
            DiagLogger.w(TAG, "ensureHiddenBooksTable failed: " + e.getMessage());
        }
    }

    public void ensureBookResetOverridesTable(@Nullable SQLiteDatabase db) {
        if (resetOverridesSchemaChecked || db == null || db.isReadOnly()) return;
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS book_reset_overrides ("
                    + "uuid TEXT PRIMARY KEY,"
                    + "reset_ts INTEGER,"
                    + "target_shelf TEXT,"
                    + "needs_cloud_reset INTEGER DEFAULT 0"
                    + ")");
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
                IoQuietly.close(c);
            }
            if (!hasNeedsCloudReset) {
                db.execSQL("ALTER TABLE book_reset_overrides ADD COLUMN needs_cloud_reset INTEGER DEFAULT 0");
            }
            resetOverridesSchemaChecked = true;
        } catch (Exception e) {
            DiagLogger.w(TAG, "ensureBookResetOverridesTable failed: " + e.getMessage());
        }
    }

    public void ensureV12Tables(@Nullable SQLiteDatabase db) {
        if (v12TablesEnsured || db == null || db.isReadOnly()) return;
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS user_bookshelves ("
                    + "uuid TEXT PRIMARY KEY,"
                    + "title TEXT,"
                    + "kind TEXT,"
                    + "books_count INTEGER DEFAULT 0,"
                    + "creator_name TEXT,"
                    + "following INTEGER DEFAULT 0,"
                    + "updated_at INTEGER DEFAULT 0"
                    + ")");
            db.execSQL("CREATE TABLE IF NOT EXISTS bookshelf_items ("
                    + "shelf_uuid TEXT,"
                    + "book_uuid TEXT,"
                    + "position INTEGER DEFAULT 0,"
                    + "PRIMARY KEY (shelf_uuid, book_uuid)"
                    + ")");
            db.execSQL("CREATE TABLE IF NOT EXISTS series_cache ("
                    + "series_uuid TEXT PRIMARY KEY,"
                    + "title TEXT,"
                    + "authors TEXT,"
                    + "description TEXT,"
                    + "total_books INTEGER DEFAULT 0,"
                    + "following INTEGER DEFAULT 0,"
                    + "next_book_uuid TEXT,"
                    + "items_json TEXT,"
                    + "updated_at INTEGER DEFAULT 0"
                    + ")");
            v12TablesEnsured = true;
        } catch (Throwable t) {
            DiagLogger.w(TAG, "ensureV12Tables failed: " + t.getMessage());
        }
    }

    public void ensureV13Tables(@Nullable SQLiteDatabase db) {
        if (v13TablesEnsured || db == null || db.isReadOnly()) return;
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS books_progress ("
                    + "book_uuid TEXT PRIMARY KEY,"
                    + "document_uuid TEXT,"
                    + "cfi_start TEXT,"
                    + "cfi_end TEXT,"
                    + "progress REAL DEFAULT 0,"
                    + "read_at_ms INTEGER DEFAULT 0,"
                    + "source TEXT DEFAULT 'LOCAL_CONSUMPTION'"
                    + ")");
            db.execSQL("CREATE TABLE IF NOT EXISTS books_reading ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "book_uuid TEXT NOT NULL,"
                    + "document_uuid TEXT,"
                    + "cfi_start TEXT NOT NULL,"
                    + "cfi_end TEXT NOT NULL,"
                    + "read_at_ms INTEGER NOT NULL,"
                    + "timezone_id TEXT NOT NULL,"
                    + "timespent_ms INTEGER DEFAULT 0,"
                    + "session_id TEXT,"
                    + "consumption_type TEXT DEFAULT 'CONSUMPTION'"
                    + ")");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_books_reading_book ON books_reading(book_uuid, id)");
            db.execSQL("CREATE TABLE IF NOT EXISTS sync_meta ("
                    + "meta_key TEXT PRIMARY KEY,"
                    + "meta_value TEXT"
                    + ")");
            db.execSQL("CREATE TABLE IF NOT EXISTS followed_authors ("
                    + "uuid TEXT PRIMARY KEY,"
                    + "name TEXT,"
                    + "avatar_url TEXT,"
                    + "works_count INTEGER DEFAULT 0,"
                    + "roles TEXT,"
                    + "muted INTEGER DEFAULT 0,"
                    + "updated_at INTEGER DEFAULT 0"
                    + ")");
            db.execSQL("CREATE TABLE IF NOT EXISTS reading_stats_log ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "day_key TEXT NOT NULL,"
                    + "hour_of_day INTEGER NOT NULL,"
                    + "book_uuid TEXT NOT NULL,"
                    + "book_title TEXT,"
                    + "book_author TEXT,"
                    + "session_id TEXT,"
                    + "read_at_ms INTEGER NOT NULL,"
                    + "duration_ms INTEGER NOT NULL"
                    + ")");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_reading_stats_day ON reading_stats_log(day_key, hour_of_day)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_reading_stats_ms ON reading_stats_log(read_at_ms)");
            v13TablesEnsured = true;
        } catch (Throwable t) {
            DiagLogger.w(TAG, "ensureV13Tables failed: " + t.getMessage());
        }
    }
}
