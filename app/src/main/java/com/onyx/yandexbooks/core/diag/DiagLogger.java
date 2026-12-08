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

    private static final Object LOCK = new Object();
    private static final Deque<String> RING = new ArrayDeque<String>(MAX_ENTRIES + 1);
    private static File persistFile = null;
    private static final java.util.concurrent.ExecutorService PERSIST_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor();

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
        final String snapshotToSave;
        final File targetFile;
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
            if (shouldPersist && persistFile != null) {
                StringBuilder sb = new StringBuilder();
                int skip = Math.max(0, RING.size() - 40);
                int idx = 0;
                for (String entry : RING) {
                    if (idx++ >= skip) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(entry);
                    }
                }
                snapshotToSave = sb.toString();
                targetFile = persistFile;
            } else {
                snapshotToSave = null;
                targetFile = null;
            }
        }
        if (snapshotToSave != null && targetFile != null) {
            try {
                PERSIST_EXEC.execute(new Runnable() {
                    @Override
                    public void run() {
                        FileOutputStream fos = null;
                        try {
                            String trimmed = snapshotToSave;
                            if (trimmed.length() > MAX_PERSIST_BYTES) {
                                trimmed = trimmed.substring(trimmed.length() - MAX_PERSIST_BYTES);
                            }
                            fos = new FileOutputStream(targetFile, false);
                            fos.write(trimmed.getBytes("UTF-8"));
                            fos.flush();
                        } catch (Throwable ignored) {
                        } finally {
                            if (fos != null) {
                                try { fos.close(); } catch (Throwable ignored) {}
                            }
                        }
                    }
                });
            } catch (Throwable ignored) {}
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
        synchronized (LOCK) {
            RING.clear();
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
