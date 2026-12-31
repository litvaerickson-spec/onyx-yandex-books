package com.onyx.yandexbooks.core.storage;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;

import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.util.IoQuietly;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Управление выбором носителя для кэша книг (внутренняя память или съёмная microSD-карта).
 * База данных SQLite и обложки библиотеки всегда остаются во внутренней памяти.
 */
public final class StorageVolumeHelper {

    private static final String TAG = "StorageVolumeHelper";
    public static final String BOOKS_DIR_NAME = "cached_books";
    private static final long CACHE_TTL_MS = 5_000L;

    private static volatile long cachedAtElapsedMs = 0L;
    private static volatile List<StorageOption> cachedOptions = null;
    private static volatile List<File> cachedAllRoots = null;

    public static void invalidateCache() {
        cachedAtElapsedMs = 0L;
        cachedOptions = null;
        cachedAllRoots = null;
    }

    private static long safeElapsedMs() {
        try {
            return android.os.SystemClock.elapsedRealtime();
        } catch (Throwable t) {
            return System.currentTimeMillis();
        }
    }

    public static final class StorageOption {
        public final String id; // AppSettings.STORAGE_INTERNAL или STORAGE_SD_CARD
        public final String label;
        public final File booksRoot;
        public final long freeBytes;
        public final boolean removable;
        public final boolean available;

        public StorageOption(String id, String label, File booksRoot, long freeBytes, boolean removable, boolean available) {
            this.id = id;
            this.label = label;
            this.booksRoot = booksRoot;
            this.freeBytes = Math.max(0L, freeBytes);
            this.removable = removable;
            this.available = available;
        }
    }

    public static final class MigrationResult {
        public final int movedBooks;
        public final int skippedBooks;
        public final int failedBooks;
        public final long movedBytes;

        public MigrationResult(int movedBooks, int skippedBooks, int failedBooks, long movedBytes) {
            this.movedBooks = movedBooks;
            this.skippedBooks = skippedBooks;
            this.failedBooks = failedBooks;
            this.movedBytes = movedBytes;
        }
    }

    public interface MigrationProgressListener {
        void onProgress(int doneBooks, int totalBooks);
    }

    private StorageVolumeHelper() {}

    public static File getInternalBooksRoot(Context ctx) {
        return new File(ctx.getFilesDir(), BOOKS_DIR_NAME);
    }

    public static List<StorageOption> listStorageOptions(Context ctx) {
        long now = safeElapsedMs();
        List<StorageOption> cached = cachedOptions;
        if (cached != null && now - cachedAtElapsedMs >= 0L && now - cachedAtElapsedMs < CACHE_TTL_MS) {
            return new ArrayList<>(cached);
        }
        List<StorageOption> out = new ArrayList<>();
        File internalRoot = getInternalBooksRoot(ctx);
        if (!internalRoot.exists() && !internalRoot.mkdirs()) {
            DiagLogger.w(TAG, "Cannot mkdirs internal root: " + internalRoot.getAbsolutePath());
        }
        out.add(new StorageOption(
                AppSettings.STORAGE_INTERNAL,
                "Внутренняя память",
                internalRoot,
                getFreeBytesSafe(internalRoot.exists() ? internalRoot : ctx.getFilesDir()),
                false,
                true));

        if (Build.VERSION.SDK_INT >= 19) {
            try {
                File[] extDirs = ctx.getExternalFilesDirs(null);
                if (extDirs != null) {
                    int sdIndex = 0;
                    Set<String> seen = new HashSet<>();
                    seen.add(canonicalOrAbs(internalRoot));
                    for (int i = 1; i < extDirs.length; i++) {
                        File extDir = extDirs[i];
                        if (extDir == null) continue;
                        if (!isDirMountedWritable(extDir)) continue;
                        File sdRoot = new File(extDir, BOOKS_DIR_NAME);
                        if (!seen.add(canonicalOrAbs(sdRoot))) continue;
                        sdIndex++;
                        String label = sdIndex == 1
                                ? "Карта памяти (SD)"
                                : "Карта памяти (SD #" + sdIndex + ")";
                        long free = getFreeBytesSafe(sdRoot.exists() ? sdRoot : extDir);
                        out.add(new StorageOption(
                                AppSettings.STORAGE_SD_CARD,
                                label,
                                sdRoot,
                                free,
                                true,
                                true));
                    }
                }
            } catch (Throwable t) {
                DiagLogger.w(TAG, "getExternalFilesDirs failed: " + t.getMessage());
            }
        }
        cachedOptions = out;
        cachedAtElapsedMs = now;
        return new ArrayList<>(out);
    }

