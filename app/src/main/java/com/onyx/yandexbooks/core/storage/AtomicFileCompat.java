package com.onyx.yandexbooks.core.storage;

import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.util.IoQuietly;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;

/**
 * Crash-safe atomic file persistence compatible with Android API 17+.
 * Uses write-to-temp + fsync + backup swap so process death mid-write
 * cannot leave a truncated or zero-byte target file.
 */
public final class AtomicFileCompat {

    private static final Charset UTF_8 = Charset.forName("UTF-8");

    private AtomicFileCompat() {}

    public static boolean writeUtf8(File target, String text) {
        return writeUtf8(target, text, true);
    }

    public static boolean writeUtf8(File target, String text, boolean syncToDisk) {
        if (target == null) return false;
        byte[] bytes = (text != null ? text : "").getBytes(UTF_8);
        return writeBytes(target, bytes, syncToDisk);
    }

    public static boolean writeBytes(File target, byte[] data) {
        return writeBytes(target, data, true);
    }

    public static boolean writeBytes(File target, byte[] data, boolean syncToDisk) {
        if (target == null || data == null) return false;
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return false;
        }
        String baseName = target.getName();
        File tmp = new File(parent, baseName + ".new." + Thread.currentThread().getId());
        File bak = new File(parent, baseName + ".bak");

        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(tmp, false);
            fos.write(data);
            fos.flush();
            if (syncToDisk) {
                try {
                    fos.getFD().sync();
                } catch (Throwable syncErr) {
                    DiagLogger.w("AtomicFileCompat", "FD sync skipped: " + syncErr.getClass().getSimpleName());
                }
            }
            fos.close();
            fos = null;

            if (target.exists()) {
                if (bak.exists()) {
                    deleteQuietly(bak);
                }
                if (!target.renameTo(bak)) {
                    deleteQuietly(target);
                }
            }
            if (tmp.renameTo(target)) {
                deleteQuietly(bak);
                return true;
            }
            // Fallback direct copy only if atomic rename failed across mount boundaries
            FileOutputStream direct = null;
            try {
                direct = new FileOutputStream(target, false);
                direct.write(data);
                direct.flush();
                if (syncToDisk) {
                    try {
                        direct.getFD().sync();
                    } catch (Throwable syncErr) {
                        DiagLogger.w("AtomicFileCompat", "Direct FD sync skipped: " + syncErr.getClass().getSimpleName());
                    }
                }
                deleteQuietly(bak);
                return true;
            } finally {
                IoQuietly.close(direct);
            }
        } catch (IOException e) {
            if (!target.exists() && bak.exists()) {
                try {
                    if (!bak.renameTo(target)) {
                        DiagLogger.w("AtomicFileCompat", "Backup rename fallback left .bak intact");
                    }
                } catch (Throwable renameErr) {
                    DiagLogger.w("AtomicFileCompat", "Backup rename failed: " + renameErr.getMessage());
                }
            }
            return false;
        } finally {
            IoQuietly.close(fos);
            if (tmp.exists()) {
                IoQuietly.delete(tmp);
            }
        }
    }

    public static String readUtf8(File target, int maxBytes) {
        if (target == null || maxBytes <= 0) return "";
        File parent = target.getParentFile();
        File bak = (parent != null) ? new File(parent, target.getName() + ".bak") : null;
        File toRead = (target.exists() && target.isFile() && target.length() > 0L) ? target : bak;
        if (toRead == null || !toRead.exists() || !toRead.isFile() || toRead.length() <= 0L) {
            return "";
        }
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(toRead);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while (total < maxBytes && (n = fis.read(buf, 0, Math.min(buf.length, maxBytes - total))) != -1) {
                bos.write(buf, 0, n);
                total += n;
            }
            return new String(bos.toByteArray(), UTF_8);
        } catch (Throwable readErr) {
            DiagLogger.w("AtomicFileCompat", "readUtf8 failed: " + readErr.getMessage());
            return "";
        } finally {
            IoQuietly.close(fis);
        }
    }

    public static boolean deleteWithBackup(File target) {
        if (target == null) return false;
        boolean ok = true;
        File parent = target.getParentFile();
        if (parent != null) {
            File bak = new File(parent, target.getName() + ".bak");
            if (bak.exists()) {
                ok &= bak.delete();
            }
        }
        if (target.exists()) {
            ok &= target.delete();
        }
        return ok;
    }

    private static void deleteQuietly(File f) {
        IoQuietly.delete(f);
    }
}
