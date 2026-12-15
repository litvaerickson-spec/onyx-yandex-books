package com.onyx.yandexbooks.core.diag;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Locale;

/**
 * Лёгкий потокобезопасный кольцевой буфер диагностических событий в памяти.
 * Хранит последние 180 записей и сохраняет хвост предупреждений/ошибок на диск,
 * чтобы лог не терялся после перезапуска зависшего приложения перед отправкой отчёта.
 */
public final class DiagLogger {

    public static final int MAX_ENTRIES = 180;
    private static final int MAX_MESSAGE_LEN = 260;
    private static final int MAX_PERSIST_BYTES = 6 * 1024;
    private static final String DIAG_TAIL_FILE = "diag_tail.txt";

    private static final java.util.concurrent.atomic.AtomicInteger ioFailureCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final Object LOCK = new Object();
    private static final Deque<String> RING = new ArrayDeque<String>(MAX_ENTRIES + 1);
    @SuppressWarnings("NullAway")
    private static File persistFile = null;
    private static final java.util.concurrent.ExecutorService PERSIST_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.atomic.AtomicBoolean PERSIST_SCHEDULED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private DiagLogger() {}

    public static void initPersistence(File filesDir) {
        if (filesDir == null) return;
        File f;
        try {
            f = new File(filesDir, DIAG_TAIL_FILE);
        } catch (Throwable ignored) {
            return;
        }
        synchronized (LOCK) {
            if (persistFile != null) return;
            persistFile = f;
            if (f.exists() && f.isFile() && f.length() > 0) {
                BufferedReader br = null;
                try {
                    br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
                    String line;
                    while ((line = br.readLine()) != null) {
                        String clean = line.trim();
                        if (!clean.isEmpty()) {
                            while (RING.size() >= MAX_ENTRIES) RING.pollFirst();
                            RING.addLast(clean.startsWith("[prev]") ? clean : ("[prev] " + clean));
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (br != null) {
                        try { br.close(); } catch (Throwable ignored) {}
                    }
                }
            }
        }
    }

    public static void i(String tag, String message) {
        append("I", tag, message, false);
    }

    /**
     * Записывает компактный структурный breadcrumb-маркер жизненного цикла в кольцевой буфер.
     */
    public static void breadcrumb(String category, String event) {
        String safeCat = (category != null && !category.trim().isEmpty()) ? category.trim() : "APP";
        String safeEv = event != null ? event : "";
        append("B", safeCat, safeEv, false);
    }

    /**
     * Возвращает однострочный срез памяти JVM и числа открытых файловых дескрипторов (/proc/self/fd).
     */
    public static String formatRuntimeSnapshot() {
        Runtime rt = Runtime.getRuntime();
        long maxMb = rt.maxMemory() / (1024L * 1024L);
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
        int fdCount = -1;
        try {
            File fdDir = new File("/proc/self/fd");
            if (fdDir.exists() && fdDir.isDirectory()) {
                String[] list = fdDir.list();
                if (list != null) {
                    fdCount = list.length;
                }
            }
        } catch (Throwable ignored) {
        }
        return String.format(Locale.US, "heap=%d/%dMB openFd=%d diagEntries=%d ioErr=%d",
                usedMb, maxMb, fdCount, getEntryCount(), ioFailureCount.get());
    }

    public static void w(String tag, String message) {
        append("W", tag, message, true);
    }

    public static void e(String tag, String message) {
        append("E", tag, message, true);
    }

    public static void e(String tag, String message, Throwable t) {
        String suffix = (t != null)
                ? (" | " + t.getClass().getSimpleName() + ": " + (t.getMessage() != null ? t.getMessage() : ""))
                : "";
        append("E", tag, (message != null ? message : "") + suffix, true);
    }

    private static void append(String level, String tag, String message, boolean shouldPersist) {
        String safeTag = (tag != null && !tag.trim().isEmpty()) ? tag.trim() : "App";
        String cleanMsg = DiagSanitizer.capLength(
                DiagSanitizer.sanitize(message != null ? message.replace('\n', ' ').replace('\r', ' ').trim() : ""),
                MAX_MESSAGE_LEN);
        String body = level + "/" + safeTag + ": " + cleanMsg;
        final long nowMs = System.currentTimeMillis();
        String ts = formatTime(nowMs);
        String line = "[" + ts + "] " + body;
        try {
            android.util.Log.i("YBDiag", body);
        } catch (Throwable ignored) {
        }
        boolean enqueuePersist = false;
        synchronized (LOCK) {
            // Защита от замусоривания кольцевого буфера повторяющимися однотипными ошибками (только для E/-сообщений в пределах 3 последних записей),
            // но события жизненного цикла I/W (например повторная попытка после «Отмена» или цикл синхронизации) не подавляются.
            if ("E".equals(level)) {
                int skipCheck = Math.max(0, RING.size() - 3);
                int idxCheck = 0;
                for (String existing : RING) {
                    if (idxCheck++ >= skipCheck) {
                        int closeBr = existing.indexOf("] ");
                        String existingBody = (closeBr >= 0 && closeBr + 2 < existing.length())
                                ? existing.substring(closeBr + 2) : existing;
                        if (body.equals(existingBody)) {
                            return;
                        }
                    }
                }
            }
            while (RING.size() >= MAX_ENTRIES) {
                RING.pollFirst();
            }
            RING.addLast(line);
            enqueuePersist = (shouldPersist && persistFile != null);
        }
        if (enqueuePersist && PERSIST_SCHEDULED.compareAndSet(false, true)) {
            try {
                PERSIST_EXEC.execute(new Runnable() {
                    @Override
                    public void run() {
                        flushRingTailAtomically();
                    }
                });
            } catch (Throwable ignored) {
                PERSIST_SCHEDULED.set(false);
            }
        }
    }

    private static void flushRingTailAtomically() {
        FileOutputStream fos = null;
        File tmp = null;
        try {
            PERSIST_SCHEDULED.set(false);
            final File targetFile;
            final java.util.ArrayList<String> lines = new java.util.ArrayList<>();
            synchronized (LOCK) {
                targetFile = persistFile;
                if (targetFile == null || RING.isEmpty()) {
                    return;
                }
                int skip = Math.max(0, RING.size() - 40);
                int idx = 0;
                for (String entry : RING) {
                    if (idx++ >= skip) {
                        lines.add(entry);
                    }
                }
            }
            // Обрезаем хвост построчно, чтобы суммарный размер в UTF-8 не превышал MAX_PERSIST_BYTES
            java.nio.charset.Charset utf8 = java.nio.charset.Charset.forName("UTF-8");
            java.util.ArrayList<String> kept = new java.util.ArrayList<>(lines.size());
            int totalBytes = 0;
            for (int i = lines.size() - 1; i >= 0; i--) {
                String item = lines.get(i);
                int itemBytes = item.getBytes(utf8).length + (kept.isEmpty() ? 0 : 1);
                if (totalBytes + itemBytes > MAX_PERSIST_BYTES) {
                    if (kept.isEmpty()) {
                        byte[] raw = item.getBytes(utf8);
                        int start = Math.max(0, raw.length - MAX_PERSIST_BYTES);
                        while (start < raw.length && (raw[start] & 0xC0) == 0x80) start++;
                        kept.add(new String(raw, start, raw.length - start, utf8));
                    }
                    break;
                }
                kept.add(item);
                totalBytes += itemBytes;
            }
            StringBuilder sb = new StringBuilder();
            for (int i = kept.size() - 1; i >= 0; i--) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(kept.get(i));
            }
            File parent = targetFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return;
            }
            tmp = new File(parent, DIAG_TAIL_FILE + ".tmp");
            fos = new FileOutputStream(tmp, false);
            fos.write(sb.toString().getBytes(utf8));
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Throwable ignored) {
                // FUSE/virtual FS fallback
            }
            fos.close();
            fos = null;
            if (targetFile.exists() && !targetFile.delete()) {
                return;
            }
            if (!tmp.renameTo(targetFile)) {
                FileOutputStream direct = null;
                try {
                    direct = new FileOutputStream(targetFile, false);
                    direct.write(sb.toString().getBytes(utf8));
                    direct.flush();
                } finally {
                    if (direct != null) {
                        closeQuiet(direct);
                    }
                }
            }
        } catch (Throwable err) {
            ioFailureCount.incrementAndGet();
        } finally {
            if (fos != null) {
                closeQuiet(fos);
            }
            if (tmp != null && tmp.exists()) {
                deleteQuiet(tmp);
            }
        }
    }

    private static void closeQuiet(FileOutputStream s) {
        if (s != null) {
            try { s.close(); } catch (Throwable e) { ioFailureCount.incrementAndGet(); }
        }
    }

    private static void deleteQuiet(File f) {
        if (f != null && f.exists()) {
            try {
                if (!f.delete()) {
                    ioFailureCount.incrementAndGet();
                }
            } catch (Throwable e) {
                ioFailureCount.incrementAndGet();
            }
        }
    }

    private static String formatTime(long ms) {
        try {
            SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.US);
            return sdf.format(new Date(ms));
        } catch (Throwable ignored) {
            return String.valueOf(ms / 1000L);
        }
    }

    public static String dumpFormatted() {
        StringBuilder sb = new StringBuilder();
        synchronized (LOCK) {
            if (RING.isEmpty()) {
                return "(записей пока нет)";
            }
            for (String entry : RING) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(entry);
            }
        }
        return sb.toString();
    }

    public static int getEntryCount() {
        synchronized (LOCK) {
            return RING.size();
        }
    }

    public static void clear() {
        final File toDelete;
        synchronized (LOCK) {
            RING.clear();
            toDelete = persistFile;
        }
        PERSIST_SCHEDULED.set(false);
        if (toDelete != null) {
            deleteQuiet(toDelete);
        }
    }

    /**
     * Удобный хелпер для сохранения краткого stack trace без спама.
     */
    public static String formatThrowableShort(Throwable t) {
        if (t == null) return "";
        try {
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            t.printStackTrace(pw);
            pw.flush();
            return DiagSanitizer.capLength(DiagSanitizer.sanitize(sw.toString()), 1200);
        } catch (Throwable ignored) {
            return t.getClass().getName();
        }
    }
}