    public static boolean isDirMountedWritable(File dir) {
        if (dir == null) return false;
        String state = resolveStorageStateCompat(dir);
        if (state != null && !Environment.MEDIA_MOUNTED.equals(state)) {
            return false;
        }
        if (!dir.exists() && !dir.mkdirs()) {
            return false;
        }
        return dir.isDirectory() && dir.canWrite();
    }

    private static String resolveStorageStateCompat(File dir) {
        if (Build.VERSION.SDK_INT >= 21) {
            try {
                Method m = Environment.class.getMethod("getExternalStorageState", File.class);
                Object res = m.invoke(null, dir);
                if (res instanceof String) return (String) res;
            } catch (Throwable t) {
                DiagLogger.w(TAG, "getExternalStorageState(File) failed: " + t.getMessage());
            }
        } else if (Build.VERSION.SDK_INT >= 19) {
            try {
                @SuppressWarnings("deprecation")
                String res = Environment.getStorageState(dir);
                return res;
            } catch (Throwable t) {
                DiagLogger.w(TAG, "getStorageState(File) failed: " + t.getMessage());
            }
        }
        return null;
    }

    public static File resolveActiveBooksRoot(Context ctx, AppSettings settings) {
        File internal = getInternalBooksRoot(ctx);
        if (settings != null && AppSettings.STORAGE_SD_CARD.equals(settings.getBookStorageMode())) {
            String savedSdPath = settings.getBookStorageSdPath();
            List<StorageOption> options = listStorageOptions(ctx);
            StorageOption fallbackSd = null;
            for (StorageOption opt : options) {
                if (!opt.removable || !opt.available) continue;
                if (fallbackSd == null) fallbackSd = opt;
                if (!savedSdPath.isEmpty()
                        && canonicalOrAbs(opt.booksRoot).equals(savedSdPath)) {
                    ensureDirExists(opt.booksRoot);
                    return opt.booksRoot;
                }
            }
            if (fallbackSd != null) {
                ensureDirExists(fallbackSd.booksRoot);
                return fallbackSd.booksRoot;
            }
        }
        ensureDirExists(internal);
        return internal;
    }

    public static List<File> getAllBookRoots(Context ctx) {
        long now = safeElapsedMs();
        List<File> cached = cachedAllRoots;
        if (cached != null && now - cachedAtElapsedMs >= 0L && now - cachedAtElapsedMs < CACHE_TTL_MS) {
            return new ArrayList<>(cached);
        }
        List<File> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        File internal = getInternalBooksRoot(ctx);
        seen.add(canonicalOrAbs(internal));
        out.add(internal);

        if (Build.VERSION.SDK_INT >= 19) {
            try {
                File[] extDirs = ctx.getExternalFilesDirs(null);
                if (extDirs != null) {
                    for (int i = 1; i < extDirs.length; i++) {
                        File ext = extDirs[i];
                        if (ext == null || !isDirMountedWritable(ext)) continue;
                        File sdRoot = new File(ext, BOOKS_DIR_NAME);
                        if (seen.add(canonicalOrAbs(sdRoot))) {
                            out.add(sdRoot);
                        }
                    }
                }
            } catch (Throwable t) {
                DiagLogger.w(TAG, "getAllBookRoots failed: " + t.getMessage());
            }
        }
        cachedAllRoots = out;
        if (cachedAtElapsedMs == 0L || now - cachedAtElapsedMs >= CACHE_TTL_MS) {
            cachedAtElapsedMs = now;
        }
        return new ArrayList<>(out);
    }

    private static final String LOCAL_USER_GUIDE_DIR = "__local_user_guide__";

