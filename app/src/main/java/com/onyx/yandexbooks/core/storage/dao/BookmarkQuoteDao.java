package com.onyx.yandexbooks.core.storage.dao;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import com.onyx.yandexbooks.core.api.models.Quote;
import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.storage.AppSettings;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;
import com.onyx.yandexbooks.core.util.IoQuietly;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * DAO для работы с пользовательскими закладками и цитатами в SQLite.
 * Вынесен из монолита DatabaseHelper по паттерну Strangler Fig.
 */
public final class BookmarkQuoteDao {

    private static final String TAG = "BookmarkQuoteDao";
    private final SQLiteOpenHelper openHelper;

    public BookmarkQuoteDao(SQLiteOpenHelper openHelper) {
        this.openHelper = openHelper;
    }

    public static void ensureBookmarksTable(@Nullable SQLiteDatabase db) {
        if (db == null || db.isReadOnly()) return;
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS bookmarks ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "book_uuid TEXT,"
                    + "chapter_index INTEGER,"
                    + "page_index INTEGER,"
                    + "title TEXT,"
                    + "snippet TEXT,"
                    + "timestamp INTEGER,"
                    + "created_at INTEGER"
                    + ")");
        } catch (Exception e) {
            DiagLogger.w(TAG, "ensureBookmarksTable failed: " + e.getMessage());
        }
    }

    public static void ensureQuotesTable(@Nullable SQLiteDatabase db) {
        if (db == null || db.isReadOnly()) return;
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS quotes ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "book_uuid TEXT,"
                    + "quote_uuid TEXT,"
                    + "chapter_index INTEGER,"
                    + "start_offset INTEGER,"
                    + "end_offset INTEGER,"
                    + "cfi TEXT,"
                    + "text TEXT,"
                    + "note TEXT,"
                    + "created_at INTEGER,"
                    + "synced INTEGER DEFAULT 0"
                    + ")");
        } catch (Exception e) {
            DiagLogger.w(TAG, "ensureQuotesTable failed: " + e.getMessage());
        }
    }

    public long addBookmark(String bookUuid, int chapterIndex, int pageIndex, @Nullable String title, @Nullable String snippet) {
        synchronized (openHelper) {
            try {
                SQLiteDatabase db = openHelper.getWritableDatabase();
                ensureBookmarksTable(db);
                ContentValues cv = new ContentValues();
                cv.put("book_uuid", bookUuid);
                cv.put("chapter_index", chapterIndex);
                cv.put("page_index", pageIndex);
                cv.put("title", title != null ? title : "");
                cv.put("snippet", snippet != null ? snippet : "");
                long nowMs = System.currentTimeMillis();
                cv.put("timestamp", nowMs);
                cv.put("created_at", nowMs);
                return db.insert("bookmarks", null, cv);
            } catch (Exception e) {
                DiagLogger.e(TAG, "Failed to add bookmark", e);
                return -1L;
            }
        }
    }

    public List<DatabaseHelper.Bookmark> getBookmarks(String bookUuid) {
        synchronized (openHelper) {
            List<DatabaseHelper.Bookmark> list = new ArrayList<>();
            Cursor c = null;
            try {
                SQLiteDatabase db = openHelper.getReadableDatabase();
                c = db.rawQuery("SELECT * FROM bookmarks WHERE book_uuid = ? ORDER BY timestamp DESC", new String[]{bookUuid});
                if (c != null) {
                    int colId = c.getColumnIndex("id");
                    int colBookUuid = c.getColumnIndex("book_uuid");
                    int colChapter = c.getColumnIndex("chapter_index");
                    int colPage = c.getColumnIndex("page_index");
                    int colTitle = c.getColumnIndex("title");
                    int colSnippet = c.getColumnIndex("snippet");
                    int colTs = c.getColumnIndex("timestamp");
                    while (c.moveToNext()) {
                        DatabaseHelper.Bookmark b = new DatabaseHelper.Bookmark();
                        b.id = colId >= 0 ? c.getLong(colId) : 0L;
                        b.bookUuid = safeStr(c, colBookUuid);
                        b.chapterIndex = colChapter >= 0 ? c.getInt(colChapter) : 0;
                        b.pageIndex = colPage >= 0 ? c.getInt(colPage) : 0;
                        b.title = safeStr(c, colTitle);
                        b.snippet = safeStr(c, colSnippet);
                        b.timestamp = colTs >= 0 ? c.getLong(colTs) : 0L;
                        list.add(b);
                    }
                }
            } catch (Exception e) {
                DiagLogger.e(TAG, "Failed to get bookmarks", e);
            } finally {
                IoQuietly.close(c);
            }
            return list;
        }
    }

    public void deleteBookmark(long id) {
        synchronized (openHelper) {
            try {
                SQLiteDatabase db = openHelper.getWritableDatabase();
                ensureBookmarksTable(db);
                db.delete("bookmarks", "id = ?", new String[]{String.valueOf(id)});
            } catch (Exception e) {
                DiagLogger.e(TAG, "Failed to delete bookmark", e);
            }
        }
    }

    public long insertQuote(@Nullable Quote quote) {
        if (quote == null || quote.bookUuid == null) return -1L;
        synchronized (openHelper) {
            try {
                SQLiteDatabase db = openHelper.getWritableDatabase();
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
                long now = quote.createdAt > 0L ? quote.createdAt : System.currentTimeMillis();
                cv.put("created_at", now);
                cv.put("synced", quote.synced ? 1 : 0);
                long id = db.insert("quotes", null, cv);
                quote.id = id;
                quote.createdAt = now;
                return id;
            } catch (Exception e) {
                DiagLogger.e(TAG, "Failed to insert quote", e);
                return -1L;
            }
        }
    }

    public List<Quote> getQuotesForBook(@Nullable String bookUuid) {
        List<Quote> list = new ArrayList<>();
        if (bookUuid == null) return list;
        synchronized (openHelper) {
            Cursor c = null;
            try {
                SQLiteDatabase db = openHelper.getReadableDatabase();
                c = db.rawQuery("SELECT * FROM quotes WHERE book_uuid = ? ORDER BY created_at DESC", new String[]{bookUuid});
                if (c != null) {
                    while (c.moveToNext()) {
                        list.add(readQuoteFromCursor(c));
                    }
                }
            } catch (Exception e) {
                DiagLogger.e(TAG, "Failed to get quotes", e);
            } finally {
                IoQuietly.close(c);
            }
        }
        return list;
    }

    public List<Quote> getQuotesForChapter(@Nullable String bookUuid, int chapterIndex) {
        List<Quote> list = new ArrayList<>();
        if (bookUuid == null) return list;
        synchronized (openHelper) {
            Cursor c = null;
            try {
                SQLiteDatabase db = openHelper.getReadableDatabase();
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
                DiagLogger.e(TAG, "Failed to get chapter quotes", e);
            } finally {
                IoQuietly.close(c);
            }
        }
        return list;
    }

    private static Quote readQuoteFromCursor(Cursor c) {
        Quote q = new Quote();
        int colId = c.getColumnIndex("id");
        int colBook = c.getColumnIndex("book_uuid");
        int colUuid = c.getColumnIndex("quote_uuid");
        int colCh = c.getColumnIndex("chapter_index");
        int colStart = c.getColumnIndex("start_offset");
        int colEnd = c.getColumnIndex("end_offset");
        int colCfi = c.getColumnIndex("cfi");
        int colText = c.getColumnIndex("text");
        int colNote = c.getColumnIndex("note");
        int colCreated = c.getColumnIndex("created_at");
        int colSynced = c.getColumnIndex("synced");

        q.id = colId >= 0 ? c.getLong(colId) : 0L;
        q.bookUuid = safeStr(c, colBook);
        q.quoteUuid = safeStr(c, colUuid);
        q.chapterIndex = colCh >= 0 ? c.getInt(colCh) : 0;
        q.startOffset = colStart >= 0 ? c.getInt(colStart) : 0;
        q.endOffset = colEnd >= 0 ? c.getInt(colEnd) : 0;
        q.cfi = safeStr(c, colCfi);
        q.text = safeStr(c, colText);
        q.note = safeStr(c, colNote);
        q.createdAt = colCreated >= 0 ? c.getLong(colCreated) : 0L;
        q.synced = colSynced >= 0 && c.getInt(colSynced) == 1;
        return q;
    }

    private static String safeStr(Cursor c, int col) {
        if (col < 0) return "";
        String val = c.getString(col);
        return val != null ? val : "";
    }

    public void deleteQuote(long id) {
        synchronized (openHelper) {
            try {
                SQLiteDatabase db = openHelper.getWritableDatabase();
                ensureQuotesTable(db);
                db.delete("quotes", "id = ?", new String[]{String.valueOf(id)});
            } catch (Exception e) {
                DiagLogger.e(TAG, "Failed to delete quote", e);
            }
        }
    }

    public void markQuoteSynced(long id, @Nullable String remoteQuoteUuid) {
        synchronized (openHelper) {
            try {
                SQLiteDatabase db = openHelper.getWritableDatabase();
                ensureQuotesTable(db);
                ContentValues cv = new ContentValues();
                cv.put("synced", 1);
                if (remoteQuoteUuid != null && !remoteQuoteUuid.isEmpty()) {
                    cv.put("quote_uuid", remoteQuoteUuid);
                }
                db.update("quotes", cv, "id = ?", new String[]{String.valueOf(id)});
            } catch (Exception e) {
                DiagLogger.e(TAG, "Failed to mark quote synced", e);
            }
        }
    }

    public void upsertCloudQuotes(@Nullable String bookUuid, @Nullable List<Quote> cloudQuotes) {
        if (bookUuid == null || cloudQuotes == null || cloudQuotes.isEmpty()) return;
        synchronized (openHelper) {
            try {
                SQLiteDatabase db = openHelper.getWritableDatabase();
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
                        existing.add(cq);
                    }
                }
            } catch (Exception e) {
                DiagLogger.e(TAG, "Failed to upsert cloud quotes", e);
            }
        }
    }

    public void updateQuoteLocation(long id, int chapterIndex, int startOffset, int endOffset) {
        if (id <= 0L) return;
        synchronized (openHelper) {
            try {
                SQLiteDatabase db = openHelper.getWritableDatabase();
                ensureQuotesTable(db);
                ContentValues cv = new ContentValues();
                cv.put("chapter_index", Math.max(0, chapterIndex));
                cv.put("start_offset", Math.max(0, startOffset));
                cv.put("end_offset", Math.max(Math.max(0, startOffset), endOffset));
                db.update("quotes", cv, "id = ?", new String[]{String.valueOf(id)});
            } catch (Exception e) {
                DiagLogger.w(TAG, "updateQuoteLocation failed: " + e.getMessage());
            }
        }
    }

    public void replaceSyncedCloudQuotes(@Nullable String bookUuid, @Nullable List<Quote> personalCloudQuotes) {
        if (bookUuid == null || bookUuid.isEmpty()) return;
        synchronized (openHelper) {
            SQLiteDatabase db = null;
            try {
                db = openHelper.getWritableDatabase();
                db.beginTransaction();
                ensureQuotesTable(db);
                // Сохраняем уже вычисленные точные смещения, чтобы облачная сверка не сбрасывала подсветку и прыжки
                java.util.Map<String, int[]> prevLocByUuid = new java.util.HashMap<>();
                java.util.Map<String, int[]> prevLocByText = new java.util.HashMap<>();
                List<Quote> existing = getQuotesForBook(bookUuid);
                for (Quote ex : existing) {
                    if (ex == null || ex.startOffset <= 0) continue;
                    int[] loc = new int[]{ex.chapterIndex, ex.startOffset, ex.endOffset};
                    if (ex.quoteUuid != null && !ex.quoteUuid.isEmpty()) {
                        prevLocByUuid.put(ex.quoteUuid, loc);
                    }
                    if (ex.text != null && !ex.text.trim().isEmpty()) {
                        prevLocByText.put(ex.text.trim(), loc);
                    }
                }
                if (personalCloudQuotes != null) {
                    for (Quote cq : personalCloudQuotes) {
                        if (cq == null || cq.startOffset > 0) continue;
                        int[] prev = (cq.quoteUuid != null && !cq.quoteUuid.isEmpty())
                                ? prevLocByUuid.get(cq.quoteUuid) : null;
                        if (prev == null && cq.text != null && !cq.text.trim().isEmpty()) {
                            prev = prevLocByText.get(cq.text.trim());
                        }
                        if (prev != null) {
                            cq.chapterIndex = prev[0];
                            cq.startOffset = prev[1];
                            cq.endOffset = prev[2];
                        }
                    }
                }
                db.delete("quotes", "book_uuid = ? AND synced = 1", new String[]{bookUuid});
                if (personalCloudQuotes != null && !personalCloudQuotes.isEmpty()) {
                    upsertCloudQuotes(bookUuid, personalCloudQuotes);
                }
                db.setTransactionSuccessful();
            } catch (Exception e) {
                DiagLogger.e(TAG, "Failed to replace synced cloud quotes", e);
            } finally {
                IoQuietly.endTransaction(db);
            }
        }
    }

    public void purgeLegacyCloudQuotesIfNeeded(@Nullable AppSettings settings) {
        if (settings == null || settings.isQuotesPurgedV201()) return;
        synchronized (openHelper) {
            try {
                SQLiteDatabase db = openHelper.getWritableDatabase();
                ensureQuotesTable(db);
                db.delete("quotes", "synced = 1", null);
                settings.setQuotesPurgedV201(true);
            } catch (Exception e) {
                DiagLogger.w(TAG, "Failed to purge legacy cloud quotes: " + e.getMessage());
            }
        }
    }
}
