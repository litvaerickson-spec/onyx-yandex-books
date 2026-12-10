package com.onyx.yandexbooks.core.util;

import android.database.Cursor;

import java.io.Closeable;
import java.io.File;

/**
 * Shared resource cleanup helpers to eliminate duplicated empty try/catch blocks
 * on Closeable, SQLite Cursor, and temporary files.
 */
public final class IoQuietly {

    private IoQuietly() {}

    public static void close(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
                // Cleanup close best-effort
                android.util.Log.v("IoQuietly", "close ignored");
            }
        }
    }

    public static void close(Cursor c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
                android.util.Log.v("IoQuietly", "cursor close ignored");
            }
        }
    }

    public static boolean delete(File file) {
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
