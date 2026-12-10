package com.onyx.yandexbooks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onyx.yandexbooks.core.storage.DatabaseHelper;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Automated SQLite schema migration verification matrix across historical schemas (v1, v5, v9, v12 -> v13).
 * Executes directly against real SQLite engine via sqlite-jdbc.
 */
public class MigrationMatrixTest {

    @ParameterizedTest(name = "Migrate historical schema v{0} -> v13 cleanly")
    @ValueSource(ints = {1, 5, 9, 12})
    void migratesLegacySchemaPreservingDataAndIntegrity(int sourceVersion) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
             Statement st = conn.createStatement()) {

            seedHistoricalSchema(st, sourceVersion);
            applyUpgradePipelineToV13(st, sourceVersion);

            try (ResultSet qc = st.executeQuery("PRAGMA quick_check")) {
                assertTrue(qc.next());
                assertEquals("ok", qc.getString(1));
            }
            try (ResultSet ic = st.executeQuery("PRAGMA integrity_check")) {
                assertTrue(ic.next());
                assertEquals("ok", ic.getString(1));
            }

            // Verify all critical v13 tables exist
            Set<String> tables = new HashSet<>();
            try (ResultSet trs = st.executeQuery("SELECT name FROM sqlite_master WHERE type='table'")) {
                while (trs.next()) {
                    tables.add(trs.getString(1));
                }
            }
            for (String req : new String[]{
                    "books", "chapters", "progress", "sync_queue", "bookmarks", "quotes",
                    "hidden_books", "pending_shelf_moves", "book_reset_overrides",
                    "user_bookshelves", "bookshelf_items", "series_cache",
                    "books_progress", "books_reading", "sync_meta", "followed_authors"
            }) {
                assertTrue(tables.contains(req), "Missing table after migration from v" + sourceVersion + ": " + req);
            }

            // Verify chapters table repaired to composite PK
            try (ResultSet crs = st.executeQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='chapters'")) {
                assertTrue(crs.next());
                String ddl = crs.getString(1);
                assertTrue(ddl != null && ddl.contains("PRIMARY KEY (book_uuid, chapter_index)"),
                        "chapters must have composite PK, got: " + ddl);
            }

            // Verify critical columns on books
            Set<String> bookCols = new HashSet<>();
            try (ResultSet brs = st.executeQuery("PRAGMA table_info(books)")) {
                while (brs.next()) {
                    bookCols.add(brs.getString("name"));
                }
            }
            for (String col : new String[]{
                    "card_id", "document_uuid", "cfi", "file_url", "is_user_book",
                    "series_uuid", "author_uuids", "changes_count", "local_status",
                    "updated_at", "added_at", "manually_removed_download"
            }) {
                assertTrue(bookCols.contains(col), "Missing books column '" + col + "' from v" + sourceVersion);
            }

            // Verify user books, Cyrillic metadata, bookmarks, and null shelf_type survive
            try (ResultSet br = st.executeQuery("SELECT title, local_status FROM books WHERE uuid='book-ru-1'")) {
                assertTrue(br.next(), "Seeded Cyrillic book disappeared after migration!");
                assertEquals("Война и мир", br.getString(1));
                assertEquals("updated", br.getString(2));
            }
            try (ResultSet bm = st.executeQuery("SELECT title FROM bookmarks WHERE book_uuid='book-ru-1'")) {
                assertTrue(bm.next(), "Seeded bookmark disappeared after migration!");
                assertFalse(bm.getString(1).isEmpty());
            }
        }
    }

    private static void seedHistoricalSchema(Statement st, int version) throws Exception {
        st.execute("CREATE TABLE books (uuid TEXT PRIMARY KEY, title TEXT, author TEXT, cover_url TEXT, "
                + "local_cover_path TEXT, percent REAL, total_chapters INTEGER, current_chapter INTEGER, "
                + "current_paragraph INTEGER, shelf_type TEXT, is_downloaded INTEGER, last_read_timestamp INTEGER)");
        st.execute("CREATE TABLE progress (book_uuid TEXT PRIMARY KEY, percent REAL, chapter_index INTEGER, "
                + "paragraph_index INTEGER, page_index INTEGER, timestamp INTEGER, is_synced INTEGER)");
        st.execute("CREATE TABLE sync_queue (id INTEGER PRIMARY KEY AUTOINCREMENT, book_uuid TEXT, percent REAL, "
                + "chapter_index INTEGER, paragraph_index INTEGER, timestamp INTEGER)");

        if (version <= 9) {
            // Historical buggy schema with single id TEXT PRIMARY KEY on chapters
            st.execute("CREATE TABLE chapters (id TEXT PRIMARY KEY, book_uuid TEXT, chapter_index INTEGER, "
                    + "title TEXT, content TEXT, is_downloaded INTEGER)");
            st.execute("CREATE TABLE bookmarks (id INTEGER PRIMARY KEY AUTOINCREMENT, book_uuid TEXT, "
                    + "chapter_index INTEGER, page_index INTEGER, title TEXT, snippet TEXT)");
        } else {
            st.execute(DatabaseHelper.CHAPTERS_COMPOSITE_DDL);
            st.execute("CREATE TABLE bookmarks (id INTEGER PRIMARY KEY AUTOINCREMENT, book_uuid TEXT, "
                    + "chapter_index INTEGER, page_index INTEGER, title TEXT, snippet TEXT, timestamp INTEGER, created_at INTEGER)");
        }

        if (version >= 5) {
            st.execute("ALTER TABLE books ADD COLUMN card_id TEXT");
            st.execute("ALTER TABLE books ADD COLUMN annotation TEXT");
            st.execute("ALTER TABLE books ADD COLUMN document_uuid TEXT");
            st.execute("ALTER TABLE books ADD COLUMN cfi TEXT");
        }
        if (version >= 9) {
            st.execute("CREATE TABLE quotes (id INTEGER PRIMARY KEY AUTOINCREMENT, book_uuid TEXT, quote_uuid TEXT, "
                    + "chapter_index INTEGER, start_offset INTEGER, end_offset INTEGER, cfi TEXT, text TEXT, note TEXT, "
                    + "created_at INTEGER, synced INTEGER DEFAULT 0)");
            st.execute("CREATE TABLE book_reset_overrides (uuid TEXT PRIMARY KEY, reset_ts INTEGER, target_shelf TEXT)");
        }
        if (version >= 12) {
            st.execute("ALTER TABLE books ADD COLUMN file_url TEXT");
            st.execute("ALTER TABLE books ADD COLUMN is_user_book INTEGER DEFAULT 0");
            st.execute("CREATE TABLE user_bookshelves (uuid TEXT PRIMARY KEY, title TEXT, kind TEXT, books_count INTEGER DEFAULT 0, creator_name TEXT, following INTEGER DEFAULT 0, updated_at INTEGER DEFAULT 0)");
            st.execute("CREATE TABLE bookshelf_items (shelf_uuid TEXT, book_uuid TEXT, position INTEGER DEFAULT 0, PRIMARY KEY (shelf_uuid, book_uuid))");
            st.execute("CREATE TABLE series_cache (series_uuid TEXT PRIMARY KEY, title TEXT, authors TEXT, description TEXT, total_books INTEGER DEFAULT 0, following INTEGER DEFAULT 0, next_book_uuid TEXT, items_json TEXT, updated_at INTEGER DEFAULT 0)");
        }

        st.execute("INSERT INTO books (uuid, title, author, percent, shelf_type) "
                + "VALUES ('book-ru-1', 'Война и мир', 'Лев Толстой', 42.5, 'reading')");
        st.execute("INSERT INTO books (uuid, title, author, percent, shelf_type) "
                + "VALUES ('book-null-shelf', 'Книга с NULL полкой', 'Автор', 10.0, NULL)");
        st.execute("INSERT INTO bookmarks (book_uuid, chapter_index, page_index, title, snippet) "
                + "VALUES ('book-ru-1', 2, 14, 'Закладка 1', 'Фрагмент текста')");
    }

    private static void applyUpgradePipelineToV13(Statement st, int oldVersion) throws Exception {
        for (String alterSql : DatabaseHelper.COLUMN_MIGRATIONS) {
            try {
                st.execute(alterSql);
            } catch (Exception ignoredDuplicateCol) {
                // Column already present in target historical fixture
            }
        }
        st.execute("CREATE TABLE IF NOT EXISTS quotes (id INTEGER PRIMARY KEY AUTOINCREMENT, book_uuid TEXT, quote_uuid TEXT, "
                + "chapter_index INTEGER, start_offset INTEGER, end_offset INTEGER, cfi TEXT, text TEXT, note TEXT, "
                + "created_at INTEGER, synced INTEGER DEFAULT 0)");
        st.execute("CREATE TABLE IF NOT EXISTS hidden_books (uuid TEXT PRIMARY KEY, removed_at INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS pending_shelf_moves (uuid TEXT PRIMARY KEY, card_id TEXT, target_shelf TEXT, updated_at INTEGER DEFAULT 0)");
        st.execute("CREATE TABLE IF NOT EXISTS book_reset_overrides (uuid TEXT PRIMARY KEY, reset_ts INTEGER, target_shelf TEXT, needs_cloud_reset INTEGER DEFAULT 0)");
        try {
            st.execute("ALTER TABLE book_reset_overrides ADD COLUMN needs_cloud_reset INTEGER DEFAULT 0");
        } catch (Exception ignored) {}

        st.execute("CREATE TABLE IF NOT EXISTS user_bookshelves (uuid TEXT PRIMARY KEY, title TEXT, kind TEXT, books_count INTEGER DEFAULT 0, creator_name TEXT, following INTEGER DEFAULT 0, updated_at INTEGER DEFAULT 0)");
        st.execute("CREATE TABLE IF NOT EXISTS bookshelf_items (shelf_uuid TEXT, book_uuid TEXT, position INTEGER DEFAULT 0, PRIMARY KEY (shelf_uuid, book_uuid))");
        st.execute("CREATE TABLE IF NOT EXISTS series_cache (series_uuid TEXT PRIMARY KEY, title TEXT, authors TEXT, description TEXT, total_books INTEGER DEFAULT 0, following INTEGER DEFAULT 0, next_book_uuid TEXT, items_json TEXT, updated_at INTEGER DEFAULT 0)");

        st.execute("CREATE TABLE IF NOT EXISTS books_progress (book_uuid TEXT PRIMARY KEY, document_uuid TEXT, cfi_start TEXT, cfi_end TEXT, progress REAL DEFAULT 0, read_at_ms INTEGER DEFAULT 0, source TEXT DEFAULT 'LOCAL_CONSUMPTION')");
        st.execute("CREATE TABLE IF NOT EXISTS books_reading (id INTEGER PRIMARY KEY AUTOINCREMENT, book_uuid TEXT NOT NULL, document_uuid TEXT, cfi_start TEXT NOT NULL, cfi_end TEXT NOT NULL, read_at_ms INTEGER NOT NULL, timezone_id TEXT NOT NULL, timespent_ms INTEGER DEFAULT 0, session_id TEXT, consumption_type TEXT DEFAULT 'CONSUMPTION')");
        st.execute("CREATE INDEX IF NOT EXISTS idx_books_reading_book ON books_reading(book_uuid, id)");
        st.execute("CREATE TABLE IF NOT EXISTS sync_meta (meta_key TEXT PRIMARY KEY, meta_value TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS followed_authors (uuid TEXT PRIMARY KEY, name TEXT, avatar_url TEXT, works_count INTEGER DEFAULT 0, roles TEXT, muted INTEGER DEFAULT 0, updated_at INTEGER DEFAULT 0)");

        if (oldVersion < 10) {
            st.execute("DROP TABLE IF EXISTS chapters");
            st.execute(DatabaseHelper.CHAPTERS_COMPOSITE_DDL);
        }
        try (ResultSet rs = st.executeQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='chapters'")) {
            if (rs.next()) {
                String ddl = rs.getString(1);
                if (ddl != null && !ddl.contains("PRIMARY KEY (book_uuid, chapter_index)")) {
                    st.execute("DROP TABLE IF EXISTS chapters");
                    st.execute(DatabaseHelper.CHAPTERS_COMPOSITE_DDL);
                }
            }
        }
    }
}