    /**
     * Быстрое пакетное сканирование всех носителей (по одному listFiles() на корень).
     * Возвращает множество безопасных имён каталогов книг, где есть book.epub (> 500 Б) или ch_0.txt.
     * Вызывать строго на фоновом потоке AppExecutors.io(), НЕ на главном потоке UI!
     */
    public static Set<String> scanDownloadedBookDirNames(Context ctx) {
        Set<String> found = new HashSet<>();
        if (ctx == null) return found;
        List<File> roots = getAllBookRoots(ctx);
        for (int i = 0; i < roots.size(); i++) {
            File root = roots.get(i);
            if (root == null || !root.isDirectory()) continue;
            File[] subdirs = root.listFiles();
            if (subdirs == null) continue;
            for (int j = 0; j < subdirs.length; j++) {
                File d = subdirs[j];
                if (d == null || !d.isDirectory()) continue;
                if (LOCAL_USER_GUIDE_DIR.equals(d.getName())) continue;
                File epub = new File(d, "book.epub");
                File ch0 = new File(d, "ch_0.txt");
                if ((epub.exists() && epub.length() > 500L) || (ch0.exists() && ch0.length() > 0L)) {
                    found.add(d.getName());
                }
            }
        }
        return found;
    }

    public static String formatShortPath(File dir) {
        if (dir == null) return "";
        String path = dir.getAbsolutePath();
        int idx = path.indexOf("/Android/data/");
        if (idx > 0) {
            return "…" + path.substring(idx);
        }
        if (path.startsWith("/data/user/0/")) {
            return "Внутр. память приложения";
        }
        if (path.startsWith("/data/data/")) {
            return "Внутр. память приложения";
        }
        return path;
    }

