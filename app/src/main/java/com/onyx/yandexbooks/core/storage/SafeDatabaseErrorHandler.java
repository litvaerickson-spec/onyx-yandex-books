package com.onyx.yandexbooks.core.storage;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.DatabaseErrorHandler;
import android.database.DefaultDatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;

import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.util.IoQuietly;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * Custom SQLite DatabaseErrorHandler that prevents silent unlogged data loss.
 * Quarantines at most one snapshot of the corrupt database + sidecars for forensics,
 * records a recovery flag so the UI can trigger cloud resync/backup restore,
 * then delegates cleanup to DefaultDatabaseErrorHandler.
 */
public final class SafeDatabaseErrorHandler implements DatabaseErrorHandler {

    private static final String TAG = "SafeDbErrorHandler";
    private static final String PREFS = "ybooks_db_safety";
    private static final String KEY_CORRUPT_FLAG = "db_corruption_detected";
    private static final String KEY_CORRUPT_AT_MS = "db_corruption_at_ms";
    private static final long MAX_QUARANTINE_BYTES = 20L * 1024L * 1024L;

    private final Context appContext;
    private final DefaultDatabaseErrorHandler defaultHandler = new DefaultDatabaseErrorHandler();

    public SafeDatabaseErrorHandler(Context context) {
        this.appContext = (context != null) ? context.getApplicationContext() : null;
    }

    @Override
    public void onCorruption(SQLiteDatabase dbObj) {
        String dbPath = (dbObj != null) ? dbObj.getPath() : "";
        DiagLogger.e(TAG, "CRITICAL: SQLite corruption detected at " + dbPath);

        if (appContext != null) {
            try {
                SharedPreferences sp = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                sp.edit()
                        .putBoolean(KEY_CORRUPT_FLAG, true)
                        .putLong(KEY_CORRUPT_AT_MS, System.currentTimeMillis())
                        .commit();
            } catch (Throwable spErr) {
                DiagLogger.w(TAG, "SharedPrefs flag write failed: " + spErr.getMessage());
            }

            quarantineCorruptFiles(dbPath);
        }

        try {
            defaultHandler.onCorruption(dbObj);
        } catch (Throwable t) {
            DiagLogger.e(TAG, "DefaultDatabaseErrorHandler cleanup failed", t);
        }
    }

    private void quarantineCorruptFiles(String dbPath) {
        if (appContext == null || dbPath == null || dbPath.trim().isEmpty() || ":memory:".equals(dbPath)) {
            return;
        }
        try {
            File quarantineDir = new File(appContext.getFilesDir(), "corrupt_quarantine");
            if (!quarantineDir.exists() && !quarantineDir.mkdirs()) {
                return;
            }
            String[] suffixes = new String[]{"", "-wal", "-shm", "-journal"};
            for (int i = 0; i < suffixes.length; i++) {
                File src = new File(dbPath + suffixes[i]);
                File dst = new File(quarantineDir, "last_corrupt.db" + suffixes[i]);
                if (src.exists() && src.isFile() && src.length() > 0L && src.length() <= MAX_QUARANTINE_BYTES) {
                    copyBounded(src, dst);
                } else if (dst.exists()) {
                    IoQuietly.delete(dst);
                }
            }
        } catch (Throwable t) {
            DiagLogger.w(TAG, "Quarantine backup skipped: " + t.getMessage());
        }
    }

    private static void copyBounded(File src, File dst) {
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst, false);
            byte[] buf = new byte[8192];
            long copied = 0L;
            int n;
            while (copied < MAX_QUARANTINE_BYTES && (n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                copied += n;
            }
            out.flush();
        } catch (Throwable copyErr) {
            DiagLogger.w(TAG, "Quarantine file copy skipped: " + copyErr.getMessage());
        } finally {
            IoQuietly.close(out);
            IoQuietly.close(in);
        }
    }

    public static boolean consumePendingCorruptionNotice(Context context) {
        if (context == null) return false;
        try {
            SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            boolean flagged = sp.getBoolean(KEY_CORRUPT_FLAG, false);
            if (flagged) {
                sp.edit().putBoolean(KEY_CORRUPT_FLAG, false).apply();
            }
            return flagged;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
