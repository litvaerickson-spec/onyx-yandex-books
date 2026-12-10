package com.onyx.yandexbooks.core.util;

import android.database.Cursor;

import org.jspecify.annotations.Nullable;

import java.io.Closeable;
import java.io.File;

/**
 * Shared resource cleanup helpers to eliminate duplicated empty try/catch blocks
 * on Closeable, SQLite Cursor, and temporary files.
 */
public final class IoQuietly {

    private IoQuietly() {}

    public static void close(@Nullable Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
                // Cleanup close best-effort
                android.util.Log.v("IoQuietly", "close ignored");
            }
        }
    }

    public static void close(@Nullable Cursor c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
                android.util.Log.v("IoQuietly", "cursor close ignored");
            }
        }
    }

    public static void close(java.util.zip.@Nullable ZipFile zf) {
        if (zf != null) {
            try {
                zf.close();
            } catch (Throwable ignored) {
                android.util.Log.v("IoQuietly", "zip close ignored");
            }
        }
    }

    public static void dismiss(android.app.@Nullable Dialog dialog) {
        if (dialog != null) {
            try {
                if (dialog.isShowing()) {
                    dialog.dismiss();
                }
            } catch (Throwable ignored) {
                android.util.Log.v("IoQuietly", "dialog dismiss ignored");
            }
        }
    }

    public static void cancel(okhttp3.@Nullable Call call) {
        if (call != null) {
            try {
                call.cancel();
            } catch (Throwable ignored) {
                android.util.Log.v("IoQuietly", "call cancel ignored");
            }
        }
    }

    public static void endTransaction(android.database.sqlite.@Nullable SQLiteDatabase db) {
        if (db != null) {
            try {
                db.endTransaction();
            } catch (Throwable ignored) {
                android.util.Log.v("IoQuietly", "endTransaction ignored");
            }
        }
    }

    public static boolean delete(@Nullable File file) {
        if (file == null || !file.exists()) {
            return false;
        }
        try {
            return file.delete();
        } catch (Throwable ignored) {
            return false;
        }
    }
}