    public static boolean isSdCardAvailable(Context ctx) {
        for (StorageOption opt : listStorageOptions(ctx)) {
            if (opt.removable && opt.available) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasDownloadedContentInDir(File bookDir) {
        if (bookDir == null || !bookDir.isDirectory()) return false;
        File epub = new File(bookDir, "book.epub");
        if (epub.exists() && epub.length() > 0L) return true;
        File ch0 = new File(bookDir, "ch_0.txt");
        if (ch0.exists() && ch0.length() > 0L) return true;
        File[] children = bookDir.listFiles();
        if (children == null) return false;
        for (File f : children) {
            if (f != null && f.isFile() && f.length() > 0L
                    && f.getName().startsWith("ch_") && f.getName().endsWith(".txt")) {
                return true;
            }
        }
        return false;
    }

    public static long[] measureBooksRoot(File root) {
        long count = 0L;
        long bytes = 0L;
        if (root == null || !root.isDirectory()) {
            return new long[]{0L, 0L};
        }
        File[] subdirs = root.listFiles();
        if (subdirs == null) {
            return new long[]{0L, 0L};
        }
        for (File d : subdirs) {
            if (d == null || !d.isDirectory()) continue;
            if (LOCAL_USER_GUIDE_DIR.equals(d.getName())) continue;
            if (hasDownloadedContentInDir(d)) {
                count++;
                bytes += measureDirBytes(d);
            }
        }
        return new long[]{count, bytes};
    }

    private static long measureDirBytes(File dir) {
        long total = 0L;
        File[] files = dir.listFiles();
        if (files == null) return 0L;
        for (File f : files) {
            if (f == null) continue;
            if (f.isDirectory()) {
                total += measureDirBytes(f);
            } else {
                total += Math.max(0L, f.length());
            }
        }
        return total;
    }

    public static String formatBytesHuman(long bytes) {
        if (bytes < 0L) bytes = 0L;
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f ГБ", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, "%.1f МБ", bytes / (1024.0 * 1024.0));
        }
        return Math.max(1L, bytes / 1024L) + " КБ";
    }

    public static MigrationResult migrateBooksCache(
            File srcRoot,
            File dstRoot,
            MigrationProgressListener listener) {
        if (srcRoot == null || dstRoot == null || !srcRoot.isDirectory()) {
            return new MigrationResult(0, 0, 0, 0L);
        }
        if (canonicalOrAbs(srcRoot).equals(canonicalOrAbs(dstRoot))) {
            return new MigrationResult(0, 0, 0, 0L);
        }
        if (!dstRoot.exists() && !dstRoot.mkdirs()) {
            DiagLogger.w(TAG, "migrateBooksCache cannot mkdirs dst: " + dstRoot.getAbsolutePath());
            return new MigrationResult(0, 0, 1, 0L);
        }
        File[] subdirs = srcRoot.listFiles();
        if (subdirs == null || subdirs.length == 0) {
            return new MigrationResult(0, 0, 0, 0L);
        }
        List<File> bookDirs = new ArrayList<>();
        for (File d : subdirs) {
            if (d != null && d.isDirectory() && hasDownloadedContentInDir(d)) {
                bookDirs.add(d);
            }
        }
        int moved = 0;
        int skipped = 0;
        int failed = 0;
        long movedBytes = 0L;
        int total = bookDirs.size();
        for (int i = 0; i < total; i++) {
            File srcBook = bookDirs.get(i);
            File dstBook = new File(dstRoot, srcBook.getName());
            long[] dirBytes = new long[]{0L};
            if (hasDownloadedContentInDir(dstBook)) {
                skipped++;
            } else if (copyDirVerified(srcBook, dstBook, dirBytes)) {
                if (!deleteRecursive(srcBook)) {
                    DiagLogger.w(TAG, "Could not remove migrated source dir: " + srcBook.getAbsolutePath());
                }
                moved++;
                movedBytes += dirBytes[0];
            } else {
                deleteRecursive(dstBook);
                failed++;
            }
            if (listener != null) {
                listener.onProgress(i + 1, total);
            }
        }
        return new MigrationResult(moved, skipped, failed, movedBytes);
    }

    private static boolean copyDirVerified(File src, File dst, long[] copiedBytes) {
        if (!dst.exists() && !dst.mkdirs()) {
            return false;
        }
        File[] children = src.listFiles();
        if (children == null) {
            return true;
        }
        for (File child : children) {
            if (child == null) continue;
            File target = new File(dst, child.getName());
            if (child.isDirectory()) {
                if (!copyDirVerified(child, target, copiedBytes)) {
                    return false;
                }
            } else if (child.isFile()) {
                String nm = child.getName();
                if (nm.endsWith(".tmp") || nm.endsWith(".mig")) {
                    continue;
                }
                if (!copyFileVerified(child, target)) {
                    return false;
                }
                copiedBytes[0] += child.length();
            }
        }
        return true;
    }

    private static boolean copyFileVerified(File src, File dst) {
        File tmp = new File(dst.getParentFile(), dst.getName() + ".mig");
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(tmp);
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            IoQuietly.close(out);
            out = null;
            IoQuietly.close(in);
            in = null;
            if (tmp.length() != src.length()) {
                if (tmp.exists() && !tmp.delete()) {
                    DiagLogger.w(TAG, "Failed to delete partial mig file: " + tmp.getAbsolutePath());
                }
                return false;
            }
            if (dst.exists() && !dst.delete()) {
                DiagLogger.w(TAG, "Failed to replace dst file: " + dst.getAbsolutePath());
                return false;
            }
            return tmp.renameTo(dst);
        } catch (Throwable t) {
            DiagLogger.w(TAG, "copyFileVerified failed for " + src.getName() + ": " + t.getMessage());
            if (tmp.exists() && !tmp.delete()) {
                DiagLogger.w(TAG, "Failed to cleanup mig file: " + tmp.getAbsolutePath());
            }
            return false;
        } finally {
            if (out != null) IoQuietly.close(out);
            if (in != null) IoQuietly.close(in);
        }
    }

    private static boolean deleteRecursive(File file) {
        if (file == null || !file.exists()) return true;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        return file.delete();
    }

    private static long getFreeBytesSafe(File dir) {
        try {
            if (dir == null || !dir.exists()) return 0L;
            StatFs stat = new StatFs(dir.getAbsolutePath());
            if (Build.VERSION.SDK_INT >= 18) {
                return Math.max(0L, stat.getAvailableBytes());
            }
            @SuppressWarnings("deprecation")
            long blocks = stat.getAvailableBlocks();
            @SuppressWarnings("deprecation")
            long blockSize = stat.getBlockSize();
            return Math.max(0L, blocks * blockSize);
        } catch (Throwable t) {
            DiagLogger.w(TAG, "getFreeBytesSafe failed: " + t.getMessage());
            return 0L;
        }
    }

    private static void ensureDirExists(File dir) {
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            DiagLogger.w(TAG, "ensureDirExists failed: " + dir.getAbsolutePath());
        }
    }

    public static String canonicalOrAbs(File f) {
        if (f == null) return "";
        try {
            return f.getCanonicalPath();
        } catch (Throwable t) {
            return f.getAbsolutePath();
        }
    }
}
