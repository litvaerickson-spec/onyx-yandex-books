package com.onyx.yandexbooks.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Environment;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.onyx.yandexbooks.core.diag.CrashHandler;
import com.onyx.yandexbooks.core.diag.CrashLoopGuard;
import com.onyx.yandexbooks.core.diag.DiagLogger;
import com.onyx.yandexbooks.core.eink.EinkScrollView;
import com.onyx.yandexbooks.core.storage.AppSettings;
import com.onyx.yandexbooks.core.storage.AtomicFileCompat;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;
import com.onyx.yandexbooks.core.ui.EinkNotice;
import com.onyx.yandexbooks.core.ui.EinkSystemBarsHelper;
import com.onyx.yandexbooks.core.ui.OrientationHelper;

import java.io.File;

/**
 * Minimal E-Ink recovery screen shown only when CrashLoopGuard detects
 * repeated startup crashes (>= 2 crashes within 18s of launch).
 * Initializes zero caches, network clients, or book parsers on startup.
 */
public class SafeModeActivity extends Activity {

    public static final String EXTRA_BYPASS_AUTO_OPEN = "safe_mode_bypass_auto_open";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        CrashLoopGuard.markSafeModeEntered();
        super.onCreate(savedInstanceState);
        OrientationHelper.applyLibraryOrientation(this, new AppSettings(this));
        EinkSystemBarsHelper.applyStatusBarTheme(this, false);

        final float density = getResources().getDisplayMetrics().density;
        EinkScrollView scroll = new EinkScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        int pad = (int) (18 * density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Безопасный режим восстановления");
        title.setTextSize(18);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(Color.BLACK);
        root.addView(title);

        TextView desc = new TextView(this);
        desc.setText("Приложение дважды закрылось сразу после запуска.\n"
                + "Ваши книги в библиотеке и закладки не тронуты.\n"
                + "Выберите безопасное действие:");
        desc.setTextSize(14);
        desc.setTextColor(Color.BLACK);
        desc.setLineSpacing(0f, 1.25f);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        descLp.setMargins(0, (int) (10 * density), 0, (int) (14 * density));
        root.addView(desc, descLp);

        final TextView statusView = new TextView(this);
        statusView.setText("Готов к восстановлению.");
        statusView.setTextSize(13);
        statusView.setTextColor(Color.BLACK);
        statusView.setPadding((int) (10 * density), (int) (8 * density), (int) (10 * density), (int) (8 * density));

        root.addView(createActionButton("1. Открыть библиотеку (обычный запуск)", density, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                CrashLoopGuard.reset(SafeModeActivity.this);
                Intent intent = new Intent(SafeModeActivity.this, MainActivity.class);
                intent.putExtra(EXTRA_BYPASS_AUTO_OPEN, true);
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                finish();
            }
        }));

        root.addView(createActionButton("2. Очистить временный кэш рендера", density, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int removed = clearTempCachesSafe(SafeModeActivity.this);
                statusView.setText("Удалено временных файлов: " + removed + ". Библиотека и закладки сохранены.");
            }
        }));

        root.addView(createActionButton("3. Проверить и починить базу данных SQLite", density, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    DatabaseHelper db = DatabaseHelper.getInstance(SafeModeActivity.this);
                    boolean ok = db.runQuickIntegrityCheck();
                    if (ok) {
                        statusView.setText("Проверка SQLite (PRAGMA quick_check): OK.");
                    } else {
                        boolean restored = db.restoreBackupFromPublicStorageIfNeeded(SafeModeActivity.this, true);
                        statusView.setText(restored
                                ? "База восстановлена из резервной копии."
                                : "Обнаружено повреждение. При открытии запустится ресинхронизация.");
                    }
                } catch (Throwable t) {
                    statusView.setText("Ошибка проверки БД: " + t.getMessage());
                }
            }
        }));

        root.addView(createActionButton("4. Сохранить диагностический отчёт", density, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String report = CrashHandler.readPendingCrash(SafeModeActivity.this);
                if (report.trim().isEmpty()) {
                    report = DiagLogger.dumpFormatted();
                }
                File outDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "YandexBooks");
                if (!outDir.exists() && !outDir.mkdirs()) {
                    outDir = getFilesDir();
                }
                File outFile = new File(outDir, "ybooks_recovery_diag.txt");
                boolean ok = AtomicFileCompat.writeUtf8(outFile, report);
                if (ok) {
                    statusView.setText("Отчёт сохранён: " + outFile.getAbsolutePath());
                } else {
                    EinkNotice.show(SafeModeActivity.this, "Ошибка", "Не удалось записать файл отчёта.");
                }
            }
        }));

        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.setMargins(0, (int) (12 * density), 0, 0);
        root.addView(statusView, statusLp);

        scroll.addView(root);
        setContentView(scroll);
    }

    private Button createActionButton(String label, float density, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(14);
        b.setTypeface(null, Typeface.BOLD);
        b.setTextColor(Color.BLACK);
        b.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        b.setMinimumHeight((int) (46 * density));
        int p = (int) (10 * density);
        b.setPadding(p, p, p, p);
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, (int) (8 * density));
        b.setLayoutParams(lp);
        return b;
    }

    private static int clearTempCachesSafe(Context ctx) {
        int count = 0;
        count += deleteDirContents(ctx.getCacheDir());
        File covers = new File(ctx.getCacheDir(), "book_covers");
        count += deleteDirContents(covers);
        return count;
    }

    private static int deleteDirContents(File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return 0;
        int count = 0;
        File[] children = dir.listFiles();
        if (children == null) return 0;
        for (File child : children) {
            if (child.isDirectory()) {
                count += deleteDirContents(child);
            }
            if (child.delete()) {
                count++;
            }
        }
        return count;
    }
}
