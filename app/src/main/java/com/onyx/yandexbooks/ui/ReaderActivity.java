package com.onyx.yandexbooks.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.net.Uri;
import java.io.File;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.DynamicDrawableSpan;
import android.text.style.ImageSpan;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.text.TextUtils;

import com.onyx.yandexbooks.core.api.models.Quote;
import java.text.SimpleDateFormat;
import java.util.Date;

import com.onyx.yandexbooks.R;
import com.onyx.yandexbooks.core.reader.ReaderSessionFSM;
import com.onyx.yandexbooks.ui.reader.ReaderTapZoneController;
import com.onyx.yandexbooks.core.api.YandexBooksApiClient;
import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.api.models.Chapter;
import com.onyx.yandexbooks.core.api.models.ReadingProgress;
import com.onyx.yandexbooks.core.auth.TokenStorage;
import com.onyx.yandexbooks.core.eink.EinkListView;
import com.onyx.yandexbooks.core.eink.EinkScrollView;
import com.onyx.yandexbooks.core.eink.EpdController;
import com.onyx.yandexbooks.core.eink.HardwareKeyHandler;
import com.onyx.yandexbooks.core.epub.EpubFormatting;
import com.onyx.yandexbooks.core.epub.EpubParser;
import com.onyx.yandexbooks.core.storage.AppSettings;
import com.onyx.yandexbooks.core.storage.CacheManager;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;
import com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator;
import com.onyx.yandexbooks.core.sync.SyncOrchestrator;
import com.onyx.yandexbooks.core.typography.FontHelper;
import com.onyx.yandexbooks.core.ui.EinkImageViewerDialog;
import com.onyx.yandexbooks.core.ui.EinkNotice;
import com.onyx.yandexbooks.core.ui.EinkOptionPickerDialog;
import com.onyx.yandexbooks.core.ui.EinkSystemBarsHelper;
import com.onyx.yandexbooks.core.ui.OrientationHelper;
import com.onyx.yandexbooks.core.typography.TextPaginator;
import com.onyx.yandexbooks.core.typography.TypographyConfig;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Экран чтения в стиле Onyx NeoReader с нативным Canvas-рендерером,
 * аппаратным управлением Darwin, интерактивным слайдером и типографикой AlReader.
 */
public class ReaderActivity extends Activity {

    private static final String TAG = "ReaderActivity";

    private ReaderCanvasView readerCanvas;

    // Панели управления в стиле Onyx NeoReader
    private View readerTopBar;
    private View readerTopDivider;
    private View readerBottomBar;
    private View readerChapterRow;
    private View readerSeekbarRow;
    private View readerFormatPanel;
    private View readerFormatScroll;

    // Верхняя панель
    private Button btnReaderBack;
    private TextView readerBookTitleTop;
    private Button btnReaderRefresh;
    private Button btnReaderCloseOverlay;

    // Нижняя панель: навигация по главам
    private TextView readerChapterTitleView;
    private Button btnPrevChapter;
    private Button btnNextChapter;

    // Слайдер страниц
    private Button btnSliderPageBack;
    private SeekBar readerPageSeekbar;
    private Button btnSliderPageForward;
    private TextView readerPageCounter;

    // Три главные вкладки NeoReader
    private Button btnTabToc;
    private Button btnTabProgress;
    private Button btnTabFormat;

    // Подвкладки панели Формат
    private Button btnSubtabView;
    private Button btnSubtabFormat;
    private Button btnSubtabSpacing;
    private Button btnCloseFormatPanel;
    private View formatScrollNavBar;
    private Button btnFormatScrollUp;
    private TextView formatScrollIndicator;
    private Button btnFormatScrollDown;
    private View layoutSubtabViewContainer;
    private View layoutSubtabFormatContainer;
    private View layoutSubtabSpacingContainer;
    private String activeSubtab = "view"; // "view", "format", "spacing"

    // Элементы подвкладки «Вид»
    private TextView fontSizeLabel;
    private Button btnFontDecrease;
    private Button btnFontIncrease;
    private SeekBar seekbarFontSize;
    private Button btnToggleFontFamily;
    private Button btnToggleIndent;
    private Button btnToggleTapZones;
    private Button btnToggleEdgeBrightness;
    private Button btnToggleEpdRefresh;
    private Button btnToggleFullscreen;
    private View rowToggleAudioSync;
    private Button btnToggleAudioSync;
    private boolean hasLinkedAudio = false;
    private boolean audioSyncPromptShown = false;
    private Runnable pendingReparseWatchdog = null;

    // Элементы подвкладки «Формат»
    private Button btnToggleTextAlign; // Выравнивание текста
    private Button btnToggleContrast; // Утолщение текста
    private Button btnToggleBionicReading; // Бионическое чтение
    private Button btnToggleHyphenation; // Переносы слов

    private static final int REQUEST_IMPORT_FONT = 7001;
    private double pendingRepagAnchorFraction = -1.0;
    private int pendingRepagAnchorCharOffset = -1;
    private Runnable pendingRepagRunnable = null;
    private Runnable pendingPrepagRunnable = null;
    private Button btnToggleEinkContrast; // Контраст E-Ink
    private Button btnToggleNightMode; // Цветовая тема (Светлая / Тёмная)
    private Button btnToggleEpubFonts; // Шрифт книги из EPUB (v1.7.0)

    // Элементы подвкладки «Между строк»
    private Button btnToggleSideButtons;
    private Button btnToggleLineSpacing;
    private Button btnToggleMargins;
    private Button btnToggleVertMargins;
    private Button btnToggleFooterOffset;
    private Button btnToggleChapterRemaining;
    private Button btnToggleOrientation;

    private final ArrayDeque<Long> recentPageDurationsMs = new ArrayDeque<>();
    private long lastPageTurnElapsedMs = 0L;

    private String bookUuid;
    private String bookTitle;
    public static final String EXTRA_LOCAL_ONLY_BOOK = "local_only_book";
    public static final String LOCAL_USER_GUIDE_UUID = "__local_user_guide__";
    private boolean isLocalOnlyBook = false;
    private List<Chapter> chapters = new ArrayList<>();
    private int currentChapterIndex = 0;
    private List<TextPaginator.Page> currentPages = new ArrayList<>();
    private int currentPageIndex = 0;
    private int pageTurnCounter = 0;
    private boolean hasPerformedInitialRefresh = false;

    // Взвешенный расчет прогресса по длине глав (исключает ложные перескоки в конец книги)
    private long[] chapterLengths;
    private long totalBookLength = 0;
    private boolean isInitialLoading = true; // Защита от перезаписи облачного прогресса при старте
    private boolean userHasInteracted = false; // Отслеживает факт реального листания/взаимодействия пользователем

    // Сквозной подсчет страниц книги от общего объема
    private int[] chapterPageCounts;
    private boolean[] chapterPageExact;
    private int totalBookPages = 1;
    private int globalPageIndex = 1;
    private double avgCharsPerPage = 750.0;

    // Фоновый исполнитель пагинации: полностью исключает блокировку UI-потока и ANR
    private final ExecutorService paginationExecutor = com.onyx.yandexbooks.core.concurrency.AppExecutors.newSingleDaemonExecutor("ybooks-reader-pag");
    private final ExecutorService prepaginationExecutor = com.onyx.yandexbooks.core.concurrency.AppExecutors.newSingleDaemonExecutor("ybooks-reader-prepag");
    private final AtomicLong paginationTaskId = new AtomicLong(0);
    private final AtomicLong prepaginationTaskId = new AtomicLong(0);

    private boolean submitExecutorTask(ExecutorService executor, Runnable task) {
        if (executor == null || task == null || executor.isShutdown() || isFinishing()) return false;
        if (android.os.Build.VERSION.SDK_INT >= 17 && isDestroyed()) return false;
        try {
            executor.execute(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            return false;
        }
    }
    private String currentPrepagConfigSig = "";
    private volatile boolean isPaginating = false;
    private int lastPaginatedWidth = 0;
    private int lastPaginatedHeight = 0;

    // Индикатор подготовки книги
    private View readerLoadingOverlay;
    private TextView readerLoadingText;

    // Внутрипамятный кэш страниц, DOM-блоков CFI и оглавления для мгновенного перелистывания (0 мс)
    private final Map<Integer, List<TextPaginator.Page>> chapterPagesMemoryCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Integer, String> chapterTextMemoryCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Integer, List<EpubParser.DomBlockStep>> chapterDomBlocksMemoryCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, int[]> resolvedCloudCfiTargets = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile List<EpubParser.TocNode> cachedTocTree = null;
    private volatile long sessionOpenLocalTs = 0L;
    private volatile double sessionOpenLocalPct = 0.0;
    private volatile String pendingInitialCfiForLocalOpen = null;
    private volatile String lastSavedCloudSignature = "";
    private volatile ReadingProgress pendingCloudProgress = null;
    private volatile boolean pendingDeferredSave = false;
    private volatile boolean pendingDeferredGatedSave = false;
    private volatile long activeSavingGateToken = 0L;
    private volatile String pendingNextSeriesUuid = null;
    private Runnable pendingConfigRepagRunnable = null;

    private TypographyConfig typographyConfig;
    private TextPaginator paginator;
    private HardwareKeyHandler keyHandler;
    private CacheManager cacheManager;
    private DatabaseHelper dbHelper;
    private YandexBooksApiClient apiClient;
    private com.onyx.yandexbooks.core.storage.AppSettings appSettings;

    // Debounced автосохранение позиции чтения (1000 мс) и периодический сброс очереди (60 с)
    private final Handler autoSaveHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService foregroundSyncExecutor = com.onyx.yandexbooks.core.concurrency.AppExecutors.newSingleDaemonExecutor("ybooks-reader-fgsync");
    private final ExecutorService quickSyncExecutor = com.onyx.yandexbooks.core.concurrency.AppExecutors.newSingleDaemonExecutor("ybooks-reader-qsync");
    private final List<Dialog> activeDialogs = new ArrayList<>();
    private volatile boolean interactedDuringForegroundSync = false;
    private volatile long lastBackgroundElapsedMs = 0L;
    private volatile String initialBookTitle = "";
    private volatile String initialBookAuthor = "";
    private volatile String initialBookCover = "";
    private int restoredChapterIndexFromState = -1;
    private int restoredPageIndexFromState = 0;
    private boolean isActivityDestroyedCompat() {
        return android.os.Build.VERSION.SDK_INT >= 17 && isDestroyed();
    }

    private void applyEinkDialogWindowFlags(Dialog dialog) {
        if (dialog != null && dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setWindowAnimations(0);
        }
    }

    private void registerActiveDialog(final Dialog dialog) {
        if (dialog == null) return;
        for (java.util.Iterator<Dialog> it = activeDialogs.iterator(); it.hasNext(); ) {
            Dialog prev = it.next();
            if (prev == null || !prev.isShowing()) {
                it.remove();
            }
        }
        activeDialogs.add(dialog);
    }

    private final Runnable autoSaveRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                if (userHasInteracted && !isPaginating && !isInitialLoading) {
                    saveProgress();
                }
            } catch (Throwable t) {
                Log.e(TAG, "Error in autoSaveRunnable", t);
            }
        }
    };
    private final Runnable periodicOutboxFlushRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                if (!isLocalOnlyBook && !isFinishing() && !isActivityDestroyedCompat()
                        && isNetworkAvailable() && dbHelper != null && apiClient != null
                        && !foregroundSyncExecutor.isShutdown()) {
                    foregroundSyncExecutor.execute(new Runnable() {
                        @Override
                        public void run() {
                            com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance()
                                    .flushOutboxSync(dbHelper, apiClient);
                        }
                    });
                }
            } catch (Throwable ignored) {
            } finally {
                if (!isFinishing() && !isActivityDestroyedCompat()) {
                    autoSaveHandler.postDelayed(this, 60_000L);
                }
            }
        }
    };

    private boolean isNetworkAvailable() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                android.net.NetworkInfo netInfo = cm.getActiveNetworkInfo();
                return netInfo != null && netInfo.isConnected();
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void scheduleAutoSaveProgress() {
        autoSaveHandler.removeCallbacks(autoSaveRunnable);
        autoSaveHandler.postDelayed(autoSaveRunnable, 1000L);
    }

    @Override
    protected void attachBaseContext(android.content.Context newBase) {
        float uiScale = 1.0f;
        try {
            uiScale = new com.onyx.yandexbooks.core.storage.AppSettings(newBase).getUiScale();
        } catch (Throwable ignored) {}
        super.attachBaseContext(com.onyx.yandexbooks.core.ui.UiScaleHelper.wrapBaseContext(newBase, uiScale));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        com.onyx.yandexbooks.core.storage.AppSettings settings = new com.onyx.yandexbooks.core.storage.AppSettings(this);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(getApplicationContext(), settings.getUiScale());
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(this, settings.getUiScale());
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_reader);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(findViewById(android.R.id.content));

        bookUuid = getIntent().getStringExtra("book_uuid");
        bookTitle = getIntent().getStringExtra("book_title");
        String intentAuthor = getIntent().getStringExtra("book_author");
        String intentCover = getIntent().getStringExtra("book_cover");
        if (savedInstanceState != null) {
            if (bookUuid == null || bookUuid.isEmpty()) {
                bookUuid = savedInstanceState.getString("state_book_uuid");
            }
            if (bookTitle == null || bookTitle.isEmpty()) {
                bookTitle = savedInstanceState.getString("state_book_title");
            }
            if (intentAuthor == null || intentAuthor.isEmpty()) {
                intentAuthor = savedInstanceState.getString("state_book_author");
            }
            if (intentCover == null || intentCover.isEmpty()) {
                intentCover = savedInstanceState.getString("state_book_cover");
            }
            restoredChapterIndexFromState = savedInstanceState.getInt("state_chapter_index", -1);
            restoredPageIndexFromState = savedInstanceState.getInt("state_page_index", 0);
        }
        initialBookTitle = bookTitle != null ? bookTitle : "";
        initialBookAuthor = intentAuthor != null ? intentAuthor : "";
        initialBookCover = intentCover != null ? intentCover : "";
        com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance().resetBookSessionCounters();
        isLocalOnlyBook = getIntent().getBooleanExtra(EXTRA_LOCAL_ONLY_BOOK, false)
                || (savedInstanceState != null && savedInstanceState.getBoolean("state_local_only", false))
                || LOCAL_USER_GUIDE_UUID.equals(bookUuid);
        com.onyx.yandexbooks.core.diag.DiagLogger.breadcrumb("READER", "onCreate local=" + isLocalOnlyBook + " restored=" + (savedInstanceState != null));
        String intentAudioUuid = getIntent().getStringExtra("linked_audio_uuid");
        if (intentAudioUuid != null && !intentAudioUuid.trim().isEmpty()) {
            hasLinkedAudio = true;
        }

        readerCanvas = (ReaderCanvasView) findViewById(R.id.reader_canvas);
        readerLoadingOverlay = findViewById(R.id.reader_loading_overlay);
        readerLoadingText = (TextView) findViewById(R.id.reader_loading_text);

        readerTopBar = findViewById(R.id.reader_top_bar);
        readerTopDivider = findViewById(R.id.reader_top_divider);
        readerBottomBar = findViewById(R.id.reader_bottom_bar);
        readerChapterRow = findViewById(R.id.reader_chapter_row);
        readerSeekbarRow = findViewById(R.id.reader_seekbar_row);
        readerFormatPanel = findViewById(R.id.reader_format_panel);
        readerFormatScroll = findViewById(R.id.reader_format_scroll);

        btnReaderBack = (Button) findViewById(R.id.btn_reader_back);
        readerBookTitleTop = (TextView) findViewById(R.id.reader_book_title_top);
        btnReaderRefresh = (Button) findViewById(R.id.btn_reader_refresh);
        btnReaderCloseOverlay = (Button) findViewById(R.id.btn_reader_close_overlay);

        readerChapterTitleView = (TextView) findViewById(R.id.reader_chapter_title_view);
        btnPrevChapter = (Button) findViewById(R.id.btn_prev_chapter);
        btnNextChapter = (Button) findViewById(R.id.btn_next_chapter);

        btnSliderPageBack = (Button) findViewById(R.id.btn_slider_page_back);
        readerPageSeekbar = (SeekBar) findViewById(R.id.reader_page_seekbar);
        btnSliderPageForward = (Button) findViewById(R.id.btn_slider_page_forward);
        readerPageCounter = (TextView) findViewById(R.id.reader_page_counter);

        btnTabToc = (Button) findViewById(R.id.btn_tab_toc);
        btnTabProgress = (Button) findViewById(R.id.btn_tab_progress);
        btnTabFormat = (Button) findViewById(R.id.btn_tab_format);

        // Подвкладки панели Формат
        btnSubtabView = (Button) findViewById(R.id.btn_subtab_view);
        btnSubtabFormat = (Button) findViewById(R.id.btn_subtab_format);
        btnSubtabSpacing = (Button) findViewById(R.id.btn_subtab_spacing);
        btnCloseFormatPanel = (Button) findViewById(R.id.btn_close_format_panel);
        formatScrollNavBar = findViewById(R.id.format_scroll_nav_bar);
        btnFormatScrollUp = (Button) findViewById(R.id.btn_format_scroll_up);
        formatScrollIndicator = (TextView) findViewById(R.id.format_scroll_indicator);
        btnFormatScrollDown = (Button) findViewById(R.id.btn_format_scroll_down);

        layoutSubtabViewContainer = findViewById(R.id.layout_subtab_view_container);
        layoutSubtabFormatContainer = findViewById(R.id.layout_subtab_format_container);
        layoutSubtabSpacingContainer = findViewById(R.id.layout_subtab_spacing_container);

        // Контролы подвкладки «Вид»
        fontSizeLabel = (TextView) findViewById(R.id.font_size_label);
        btnFontDecrease = (Button) findViewById(R.id.btn_font_decrease);
        btnFontIncrease = (Button) findViewById(R.id.btn_font_increase);
        seekbarFontSize = (SeekBar) findViewById(R.id.seekbar_font_size);
        btnToggleFontFamily = (Button) findViewById(R.id.btn_toggle_font_family);
        btnToggleIndent = (Button) findViewById(R.id.btn_toggle_indent);
        btnToggleTapZones = (Button) findViewById(R.id.btn_toggle_tap_zones);
        btnToggleSideButtons = (Button) findViewById(R.id.btn_toggle_side_buttons);
        btnToggleEdgeBrightness = (Button) findViewById(R.id.btn_toggle_edge_brightness);
        btnToggleEpdRefresh = (Button) findViewById(R.id.btn_toggle_epd_refresh);
        btnToggleFullscreen = (Button) findViewById(R.id.btn_toggle_fullscreen);
        rowToggleAudioSync = findViewById(R.id.row_toggle_audio_sync);
        btnToggleAudioSync = (Button) findViewById(R.id.btn_toggle_audio_sync);
        if (rowToggleAudioSync != null) {
            updateAudioSyncRowVisibility();
        }

        // Контролы подвкладки «Формат»
        btnToggleTextAlign = (Button) findViewById(R.id.btn_toggle_text_align);
        btnToggleContrast = (Button) findViewById(R.id.btn_toggle_contrast);
        btnToggleBionicReading = (Button) findViewById(R.id.btn_toggle_bionic_reading);
        btnToggleHyphenation = (Button) findViewById(R.id.btn_toggle_hyphenation);
        btnToggleEinkContrast = (Button) findViewById(R.id.btn_toggle_eink_contrast);
        btnToggleNightMode = (Button) findViewById(R.id.btn_toggle_night_mode);
        btnToggleEpubFonts = (Button) findViewById(R.id.btn_toggle_epub_fonts);

        // Контролы подвкладки «Между строк»
        btnToggleLineSpacing = (Button) findViewById(R.id.btn_toggle_line_spacing);
        btnToggleMargins = (Button) findViewById(R.id.btn_toggle_margins);
        btnToggleVertMargins = (Button) findViewById(R.id.btn_toggle_vert_margins);
        btnToggleFooterOffset = (Button) findViewById(R.id.btn_toggle_footer_offset);
        btnToggleChapterRemaining = (Button) findViewById(R.id.btn_toggle_chapter_remaining);
        btnToggleOrientation = (Button) findViewById(R.id.btn_toggle_orientation);

        if (readerBookTitleTop != null) {
            readerBookTitleTop.setText(bookTitle != null ? bookTitle : "Яндекс Книги");
        }

        appSettings = new com.onyx.yandexbooks.core.storage.AppSettings(this);
        applyOrientation();
        applyFullscreenMode();
        typographyConfig = new TypographyConfig();
        typographyConfig.setFontSizeSp(appSettings.getFontSizeSp());
        typographyConfig.setFontFamily(appSettings.getFontFamily());
        typographyConfig.setLineSpacingMultiplier(appSettings.getLineSpacingMultiplier());
        typographyConfig.setParagraphIndentPx(appSettings.getParagraphIndentPx());
        typographyConfig.setHyphenationEnabled(appSettings.isHyphenationEnabled());
        typographyConfig.setTextAlignMode(appSettings.getTextAlignMode());
        typographyConfig.setBoldText(appSettings.isBoldText());
        typographyConfig.setBionicReading(appSettings.isBionicReading());
        typographyConfig.setContrastMode(appSettings.getContrastMode());
        typographyConfig.setVerticalMarginMode(appSettings.getVerticalMarginMode());
        typographyConfig.setNightMode(appSettings.isNightMode());
        typographyConfig.setTapZoneMode(appSettings.getTapZoneMode());
        typographyConfig.setCustomTapZones(appSettings.getCustomTapZones());
        typographyConfig.setUseEpubFonts(appSettings.isUseEpubFonts());
        typographyConfig.setEpdFullRefreshInterval(appSettings.getEpdFullRefreshInterval());
        typographyConfig.setChapterRemainingMode(appSettings.getChapterRemainingMode());
        typographyConfig.setChapterRemainingPosition(appSettings.getChapterRemainingPosition());
        typographyConfig.setDensityScale(getResources().getDisplayMetrics().density);
        EinkSystemBarsHelper.applyStatusBarTheme(this, typographyConfig.isNightMode());
        applyFooterOffsetToConfig();

        int marginPx = appSettings.getMarginPaddingPx();
        typographyConfig.setPaddingLeftPx(marginPx);
        typographyConfig.setPaddingRightPx(marginPx);

        paginator = new TextPaginator();
        paginator.setImageDimensionProvider(new TextPaginator.ImageDimensionProvider() {
            @Override
            public int[] getImageDimensions(String imagePath) {
                return (cacheManager != null && bookUuid != null)
                        ? cacheManager.getImageDimensionsFromEpub(bookUuid, imagePath)
                        : null;
            }
        });

        if (readerCanvas != null) {
            readerCanvas.setTypographyConfig(typographyConfig);
            long persistedMs = appSettings.getMedianMsPerPage();
            if (persistedMs > 0L) {
                readerCanvas.setChapterMedianMsPerPage(persistedMs);
            }
        }

        TokenStorage tokenStorage = new TokenStorage(this);
        apiClient = new YandexBooksApiClient(tokenStorage);
        cacheManager = new CacheManager(this, apiClient);
        dbHelper = DatabaseHelper.getInstance(this);
        dbHelper.purgeLegacyCloudQuotesIfNeeded(appSettings);

        if (readerCanvas != null && bookUuid != null) {
            readerCanvas.setEpubFontPaths(cacheManager.loadBookEpubFonts(bookUuid));
        }

        if (readerCanvas != null) {
            readerCanvas.setImageLoader(new ReaderCanvasView.ImageLoader() {
                @Override
                public Bitmap loadImage(String imagePath, int reqWidth, int reqHeight) {
                    return cacheManager.loadImageFromEpub(bookUuid, imagePath, reqWidth, reqHeight);
                }

                @Override
                public Bitmap loadCover(int reqWidth, int reqHeight) {
                    return cacheManager.getCoverBitmap(bookUuid, reqWidth, reqHeight);
                }
            });
            readerCanvas.setOnImageTapListener(new ReaderCanvasView.OnImageTapListener() {
                @Override
                public void onImageTap(final String imagePath) {
                    if (imagePath == null || imagePath.isEmpty() || cacheManager == null || bookUuid == null) {
                        return;
                    }
                    if (isMenuOverlayVisible()) {
                        hideMenuOverlay();
                        return;
                    }
                    submitExecutorTask(paginationExecutor, new Runnable() {
                        @Override
                        public void run() {
                            final Bitmap bmp = cacheManager.loadImageForViewer(bookUuid, imagePath, 1600);
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    if (isFinishing() || isActivityDestroyedCompat() || bmp == null || bmp.isRecycled()) {
                                        if (bmp != null && !bmp.isRecycled()) {
                                            bmp.recycle();
                                        }
                                        return;
                                    }
                                    boolean night = (typographyConfig != null && typographyConfig.isNightMode());
                                    EinkImageViewerDialog.show(ReaderActivity.this, bmp, night);
                                }
                            });
                        }
                    });
                }
            });
        }

        setupHardwareKeys();
        setupCanvasListeners();
        setupNeoReaderControls();

        if (readerCanvas != null) {
            readerCanvas.post(new Runnable() {
                @Override
                public void run() {
                    loadBookData();
                }
            });
        } else {
            loadBookData();
        }
    }

    private void setupHardwareKeys() {
        keyHandler = new HardwareKeyHandler(new HardwareKeyHandler.OnKeyActionListener() {
            @Override
            public void onPageForward() {
                if (readerFormatPanel != null && readerFormatPanel.getVisibility() == View.VISIBLE
                        && formatScrollNavBar != null && formatScrollNavBar.getVisibility() == View.VISIBLE) {
                    scrollFormatPanelPage(true);
                    return;
                }
                flipPageForward();
            }

            @Override
            public void onPageBackward() {
                if (readerFormatPanel != null && readerFormatPanel.getVisibility() == View.VISIBLE
                        && formatScrollNavBar != null && formatScrollNavBar.getVisibility() == View.VISIBLE) {
                    scrollFormatPanelPage(false);
                    return;
                }
                flipPageBackward();
            }

            @Override
            public void onLongPressRefresh() {
                forceEpdFullCycleRefresh();
            }
        });
    }

    private void setupCanvasListeners() {
        readerCanvas.setInteractionListener(new ReaderCanvasView.OnReaderInteractionListener() {
            @Override
            public void onPageForward() {
                if (isMenuOverlayVisible()) {
                    hideMenuOverlay();
                } else {
                    flipPageForward();
                }
            }

            @Override
            public void onPageBackward() {
                if (isMenuOverlayVisible()) {
                    hideMenuOverlay();
                } else {
                    flipPageBackward();
                }
            }

            @Override
            public void onCenterTap() {
                toggleMenuOverlay();
            }
        });

        readerCanvas.setOnCanvasSizeChangeListener(new ReaderCanvasView.OnCanvasSizeChangeListener() {
            @Override
            public void onCanvasSizeChanged(int width, int height) {
                if (width > 0 && height > 0) {
                    if (lastPaginatedWidth > 0 && lastPaginatedHeight > 0 &&
                            (width != lastPaginatedWidth || height != lastPaginatedHeight)) {
                        repaginateCurrentChapter();
                    }
                }
            }
        });

        readerCanvas.setEdgeBrightnessEnabled(appSettings.isEdgeBrightnessSwipeEnabled());
        int[] initialFl = EpdController.readFrontlightPercent(this);
        if (initialFl != null && initialFl.length >= 2) {
            appSettings.setEdgeFrontlightCold(initialFl[0]);
            appSettings.setEdgeFrontlightWarm(initialFl[1]);
        }
        readerCanvas.setInitialFrontlightLevels(appSettings.getEdgeFrontlightCold(), appSettings.getEdgeFrontlightWarm());

        readerCanvas.setOnFootnoteTapListener(new ReaderCanvasView.OnFootnoteTapListener() {
            @Override
            public void onFootnoteTap(String marker, String noteText) {
                EinkNotice.showReadable(ReaderActivity.this, "Сноска " + marker, noteText, getReadablePopupTextSizeSp());
            }
        });

        readerCanvas.setOnLinkTapListener(new ReaderCanvasView.OnLinkTapListener() {
            @Override
            public void onLinkTap(final String target, final String label) {
                handleCanvasLinkTap(target, label);
            }
        });

        readerCanvas.setOnExtraTapActionListener(new ReaderCanvasView.OnExtraTapActionListener() {
            @Override
            public void onOpenToc() {
                showTableOfContentsDialog();
            }

            @Override
            public void onToggleBookmark() {
                addQuickBookmarkAtCurrentPosition();
            }

            @Override
            public void onForceRefresh() {
                EpdController.applyGCOnce(readerCanvas);
                EpdController.requestFullRefresh(ReaderActivity.this, readerCanvas);
            }
        });

        readerCanvas.setOnTextSelectionListener(new ReaderCanvasView.OnTextSelectionListener() {
            @Override
            public void onTextSelected(String selectedText, int startOffset, int endOffset) {
                showTextSelectionActionDialog(selectedText, startOffset, endOffset);
            }
        });

        readerCanvas.setOnEdgeBrightnessGestureListener(new ReaderCanvasView.OnEdgeBrightnessGestureListener() {
            @Override
            public void onEdgeBrightnessChanged(boolean isWarmEdge, int newPercent) {
                if (isWarmEdge) {
                    appSettings.setEdgeFrontlightWarm(newPercent);
                } else {
                    appSettings.setEdgeFrontlightCold(newPercent);
                }
                int cold = appSettings.getEdgeFrontlightCold();
                int warm = appSettings.getEdgeFrontlightWarm();
                boolean applied = EpdController.isOnyxDevice()
                        && EpdController.setFrontlight(ReaderActivity.this, cold, warm, isWarmEdge);
                if (!applied && getWindow() != null) {
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    lp.screenBrightness = Math.max(0.05f, Math.min(1.0f, newPercent / 100f));
                    getWindow().setAttributes(lp);
                }
            }
        });
    }

    private boolean isMenuOverlayVisible() {
        return readerBottomBar != null && readerBottomBar.getVisibility() == View.VISIBLE;
    }

    private void toggleMenuOverlay() {
        if (isMenuOverlayVisible()) {
            hideMenuOverlay();
        } else {
            showMenuOverlay();
        }
    }

    private void showMenuOverlay() {
        if (readerTopBar != null) readerTopBar.setVisibility(View.VISIBLE);
        if (readerTopDivider != null) readerTopDivider.setVisibility(View.VISIBLE);
        if (readerBottomBar != null) readerBottomBar.setVisibility(View.VISIBLE);
        updateMenuControls();
        EpdController.requestFullRefresh(this, null);
    }

    private void updateFormatTabButtonStyle(boolean formatOpen) {
        if (btnTabFormat != null) {
            btnTabFormat.setBackgroundResource(formatOpen ? R.drawable.btn_eink_primary : R.drawable.btn_eink);
            btnTabFormat.setTextColor(Color.BLACK);
            btnTabFormat.setTypeface(null, Typeface.BOLD);
        }
        // Когда открыта панель «Формат», временно скрываем строку главы и ползунок страниц,
        // чтобы освободить максимум живого текста книги для визуального подбора размера и отступов.
        int navVisibility = formatOpen ? View.GONE : View.VISIBLE;
        if (readerChapterRow != null) {
            readerChapterRow.setVisibility(navVisibility);
        }
        if (readerSeekbarRow != null) {
            readerSeekbarRow.setVisibility(navVisibility);
        }
    }

    private void hideMenuOverlay() {
        if (readerTopBar != null) readerTopBar.setVisibility(View.GONE);
        if (readerTopDivider != null) readerTopDivider.setVisibility(View.GONE);
        if (readerBottomBar != null) readerBottomBar.setVisibility(View.GONE);
        if (readerFormatPanel != null) readerFormatPanel.setVisibility(View.GONE);
        updateFormatTabButtonStyle(false);
        forceEpdRefresh();
    }

    private void setupNeoReaderControls() {
        // Верхняя панель
        if (btnReaderBack != null) {
            btnReaderBack.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    autoSaveHandler.removeCallbacks(autoSaveRunnable);
                    if (userHasInteracted && !isPaginating) {
                        saveProgress();
                        if (!isLocalOnlyBook && isNetworkAvailable()) {
                            SyncOrchestrator.getInstance(ReaderActivity.this).flushOfflineQueue();
                        }
                    }
                    finish();
                }
            });
        }

        if (btnReaderRefresh != null) {
            btnReaderRefresh.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    forceEpdFullCycleRefresh();
                }
            });
        }

        if (btnReaderCloseOverlay != null) {
            btnReaderCloseOverlay.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    hideMenuOverlay();
                }
            });
        }

        // Переход по главам
        if (btnPrevChapter != null) {
            btnPrevChapter.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (isPaginating) return;
                    if (chapters != null && currentChapterIndex > 0) {
                        currentChapterIndex--;
                        currentPageIndex = 0;
                        isInitialLoading = false;
                        userHasInteracted = true;
                        pendingDeferredSave = true;
                        loadChapter(currentChapterIndex);
                    } else {
                        EinkNotice.show(ReaderActivity.this, "Главы книги", "Это первая глава книги.");
                    }
                }
            });
        }

        if (btnNextChapter != null) {
            btnNextChapter.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (isPaginating) return;
                    if (chapters != null && currentChapterIndex + 1 < chapters.size()) {
                        currentChapterIndex++;
                        currentPageIndex = 0;
                        isInitialLoading = false;
                        userHasInteracted = true;
                        pendingDeferredSave = true;
                        loadChapter(currentChapterIndex);
                    } else {
                        EinkNotice.show(ReaderActivity.this, "Главы книги", "Это последняя глава книги.");
                    }
                }
            });
        }

        // Кнопки и SeekBar листания страниц
        if (btnSliderPageBack != null) {
            btnSliderPageBack.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    flipPageBackward();
                }
            });
        }

        if (btnSliderPageForward != null) {
            btnSliderPageForward.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    flipPageForward();
                }
            });
        }

        if (readerPageSeekbar != null) {
            readerPageSeekbar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (fromUser && chapters != null && !chapters.isEmpty()) {
                        int targetGlobal = progress;
                        int acc = 0;
                        int dragCh = 0;
                        int dragPageInCh = 0;
                        int dragChPages = 1;
                        for (int i = 0; i < chapters.size(); i++) {
                            int chPages = (chapterPageCounts != null && i < chapterPageCounts.length) ? Math.max(1, chapterPageCounts[i]) : 1;
                            if (targetGlobal < acc + chPages || i == chapters.size() - 1) {
                                dragCh = i;
                                dragChPages = chPages;
                                dragPageInCh = Math.max(0, Math.min(chPages - 1, targetGlobal - acc));
                                break;
                            }
                            acc += chPages;
                        }
                        globalPageIndex = Math.max(1, Math.min(totalBookPages, progress + 1));
                        if (readerPageCounter != null) {
                            double percent = (totalBookLength > 0 && chapterLengths != null && dragCh < chapterLengths.length)
                                    ? calculateStablePercentForChapterPos(dragCh, -1, 0, dragPageInCh, dragChPages)
                                    : calculateCurrentGlobalPercent();
                            readerPageCounter.setText(String.format(Locale.getDefault(), "%d/%d (%.0f%%)", globalPageIndex, totalBookPages, percent));
                        }
                    }
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {}

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    if (chapters != null && !chapters.isEmpty()) {
                        int targetGlobal = seekBar.getProgress();
                        int acc = 0;
                        int targetCh = 0;
                        int targetP = 0;
                        for (int i = 0; i < chapters.size(); i++) {
                            int chPages = (chapterPageCounts != null && i < chapterPageCounts.length) ? chapterPageCounts[i] : 1;
                            if (targetGlobal < acc + chPages || i == chapters.size() - 1) {
                                targetCh = i;
                                targetP = Math.max(0, targetGlobal - acc);
                                break;
                            }
                            acc += chPages;
                        }
                        isInitialLoading = false;
                        userHasInteracted = true;
                        if (targetCh == currentChapterIndex) {
                            int maxIdx = (currentPages != null && !currentPages.isEmpty()) ? currentPages.size() - 1 : 0;
                            currentPageIndex = Math.max(0, Math.min(targetP, maxIdx));
                            renderCurrentPage();
                            scheduleAutoSaveProgress();
                        } else {
                            currentChapterIndex = targetCh;
                            currentPageIndex = Math.max(0, targetP);
                            pendingDeferredSave = true;
                            loadChapter(targetCh, currentPageIndex);
                        }
                        EpdController.requestFullRefresh(ReaderActivity.this, readerCanvas);
                    }
                }
            });
        }

        // 3 главные вкладки управления NeoReader
        if (btnTabToc != null) {
            btnTabToc.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showTableOfContentsDialog();
                }
            });
        }

        if (btnTabProgress != null) {
            btnTabProgress.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showProgressDialog();
                }
            });
        }

        if (btnTabFormat != null) {
            btnTabFormat.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (readerFormatPanel != null) {
                        int vis = (readerFormatPanel.getVisibility() == View.VISIBLE) ? View.GONE : View.VISIBLE;
                        readerFormatPanel.setVisibility(vis);
                        updateFormatTabButtonStyle(vis == View.VISIBLE);
                        if (vis == View.VISIBLE) {
                            readerFormatPanel.requestFocus();
                            adjustFormatPanelHeight();
                            if (readerFormatScroll != null) {
                                readerFormatScroll.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        adjustFormatPanelHeight();
                                    }
                                });
                            }
                        }
                        EpdController.requestFullRefresh(ReaderActivity.this, null);
                    }
                }
            });
        }

        if (btnCloseFormatPanel != null) {
            btnCloseFormatPanel.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (readerFormatPanel != null) {
                        readerFormatPanel.setVisibility(View.GONE);
                        updateFormatTabButtonStyle(false);
                        EpdController.requestFullRefresh(ReaderActivity.this, null);
                    }
                }
            });
        }

        if (readerFormatScroll instanceof com.onyx.yandexbooks.core.eink.EinkScrollView) {
            ((com.onyx.yandexbooks.core.eink.EinkScrollView) readerFormatScroll).setOnScrollChangedListener(
                    new com.onyx.yandexbooks.core.eink.EinkScrollView.OnScrollChangedListener() {
                        @Override
                        public void onScrollChanged(int scrollY, int maxScrollY) {
                            updateFormatScrollNavState();
                        }
                    });
        }
        if (btnFormatScrollUp != null) {
            btnFormatScrollUp.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    scrollFormatPanelPage(false);
                }
            });
        }
        if (btnFormatScrollDown != null) {
            btnFormatScrollDown.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    scrollFormatPanelPage(true);
                }
            });
        }

        // Переключение подвкладок панели Формат: [ Вид ] | [ Формат ] | [ Между строк ]
        if (btnSubtabView != null) {
            btnSubtabView.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchFormatSubtab("view");
                }
            });
        }
        if (btnSubtabFormat != null) {
            btnSubtabFormat.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchFormatSubtab("format");
                }
            });
        }
        if (btnSubtabSpacing != null) {
            btnSubtabSpacing.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchFormatSubtab("spacing");
                }
            });
        }
        switchFormatSubtab("view");

        // Подвкладка 1: Вид (Размер шрифта, Гарнитура, Абзацный отступ)
        if (fontSizeLabel != null) {
            fontSizeLabel.setText(String.valueOf(typographyConfig.getFontSizeSp()));
        }

        if (seekbarFontSize != null) {
            seekbarFontSize.setMax(48); // 12sp .. 60sp
            seekbarFontSize.setProgress(Math.max(0, Math.min(48, typographyConfig.getFontSizeSp() - 12)));
            final long[] lastDragPreviewMs = new long[]{0L};
            seekbarFontSize.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (fromUser) {
                        int size = 12 + progress;
                        typographyConfig.setFontSizeSp(size);
                        if (fontSizeLabel != null) fontSizeLabel.setText(String.valueOf(size));
                        long now = android.os.SystemClock.uptimeMillis();
                        if (now - lastDragPreviewMs[0] >= 140L) {
                            lastDragPreviewMs[0] = now;
                            if (pendingRepagAnchorCharOffset < 0 && currentPages != null && !currentPages.isEmpty() && currentPageIndex < currentPages.size()) {
                                pendingRepagAnchorCharOffset = Math.max(0, currentPages.get(currentPageIndex).startCharOffset);
                                pendingRepagAnchorFraction = (double) currentPageIndex / (double) Math.max(1, currentPages.size());
                            }
                            renderInstantViewportPreview(Math.max(0, pendingRepagAnchorCharOffset));
                        }
                    }
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {}

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    int size = 12 + seekBar.getProgress();
                    typographyConfig.setFontSizeSp(size);
                    appSettings.setFontSizeSp(size);
                    if (fontSizeLabel != null) fontSizeLabel.setText(String.valueOf(size));
                    scheduleDebouncedRepaginate();
                }
            });
        }

        if (btnFontIncrease != null) {
            btnFontIncrease.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    int cur = typographyConfig.getFontSizeSp();
                    if (cur < 60) {
                        int next = cur + 1;
                        typographyConfig.setFontSizeSp(next);
                        appSettings.setFontSizeSp(next);
                        if (fontSizeLabel != null) fontSizeLabel.setText(String.valueOf(next));
                        if (seekbarFontSize != null) seekbarFontSize.setProgress(Math.max(0, Math.min(48, next - 12)));
                        scheduleDebouncedRepaginate();
                    }
                }
            });
        }

        if (btnFontDecrease != null) {
            btnFontDecrease.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    int cur = typographyConfig.getFontSizeSp();
                    if (cur > 12) {
                        int next = cur - 1;
                        typographyConfig.setFontSizeSp(next);
                        appSettings.setFontSizeSp(next);
                        if (fontSizeLabel != null) fontSizeLabel.setText(String.valueOf(next));
                        if (seekbarFontSize != null) seekbarFontSize.setProgress(Math.max(0, Math.min(48, next - 12)));
                        scheduleDebouncedRepaginate();
                    }
                }
            });
        }

        updateFontFamilyButtonText();
        if (btnToggleFontFamily != null) {
            btnToggleFontFamily.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showFontSelectionDialog();
                }
            });
        }

        updateIndentButtonText();
        if (btnToggleIndent != null) {
            btnToggleIndent.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showIndentPickerDialog();
                }
            });
        }

        updateSideButtonsButtonText();
        if (btnToggleSideButtons != null) {
            btnToggleSideButtons.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showSideButtonsPickerDialog();
                }
            });
        }

        updateTapZonesButtonText();
        if (btnToggleTapZones != null) {
            btnToggleTapZones.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showTapZoneSettingsDialog();
                }
            });
            btnToggleTapZones.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    showCustomTapZoneGridDialog();
                    return true;
                }
            });
        }

        updateFullscreenButtonText();
        if (btnToggleFullscreen != null) {
            btnToggleFullscreen.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean next = !appSettings.isFullscreenReader();
                    appSettings.setFullscreenReader(next);
                    applyFullscreenMode();
                    updateFullscreenButtonText();
                    if (readerFormatScroll != null) {
                        readerFormatScroll.post(new Runnable() {
                            @Override
                            public void run() {
                                adjustFormatPanelHeight();
                            }
                        });
                    }
                }
            });
        }

        updateEdgeBrightnessButtonText();
        if (btnToggleEdgeBrightness != null) {
            btnToggleEdgeBrightness.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean next = !appSettings.isEdgeBrightnessSwipeEnabled();
                    appSettings.setEdgeBrightnessSwipeEnabled(next);
                    if (readerCanvas != null) {
                        readerCanvas.setEdgeBrightnessEnabled(next);
                    }
                    updateEdgeBrightnessButtonText();
                    EinkNotice.show(ReaderActivity.this, "Подсветка по краям",
                            next
                                    ? "Включена: вертикальный свайп по левому узкому краю регулирует тёплый свет, по правому — холодный.\n\nКороткие касания и зоны перелистывания работают как прежде."
                                    : "Отключена: вертикальные движения по краям экрана игнорируются.");
                }
            });
        }

        updateAudioSyncButtonText();
        if (btnToggleAudioSync != null) {
            btnToggleAudioSync.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean next = !appSettings.isAudioSyncEnabled();
                    appSettings.setAudioSyncEnabled(next);
                    updateAudioSyncButtonText();
                }
            });
        }

        updateEpdRefreshButtonText();
        if (btnToggleEpdRefresh != null) {
            btnToggleEpdRefresh.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showEpdRefreshPickerDialog();
                }
            });
        }

        // Подвкладка 2: Формат (Жирный/Обычный, Переносы слов TeX, Контраст E-Ink)
        updateContrastButtonText();
        updateTextAlignButtonText();
        if (btnToggleTextAlign != null) {
            btnToggleTextAlign.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showTextAlignPickerDialog();
                }
            });
        }

        if (btnToggleContrast != null) {
            btnToggleContrast.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean bold = !typographyConfig.isBoldText();
                    typographyConfig.setBoldText(bold);
                    appSettings.setBoldText(bold);
                    updateContrastButtonText();
                    if (readerCanvas != null) readerCanvas.setTypographyConfig(typographyConfig);
                    repaginateCurrentChapter();
                }
            });
        }

        updateBionicReadingButtonText();
        if (btnToggleBionicReading != null) {
            btnToggleBionicReading.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean enabled = !typographyConfig.isBionicReading();
                    typographyConfig.setBionicReading(enabled);
                    appSettings.setBionicReading(enabled);
                    updateBionicReadingButtonText();
                    if (readerCanvas != null) readerCanvas.setTypographyConfig(typographyConfig);
                    repaginateCurrentChapter();
                }
            });
        }

        updateHyphenationButtonText();
        if (btnToggleHyphenation != null) {
            btnToggleHyphenation.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean enabled = !typographyConfig.isHyphenationEnabled();
                    typographyConfig.setHyphenationEnabled(enabled);
                    appSettings.setHyphenationEnabled(enabled);
                    updateHyphenationButtonText();
                    repaginateCurrentChapter();
                }
            });
        }

        updateEinkContrastButtonText();
        if (btnToggleEinkContrast != null) {
            btnToggleEinkContrast.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    String cur = typographyConfig.getContrastMode();
                    String next = "high".equalsIgnoreCase(cur) ? "normal" : "high";
                    typographyConfig.setContrastMode(next);
                    appSettings.setContrastMode(next);
                    updateEinkContrastButtonText();
                    if (readerCanvas != null) {
                        readerCanvas.setTypographyConfig(typographyConfig);
                        readerCanvas.invalidate();
                    }
                    forceEpdRefresh();
                }
            });
        }

        updateNightModeButtonText();
        if (btnToggleNightMode != null) {
            btnToggleNightMode.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean next = !typographyConfig.isNightMode();
                    typographyConfig.setNightMode(next);
                    appSettings.setNightMode(next);
                    updateNightModeButtonText();
                    EinkSystemBarsHelper.applyStatusBarTheme(ReaderActivity.this, next);
                    if (readerCanvas != null) {
                        readerCanvas.setTypographyConfig(typographyConfig);
                        readerCanvas.invalidate();
                    }
                    forceEpdRefresh();
                }
            });
        }

        updateEpubFontsButtonText();
        if (btnToggleEpubFonts != null) {
            btnToggleEpubFonts.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean next = !typographyConfig.isUseEpubFonts();
                    typographyConfig.setUseEpubFonts(next);
                    appSettings.setUseEpubFonts(next);
                    updateEpubFontsButtonText();
                    Map<String, String> bookFonts = (cacheManager != null && bookUuid != null)
                            ? cacheManager.loadBookEpubFonts(bookUuid) : null;
                    if (readerCanvas != null) {
                        readerCanvas.setEpubFontPaths(bookFonts);
                        readerCanvas.setTypographyConfig(typographyConfig);
                    }
                    if (next && (bookFonts == null || bookFonts.isEmpty())) {
                        EinkNotice.show(ReaderActivity.this, "Шрифт книги (EPUB)",
                                "Режим включён, однако в этом файле EPUB не обнаружены встроенные шрифты (.ttf / .otf) — используется выбранный шрифт из настроек.");
                    }
                    repaginateCurrentChapter();
                }
            });
        }

        // Подвкладка 3: Между строк (Межстрочный интервал, Боковые поля, Верх/низ поля)
        updateLineSpacingButtonText();
        if (btnToggleLineSpacing != null) {
            btnToggleLineSpacing.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showLineSpacingPickerDialog();
                }
            });
        }

        if (btnToggleMargins != null) {
            btnToggleMargins.setText(getMarginButtonText());
            btnToggleMargins.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showMarginPickerDialog();
                }
            });
        }

        updateVertMarginButtonText();
        if (btnToggleVertMargins != null) {
            btnToggleVertMargins.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showVertMarginPickerDialog();
                }
            });
        }

        updateFooterOffsetButtonText();
        if (btnToggleFooterOffset != null) {
            btnToggleFooterOffset.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showFooterOffsetPickerDialog();
                }
            });
        }

        updateChapterRemainingButtonText();
        if (btnToggleChapterRemaining != null) {
            btnToggleChapterRemaining.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showChapterRemainingPickerDialog();
                }
            });
        }

        updateOrientationButtonText();
        if (btnToggleOrientation != null) {
            btnToggleOrientation.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showOrientationPickerDialog();
                }
            });
        }

        // Защита от утечки кликов на readerCanvas под панелями
        if (readerTopBar != null) {
            readerTopBar.setClickable(true);
            readerTopBar.setFocusable(true);
        }
        if (readerBottomBar != null) {
            readerBottomBar.setClickable(true);
            readerBottomBar.setFocusable(true);
        }
        if (readerFormatPanel != null) {
            readerFormatPanel.setClickable(true);
            readerFormatPanel.setFocusable(true);
        }

        // Полноразмерные зоны касания (Full-Row Clickable Targets для E-Ink тачскринов)
        setupRowClick(R.id.row_toggle_font_family, btnToggleFontFamily);
        setupRowClick(R.id.row_toggle_indent, btnToggleIndent);
        setupRowClick(R.id.row_toggle_tap_zones, btnToggleTapZones);
        setupRowClick(R.id.row_toggle_side_buttons, btnToggleSideButtons);
        setupRowClick(R.id.row_toggle_edge_brightness, btnToggleEdgeBrightness);
        setupRowClick(R.id.row_toggle_epd_refresh, btnToggleEpdRefresh);
        setupRowClick(R.id.row_toggle_fullscreen, btnToggleFullscreen);
        setupRowClick(R.id.row_toggle_audio_sync, btnToggleAudioSync);
        setupRowClick(R.id.row_toggle_text_align, btnToggleTextAlign);
        setupRowClick(R.id.row_toggle_contrast, btnToggleContrast);
        setupRowClick(R.id.row_toggle_bionic_reading, btnToggleBionicReading);
        setupRowClick(R.id.row_toggle_hyphenation, btnToggleHyphenation);
        setupRowClick(R.id.row_toggle_eink_contrast, btnToggleEinkContrast);
        setupRowClick(R.id.row_toggle_night_mode, btnToggleNightMode);
        setupRowClick(R.id.row_toggle_epub_fonts, btnToggleEpubFonts);
        setupRowClick(R.id.row_toggle_line_spacing, btnToggleLineSpacing);
        setupRowClick(R.id.row_toggle_margins, btnToggleMargins);
        setupRowClick(R.id.row_toggle_vert_margins, btnToggleVertMargins);
        setupRowClick(R.id.row_toggle_footer_offset, btnToggleFooterOffset);
        setupRowClick(R.id.row_toggle_chapter_remaining, btnToggleChapterRemaining);
        setupRowClick(R.id.row_toggle_orientation, btnToggleOrientation);
    }

    private void setupRowClick(int rowId, final View targetButton) {
        View row = findViewById(rowId);
        if (row != null && targetButton != null) {
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    targetButton.performClick();
                }
            });
        }
    }

    private void switchFormatSubtab(String subtab) {
        activeSubtab = subtab;
        if (layoutSubtabViewContainer != null) {
            layoutSubtabViewContainer.setVisibility("view".equals(subtab) ? View.VISIBLE : View.GONE);
        }
        if (layoutSubtabFormatContainer != null) {
            layoutSubtabFormatContainer.setVisibility("format".equals(subtab) ? View.VISIBLE : View.GONE);
        }
        if (layoutSubtabSpacingContainer != null) {
            layoutSubtabSpacingContainer.setVisibility("spacing".equals(subtab) ? View.VISIBLE : View.GONE);
        }

        if (btnSubtabView != null) {
            boolean active = "view".equals(subtab);
            btnSubtabView.setBackgroundResource(active ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
            btnSubtabView.setTextColor(active ? Color.WHITE : Color.BLACK);
            btnSubtabView.setTypeface(null, Typeface.BOLD);
        }
        if (btnSubtabFormat != null) {
            boolean active = "format".equals(subtab);
            btnSubtabFormat.setBackgroundResource(active ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
            btnSubtabFormat.setTextColor(active ? Color.WHITE : Color.BLACK);
            btnSubtabFormat.setTypeface(null, Typeface.BOLD);
        }
        if (btnSubtabSpacing != null) {
            boolean active = "spacing".equals(subtab);
            btnSubtabSpacing.setBackgroundResource(active ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
            btnSubtabSpacing.setTextColor(active ? Color.WHITE : Color.BLACK);
            btnSubtabSpacing.setTypeface(null, Typeface.BOLD);
        }
        if (readerFormatScroll != null) {
            readerFormatScroll.scrollTo(0, 0);
        }
        adjustFormatPanelHeight();
    }

    private static class TriangleArrowDrawable extends Drawable {
        private final boolean pointUp;
        private final Paint paint;
        private final int widthPx;
        private final int heightPx;

        TriangleArrowDrawable(boolean pointUp, int color, int widthPx, int heightPx) {
            this.pointUp = pointUp;
            this.widthPx = Math.max(6, widthPx);
            this.heightPx = Math.max(5, heightPx);
            this.paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            this.paint.setColor(color);
            this.paint.setStyle(Paint.Style.FILL);
            setBounds(0, 0, this.widthPx, this.heightPx);
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            float l = b.left;
            float t = b.top;
            float r = b.right;
            float bot = b.bottom;
            float cx = (l + r) * 0.5f;
            Path path = new Path();
            if (pointUp) {
                path.moveTo(cx, t);
                path.lineTo(r, bot);
                path.lineTo(l, bot);
            } else {
                path.moveTo(l, t);
                path.lineTo(r, t);
                path.lineTo(cx, bot);
            }
            path.close();
            canvas.drawPath(path, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override
        public int getIntrinsicWidth() {
            return widthPx;
        }

        @Override
        public int getIntrinsicHeight() {
            return heightPx;
        }
    }

    private static class CenteredArrowSpan extends ImageSpan {
        CenteredArrowSpan(Drawable d) {
            super(d, DynamicDrawableSpan.ALIGN_BASELINE);
        }

        @Override
        public void draw(Canvas canvas, CharSequence text, int start, int end,
                         float x, int top, int y, int bottom, Paint paint) {
            Drawable b = getDrawable();
            canvas.save();
            Paint.FontMetricsInt fm = paint.getFontMetricsInt();
            int textCenterY = y + (fm.ascent + fm.descent) / 2;
            int transY = textCenterY - b.getBounds().height() / 2;
            canvas.translate(x, transY);
            b.draw(canvas);
            canvas.restore();
        }
    }

    private SpannableString buildFormatArrowLabel(String word, boolean pointUp, boolean enabled, float density) {
        int color = enabled ? Color.BLACK : 0xFF555555;
        int wPx = Math.max(8, Math.round(9f * density));
        int hPx = Math.max(6, Math.round(6.5f * density));
        TriangleArrowDrawable arrow = new TriangleArrowDrawable(pointUp, color, wPx, hPx);
        String raw = pointUp ? ("\u25B2 " + word) : (word + " \u25BC");
        SpannableString span = new SpannableString(raw);
        int arrowIdx = pointUp ? 0 : (raw.length() - 1);
        span.setSpan(new CenteredArrowSpan(arrow), arrowIdx, arrowIdx + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return span;
    }

    private ViewGroup getActiveFormatSubtabContainer() {
        if ("view".equals(activeSubtab) && layoutSubtabViewContainer instanceof ViewGroup) {
            return (ViewGroup) layoutSubtabViewContainer;
        } else if ("format".equals(activeSubtab) && layoutSubtabFormatContainer instanceof ViewGroup) {
            return (ViewGroup) layoutSubtabFormatContainer;
        } else if ("spacing".equals(activeSubtab) && layoutSubtabSpacingContainer instanceof ViewGroup) {
            return (ViewGroup) layoutSubtabSpacingContainer;
        }
        return null;
    }

    private List<View> getActiveFormatVisibleRows() {
        List<View> rows = new ArrayList<>();
        ViewGroup vg = getActiveFormatSubtabContainer();
        if (vg != null) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c != null && c.getVisibility() == View.VISIBLE) {
                    rows.add(c);
                }
            }
        }
        return rows;
    }

    private int getActiveFormatVisibleRowCount() {
        List<View> rows = getActiveFormatVisibleRows();
        if (!rows.isEmpty()) {
            return rows.size();
        }
        if ("view".equals(activeSubtab)) {
            return 7;
        } else if ("format".equals(activeSubtab)) {
            return 7;
        } else if ("spacing".equals(activeSubtab)) {
            return (rowToggleAudioSync != null && rowToggleAudioSync.getVisibility() == View.VISIBLE) ? 8 : 7;
        }
        return 7;
    }

    private void scrollFormatPanelPage(boolean down) {
        if (!(readerFormatScroll instanceof com.onyx.yandexbooks.core.eink.EinkScrollView)) return;
        com.onyx.yandexbooks.core.eink.EinkScrollView sv = (com.onyx.yandexbooks.core.eink.EinkScrollView) readerFormatScroll;
        int viewH = sv.getHeight() - sv.getPaddingTop() - sv.getPaddingBottom();
        if (viewH <= 0) return;
        int maxScrollY = sv.getMaxScrollY();
        if (maxScrollY <= 0) return;
        int scrollY = sv.getScrollY();
        float density = getResources().getDisplayMetrics().density;
        int tol = Math.max(4, Math.round(4 * density));

        List<View> rows = getActiveFormatVisibleRows();
        int targetY = -1;
        if (!rows.isEmpty() && rows.get(0).getHeight() > 0) {
            int rowH = Math.max(1, Math.round(44 * density));
            int rowsPerPage = Math.max(1, viewH / rowH);
            if (down) {
                // Находим первую строку, которая ещё не поместилась целиком, и прижимаем её ровно к верху области
                for (int i = 0; i < rows.size(); i++) {
                    View r = rows.get(i);
                    if (r.getBottom() > scrollY + viewH - tol && r.getTop() > scrollY + tol) {
                        targetY = Math.min(maxScrollY, r.getTop());
                        break;
                    }
                }
                if (targetY < 0 && scrollY < maxScrollY) {
                    targetY = maxScrollY;
                }
            } else {
                // Находим текущую верхнюю видимую строку и отступаем назад ровно на rowsPerPage строк
                int topIdx = 0;
                for (int i = 0; i < rows.size(); i++) {
                    if (rows.get(i).getBottom() > scrollY + tol) {
                        topIdx = i;
                        break;
                    }
                }
                int prevIdx = Math.max(0, topIdx - rowsPerPage);
                targetY = (prevIdx == 0) ? 0 : Math.max(0, rows.get(prevIdx).getTop());
                if (targetY >= scrollY && scrollY > 0) {
                    targetY = Math.max(0, scrollY - Math.max(rowH, viewH));
                }
            }
        }

        if (targetY >= 0 && targetY != scrollY) {
            sv.scrollTo(0, targetY);
            View root = sv.getRootView();
            if (root != null && root.getWidth() > 0 && root.getHeight() > 0) {
                root.invalidate(0, 0, root.getWidth(), root.getHeight());
            }
            EpdController.requestFullRefresh(this, sv);
        } else {
            int rowPx = Math.max(1, Math.round(44 * density));
            int wholeRowsStep = (viewH >= rowPx * 2) ? ((viewH / rowPx) * rowPx) : Math.max(rowPx, viewH);
            sv.pageScrollStepEink(wholeRowsStep, down);
        }
        updateFormatScrollNavState();
    }

    private void updateFormatScrollNavState() {
        if (formatScrollNavBar == null || formatScrollNavBar.getVisibility() != View.VISIBLE) return;
        if (!(readerFormatScroll instanceof com.onyx.yandexbooks.core.eink.EinkScrollView)) return;
        com.onyx.yandexbooks.core.eink.EinkScrollView sv = (com.onyx.yandexbooks.core.eink.EinkScrollView) readerFormatScroll;
        float density = getResources().getDisplayMetrics().density;
        int rowPx = Math.max(1, Math.round(44 * density));
        List<View> rows = getActiveFormatVisibleRows();
        int totalRows = !rows.isEmpty() ? rows.size() : getActiveFormatVisibleRowCount();

        int viewH = sv.getHeight() - sv.getPaddingTop() - sv.getPaddingBottom();
        if (viewH <= 0 && sv.getLayoutParams() != null && sv.getLayoutParams().height > 0) {
            viewH = sv.getLayoutParams().height;
        }
        int contentH = (sv.getChildCount() > 0 && sv.getChildAt(0) != null && sv.getChildAt(0).getHeight() > 0)
                ? sv.getChildAt(0).getHeight()
                : Math.round((totalRows * 44 + 4) * density);
        int maxScrollY = Math.max(0, contentH - Math.max(1, viewH));
        int scrollY = Math.max(0, Math.min(maxScrollY, sv.getScrollY()));

        int tol = Math.max(6, Math.round(6 * density));
        int hiddenBelow = 0;
        int hiddenAbove = 0;
        boolean hasMeasuredRows = !rows.isEmpty() && rows.get(0).getHeight() > 0;
        if (hasMeasuredRows) {
            for (int i = 0; i < rows.size(); i++) {
                View r = rows.get(i);
                if (r.getBottom() > scrollY + viewH + tol) {
                    hiddenBelow++;
                } else if (r.getTop() < scrollY - tol) {
                    hiddenAbove++;
                }
            }
        } else {
            int remPx = Math.max(0, maxScrollY - scrollY);
            hiddenBelow = (remPx <= tol)
                    ? 0
                    : Math.max(1, Math.min(totalRows - 1, (int) Math.ceil((double) remPx / (double) rowPx)));
            hiddenAbove = (scrollY <= tol) ? 0 : Math.max(1, (int) Math.round((double) scrollY / (double) rowPx));
        }

        int rowsPerPage = Math.max(1, viewH / Math.max(1, rowPx));
        int totalPages = Math.max(2, (int) Math.ceil((double) totalRows / (double) rowsPerPage));
        int currentPage;
        if (scrollY <= 2 || hiddenAbove == 0) {
            currentPage = 1;
        } else if (scrollY >= maxScrollY - 2 || hiddenBelow == 0) {
            currentPage = totalPages;
        } else {
            currentPage = Math.min(totalPages - 1, Math.max(2, 1 + (int) Math.ceil((double) hiddenAbove / (double) rowsPerPage)));
        }

        int remainingPx = Math.max(0, maxScrollY - scrollY);
        boolean canUp = (scrollY > 2);
        boolean canDown = (remainingPx > 2 && hiddenBelow > 0) || (remainingPx > tol);

        if (btnFormatScrollUp != null) {
            btnFormatScrollUp.setEnabled(canUp);
            btnFormatScrollUp.setText(buildFormatArrowLabel("Выше", true, canUp, density));
            btnFormatScrollUp.setTextColor(canUp ? Color.BLACK : 0xFF555555);
            btnFormatScrollUp.setTypeface(null, Typeface.BOLD);
            btnFormatScrollUp.setBackgroundResource((canUp && !canDown) ? R.drawable.btn_eink_primary : R.drawable.btn_eink);
            btnFormatScrollUp.setAlpha(canUp ? 1.0f : 0.65f);
        }
        if (btnFormatScrollDown != null) {
            btnFormatScrollDown.setEnabled(canDown);
            btnFormatScrollDown.setText(buildFormatArrowLabel("Ниже", false, canDown, density));
            btnFormatScrollDown.setTextColor(canDown ? Color.BLACK : 0xFF555555);
            btnFormatScrollDown.setTypeface(null, Typeface.BOLD);
            btnFormatScrollDown.setBackgroundResource(canDown ? R.drawable.btn_eink_primary : R.drawable.btn_eink);
            btnFormatScrollDown.setAlpha(canDown ? 1.0f : 0.65f);
        }
        if (formatScrollIndicator != null) {
            String badge = (hiddenBelow > 0)
                    ? String.format(Locale.US, "%d / %d · ещё %d", currentPage, totalPages, hiddenBelow)
                    : String.format(Locale.US, "Стр. %d / %d", currentPage, totalPages);
            formatScrollIndicator.setText(badge);
        }
    }

    private void adjustFormatPanelHeight() {
        if (readerFormatScroll == null) return;
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float density = dm.density;
        int rootH = (readerCanvas != null && readerCanvas.getHeight() > 0)
                ? readerCanvas.getHeight()
                : dm.heightPixels;
        int topBarH = (readerTopBar != null && readerTopBar.getHeight() > 0)
                ? readerTopBar.getHeight()
                : Math.round(52 * density);
        boolean navHidden = (readerChapterRow != null && readerChapterRow.getVisibility() == View.GONE);
        // Гарантируем большую видимую область текста книги над панелью «Формат» (>= 25% экрана и >= 96dp),
        // чтобы при смене размера шрифта, гарнитуры и отступов результат был сразу виден на странице.
        int minVisibleCanvasPx = Math.max(Math.round(96 * density), Math.round(rootH * 0.25f));
        int baseBottomChromePx = Math.round((navHidden ? 114 : 196) * density);
        int availWithoutNavPx = Math.max(Math.round(48 * density), rootH - topBarH - minVisibleCanvasPx - baseBottomChromePx);
        int maxCapWithoutNavPx = Math.min(availWithoutNavPx, Math.round(rootH * 0.46f));

        // Оцениваем реальную высоту активной подвкладки (7 строк в «Текст», 7 в «Страница», 7-8 в «Экран»)
        int visibleRows = getActiveFormatVisibleRowCount();
        int rowPx = Math.round(44 * density);
        int naturalContentPx = Math.round((visibleRows * 44 + 4) * density);
        boolean needsScroll = (maxCapWithoutNavPx < naturalContentPx);

        if (formatScrollNavBar != null) {
            formatScrollNavBar.setVisibility(needsScroll ? View.VISIBLE : View.GONE);
        }

        int targetHeight;
        if (needsScroll) {
            int scrollNavReservePx = Math.round(38 * density);
            int availWithNavPx = Math.max(Math.round(48 * density), availWithoutNavPx - scrollNavReservePx);
            int rawCap = Math.min(availWithNavPx, Math.round(rootH * 0.44f));
            // Привязываем высоту области прокрутки к целому числу строк настроек (+2dp буфер под обводку),
            // чтобы ни одна строка не обрезалась наполовину и перелистывание шло ровными целыми страницами
            int wholeRows = Math.max(1, rawCap / Math.max(1, rowPx));
            targetHeight = Math.min(rawCap, wholeRows * rowPx + Math.round(2 * density));
        } else {
            targetHeight = ViewGroup.LayoutParams.WRAP_CONTENT;
        }

        ViewGroup.LayoutParams lp = readerFormatScroll.getLayoutParams();
        if (lp != null && lp.height != targetHeight) {
            lp.height = targetHeight;
            readerFormatScroll.setLayoutParams(lp);
        }
        if (needsScroll) {
            updateFormatScrollNavState();
            readerFormatScroll.post(new Runnable() {
                @Override
                public void run() {
                    updateFormatScrollNavState();
                }
            });
        }
    }

    private void updateFontFamilyButtonText() {
        if (btnToggleFontFamily == null) return;
        String name = FontHelper.getFontDisplayName(typographyConfig.getFontFamily());
        btnToggleFontFamily.setText(name);
    }

    private void showFontSelectionDialog() {
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);

        final float density = getResources().getDisplayMetrics().density;
        DisplayMetrics dm = getResources().getDisplayMetrics();
        final int targetW = Math.min((int) (dm.widthPixels * 0.92), (int) (580 * density));
        final int targetH = Math.min((int) (dm.heightPixels * 0.88), (int) (425 * density));

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        int padH = (int) (12 * density);
        int padV = (int) (8 * density);
        root.setPadding(padH, padV, padH, padV);

        TextView titleView = new TextView(this);
        titleView.setText("Выбор шрифта для чтения");
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(0, 0, 0, (int) (2 * density));
        root.addView(titleView);

        TextView hintView = new TextView(this);
        hintView.setText("Встроенные шрифты, папка /Fonts устройства и импорт .ttf / .otf");
        hintView.setTextSize(12);
        hintView.setTextColor(Color.BLACK);
        hintView.getPaint().setFakeBoldText(true);
        hintView.setGravity(Gravity.CENTER);
        hintView.setPadding(0, 0, 0, (int) (4 * density));
        root.addView(hintView);

        View divider = new View(this);
        divider.setBackgroundColor(Color.BLACK);
        root.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density)));

        final LinearLayout fontListLayout = new LinearLayout(this);
        fontListLayout.setOrientation(LinearLayout.VERTICAL);
        fontListLayout.setPadding(0, (int) (4 * density), 0, (int) (4 * density));

        final String currentFontId = typographyConfig.getFontFamily();
        final List<FontHelper.FontItem> fonts = FontHelper.getAvailableFonts(this);
        int customCount = 0;
        for (int i = 0; i < fonts.size(); i++) {
            if (fonts.get(i).id != null && fonts.get(i).id.startsWith(FontHelper.CUSTOM_PREFIX)) {
                customCount++;
            }
        }
        if (customCount > 0) {
            hintView.setText("Найдено своих шрифтов: " + customCount + " (папка /Fonts и импорт .ttf / .otf)");
        } else {
            hintView.setText("Встроенные шрифты, папка /Fonts устройства и импорт .ttf / .otf");
        }
        final List<LinearLayout> fontItemViews = new ArrayList<LinearLayout>();

        final int[] focusedIndex = new int[] { 0 };
        for (int i = 0; i < fonts.size(); i++) {
            if (fonts.get(i).id.equalsIgnoreCase(currentFontId)) {
                focusedIndex[0] = i;
                break;
            }
        }

        for (int i = 0; i < fonts.size(); i++) {
            final int index = i;
            final FontHelper.FontItem fontItem = fonts.get(i);
            final boolean isSelected = fontItem.id.equalsIgnoreCase(currentFontId);
            Typeface tf = FontHelper.getTypeface(this, fontItem.id);

            LinearLayout itemLayout = new LinearLayout(this);
            itemLayout.setOrientation(LinearLayout.HORIZONTAL);
            itemLayout.setGravity(Gravity.CENTER_VERTICAL);
            itemLayout.setBackgroundResource(isSelected ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
            int itemPadH = (int) (8 * density);
            int itemPadV = (int) (4 * density);
            itemLayout.setPadding(itemPadH, itemPadV, itemPadH, itemPadV);
            LinearLayout.LayoutParams itemLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            itemLp.setMargins(0, (int) (2 * density), 0, (int) (2 * density));
            itemLayout.setLayoutParams(itemLp);
            itemLayout.setMinimumHeight((int) (36 * density));

            TextView bulletView = new TextView(this);
            bulletView.setText(isSelected ? "● " : "○ ");
            bulletView.setTextSize(13.5f);
            bulletView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            bulletView.setTextColor(isSelected ? Color.WHITE : Color.BLACK);
            itemLayout.addView(bulletView);

            LinearLayout textCol = new LinearLayout(this);
            textCol.setOrientation(LinearLayout.VERTICAL);
            textCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

            TextView fontNameView = new TextView(this);
            fontNameView.setText(fontItem.name);
            fontNameView.setTextSize(13.5f);
            fontNameView.setTypeface(tf, isSelected ? Typeface.BOLD : Typeface.NORMAL);
            fontNameView.getPaint().setFakeBoldText(!isSelected);
            fontNameView.setTextColor(isSelected ? Color.WHITE : Color.BLACK);
            fontNameView.setSingleLine(true);
            fontNameView.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(fontNameView);

            if (fontItem.subtitle != null && !fontItem.subtitle.isEmpty()) {
                TextView badgeView = new TextView(this);
                badgeView.setText(fontItem.subtitle);
                badgeView.setTextSize(11.0f);
                badgeView.setTypeface(null, Typeface.NORMAL);
                badgeView.setTextColor(isSelected ? Color.WHITE : Color.BLACK);
                badgeView.setMaxLines(2);
                badgeView.setPadding(0, (int) (1 * density), 0, 0);
                textCol.addView(badgeView);
            }
            itemLayout.addView(textCol);

            itemLayout.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    typographyConfig.setFontFamily(fontItem.id);
                    appSettings.setFontFamily(fontItem.id);
                    updateFontFamilyButtonText();
                    repaginateCurrentChapter();
                    EpdController.requestFullRefresh(ReaderActivity.this, null);
                }
            });

            fontItemViews.add(itemLayout);
            fontListLayout.addView(itemLayout);
        }

        final com.onyx.yandexbooks.core.eink.EinkScrollView fontScroll = new com.onyx.yandexbooks.core.eink.EinkScrollView(this);
        LinearLayout.LayoutParams fontScrollLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        fontScroll.setLayoutParams(fontScrollLp);
        fontScroll.addView(fontListLayout);
        root.addView(fontScroll);

        View bottomDivider = new View(this);
        bottomDivider.setBackgroundColor(Color.BLACK);
        root.addView(bottomDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density)));

        LinearLayout bottomBtnRow = new LinearLayout(this);
        bottomBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bottomRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (34 * density));
        bottomRowLp.setMargins(0, (int) (6 * density), 0, 0);
        bottomBtnRow.setLayoutParams(bottomRowLp);

        Button btnImportFont = new Button(this);
        btnImportFont.setText("+ Добавить шрифт (.ttf/.otf)");
        btnImportFont.setTextSize(12);
        btnImportFont.setTypeface(null, Typeface.BOLD);
        btnImportFont.setTextColor(Color.BLACK);
        btnImportFont.setBackgroundResource(R.drawable.btn_eink_primary);
        btnImportFont.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams btnImportLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        btnImportLp.setMargins(0, 0, (int) (6 * density), 0);
        btnImportFont.setLayoutParams(btnImportLp);
        btnImportFont.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                launchImportFontPicker();
            }
        });
        bottomBtnRow.addView(btnImportFont);

        Button btnClose = new Button(this);
        btnClose.setText("Закрыть");
        btnClose.setTextSize(12);
        btnClose.setTypeface(null, Typeface.BOLD);
        btnClose.setTextColor(Color.BLACK);
        btnClose.setBackgroundResource(R.drawable.btn_eink);
        btnClose.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams btnCloseLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        btnClose.setLayoutParams(btnCloseLp);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        bottomBtnRow.addView(btnClose);
        root.addView(bottomBtnRow);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        dialog.setCanceledOnTouchOutside(true);

        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (HardwareKeyHandler.isPageKey(keyCode, event)
                        || keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {

                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        int count = fonts.size();
                        if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == 93 || keyCode == 167 || keyCode == 261) {
                            focusedIndex[0] = (focusedIndex[0] + 1) % count;
                            updateFontDialogVisuals(fontItemViews, focusedIndex[0], fonts, currentFontId);
                            EpdController.requestFullRefresh(ReaderActivity.this, root);
                        } else if (keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == 92 || keyCode == 166 || keyCode == 260) {
                            focusedIndex[0] = (focusedIndex[0] - 1 + count) % count;
                            updateFontDialogVisuals(fontItemViews, focusedIndex[0], fonts, currentFontId);
                            EpdController.requestFullRefresh(ReaderActivity.this, root);
                        } else if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                            if (focusedIndex[0] >= 0 && focusedIndex[0] < count) {
                                fontItemViews.get(focusedIndex[0]).performClick();
                            }
                        }
                    }
                    return true;
                }
                return false;
            }
        });

        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                if (dialog.getWindow() != null) {
                    dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.WHITE));
                    dialog.getWindow().setLayout(targetW, targetH);
                }
                EpdController.requestFullRefresh(ReaderActivity.this, root);
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialogs.remove(dialog);
                EpdController.requestFullRefresh(ReaderActivity.this, null);
            }
        });

        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.WHITE));
            dialog.getWindow().setLayout(targetW, targetH);
        }
    }

    private void launchImportFontPicker() {
        try {
            Intent intent;
            if (android.os.Build.VERSION.SDK_INT >= 19) {
                intent = new Intent("android.intent.action.OPEN_DOCUMENT");
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            } else {
                intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                if (android.os.Build.VERSION.SDK_INT >= 18) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
            }
            startActivityForResult(Intent.createChooser(intent, "Выберите файлы шрифтов (.ttf / .otf)"), REQUEST_IMPORT_FONT);
        } catch (android.content.ActivityNotFoundException e) {
            try {
                Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                fallback.addCategory(Intent.CATEGORY_OPENABLE);
                fallback.setType("*/*");
                startActivityForResult(fallback, REQUEST_IMPORT_FONT);
            } catch (Throwable t) {
                EinkNotice.show(this, "Шрифты",
                        "Не найден системный проводник файлов. Вы можете скопировать файлы .ttf / .otf в папку /Fonts или /Books/Fonts на устройстве.");
            }
        } catch (Throwable t) {
            EinkNotice.show(this, "Шрифты", "Не удалось открыть выбор файла шрифта: " + t.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_IMPORT_FONT && resultCode == RESULT_OK && data != null) {
            List<android.net.Uri> uris = new ArrayList<>();
            if (android.os.Build.VERSION.SDK_INT >= 16 && data.getClipData() != null) {
                android.content.ClipData clip = data.getClipData();
                for (int i = 0; i < clip.getItemCount(); i++) {
                    android.content.ClipData.Item item = clip.getItemAt(i);
                    if (item != null && item.getUri() != null) {
                        uris.add(item.getUri());
                    }
                }
            }
            if (uris.isEmpty() && data.getData() != null) {
                uris.add(data.getData());
            }
            if (uris.isEmpty()) {
                return;
            }
            int importedCount = 0;
            String selectedId = null;
            for (int i = 0; i < uris.size(); i++) {
                String id = FontHelper.importFontFromUri(this, uris.get(i));
                if (id != null && !id.isEmpty()) {
                    importedCount++;
                    String lower = id.toLowerCase(Locale.US);
                    boolean looksVariant = lower.contains("bold") || lower.contains("italic") || lower.contains("oblique");
                    if (selectedId == null || (!looksVariant)) {
                        selectedId = id;
                    }
                }
            }
            if (importedCount > 0 && selectedId != null) {
                typographyConfig.setFontFamily(selectedId);
                appSettings.setFontFamily(selectedId);
                updateFontFamilyButtonText();
                repaginateCurrentChapter();
                if (importedCount == 1) {
                    EinkNotice.show(this, "Шрифт добавлен",
                            "Шрифт «" + FontHelper.getFontDisplayName(selectedId) + "» импортирован и применён.");
                } else {
                    EinkNotice.show(this, "Шрифты добавлены",
                            "Импортировано файлов шрифтов: " + importedCount + ".\nПрименён «"
                                    + FontHelper.getFontDisplayName(selectedId) + "» (парные начертания подключены автоматически).");
                }
            } else {
                EinkNotice.show(this, "Ошибка импорта",
                        "Не удалось прочитать выбранные файлы шрифтов. Убедитесь, что это корректные .ttf или .otf.");
            }
        }
    }

    private void updateFontDialogVisuals(List<LinearLayout> itemViews, int focusedIdx, List<FontHelper.FontItem> fonts, String currentFontId) {
        for (int i = 0; i < itemViews.size(); i++) {
            LinearLayout item = itemViews.get(i);
            boolean isFocused = (i == focusedIdx);
            boolean isCurrentActive = fonts.get(i).id.equalsIgnoreCase(currentFontId);
            boolean highlighted = (isFocused || isCurrentActive);
            item.setBackgroundResource(highlighted ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
            int fgColor = highlighted ? Color.WHITE : Color.BLACK;
            setTextColorRecursive(item, fgColor);
            TextView bullet = (TextView) item.getChildAt(0);
            if (bullet != null) {
                bullet.setText(isCurrentActive ? "● " : (isFocused ? "▶ " : "○ "));
            }
        }
    }

    private static void setTextColorRecursive(View view, int color) {
        if (view instanceof TextView) {
            ((TextView) view).setTextColor(color);
        } else if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                setTextColorRecursive(vg.getChildAt(i), color);
            }
        }
    }

    private void updateIndentButtonText() {
        if (btnToggleIndent == null) return;
        btnToggleIndent.setText(typographyConfig.getParagraphIndentPx() + " px");
    }

    private final EinkOptionPickerDialog.DialogHooks optionPickerHooks = new EinkOptionPickerDialog.DialogHooks() {
        @Override
        public void applyWindowFlags(Dialog dialog) {
            ReaderActivity.this.applyEinkDialogWindowFlags(dialog);
        }

        @Override
        public void onDialogCreated(Dialog dialog) {
            ReaderActivity.this.registerActiveDialog(dialog);
        }

        @Override
        public void onDialogDismissed(Dialog dialog) {
            activeDialogs.remove(dialog);
        }
    };

    private boolean isSideButtonsInvertedNow() {
        return OrientationHelper.shouldInvertSideButtons(
                appSettings != null ? appSettings.getSideButtonsMode() : AppSettings.SIDE_BUTTONS_STANDARD,
                OrientationHelper.getDisplayRotation(this));
    }

    private void showIndentPickerDialog() {
        List<EinkOptionPickerDialog.OptionItem> items = new ArrayList<>();
        items.add(new EinkOptionPickerDialog.OptionItem("0", "Отключён (0 px)"));
        items.add(new EinkOptionPickerDialog.OptionItem("20", "Малый (20 px)"));
        items.add(new EinkOptionPickerDialog.OptionItem("32", "Средний (32 px)"));
        items.add(new EinkOptionPickerDialog.OptionItem("44", "Большой (44 px)"));
        int cur = typographyConfig.getParagraphIndentPx();
        String curVal = (cur <= 0) ? "0" : (cur <= 20 ? "20" : (cur <= 32 ? "32" : "44"));
        EinkOptionPickerDialog.show(this, "Красная строка", "Отступ первой строки абзаца", items, curVal,
                isSideButtonsInvertedNow(),
                new EinkOptionPickerDialog.OnOptionSelectedListener() {
                    @Override
                    public void onOptionSelected(int index, EinkOptionPickerDialog.OptionItem item) {
                        int next = Integer.parseInt(item.value);
                        typographyConfig.setParagraphIndentPx(next);
                        appSettings.setParagraphIndentPx(next);
                        updateIndentButtonText();
                        repaginateCurrentChapter();
                    }
                }, optionPickerHooks);
    }

    private void updateSideButtonsButtonText() {
        if (btnToggleSideButtons == null || appSettings == null) return;
        btnToggleSideButtons.setText(OrientationHelper.getSideButtonsLabel(appSettings.getSideButtonsMode()));
    }

    private void showSideButtonsPickerDialog() {
        List<EinkOptionPickerDialog.OptionItem> items = new ArrayList<>();
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.SIDE_BUTTONS_STANDARD, "Стандарт",
                "Использовать порядок кнопок системы (если прошивка сама меняет их при повороте)"));
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.SIDE_BUTTONS_INVERT_180, "Менять при 180°",
                "Автоматически менять Вперёд ↔ Назад при перевороте экрана вверх ногами"));
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.SIDE_BUTTONS_ALWAYS_INVERT, "Всегда наоборот",
                "Постоянно поменять верхнюю и нижнюю боковые кнопки местами"));
        EinkOptionPickerDialog.show(this, "Боковые кнопки", "Настройка листания кнопками корпуса", items,
                appSettings.getSideButtonsMode(), isSideButtonsInvertedNow(),
                new EinkOptionPickerDialog.OnOptionSelectedListener() {
                    @Override
                    public void onOptionSelected(int index, EinkOptionPickerDialog.OptionItem item) {
                        appSettings.setSideButtonsMode(item.value);
                        updateSideButtonsButtonText();
                        if (keyHandler != null) {
                            keyHandler.setInverted(isSideButtonsInvertedNow());
                        }
                    }
                }, optionPickerHooks);
    }

    private void updateTapZonesButtonText() {
        if (btnToggleTapZones == null) return;
        String mode = typographyConfig.getTapZoneMode();
        if (com.onyx.yandexbooks.core.storage.AppSettings.TAP_ZONE_LEFT_HANDED.equalsIgnoreCase(mode)) {
            btnToggleTapZones.setText("Для левшей");
        } else if (com.onyx.yandexbooks.core.storage.AppSettings.TAP_ZONE_TOP_BACK_BOTTOM_FWD.equalsIgnoreCase(mode)) {
            btnToggleTapZones.setText("Верх/Низ");
        } else if (com.onyx.yandexbooks.core.storage.AppSettings.TAP_ZONE_CUSTOM.equalsIgnoreCase(mode)) {
            btnToggleTapZones.setText("Своя 3×3");
        } else {
            btnToggleTapZones.setText("Стандарт");
        }
    }

    private void updateFullscreenButtonText() {
        if (btnToggleFullscreen == null || appSettings == null) return;
        btnToggleFullscreen.setText(appSettings.isFullscreenReader() ? "Скрыт бар" : "Выкл");
    }

    private void applyFullscreenMode() {
        if (getWindow() == null || appSettings == null) return;
        if (appSettings.isFullscreenReader()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        }
        EinkSystemBarsHelper.applyStatusBarTheme(this, typographyConfig != null && typographyConfig.isNightMode());
    }

    private void addQuickBookmarkAtCurrentPosition() {
        if (dbHelper == null || bookUuid == null || bookUuid.isEmpty()) return;
        String title = getActiveChapterTitle();
        String snippet = "";
        if (currentPages != null && currentPageIndex < currentPages.size()) {
            TextPaginator.Page page = currentPages.get(currentPageIndex);
            if (page != null && page.lines != null) {
                StringBuilder sb = new StringBuilder();
                for (TextPaginator.Line line : page.lines) {
                    if (line != null && line.text != null) sb.append(line.text).append(" ");
                    if (sb.length() > 90) break;
                }
                snippet = sb.toString().trim();
                if (snippet.length() > 90) snippet = snippet.substring(0, 90) + "...";
            }
        }
        dbHelper.addBookmark(bookUuid, currentChapterIndex, currentPageIndex, title, snippet);
        EinkNotice.show(ReaderActivity.this, "Закладка", "Закладка сохранена:\n" + title + " (стр. " + globalPageIndex + ")");
    }

    private void updateEdgeBrightnessButtonText() {
        if (btnToggleEdgeBrightness == null || appSettings == null) return;
        btnToggleEdgeBrightness.setText(appSettings.isEdgeBrightnessSwipeEnabled() ? "Свайп (Вкл)" : "Выключена");
    }

    private void updateAudioSyncButtonText() {
        if (btnToggleAudioSync == null || appSettings == null) return;
        btnToggleAudioSync.setText(appSettings.isAudioSyncEnabled() ? "Спрашивать" : "Выключена");
    }

    private void updateAudioSyncRowVisibility() {
        if (rowToggleAudioSync == null) return;
        rowToggleAudioSync.setVisibility(hasLinkedAudio ? View.VISIBLE : View.GONE);
    }

    private void updateEpdRefreshButtonText() {
        if (btnToggleEpdRefresh == null || appSettings == null) return;
        int interval = appSettings.getEpdFullRefreshInterval();
        if (interval <= 0) {
            btnToggleEpdRefresh.setText("Откл");
        } else if (interval == 1) {
            btnToggleEpdRefresh.setText("Каждую 1 стр.");
        } else {
            btnToggleEpdRefresh.setText("Каждые " + interval + " стр.");
        }
    }

    private void showEpdRefreshPickerDialog() {
        if (appSettings == null || typographyConfig == null) return;
        int[] presets = AppSettings.EPD_REFRESH_PRESETS;
        List<EinkOptionPickerDialog.OptionItem> items = new ArrayList<>();
        for (int p : presets) {
            String label = (p <= 0) ? "Откл" : (p == 1 ? "Каждую 1 стр." : ("Каждые " + p + " стр."));
            String sub = (p <= 0) ? "Только ручная очистка экрана" : "";
            items.add(new EinkOptionPickerDialog.OptionItem(String.valueOf(p), label, sub));
        }
        String cur = String.valueOf(appSettings.getEpdFullRefreshInterval());
        EinkOptionPickerDialog.show(this, "Полная очистка E-Ink", "Как часто убирать остаточные следы", items,
                cur, isSideButtonsInvertedNow(),
                new EinkOptionPickerDialog.OnOptionSelectedListener() {
                    @Override
                    public void onOptionSelected(int index, EinkOptionPickerDialog.OptionItem item) {
                        int next = Integer.parseInt(item.value);
                        appSettings.setEpdFullRefreshInterval(next);
                        typographyConfig.setEpdFullRefreshInterval(next);
                        pageTurnCounter = 0;
                        updateEpdRefreshButtonText();
                        if (next > 0) {
                            forceEpdRefresh();
                        }
                    }
                }, optionPickerHooks);
    }

    private final ReaderTapZoneController.Host tapZoneHost = new ReaderTapZoneController.Host() {
        @Override
        public void applyEinkDialogWindowFlags(Dialog dialog) {
            ReaderActivity.this.applyEinkDialogWindowFlags(dialog);
        }

        @Override
        public void registerActiveDialog(Dialog dialog) {
            ReaderActivity.this.registerActiveDialog(dialog);
        }

        @Override
        public void applyTapZoneMode(String mode) {
            ReaderActivity.this.applyTapZoneMode(mode);
        }
    };

    private void showTapZoneSettingsDialog() {
        ReaderTapZoneController.showTapZoneSettingsDialog(this, tapZoneHost, typographyConfig);
    }

    private void applyTapZoneMode(String mode) {
        typographyConfig.setTapZoneMode(mode);
        typographyConfig.setCustomTapZones(appSettings.getCustomTapZones());
        appSettings.setTapZoneMode(mode);
        updateTapZonesButtonText();
        if (readerCanvas != null) {
            readerCanvas.setTypographyConfig(typographyConfig);
        }
    }

    private void showCustomTapZoneGridDialog() {
        ReaderTapZoneController.showCustomTapZoneGridDialog(this, tapZoneHost, appSettings);
    }

    private void updateTextAlignButtonText() {
        if (btnToggleTextAlign == null || typographyConfig == null) return;
        String mode = typographyConfig.getTextAlignMode();
        if (com.onyx.yandexbooks.core.storage.AppSettings.TEXT_ALIGN_LEFT.equalsIgnoreCase(mode)) {
            btnToggleTextAlign.setText("По левому");
        } else if (com.onyx.yandexbooks.core.storage.AppSettings.TEXT_ALIGN_BOOK.equalsIgnoreCase(mode)) {
            btnToggleTextAlign.setText("Как в книге");
        } else {
            btnToggleTextAlign.setText("По ширине");
        }
    }

    private void showTextAlignPickerDialog() {
        List<EinkOptionPickerDialog.OptionItem> items = new ArrayList<>();
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.TEXT_ALIGN_JUSTIFY, "По ширине", "Ровные поля слева и справа"));
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.TEXT_ALIGN_LEFT, "По левому краю", "Без растягивания пробелов"));
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.TEXT_ALIGN_BOOK, "Как в книге", "Сохранять выравнивание из EPUB"));
        EinkOptionPickerDialog.show(this, "Выравнивание текста", null, items,
                typographyConfig.getTextAlignMode(), isSideButtonsInvertedNow(),
                new EinkOptionPickerDialog.OnOptionSelectedListener() {
                    @Override
                    public void onOptionSelected(int index, EinkOptionPickerDialog.OptionItem item) {
                        typographyConfig.setTextAlignMode(item.value);
                        appSettings.setTextAlignMode(item.value);
                        updateTextAlignButtonText();
                        repaginateCurrentChapter();
                    }
                }, optionPickerHooks);
    }

    private void updateContrastButtonText() {
        if (btnToggleContrast == null) return;
        btnToggleContrast.setText(typographyConfig.isBoldText() ? "Жирный" : "Обычный");
    }

    private void updateBionicReadingButtonText() {
        if (btnToggleBionicReading == null) return;
        btnToggleBionicReading.setText(typographyConfig.isBionicReading() ? "Включён" : "Выключен");
    }

    private void updateHyphenationButtonText() {
        if (btnToggleHyphenation == null) return;
        btnToggleHyphenation.setText(typographyConfig.isHyphenationEnabled() ? "Включены" : "Отключены");
    }

    private void updateEinkContrastButtonText() {
        if (btnToggleEinkContrast == null) return;
        btnToggleEinkContrast.setText("high".equalsIgnoreCase(typographyConfig.getContrastMode()) ? "Высокий" : "Обычный");
    }

    private void updateNightModeButtonText() {
        if (btnToggleNightMode == null) return;
        btnToggleNightMode.setText(typographyConfig.isNightMode() ? "Тёмная" : "Светлая");
    }

    private void updateEpubFontsButtonText() {
        if (btnToggleEpubFonts == null || typographyConfig == null) return;
        btnToggleEpubFonts.setText(typographyConfig.isUseEpubFonts() ? "Из EPUB" : "Из настроек");
    }

    private void updateLineSpacingButtonText() {
        if (btnToggleLineSpacing == null) return;
        btnToggleLineSpacing.setText(String.format(Locale.US, "%.2fx", typographyConfig.getLineSpacingMultiplier()));
    }

    private void showLineSpacingPickerDialog() {
        float[] presets = new float[]{0.75f, 0.85f, 0.95f, 1.00f, 1.15f, 1.25f, 1.50f, 1.75f};
        List<EinkOptionPickerDialog.OptionItem> items = new ArrayList<>();
        String cur = String.format(Locale.US, "%.2f", typographyConfig.getLineSpacingMultiplier());
        float closestDiff = Float.MAX_VALUE;
        String selectedVal = "1.25";
        for (float p : presets) {
            String val = String.format(Locale.US, "%.2f", p);
            items.add(new EinkOptionPickerDialog.OptionItem(val, val + "x"));
            float diff = Math.abs(p - typographyConfig.getLineSpacingMultiplier());
            if (diff < closestDiff) {
                closestDiff = diff;
                selectedVal = val;
            }
        }
        if (cur.equals("1.25")) selectedVal = "1.25";
        EinkOptionPickerDialog.show(this, "Межстрочный интервал", null, items, selectedVal,
                isSideButtonsInvertedNow(),
                new EinkOptionPickerDialog.OnOptionSelectedListener() {
                    @Override
                    public void onOptionSelected(int index, EinkOptionPickerDialog.OptionItem item) {
                        float next = Float.parseFloat(item.value);
                        typographyConfig.setLineSpacingMultiplier(next);
                        appSettings.setLineSpacingMultiplier(next);
                        updateLineSpacingButtonText();
                        if (readerCanvas != null) readerCanvas.setTypographyConfig(typographyConfig);
                        repaginateCurrentChapter();
                    }
                }, optionPickerHooks);
    }

    private String getMarginButtonText() {
        String mode = appSettings.getMarginMode();
        if (com.onyx.yandexbooks.core.storage.AppSettings.MARGIN_EXTRA_NARROW.equalsIgnoreCase(mode)) {
            return "Сверх-узкие (8)";
        } else if (com.onyx.yandexbooks.core.storage.AppSettings.MARGIN_MEDIUM.equalsIgnoreCase(mode)) {
            return "Средние (32)";
        } else if (com.onyx.yandexbooks.core.storage.AppSettings.MARGIN_WIDE.equalsIgnoreCase(mode)) {
            return "Широкие (48)";
        } else {
            return "Узкие (18)";
        }
    }

    private void showMarginPickerDialog() {
        List<EinkOptionPickerDialog.OptionItem> items = new ArrayList<>();
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.MARGIN_EXTRA_NARROW, "Сверх-узкие (8)"));
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.MARGIN_NARROW, "Узкие (18)"));
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.MARGIN_MEDIUM, "Средние (32)"));
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.MARGIN_WIDE, "Широкие (48)"));
        EinkOptionPickerDialog.show(this, "Боковые поля (Л/П)", null, items,
                appSettings.getMarginMode(), isSideButtonsInvertedNow(),
                new EinkOptionPickerDialog.OnOptionSelectedListener() {
                    @Override
                    public void onOptionSelected(int index, EinkOptionPickerDialog.OptionItem item) {
                        appSettings.setMarginMode(item.value);
                        int px = appSettings.getMarginPaddingPx();
                        typographyConfig.setPaddingLeftPx(px);
                        typographyConfig.setPaddingRightPx(px);
                        if (btnToggleMargins != null) btnToggleMargins.setText(getMarginButtonText());
                        if (readerCanvas != null) readerCanvas.setTypographyConfig(typographyConfig);
                        repaginateCurrentChapter();
                    }
                }, optionPickerHooks);
    }

    private void updateVertMarginButtonText() {
        if (btnToggleVertMargins == null) return;
        String mode = typographyConfig.getVerticalMarginMode();
        if ("small".equalsIgnoreCase(mode)) {
            btnToggleVertMargins.setText("Малые");
        } else if ("large".equalsIgnoreCase(mode)) {
            btnToggleVertMargins.setText("Большие");
        } else {
            btnToggleVertMargins.setText("Стандарт");
        }
    }

    private void showVertMarginPickerDialog() {
        List<EinkOptionPickerDialog.OptionItem> items = new ArrayList<>();
        items.add(new EinkOptionPickerDialog.OptionItem("small", "Малые"));
        items.add(new EinkOptionPickerDialog.OptionItem("normal", "Стандарт"));
        items.add(new EinkOptionPickerDialog.OptionItem("large", "Большие"));
        EinkOptionPickerDialog.show(this, "Верх/низ поля", null, items,
                typographyConfig.getVerticalMarginMode(), isSideButtonsInvertedNow(),
                new EinkOptionPickerDialog.OnOptionSelectedListener() {
                    @Override
                    public void onOptionSelected(int index, EinkOptionPickerDialog.OptionItem item) {
                        typographyConfig.setVerticalMarginMode(item.value);
                        appSettings.setVerticalMarginMode(item.value);
                        applyFooterOffsetToConfig();
                        updateVertMarginButtonText();
                        if (readerCanvas != null) readerCanvas.setTypographyConfig(typographyConfig);
                        repaginateCurrentChapter();
                    }
                }, optionPickerHooks);
    }

    private TypographyConfig cloneTypographyConfig(TypographyConfig src) {
        TypographyConfig dst = new TypographyConfig();
        if (src == null) return dst;
        dst.setFontSizeSp(src.getFontSizeSp());
        dst.setFontFamily(src.getFontFamily());
        dst.setLineSpacingMultiplier(src.getLineSpacingMultiplier());
        dst.setParagraphIndentPx(src.getParagraphIndentPx());
        dst.setContrastMode(src.getContrastMode());
        dst.setVerticalMarginMode(src.getVerticalMarginMode());
        dst.setPaddingLeftPx(src.getPaddingLeftPx());
        dst.setPaddingRightPx(src.getPaddingRightPx());
        dst.setPaddingTopPx(src.getPaddingTopPx());
        dst.setPaddingBottomPx(src.getPaddingBottomPx());
        dst.setFooterBottomOffsetDp(src.getFooterBottomOffsetDp());
        dst.setFooterReservedHeightPx(src.getFooterReservedHeightPx());
        dst.setHyphenationEnabled(src.isHyphenationEnabled());
        dst.setTextAlignMode(src.getTextAlignMode());
        dst.setJustifyEnabled(src.isJustifyEnabled());
        dst.setBoldText(src.isBoldText());
        dst.setBionicReading(src.isBionicReading());
        dst.setNightMode(src.isNightMode());
        dst.setTapZoneMode(src.getTapZoneMode());
        dst.setCustomTapZones(src.getCustomTapZones());
        dst.setUseEpubFonts(src.isUseEpubFonts());
        dst.setDensityScale(src.getDensityScale());
        dst.setChapterRemainingMode(src.getChapterRemainingMode());
        dst.setChapterRemainingPosition(src.getChapterRemainingPosition());
        return dst;
    }

    private void applyFooterOffsetToConfig() {
        if (typographyConfig == null || appSettings == null) return;
        int offsetDp = appSettings.getReaderFooterOffsetDp();
        typographyConfig.setFooterBottomOffsetDp(offsetDp);
        float density = getResources().getDisplayMetrics().density;
        int offsetPx = Math.round(offsetDp * density);
        typographyConfig.setPaddingBottomPx(Math.max(typographyConfig.getPaddingBottomPx(), offsetPx));
        int fallbackReserve = Math.max(26, Math.round(24 * density));
        int canvasReserve = readerCanvas != null ? readerCanvas.getRequiredFooterReservedHeightPx() : fallbackReserve;
        typographyConfig.setFooterReservedHeightPx(Math.max(fallbackReserve, canvasReserve));
    }

    private void updateFooterOffsetButtonText() {
        if (btnToggleFooterOffset == null || appSettings == null) return;
        int dp = appSettings.getReaderFooterOffsetDp();
        if (dp <= 10) {
            btnToggleFooterOffset.setText(dp + " dp (Малый)");
        } else if (dp <= 18) {
            btnToggleFooterOffset.setText(dp + " dp (Darwin)");
        } else if (dp <= 28) {
            btnToggleFooterOffset.setText(dp + " dp (Крупный)");
        } else {
            btnToggleFooterOffset.setText(dp + " dp (Макс.)");
        }
    }

    private void showFooterOffsetPickerDialog() {
        List<EinkOptionPickerDialog.OptionItem> items = new ArrayList<>();
        items.add(new EinkOptionPickerDialog.OptionItem("8", "8 dp (Малый)", "Для экранов без утопленной рамки"));
        items.add(new EinkOptionPickerDialog.OptionItem("16", "16 dp (Darwin)", "Оптимально по умолчанию"));
        items.add(new EinkOptionPickerDialog.OptionItem("24", "24 dp (Крупный)"));
        items.add(new EinkOptionPickerDialog.OptionItem("32", "32 dp (Очень крупный)"));
        items.add(new EinkOptionPickerDialog.OptionItem("40", "40 dp (Макс.)"));
        items.add(new EinkOptionPickerDialog.OptionItem("48", "48 dp (Утопленный бортик)"));
        int cur = appSettings.getReaderFooterOffsetDp();
        String sel = cur <= 10 ? "8" : (cur <= 20 ? "16" : (cur <= 28 ? "24" : (cur <= 36 ? "32" : (cur <= 44 ? "40" : "48"))));
        EinkOptionPickerDialog.show(this, "Отступ снизу (часы и заряд)", "Отступ нижнего колонтитула от края экрана", items,
                sel, isSideButtonsInvertedNow(),
                new EinkOptionPickerDialog.OnOptionSelectedListener() {
                    @Override
                    public void onOptionSelected(int index, EinkOptionPickerDialog.OptionItem item) {
                        int next = Integer.parseInt(item.value);
                        appSettings.setReaderFooterOffsetDp(next);
                        typographyConfig.setVerticalMarginMode(typographyConfig.getVerticalMarginMode());
                        applyFooterOffsetToConfig();
                        updateFooterOffsetButtonText();
                        if (readerCanvas != null) readerCanvas.setTypographyConfig(typographyConfig);
                        repaginateCurrentChapter();
                    }
                }, optionPickerHooks);
    }

    private void updateChapterRemainingButtonText() {
        if (btnToggleChapterRemaining == null || appSettings == null) return;
        String mode = appSettings.getChapterRemainingMode();
        if (AppSettings.CHAPTER_REMAINING_PAGES.equalsIgnoreCase(mode)) {
            btnToggleChapterRemaining.setText("Стр. главы");
        } else if (AppSettings.CHAPTER_REMAINING_PAGES_TIME.equalsIgnoreCase(mode)) {
            btnToggleChapterRemaining.setText("Глава: время");
        } else if (AppSettings.CHAPTER_REMAINING_BOOK_TIME.equalsIgnoreCase(mode)) {
            btnToggleChapterRemaining.setText("Книга: время");
        } else if (AppSettings.CHAPTER_REMAINING_CHAPTER_AND_BOOK.equalsIgnoreCase(mode)) {
            btnToggleChapterRemaining.setText("Глава + книга");
        } else {
            btnToggleChapterRemaining.setText("Выключен");
        }
    }

    private void showChapterRemainingPickerDialog() {
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);

        final float density = getResources().getDisplayMetrics().density;
        DisplayMetrics dm = getResources().getDisplayMetrics();

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = Math.round(14 * density);
        root.setPadding(pad, pad, pad, pad);

        TextView titleView = new TextView(this);
        titleView.setText("Остаток главы / книги");
        titleView.setTextSize(15);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(0, 0, 0, Math.round(8 * density));
        root.addView(titleView);

        View topDiv = new View(this);
        topDiv.setBackgroundColor(Color.BLACK);
        root.addView(topDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(density))));

        TextView modeHeader = new TextView(this);
        modeHeader.setText("Что показывать:");
        modeHeader.setTextSize(12);
        modeHeader.setTypeface(null, Typeface.BOLD);
        modeHeader.setTextColor(Color.BLACK);
        modeHeader.setPadding(0, Math.round(10 * density), 0, Math.round(4 * density));
        root.addView(modeHeader);

        final String[] modeValues = new String[]{
                AppSettings.CHAPTER_REMAINING_OFF,
                AppSettings.CHAPTER_REMAINING_PAGES,
                AppSettings.CHAPTER_REMAINING_PAGES_TIME,
                AppSettings.CHAPTER_REMAINING_BOOK_TIME,
                AppSettings.CHAPTER_REMAINING_CHAPTER_AND_BOOK
        };
        final String[] modeLabels = new String[]{
                "Выключен",
                "Только страницы до конца главы",
                "Страницы и время до конца главы",
                "Время до конца книги",
                "Глава + книга (страницы и время)"
        };

        final String[] selectedMode = new String[]{appSettings.getChapterRemainingMode()};
        final String[] selectedPos = new String[]{appSettings.getChapterRemainingPosition()};
        final List<Button> modeButtons = new ArrayList<>();
        final List<Button> posButtons = new ArrayList<>();

        final Runnable refreshSelectionStyles = new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < modeButtons.size(); i++) {
                    boolean active = modeValues[i].equalsIgnoreCase(selectedMode[0]);
                    Button b = modeButtons.get(i);
                    b.setBackgroundResource(active ? R.drawable.tab_eink_active : R.drawable.btn_eink);
                    b.setTextColor(active ? Color.WHITE : Color.BLACK);
                }
                String[] posVals = new String[]{
                        AppSettings.REMAINING_POS_BOTTOM_RIGHT,
                        AppSettings.REMAINING_POS_BOTTOM_CENTER,
                        AppSettings.REMAINING_POS_TOP_RIGHT
                };
                for (int i = 0; i < posButtons.size(); i++) {
                    boolean active = posVals[i].equalsIgnoreCase(selectedPos[0]);
                    Button b = posButtons.get(i);
                    b.setBackgroundResource(active ? R.drawable.tab_eink_active : R.drawable.btn_eink);
                    b.setTextColor(active ? Color.WHITE : Color.BLACK);
                }
            }
        };

        for (int i = 0; i < modeValues.length; i++) {
            final String val = modeValues[i];
            Button btn = new Button(this);
            btn.setText(modeLabels[i]);
            btn.setTextSize(12);
            btn.setTypeface(null, Typeface.BOLD);
            btn.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            btn.setPadding(Math.round(10 * density), 0, Math.round(10 * density), 0);
            btn.setSingleLine(true);
            btn.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.round(38 * density));
            lp.setMargins(0, 0, 0, Math.round(4 * density));
            btn.setLayoutParams(lp);
            btn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectedMode[0] = val;
                    refreshSelectionStyles.run();
                }
            });
            modeButtons.add(btn);
            root.addView(btn);
        }

        TextView posHeader = new TextView(this);
        posHeader.setText("Где размещать:");
        posHeader.setTextSize(12);
        posHeader.setTypeface(null, Typeface.BOLD);
        posHeader.setTextColor(Color.BLACK);
        posHeader.setPadding(0, Math.round(8 * density), 0, Math.round(4 * density));
        root.addView(posHeader);

        LinearLayout posRow = new LinearLayout(this);
        posRow.setOrientation(LinearLayout.HORIZONTAL);
        final String[] posValues = new String[]{
                AppSettings.REMAINING_POS_BOTTOM_RIGHT,
                AppSettings.REMAINING_POS_BOTTOM_CENTER,
                AppSettings.REMAINING_POS_TOP_RIGHT
        };
        final String[] posLabels = new String[]{"Внизу справа", "Внизу центр", "Вверху справа"};
        for (int i = 0; i < posValues.length; i++) {
            final String pv = posValues[i];
            Button pb = new Button(this);
            pb.setText(posLabels[i]);
            pb.setTextSize(11);
            pb.setTypeface(null, Typeface.BOLD);
            pb.setSingleLine(true);
            pb.setEllipsize(TextUtils.TruncateAt.END);
            pb.setPadding(Math.round(4 * density), 0, Math.round(4 * density), 0);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(0, Math.round(38 * density), 1.0f);
            if (i < posValues.length - 1) {
                plp.setMargins(0, 0, Math.round(4 * density), 0);
            }
            pb.setLayoutParams(plp);
            pb.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectedPos[0] = pv;
                    refreshSelectionStyles.run();
                }
            });
            posButtons.add(pb);
            posRow.addView(pb);
        }
        root.addView(posRow);

        refreshSelectionStyles.run();

        LinearLayout actionsRow = new LinearLayout(this);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.round(42 * density));
        actLp.setMargins(0, Math.round(12 * density), 0, 0);
        actionsRow.setLayoutParams(actLp);

        Button btnCancel = new Button(this);
        btnCancel.setText("Отмена");
        btnCancel.setTextSize(12);
        btnCancel.setTypeface(null, Typeface.BOLD);
        btnCancel.setTextColor(Color.BLACK);
        btnCancel.setBackgroundResource(R.drawable.btn_eink);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        cLp.setMargins(0, 0, Math.round(6 * density), 0);
        btnCancel.setLayoutParams(cLp);
        btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });

        Button btnApply = new Button(this);
        btnApply.setText("Применить");
        btnApply.setTextSize(12);
        btnApply.setTypeface(null, Typeface.BOLD);
        btnApply.setTextColor(Color.BLACK);
        btnApply.setBackgroundResource(R.drawable.btn_eink_primary);
        btnApply.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));
        btnApply.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                appSettings.setChapterRemainingMode(selectedMode[0]);
                appSettings.setChapterRemainingPosition(selectedPos[0]);
                typographyConfig.setChapterRemainingMode(selectedMode[0]);
                typographyConfig.setChapterRemainingPosition(selectedPos[0]);
                updateChapterRemainingButtonText();
                if (readerCanvas != null) {
                    readerCanvas.setTypographyConfig(typographyConfig);
                    readerCanvas.invalidate();
                }
                dialog.dismiss();
                forceEpdRefresh();
            }
        });

        actionsRow.addView(btnCancel);
        actionsRow.addView(btnApply);
        root.addView(actionsRow);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final int targetW = Math.min((int) (dm.widthPixels * 0.92f), Math.round(520 * density));
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialogs.remove(dialog);
                forceEpdRefresh();
            }
        });
        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.WHITE));
            dialog.getWindow().setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        EpdController.requestFullRefresh(this, root);
    }

    private void updateOrientationButtonText() {
        if (btnToggleOrientation == null) return;
        btnToggleOrientation.setText(OrientationHelper.getOrientationLabel(appSettings.getReaderOrientation()));
    }

    private void showOrientationPickerDialog() {
        List<EinkOptionPickerDialog.OptionItem> items = new ArrayList<>();
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.ORIENTATION_PORTRAIT, "Портрет (0°)",
                "Обычная вертикальная ориентация"));
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.ORIENTATION_REVERSE_PORTRAIT, "Обр. портрет (180°)",
                "Фиксированный переворот вверх ногами (удобно под другую руку)"));
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.ORIENTATION_AUTO_PORTRAIT_180, "Авто (0°↔180°)",
                "Автоповорот по датчику только вертикально, без ухода в альбомный режим"));
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.ORIENTATION_SYSTEM, "Как в системе",
                "Следовать системному переключателю автоповорота (в библиотеке — вертикально)"));
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.ORIENTATION_LANDSCAPE, "Ландшафт (90°)",
                "Альбомная ориентация только при чтении"));
        items.add(new EinkOptionPickerDialog.OptionItem(AppSettings.ORIENTATION_REVERSE_LANDSCAPE, "Обр. ландшафт (270°)",
                "Обратный альбомный режим только при чтении"));
        EinkOptionPickerDialog.show(this, "Ориентация экрана", "При 0°↔180° вёрстка и страницы не меняются", items,
                appSettings.getReaderOrientation(), isSideButtonsInvertedNow(),
                new EinkOptionPickerDialog.OnOptionSelectedListener() {
                    @Override
                    public void onOptionSelected(int index, EinkOptionPickerDialog.OptionItem item) {
                        appSettings.setReaderOrientation(item.value);
                        updateOrientationButtonText();
                        applyOrientation();
                    }
                }, optionPickerHooks);
    }

    private void applyOrientation() {
        OrientationHelper.applyReaderOrientation(this, appSettings);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (appSettings != null) {
            float wanted = appSettings.getUiScale();
            com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(getApplicationContext(), wanted);
            com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(this, wanted);
        }
        updateOrientationButtonText();
        adjustFormatPanelHeight();
        EinkSystemBarsHelper.applyStatusBarTheme(this, typographyConfig != null && typographyConfig.isNightMode());
        if (pendingConfigRepagRunnable != null && readerCanvas != null) {
            readerCanvas.removeCallbacks(pendingConfigRepagRunnable);
        }
        if (readerCanvas != null) {
            pendingConfigRepagRunnable = new Runnable() {
                @Override
                public void run() {
                    pendingConfigRepagRunnable = null;
                    if (isFinishing() || isActivityDestroyedCompat()) return;
                    int cw = readerCanvas.getWidth();
                    int ch = readerCanvas.getHeight();
                    // При перевороте ровно на 180° размеры экрана не меняются — перепагинация не нужна!
                    if (cw <= 0 || ch <= 0 || (lastPaginatedWidth <= 0 && lastPaginatedHeight <= 0)
                            || cw != lastPaginatedWidth || ch != lastPaginatedHeight) {
                        repaginateCurrentChapter();
                    }
                    EpdController.requestFullRefresh(ReaderActivity.this, readerCanvas);
                }
            };
            readerCanvas.post(pendingConfigRepagRunnable);
        }
    }

    private void updateMenuControls() {
        if (chapters != null && currentChapterIndex < chapters.size()) {
            String title = getActiveChapterTitle();
            if (title == null || title.trim().isEmpty()) {
                Chapter ch = chapters.get(currentChapterIndex);
                title = ch.getTitle();
            }
            if (title == null || title.trim().isEmpty()) {
                title = "Глава " + (currentChapterIndex + 1);
            }
            if (readerChapterTitleView != null) {
                readerChapterTitleView.setText(title);
            }
        }

        recalculateTotalBookPages();

        if (readerPageSeekbar != null) {
            readerPageSeekbar.setMax(Math.max(0, totalBookPages - 1));
            readerPageSeekbar.setProgress(Math.max(0, Math.min(globalPageIndex - 1, totalBookPages - 1)));
        }

        updatePageCounterText();
    }

    private void updatePageCounterText() {
        if (readerPageCounter != null) {
            recalculateTotalBookPages();
            double percent = calculateCurrentGlobalPercent();
            readerPageCounter.setText(String.format(Locale.getDefault(), "%d/%d (%.0f%%)", globalPageIndex, totalBookPages, percent));
        }
    }

    private void calculateTocPageNumbers(List<EpubParser.TocNode> nodes) {
        if (nodes == null || chapters == null) return;
        for (EpubParser.TocNode node : nodes) {
            int sIdx = node.spineIndex;
            if (sIdx >= 0 && sIdx < chapters.size()) {
                int preceding = 0;
                for (int i = 0; i < sIdx; i++) {
                    preceding += (chapterPageCounts != null && i < chapterPageCounts.length) ? chapterPageCounts[i] : 1;
                }
                int chPages = Math.max(1, (chapterPageCounts != null && sIdx < chapterPageCounts.length) ? chapterPageCounts[sIdx] : 1);
                long chLen = (chapterLengths != null && sIdx < chapterLengths.length) ? chapterLengths[sIdx] : 10000;
                String cachedRaw = chapterTextMemoryCache.get(sIdx);
                long approxRawLen = (cachedRaw != null && !cachedRaw.isEmpty())
                        ? cachedRaw.length()
                        : Math.max(chLen, (long) (chLen * 1.12));
                int pInCh = 0;
                List<TextPaginator.Page> memPages = chapterPagesMemoryCache.get(sIdx);
                if (memPages != null && !memPages.isEmpty()) {
                    if (node.charOffset > 0) {
                        for (int pi = 0; pi < memPages.size(); pi++) {
                            TextPaginator.Page pg = memPages.get(pi);
                            boolean inPg = (pi == memPages.size() - 1)
                                    ? (node.charOffset >= pg.startCharOffset && node.charOffset <= pg.endCharOffset)
                                    : (node.charOffset >= pg.startCharOffset && node.charOffset < pg.endCharOffset);
                            if (inPg) {
                                pInCh = pi;
                                break;
                            }
                            if (node.charOffset >= pg.endCharOffset) {
                                pInCh = pi;
                            }
                        }
                    }
                } else if (node.charOffset > 0 && approxRawLen > 0) {
                    double frac = Math.max(0.0, Math.min(1.0, (double) node.charOffset / (double) Math.max(approxRawLen, node.charOffset)));
                    pInCh = Math.max(0, Math.min(chPages - 1, (int) Math.round(frac * Math.max(0, chPages - 1))));
                }
                node.pageNumber = preceding + pInCh + 1;
            }
            if (node.children != null && !node.children.isEmpty()) {
                calculateTocPageNumbers(node.children);
            }
        }
    }

    private void flattenVisibleNodes(List<EpubParser.TocNode> source, List<EpubParser.TocNode> outList) {
        if (source == null) return;
        for (EpubParser.TocNode node : source) {
            outList.add(node);
            if (node.isExpanded && node.children != null && !node.children.isEmpty()) {
                flattenVisibleNodes(node.children, outList);
            }
        }
    }

    private void showTableOfContentsDialog() {
        showTableOfContentsDialog(false);
    }

    private void showTableOfContentsDialog(final boolean afterAsyncLoad) {
        try {
            if (isFinishing() || isActivityDestroyedCompat()) return;
            if (chapters == null || chapters.isEmpty()) {
                EinkNotice.show(this, "Оглавление", "Оглавление недоступно для этой книги.");
                return;
            }
            if (!afterAsyncLoad && (cachedTocTree == null || cachedTocTree.isEmpty()) && cacheManager != null && bookUuid != null) {
                submitExecutorTask(prepaginationExecutor, new Runnable() {
                    @Override
                    public void run() {
                        List<EpubParser.TocNode> loaded = null;
                        try {
                            loaded = cacheManager.loadTocTree(bookUuid);
                        } catch (Throwable ignored) {}
                        if (loaded != null && !loaded.isEmpty()) {
                            cachedTocTree = loaded;
                        }
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (isFinishing() || isActivityDestroyedCompat()) return;
                                showTableOfContentsDialog(true);
                            }
                        });
                    }
                });
                return;
            }

        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);

        final float density = getResources().getDisplayMetrics().density;
        DisplayMetrics dm = getResources().getDisplayMetrics();

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (12 * density);
        root.setPadding(pad, pad, pad, pad);

        TextView titleView = new TextView(this);
        titleView.setText("Содержание, закладки и цитаты");
        titleView.setTextSize(15);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(0, 0, 0, (int) (3 * density));
        root.addView(titleView);

        TextView tocHintView = new TextView(this);
        tocHintView.setText("Папки: тап — раскрыть, удержание — перейти");
        tocHintView.setTextSize(12f);
        tocHintView.setTextColor(Color.BLACK);
        tocHintView.getPaint().setFakeBoldText(true);
        tocHintView.setGravity(Gravity.CENTER);
        tocHintView.setPadding(0, 0, 0, (int) (6 * density));
        root.addView(tocHintView);

        // Сегментированные вкладки: [ Оглавление ] | [ Закладки ] | [ Цитаты ]
        LinearLayout tabsLayout = new LinearLayout(this);
        tabsLayout.setOrientation(LinearLayout.HORIZONTAL);
        tabsLayout.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (36 * density)));
        tabsLayout.setGravity(Gravity.CENTER);

        List<EpubParser.TocNode> rawTree = cachedTocTree;
        if (rawTree == null || rawTree.isEmpty()) {
            rawTree = new ArrayList<>();
            for (int i = 0; i < chapters.size(); i++) {
                Chapter ch = chapters.get(i);
                EpubParser.TocNode node = new EpubParser.TocNode("ch_" + i, ch.getTitle(), "", 0);
                node.spineIndex = i;
                node.charOffset = 0;
                rawTree.add(node);
            }
        }
        if (chapterLengths == null || chapterLengths.length != chapters.size()) {
            calculateChapterLengths();
        }
        calculateTocPageNumbers(rawTree);

        final List<EpubParser.TocNode> tocTree = rawTree;
        int curCharOffForToc = (currentPages != null && currentPageIndex >= 0 && currentPageIndex < currentPages.size())
                ? Math.max(0, currentPages.get(currentPageIndex).startCharOffset) : 0;
        final EpubParser.TocNode activeTocNode = findActiveTocNode(tocTree, currentChapterIndex, curCharOffForToc);
        if (activeTocNode != null) {
            expandAncestorsOfNode(tocTree, activeTocNode);
        }
        final List<EpubParser.TocNode> visibleTocNodes = new ArrayList<>();
        flattenVisibleNodes(tocTree, visibleTocNodes);
        int foundActivePos = -1;
        for (int ti = 0; ti < visibleTocNodes.size(); ti++) {
            if (visibleTocNodes.get(ti) == activeTocNode) {
                foundActivePos = ti;
                break;
            }
            if (foundActivePos < 0 && visibleTocNodes.get(ti).spineIndex == currentChapterIndex) {
                foundActivePos = ti;
            }
        }
        final int initialActiveTocPos = foundActivePos;

        final Button btnTabChapters = new Button(this);
        btnTabChapters.setText("Оглавление (" + visibleTocNodes.size() + ")");
        btnTabChapters.setTextSize(12f);
        btnTabChapters.setSingleLine(true);
        btnTabChapters.setEllipsize(TextUtils.TruncateAt.END);
        btnTabChapters.setTypeface(null, Typeface.BOLD);
        btnTabChapters.setBackgroundResource(R.drawable.tab_eink_active);
        btnTabChapters.setTextColor(Color.WHITE);
        LinearLayout.LayoutParams tabLp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        tabLp1.setMargins(0, 0, (int) (2 * density), 0);
        btnTabChapters.setLayoutParams(tabLp1);

        final Button btnTabBookmarks = new Button(this);
        List<DatabaseHelper.Bookmark> initialBookmarks = dbHelper.getBookmarks(bookUuid);
        btnTabBookmarks.setText("Закладки (" + initialBookmarks.size() + ")");
        btnTabBookmarks.setTextSize(12f);
        btnTabBookmarks.setSingleLine(true);
        btnTabBookmarks.setEllipsize(TextUtils.TruncateAt.END);
        btnTabBookmarks.setTypeface(null, Typeface.BOLD);
        btnTabBookmarks.setBackgroundResource(R.drawable.tab_eink_inactive);
        btnTabBookmarks.setTextColor(Color.BLACK);
        LinearLayout.LayoutParams tabLp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        tabLp2.setMargins((int) (2 * density), 0, (int) (2 * density), 0);
        btnTabBookmarks.setLayoutParams(tabLp2);

        final Button btnTabQuotes = new Button(this);
        List<Quote> initialQuotes = dbHelper.getQuotesForBook(bookUuid);
        btnTabQuotes.setText("Цитаты (" + initialQuotes.size() + ")");
        btnTabQuotes.setTextSize(12f);
        btnTabQuotes.setSingleLine(true);
        btnTabQuotes.setEllipsize(TextUtils.TruncateAt.END);
        btnTabQuotes.setTypeface(null, Typeface.BOLD);
        btnTabQuotes.setBackgroundResource(R.drawable.tab_eink_inactive);
        btnTabQuotes.setTextColor(Color.BLACK);
        LinearLayout.LayoutParams tabLp3 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        tabLp3.setMargins((int) (2 * density), 0, 0, 0);
        btnTabQuotes.setLayoutParams(tabLp3);

        tabsLayout.addView(btnTabChapters);
        tabsLayout.addView(btnTabBookmarks);
        tabsLayout.addView(btnTabQuotes);
        root.addView(tabsLayout);

        View divider = new View(this);
        divider.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density));
        divLp.setMargins(0, (int) (6 * density), 0, (int) (6 * density));
        root.addView(divider, divLp);

        // Контейнер 1: Оглавление (Древовидное оглавление NeoReader)
        final EinkListView listChaptersView = new EinkListView(this);
        listChaptersView.setDivider(new ColorDrawable(Color.BLACK));
        listChaptersView.setDividerHeight((int) Math.max(1, density));
        EpdController.configureEinkListView(this, listChaptersView);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        listChaptersView.setLayoutParams(listLp);

        final BaseAdapter tocAdapter = new BaseAdapter() {
            @Override
            public int getCount() { return visibleTocNodes.size(); }
            @Override
            public Object getItem(int pos) { return visibleTocNodes.get(pos); }
            @Override
            public long getItemId(int pos) { return pos; }
            @Override
            public View getView(final int pos, View convertView, ViewGroup parent) {
                LinearLayout rowLayout;
                if (convertView instanceof LinearLayout) {
                    rowLayout = (LinearLayout) convertView;
                } else {
                    rowLayout = new LinearLayout(ReaderActivity.this);
                    rowLayout.setOrientation(LinearLayout.HORIZONTAL);
                    rowLayout.setGravity(Gravity.CENTER_VERTICAL);
                    int pV = (int) (8 * density);
                    int pH = (int) (6 * density);
                    rowLayout.setPadding(pH, pV, pH, pV);

                    TextView tvArrow = new TextView(ReaderActivity.this);
                    tvArrow.setTag("arrow");
                    tvArrow.setTextSize(15);
                    tvArrow.setTypeface(null, Typeface.BOLD);
                    tvArrow.setGravity(Gravity.CENTER);
                    tvArrow.setTextColor(Color.BLACK);
                    tvArrow.setClickable(false);
                    tvArrow.setFocusable(false);
                    LinearLayout.LayoutParams lpArr = new LinearLayout.LayoutParams((int) (32 * density), ViewGroup.LayoutParams.WRAP_CONTENT);
                    rowLayout.addView(tvArrow, lpArr);

                    TextView tvTitle = new TextView(ReaderActivity.this);
                    tvTitle.setTag("title");
                    tvTitle.setTextSize(14);
                    tvTitle.setTextColor(Color.BLACK);
                    tvTitle.setEllipsize(TextUtils.TruncateAt.END);
                    tvTitle.setMaxLines(2);
                    LinearLayout.LayoutParams lpTit = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
                    rowLayout.addView(tvTitle, lpTit);

                    TextView tvPage = new TextView(ReaderActivity.this);
                    tvPage.setTag("page");
                    tvPage.setTextSize(13);
                    tvPage.setTypeface(null, Typeface.BOLD);
                    tvPage.setTextColor(Color.BLACK);
                    tvPage.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
                    LinearLayout.LayoutParams lpPg = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lpPg.setMargins((int) (6 * density), 0, (int) (4 * density), 0);
                    rowLayout.addView(tvPage, lpPg);
                }

                final EpubParser.TocNode node = visibleTocNodes.get(pos);
                TextView tvArrow = (TextView) rowLayout.findViewWithTag("arrow");
                TextView tvTitle = (TextView) rowLayout.findViewWithTag("title");
                TextView tvPage = (TextView) rowLayout.findViewWithTag("page");

                // Отступ по уровню вложенности (level 0, 1, 2...)
                int indentLeft = (int) ((node.level * 16 + 4) * density);
                rowLayout.setPadding(indentLeft, (int) (9 * density), (int) (6 * density), (int) (9 * density));

                tvArrow.setOnClickListener(null);
                if (node.hasChildren && node.children != null && !node.children.isEmpty()) {
                    tvArrow.setText(node.isExpanded ? "▼" : "▶");
                    tvArrow.setVisibility(View.VISIBLE);
                } else {
                    tvArrow.setText(node.level > 0 ? "•" : " ");
                    tvArrow.setVisibility(View.VISIBLE);
                }

                String title = (node.title != null && !node.title.isEmpty()) ? node.title : ("Глава " + (node.spineIndex + 1));
                boolean isCurrentToc = (activeTocNode != null)
                        ? (node == activeTocNode)
                        : (node.spineIndex == currentChapterIndex);
                if (isCurrentToc) {
                    rowLayout.setBackgroundColor(Color.BLACK);
                    tvTitle.setText(title + " (читается)");
                    tvTitle.setTypeface(null, Typeface.BOLD);
                    tvTitle.getPaint().setFakeBoldText(false);
                    tvTitle.setTextColor(Color.WHITE);
                    tvArrow.setTextColor(Color.WHITE);
                    tvPage.setTextColor(Color.WHITE);
                } else {
                    rowLayout.setBackgroundColor(Color.TRANSPARENT);
                    tvTitle.setText(title);
                    tvTitle.setTypeface(null, Typeface.NORMAL);
                    tvTitle.getPaint().setFakeBoldText(true);
                    tvTitle.setTextColor(Color.BLACK);
                    tvArrow.setTextColor(Color.BLACK);
                    tvPage.setTextColor(Color.BLACK);
                }

                tvPage.setText(String.valueOf(node.pageNumber));

                return rowLayout;
            }
        };
        listChaptersView.setAdapter(tocAdapter);

        listChaptersView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < visibleTocNodes.size()) {
                    EpubParser.TocNode clicked = visibleTocNodes.get(position);
                    // Короткое нажатие по папке со вложенными главами — раскрывает/сворачивает ветку без потери прокрутки
                    if (clicked.hasChildren && clicked.children != null && !clicked.children.isEmpty()) {
                        int firstVis = listChaptersView.getFirstVisiblePosition();
                        View firstChild = listChaptersView.getChildAt(0);
                        int topOffset = (firstChild != null) ? firstChild.getTop() : 0;
                        clicked.isExpanded = !clicked.isExpanded;
                        visibleTocNodes.clear();
                        flattenVisibleNodes(tocTree, visibleTocNodes);
                        btnTabChapters.setText("Оглавление (" + visibleTocNodes.size() + ")");
                        tocAdapter.notifyDataSetChanged();
                        listChaptersView.setSelectionFromTop(firstVis, topOffset);
                        EpdController.requestFullRefresh(ReaderActivity.this, root);
                        return;
                    }
                    dialog.dismiss();
                    hideMenuOverlay();
                    openTocNode(clicked);
                }
            }
        });
        listChaptersView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < visibleTocNodes.size()) {
                    EpubParser.TocNode clicked = visibleTocNodes.get(position);
                    dialog.dismiss();
                    hideMenuOverlay();
                    openTocNode(clicked);
                    return true;
                }
                return false;
            }
        });
        root.addView(listChaptersView);

        // Контейнер 2: Закладки
        final LinearLayout bookmarksContainer = new LinearLayout(this);
        bookmarksContainer.setOrientation(LinearLayout.VERTICAL);
        bookmarksContainer.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        bookmarksContainer.setVisibility(View.GONE);

        Button btnAddBookmark = new Button(this);
        btnAddBookmark.setText("+ Добавить текущую страницу в закладки");
        btnAddBookmark.setTextSize(13);
        btnAddBookmark.setTypeface(null, Typeface.BOLD);
        btnAddBookmark.setTextColor(Color.BLACK);
        btnAddBookmark.setBackgroundResource(R.drawable.btn_eink_primary);
        btnAddBookmark.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (38 * density)));
        bookmarksContainer.addView(btnAddBookmark);

        final EinkListView listBookmarksView = new EinkListView(this);
        listBookmarksView.setDivider(new ColorDrawable(Color.BLACK));
        listBookmarksView.setDividerHeight((int) Math.max(1, density));
        EpdController.configureEinkListView(this, listBookmarksView);
        LinearLayout.LayoutParams bmListLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        bmListLp.setMargins(0, (int) (6 * density), 0, 0);
        listBookmarksView.setLayoutParams(bmListLp);
        bookmarksContainer.addView(listBookmarksView);

        final TextView emptyBookmarksView = new TextView(this);
        emptyBookmarksView.setText("Закладок пока нет.\nНажмите кнопку выше, чтобы сохранить место чтения.");
        emptyBookmarksView.setTextSize(14.5f);
        emptyBookmarksView.setTypeface(null, Typeface.BOLD);
        emptyBookmarksView.setTextColor(Color.BLACK);
        emptyBookmarksView.setLineSpacing(2f, 1.2f);
        emptyBookmarksView.setGravity(Gravity.CENTER);
        emptyBookmarksView.setPadding((int) (12 * density), (int) (32 * density), (int) (12 * density), (int) (32 * density));
        bookmarksContainer.addView(emptyBookmarksView);

        root.addView(bookmarksContainer);

        // Адаптер закладок
        final List<DatabaseHelper.Bookmark> bookmarksList = new ArrayList<>(initialBookmarks);
        final BaseAdapter bookmarksAdapter = new BaseAdapter() {
            private final SimpleDateFormat sdf = new SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault());
            @Override
            public int getCount() { return bookmarksList.size(); }
            @Override
            public Object getItem(int pos) { return bookmarksList.get(pos); }
            @Override
            public long getItemId(int pos) { return bookmarksList.get(pos).id; }
            @Override
            public View getView(final int pos, View convertView, ViewGroup parent) {
                LinearLayout itemLayout;
                if (convertView instanceof LinearLayout) {
                    itemLayout = (LinearLayout) convertView;
                } else {
                    itemLayout = new LinearLayout(ReaderActivity.this);
                    itemLayout.setOrientation(LinearLayout.HORIZONTAL);
                    itemLayout.setGravity(Gravity.CENTER_VERTICAL);
                    int pV = (int) (9 * density);
                    int pH = (int) (4 * density);
                    itemLayout.setPadding(pH, pV, pH, pV);

                    LinearLayout textCol = new LinearLayout(ReaderActivity.this);
                    textCol.setOrientation(LinearLayout.VERTICAL);
                    textCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

                    TextView tvTitle = new TextView(ReaderActivity.this);
                    tvTitle.setTag("title");
                    tvTitle.setTextSize(14);
                    tvTitle.setTypeface(null, Typeface.BOLD);
                    tvTitle.setTextColor(Color.BLACK);
                    textCol.addView(tvTitle);

                    TextView tvSnippet = new TextView(ReaderActivity.this);
                    tvSnippet.setTag("snippet");
                    tvSnippet.setTextSize(13);
                    tvSnippet.setTextColor(Color.BLACK);
                    tvSnippet.getPaint().setFakeBoldText(true);
                    tvSnippet.setMaxLines(2);
                    tvSnippet.setEllipsize(TextUtils.TruncateAt.END);
                    textCol.addView(tvSnippet);

                    TextView tvDate = new TextView(ReaderActivity.this);
                    tvDate.setTag("date");
                    tvDate.setTextSize(12);
                    tvDate.setTextColor(Color.BLACK);
                    tvDate.getPaint().setFakeBoldText(true);
                    textCol.addView(tvDate);

                    itemLayout.addView(textCol);

                    Button btnDel = new Button(ReaderActivity.this);
                    btnDel.setTag("delete");
                    btnDel.setFocusable(false);
                    btnDel.setFocusableInTouchMode(false);
                    btnDel.setText("X");
                    btnDel.setTextSize(13);
                    btnDel.setTypeface(null, Typeface.BOLD);
                    btnDel.setTextColor(Color.BLACK);
                    btnDel.setBackgroundResource(R.drawable.btn_eink);
                    LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams((int) (32 * density), (int) (32 * density));
                    delLp.setMargins((int) (6 * density), 0, 0, 0);
                    btnDel.setLayoutParams(delLp);
                    itemLayout.addView(btnDel);
                }

                final DatabaseHelper.Bookmark bm = bookmarksList.get(pos);
                TextView tvTitle = (TextView) itemLayout.findViewWithTag("title");
                TextView tvSnippet = (TextView) itemLayout.findViewWithTag("snippet");
                TextView tvDate = (TextView) itemLayout.findViewWithTag("date");
                Button btnDel = (Button) itemLayout.findViewWithTag("delete");

                tvTitle.setText(bm.title != null ? bm.title : ("Глава " + (bm.chapterIndex + 1) + ", стр. " + (bm.pageIndex + 1)));
                tvSnippet.setText(bm.snippet != null ? bm.snippet : "");
                tvDate.setText(sdf.format(new Date(bm.timestamp)));

                btnDel.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        dbHelper.deleteBookmark(bm.id);
                        bookmarksList.remove(bm);
                        notifyDataSetChanged();
                        btnTabBookmarks.setText("Закладки (" + bookmarksList.size() + ")");
                        if (bookmarksList.isEmpty()) {
                            listBookmarksView.setVisibility(View.GONE);
                            emptyBookmarksView.setVisibility(View.VISIBLE);
                        }
                        EpdController.requestFullRefresh(ReaderActivity.this, root);
                        EinkNotice.show(ReaderActivity.this, "Закладки", "Закладка удалена.");
                    }
                });

                return itemLayout;
            }
        };
        listBookmarksView.setAdapter(bookmarksAdapter);

        final Runnable updateBookmarksVisibility = new Runnable() {
            @Override
            public void run() {
                if (bookmarksList.isEmpty()) {
                    listBookmarksView.setVisibility(View.GONE);
                    emptyBookmarksView.setVisibility(View.VISIBLE);
                } else {
                    listBookmarksView.setVisibility(View.VISIBLE);
                    emptyBookmarksView.setVisibility(View.GONE);
                }
            }
        };
        updateBookmarksVisibility.run();

        listBookmarksView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                DatabaseHelper.Bookmark bm = bookmarksList.get(position);
                dialog.dismiss();
                hideMenuOverlay();
                isInitialLoading = false;
                userHasInteracted = true;
                loadChapter(bm.chapterIndex, bm.pageIndex);
            }
        });

        // Добавление закладки
        btnAddBookmark.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String chTitle = "Глава " + (currentChapterIndex + 1);
                if (chapters != null && currentChapterIndex < chapters.size()) {
                    String t = chapters.get(currentChapterIndex).getTitle();
                    if (t != null && !t.trim().isEmpty()) {
                        chTitle = t;
                    }
                }
                String title = chTitle + ", стр. " + (currentPageIndex + 1);
                String snippet = "";
                if (currentPages != null && currentPageIndex < currentPages.size()) {
                    TextPaginator.Page page = currentPages.get(currentPageIndex);
                    if (page.lines != null && !page.lines.isEmpty()) {
                        StringBuilder sb = new StringBuilder();
                        for (TextPaginator.Line line : page.lines) {
                            if (line != null && line.text != null) sb.append(line.text).append(" ");
                            if (sb.length() > 90) break;
                        }
                        snippet = sb.toString().trim();
                        if (snippet.length() > 90) {
                            snippet = snippet.substring(0, 90) + "...";
                        }
                    }
                }
                long newId = dbHelper.addBookmark(bookUuid, currentChapterIndex, currentPageIndex, title, snippet);
                DatabaseHelper.Bookmark newBm = new DatabaseHelper.Bookmark();
                newBm.id = newId;
                newBm.bookUuid = bookUuid;
                newBm.chapterIndex = currentChapterIndex;
                newBm.pageIndex = currentPageIndex;
                newBm.title = title;
                newBm.snippet = snippet;
                newBm.timestamp = System.currentTimeMillis();

                bookmarksList.add(0, newBm);
                bookmarksAdapter.notifyDataSetChanged();
                btnTabBookmarks.setText("Закладки (" + bookmarksList.size() + ")");
                updateBookmarksVisibility.run();
                EpdController.requestFullRefresh(ReaderActivity.this, root);
                EinkNotice.show(ReaderActivity.this, "Закладки", "Закладка сохранена:\n" + title);
            }
        });

        // Контейнер 3: Цитаты и заметки
        final LinearLayout quotesContainer = new LinearLayout(this);
        quotesContainer.setOrientation(LinearLayout.VERTICAL);
        quotesContainer.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        quotesContainer.setVisibility(View.GONE);

        final List<Quote> quotesList = new ArrayList<>(initialQuotes);

        Button btnExportQuotes = new Button(this);
        btnExportQuotes.setText("Экспорт цитат в файл (.md)");
        btnExportQuotes.setTextSize(13);
        btnExportQuotes.setTypeface(null, Typeface.BOLD);
        btnExportQuotes.setTextColor(Color.BLACK);
        btnExportQuotes.setBackgroundResource(R.drawable.btn_eink_primary);
        btnExportQuotes.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (38 * density)));
        btnExportQuotes.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exportBookQuotesToFile(quotesList);
            }
        });
        quotesContainer.addView(btnExportQuotes);

        final EinkListView listQuotesView = new EinkListView(this);
        listQuotesView.setDivider(new ColorDrawable(Color.BLACK));
        listQuotesView.setDividerHeight((int) Math.max(1, density));
        EpdController.configureEinkListView(this, listQuotesView);
        LinearLayout.LayoutParams qListLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        qListLp.setMargins(0, (int) (6 * density), 0, 0);
        listQuotesView.setLayoutParams(qListLp);
        quotesContainer.addView(listQuotesView);

        final TextView emptyQuotesView = new TextView(this);
        emptyQuotesView.setText("Цитат пока нет.\nУдерживайте палец на слове на странице, чтобы выделить фрагмент и сохранить цитату.");
        emptyQuotesView.setTextSize(14.5f);
        emptyQuotesView.setTypeface(null, Typeface.BOLD);
        emptyQuotesView.setTextColor(Color.BLACK);
        emptyQuotesView.setLineSpacing(2f, 1.2f);
        emptyQuotesView.setGravity(Gravity.CENTER);
        emptyQuotesView.setPadding((int) (12 * density), (int) (32 * density), (int) (12 * density), (int) (32 * density));
        quotesContainer.addView(emptyQuotesView);

        root.addView(quotesContainer);

        final Runnable updateQuotesVisibility = new Runnable() {
            @Override
            public void run() {
                if (quotesList.isEmpty()) {
                    listQuotesView.setVisibility(View.GONE);
                    emptyQuotesView.setVisibility(View.VISIBLE);
                } else {
                    listQuotesView.setVisibility(View.VISIBLE);
                    emptyQuotesView.setVisibility(View.GONE);
                }
            }
        };
        updateQuotesVisibility.run();

        final BaseAdapter quotesAdapter = new BaseAdapter() {
            private final SimpleDateFormat qSdf = new SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault());
            @Override
            public int getCount() { return quotesList.size(); }
            @Override
            public Object getItem(int pos) { return quotesList.get(pos); }
            @Override
            public long getItemId(int pos) { return quotesList.get(pos).id; }
            @Override
            public View getView(final int pos, View convertView, ViewGroup parent) {
                LinearLayout rowLayout;
                if (convertView instanceof LinearLayout) {
                    rowLayout = (LinearLayout) convertView;
                } else {
                    rowLayout = new LinearLayout(ReaderActivity.this);
                    rowLayout.setOrientation(LinearLayout.HORIZONTAL);
                    rowLayout.setGravity(Gravity.CENTER_VERTICAL);
                    rowLayout.setPadding((int) (4 * density), (int) (9 * density), (int) (4 * density), (int) (9 * density));

                    LinearLayout col = new LinearLayout(ReaderActivity.this);
                    col.setOrientation(LinearLayout.VERTICAL);
                    col.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

                    TextView tvMeta = new TextView(ReaderActivity.this);
                    tvMeta.setTag("qmeta");
                    tvMeta.setTextSize(12.5f);
                    tvMeta.setTypeface(null, Typeface.BOLD);
                    tvMeta.setTextColor(Color.BLACK);
                    col.addView(tvMeta);

                    TextView tvText = new TextView(ReaderActivity.this);
                    tvText.setTag("qtext");
                    tvText.setTextSize(14f);
                    tvText.setTextColor(Color.BLACK);
                    tvText.getPaint().setFakeBoldText(true);
                    tvText.setMaxLines(3);
                    tvText.setEllipsize(TextUtils.TruncateAt.END);
                    col.addView(tvText);

                    TextView tvNote = new TextView(ReaderActivity.this);
                    tvNote.setTag("qnote");
                    tvNote.setTextSize(13f);
                    tvNote.setTypeface(null, Typeface.BOLD_ITALIC);
                    tvNote.setTextColor(Color.BLACK);
                    tvNote.setMaxLines(2);
                    tvNote.setEllipsize(TextUtils.TruncateAt.END);
                    col.addView(tvNote);

                    rowLayout.addView(col);

                    Button btnDelQ = new Button(ReaderActivity.this);
                    btnDelQ.setTag("qdel");
                    btnDelQ.setFocusable(false);
                    btnDelQ.setFocusableInTouchMode(false);
                    btnDelQ.setText("X");
                    btnDelQ.setTextSize(13);
                    btnDelQ.setTypeface(null, Typeface.BOLD);
                    btnDelQ.setTextColor(Color.BLACK);
                    btnDelQ.setBackgroundResource(R.drawable.btn_eink);
                    LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams((int) (32 * density), (int) (32 * density));
                    delLp.setMargins((int) (6 * density), 0, 0, 0);
                    btnDelQ.setLayoutParams(delLp);
                    rowLayout.addView(btnDelQ);
                }

                final Quote q = quotesList.get(pos);
                TextView tvMeta = (TextView) rowLayout.findViewWithTag("qmeta");
                TextView tvText = (TextView) rowLayout.findViewWithTag("qtext");
                TextView tvNote = (TextView) rowLayout.findViewWithTag("qnote");
                Button btnDelQ = (Button) rowLayout.findViewWithTag("qdel");

                tvMeta.setText("Гл. " + (q.chapterIndex + 1) + " • " + qSdf.format(new Date(q.createdAt > 0 ? q.createdAt : System.currentTimeMillis())));
                tvText.setText("«" + (q.text != null ? q.text : "") + "»");
                if (q.note != null && !q.note.trim().isEmpty()) {
                    tvNote.setVisibility(View.VISIBLE);
                    tvNote.setText("Заметка: " + q.note.trim());
                } else {
                    tvNote.setVisibility(View.GONE);
                }

                btnDelQ.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        dbHelper.deleteQuote(q.id);
                        if (!isLocalOnlyBook && q.quoteUuid != null && !q.quoteUuid.isEmpty()) {
                            apiClient.deleteBookQuote(q.quoteUuid, null);
                        }
                        quotesList.remove(q);
                        notifyDataSetChanged();
                        btnTabQuotes.setText("Цитаты (" + quotesList.size() + ")");
                        updateQuotesVisibility.run();
                        invalidateChapterQuotesCache();
                        refreshCanvasChapterQuotes(true);
                        EpdController.requestFullRefresh(ReaderActivity.this, root);
                    }
                });
                return rowLayout;
            }
        };
        listQuotesView.setAdapter(quotesAdapter);
        final AdapterView.OnItemClickListener quoteJumpAction = new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < quotesList.size()) {
                    final Quote q = quotesList.get(position);
                    dialog.dismiss();
                    hideMenuOverlay();
                    isInitialLoading = false;
                    userHasInteracted = true;
                    if (q.endOffset <= q.startOffset && q.text != null && !q.text.trim().isEmpty()) {
                        submitExecutorTask(paginationExecutor, new Runnable() {
                            @Override
                            public void run() {
                                final int[] loc = resolveQuotePositionInBookSync(q);
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (isFinishing() || isActivityDestroyedCompat()) return;
                                        int targetCh = (loc != null) ? loc[0] : q.chapterIndex;
                                        int targetOff = (loc != null) ? loc[1] : Math.max(0, q.startOffset);
                                        if (targetCh < 0) targetCh = 0;
                                        loadChapterAtCharOffset(targetCh, Math.max(0, targetOff));
                                    }
                                });
                            }
                        });
                    } else {
                        loadChapterAtCharOffset(Math.max(0, q.chapterIndex), Math.max(0, q.startOffset));
                    }
                }
            }
        };
        listQuotesView.setOnItemClickListener(quoteJumpAction);
        listQuotesView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                quoteJumpAction.onItemClick(parent, view, position, id);
                return true;
            }
        });

        // Переключение вкладок Оглавление / Закладки / Цитаты
        btnTabChapters.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                btnTabChapters.setBackgroundResource(R.drawable.tab_eink_active);
                btnTabChapters.setTextColor(Color.WHITE);
                btnTabBookmarks.setBackgroundResource(R.drawable.tab_eink_inactive);
                btnTabBookmarks.setTextColor(Color.BLACK);
                btnTabQuotes.setBackgroundResource(R.drawable.tab_eink_inactive);
                btnTabQuotes.setTextColor(Color.BLACK);
                listChaptersView.setVisibility(View.VISIBLE);
                bookmarksContainer.setVisibility(View.GONE);
                quotesContainer.setVisibility(View.GONE);
                EpdController.requestFullRefresh(ReaderActivity.this, root);
            }
        });

        btnTabBookmarks.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                btnTabBookmarks.setBackgroundResource(R.drawable.tab_eink_active);
                btnTabBookmarks.setTextColor(Color.WHITE);
                btnTabChapters.setBackgroundResource(R.drawable.tab_eink_inactive);
                btnTabChapters.setTextColor(Color.BLACK);
                btnTabQuotes.setBackgroundResource(R.drawable.tab_eink_inactive);
                btnTabQuotes.setTextColor(Color.BLACK);
                listChaptersView.setVisibility(View.GONE);
                bookmarksContainer.setVisibility(View.VISIBLE);
                quotesContainer.setVisibility(View.GONE);
                EpdController.requestFullRefresh(ReaderActivity.this, root);
            }
        });

        btnTabQuotes.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                btnTabQuotes.setBackgroundResource(R.drawable.tab_eink_active);
                btnTabQuotes.setTextColor(Color.WHITE);
                btnTabChapters.setBackgroundResource(R.drawable.tab_eink_inactive);
                btnTabChapters.setTextColor(Color.BLACK);
                btnTabBookmarks.setBackgroundResource(R.drawable.tab_eink_inactive);
                btnTabBookmarks.setTextColor(Color.BLACK);
                listChaptersView.setVisibility(View.GONE);
                bookmarksContainer.setVisibility(View.GONE);
                quotesContainer.setVisibility(View.VISIBLE);
                EpdController.requestFullRefresh(ReaderActivity.this, root);
            }
        });

        Button btnClose = new Button(this);
        btnClose.setText("Закрыть");
        btnClose.setTextSize(12);
        btnClose.setTypeface(null, Typeface.BOLD);
        btnClose.setTextColor(Color.BLACK);
        btnClose.setBackgroundResource(R.drawable.btn_eink);
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (36 * density));
        closeLp.setMargins(0, (int) (6 * density), 0, 0);
        btnClose.setLayoutParams(closeLp);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        root.addView(btnClose);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final int targetW = Math.min((int) (dm.widthPixels * 0.92), (int) (680 * density));
        final int targetH = (int) (dm.heightPixels * 0.88);

        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (HardwareKeyHandler.isPageKey(keyCode, event)) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        EinkListView activeList = (listChaptersView.getVisibility() == View.VISIBLE)
                                ? listChaptersView
                                : (quotesContainer.getVisibility() == View.VISIBLE ? listQuotesView : listBookmarksView);
                        if (activeList != null && activeList.getVisibility() == View.VISIBLE && activeList.getCount() > 0) {
                            if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == 93 || keyCode == 167 || keyCode == 261) {
                                activeList.pageScrollEink(true);
                            } else {
                                activeList.pageScrollEink(false);
                            }
                            EpdController.requestFullRefresh(ReaderActivity.this, root);
                        }
                    }
                    return true;
                }
                return false;
            }
        });

        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                if (dialog.getWindow() != null) {
                    dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.WHITE));
                    dialog.getWindow().setLayout(targetW, targetH);
                }
                if (initialActiveTocPos >= 0 && initialActiveTocPos < visibleTocNodes.size()) {
                    listChaptersView.post(new Runnable() {
                        @Override
                        public void run() {
                            if (initialActiveTocPos >= 0 && initialActiveTocPos < visibleTocNodes.size()) {
                                listChaptersView.setSelectionFromTop(initialActiveTocPos, Math.round(72 * density));
                            }
                        }
                    });
                }
                EpdController.requestFullRefresh(ReaderActivity.this, root);
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialogs.remove(dialog);
                forceEpdRefresh();
            }
        });
        registerActiveDialog(dialog);
        dialog.show();

        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.WHITE));
            dialog.getWindow().setLayout(targetW, targetH);
        }
        forceEpdRefresh();
        } catch (Throwable t) {
            Log.e(TAG, "Error displaying TOC dialog", t);
            EinkNotice.show(this, "Оглавление", "Ошибка отображения оглавления книги.");
        }
    }

    private void showProgressDialog() {
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);

        float density = getResources().getDisplayMetrics().density;
        DisplayMetrics dm = getResources().getDisplayMetrics();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (16 * density);
        root.setPadding(pad, pad, pad, pad);

        TextView titleView = new TextView(this);
        titleView.setText("Прогресс чтения");
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(0, 0, 0, (int) (8 * density));
        root.addView(titleView);

        View divider = new View(this);
        divider.setBackgroundColor(Color.BLACK);
        root.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density)));

        double percent = calculateCurrentGlobalPercent();
        int totalCh = chapters != null ? chapters.size() : 1;
        int totalP = currentPages != null ? currentPages.size() : 1;
        int remChPages = Math.max(0, totalP - (currentPageIndex + 1));
        int remBkPages = Math.max(0, totalBookPages - globalPageIndex);
        long msPerPage = ReadingStatsCalculator.blendMedianMsPerPage(
                appSettings != null ? appSettings.getMedianMsPerPage() : 0L,
                new ArrayList<>(recentPageDurationsMs));
        int remChMins = ReadingStatsCalculator.estimateRemainingMinutes(remChPages, msPerPage);
        int remBkMins = ReadingStatsCalculator.estimateRemainingMinutes(remBkPages, msPerPage);
        String remChStr = ReadingStatsCalculator.formatChapterRemainingFooter(remChPages, remChMins, remChMins > 0, false);
        String remBkStr = (remBkMins > 0)
                ? ReadingStatsCalculator.formatBookRemainingFooter(remBkPages, remBkMins, false)
                : (remBkPages + " стр.");

        TextView infoView = new TextView(this);
        infoView.setTextSize(14);
        infoView.setTextColor(Color.BLACK);
        infoView.getPaint().setFakeBoldText(true);
        infoView.setLineSpacing(4f, 1.2f);
        infoView.setPadding(0, (int) (12 * density), 0, (int) (12 * density));
        String info = "Книга: " + (bookTitle != null ? bookTitle : "") + "\n\n"
                + String.format(Locale.getDefault(), "Прочитано: %.1f%%\n", percent)
                + "Глава: " + (currentChapterIndex + 1) + " из " + totalCh + "\n"
                + "Страница главы: " + (currentPageIndex + 1) + " из " + totalP + "\n"
                + "До конца главы: " + remChStr + "\n"
                + "До конца книги: " + remBkStr + "\n\n"
                + (isLocalOnlyBook
                    ? "Встроенное офлайн-руководство.\nПозиция чтения сохраняется локально на устройстве."
                    : "Автосинхронизация срабатывает при открытии и закрытии книги.\nКнопка ниже сверяет позицию с облаком в обе стороны.");
        infoView.setText(info);
        root.addView(infoView);

        final Button btnSyncNow = new Button(this);
        btnSyncNow.setText("Синхронизировать");
        btnSyncNow.setTextSize(12);
        btnSyncNow.setTypeface(null, Typeface.BOLD);
        btnSyncNow.setTextColor(Color.BLACK);
        btnSyncNow.setBackgroundResource(R.drawable.btn_eink_primary);
        btnSyncNow.setPadding(0, 0, 0, 0);
        btnSyncNow.setSingleLine(true);
        btnSyncNow.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (42 * density)));
        if (isLocalOnlyBook) {
            btnSyncNow.setVisibility(View.GONE);
        }
        btnSyncNow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                btnSyncNow.setEnabled(false);
                btnSyncNow.setText("Проверка облака...");
                final ReadingProgress localSnapshot = (dbHelper != null && bookUuid != null) ? dbHelper.getProgress(bookUuid) : null;
                final long localTs = (localSnapshot != null) ? localSnapshot.getTimestamp() : 0L;
                final double localPct = calculateCurrentGlobalPercent();
                final int localCh = currentChapterIndex;
                final int localPar = calculateCurrentParagraphIndex();

                apiClient.getReadingProgress(bookUuid, new YandexBooksApiClient.ApiCallback<ReadingProgress>() {
                    @Override
                    public void onSuccess(final ReadingProgress cloud) {
                        submitExecutorTask(paginationExecutor, new Runnable() {
                            @Override
                            public void run() {
                                final int[] resolved = (cloud != null && cloud.getCfi() != null && !cloud.getCfi().isEmpty())
                                        ? resolveCloudCfiTargetSync(cloud.getCfi(), cloud.getChapterIndex(), cloud.getParagraphIndex())
                                        : null;
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (isFinishing()) return;
                                        if (cloud != null) {
                                            int rCh = cloud.getChapterIndex();
                                            int rPar = cloud.getParagraphIndex();
                                            final int resolvedCharOff;
                                            if (resolved != null) {
                                                rCh = resolved[0];
                                                rPar = resolved[1];
                                                resolvedCharOff = resolved[2];
                                            } else {
                                                resolvedCharOff = -1;
                                                if (cloud.getCfi() != null && !cloud.getCfi().isEmpty()) {
                                                    YandexBooksApiClient.CfiPosition cp = YandexBooksApiClient.parseCfiPosition(cloud.getCfi());
                                                    if (cp != null) {
                                                        if (cp.paragraphIndex > 0 || rPar <= 0) rPar = cp.paragraphIndex;
                                                        if (cp.chapterIndex >= 0 || !cp.opfItemId.isEmpty()) rCh = resolveChapterIndexFromCfi(cp);
                                                    }
                                                } else if (hasCoverChapter() && rCh >= 0) {
                                                    rCh = spineIndexToChapterIndex(rCh);
                                                }
                                            }
                                            double cPct = cloud.getPercent();
                                            if (cPct <= 0.05 && rCh > 0) {
                                                cPct = estimatePercentForChapter(rCh);
                                            }
                                            final int finalCloudCh = rCh;
                                            final int finalCloudPar = rPar;
                                            final double finalCloudPct = cPct;
                                            boolean cloudValid = finalCloudPct < 99.0 && (finalCloudPct > 0.1 || finalCloudCh > 0 || finalCloudPar > 0 || resolvedCharOff >= 0);
                                            boolean differs = Math.abs(finalCloudPct - localPct) >= 1.5
                                                    || finalCloudCh != localCh
                                                    || Math.abs(finalCloudPar - localPar) > 2;
                                            boolean cloudFavored = cloud.getTimestamp() > localTs + 5000L
                                                    || (cloud.getTimestamp() >= localTs && (finalCloudPct > localPct + 1.5 || finalCloudCh > localCh))
                                                    || (cloud.getTimestamp() == 0L && (localSnapshot == null || localSnapshot.isSyncedWithServer())
                                                        && (finalCloudPct > localPct + 1.5 || finalCloudCh > localCh));

                                            if (cloudValid && differs && cloudFavored) {
                                                btnSyncNow.setEnabled(true);
                                                btnSyncNow.setText("Синхронизировать");
                                                String prompt = String.format(Locale.getDefault(),
                                                        "В облаке найдена другая позиция:\nГл. %d (%.1f%%)\n\nНа устройстве сейчас:\nГл. %d (%.1f%%)\n\nВыберите действие:",
                                                        Math.max(1, finalCloudCh + 1), finalCloudPct, Math.max(1, localCh + 1), localPct);
                                                EinkNotice.showConfirm(ReaderActivity.this, "Синхронизация с облаком", prompt,
                                                        "Перейти из облака", "Отправить мою",
                                                        new Runnable() {
                                                            @Override
                                                            public void run() {
                                                                com.onyx.yandexbooks.core.util.IoQuietly.dismiss(dialog);
                                                                navigateToResolvedProgress(cloud, finalCloudCh, finalCloudPar, finalCloudPct, resolvedCharOff);
                                                            }
                                                        },
                                                        new Runnable() {
                                                            @Override
                                                            public void run() {
                                                                syncCurrentPositionToCloud(btnSyncNow, localPct, localCh);
                                                            }
                                                        });
                                                return;
                                            }
                                        }

                                        // Локальная позиция актуальна или впереди — отправляем её в облако
                                        syncCurrentPositionToCloud(btnSyncNow, localPct, localCh);
                                    }
                                });
                            }
                        });
                    }

                    @Override
                    public void onError(final String errorMessage) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (isFinishing()) return;
                                saveProgress();
                                SyncOrchestrator.getInstance(ReaderActivity.this).flushOfflineQueue();
                                btnSyncNow.setEnabled(true);
                                btnSyncNow.setText("Повторить синхронизацию");
                                EinkNotice.show(ReaderActivity.this, "Синхронизация (офлайн)",
                                        String.format(Locale.getDefault(), "Нет ответа от сервера (%s).\nПозиция (Гл. %d, %.1f%%) сохранена локально и отправится при появлении сети.",
                                                errorMessage != null ? errorMessage : "сеть недоступна", localCh + 1, localPct));
                            }
                        });
                    }
                });
            }
        });
        root.addView(btnSyncNow);

        Button btnClose = new Button(this);
        btnClose.setText("Закрыть");
        btnClose.setTextSize(12);
        btnClose.setTypeface(null, Typeface.BOLD);
        btnClose.setTextColor(Color.BLACK);
        btnClose.setBackgroundResource(R.drawable.btn_eink);
        btnClose.setPadding(0, 0, 0, 0);
        btnClose.setSingleLine(true);
        LinearLayout.LayoutParams lpClose = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (40 * density));
        lpClose.setMargins(0, (int) (8 * density), 0, 0);
        btnClose.setLayoutParams(lpClose);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        root.addView(btnClose);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final int targetW = Math.min((int) (dm.widthPixels * 0.85), (int) (520 * density));

        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (HardwareKeyHandler.isPageKey(keyCode, event)) {
                    return true;
                }
                return false;
            }
        });

        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                if (dialog.getWindow() != null) {
                    dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.WHITE));
                    dialog.getWindow().setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
                }
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialogs.remove(dialog);
                forceEpdRefresh();
            }
        });

        registerActiveDialog(dialog);
        dialog.show();

        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.WHITE));
            dialog.getWindow().setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        forceEpdRefresh();
    }

    private void syncCurrentPositionToCloud(final Button btnSyncNow, final double fallbackPct, final int fallbackCh) {
        final double pct = calculateCurrentGlobalPercent();
        final int ch = currentChapterIndex;
        final double displayPct = (pct > 0.0 || ch > 0) ? pct : fallbackPct;
        final int displayCh = (ch >= 0) ? ch : fallbackCh;
        final long nowCal = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
        final ReadingProgress progress = buildCurrentProgressSnapshot(displayPct, nowCal);
        attachReadingSessionStats(progress, true);
        lastSavedCloudSignature = "";
        SyncOrchestrator.getInstance(ReaderActivity.this).saveAndSyncProgress(progress, true, null, new YandexBooksApiClient.ApiCallback<Boolean>() {
            @Override
            public void onSuccess(Boolean result) {
                if (dbHelper != null) {
                    String endCfi = YandexBooksApiClient.buildCanonicalCfiEndFromStart(
                            progress.getCfi(), progress.getChapterIndex(), null, progress.getParagraphIndex(), 0);
                    dbHelper.applyRemoteProgressV3(
                            bookUuid, progress.getDocumentUuid(), progress.getCfi(), endCfi,
                            displayPct, nowCal, "LOCAL", true, displayPct >= 99.5);
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing()) return;
                        btnSyncNow.setEnabled(true);
                        btnSyncNow.setText("Синхронизировано");
                        EinkNotice.show(ReaderActivity.this, "Синхронизация",
                                String.format(Locale.getDefault(),
                                        "Позиция (Гл. %d, %.1f%%) синхронизирована с облаком Яндекс Книг.",
                                        displayCh + 1, displayPct));
                    }
                });
            }

            @Override
            public void onError(final String errorMessage) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing()) return;
                        btnSyncNow.setEnabled(true);
                        btnSyncNow.setText("Повторить синхронизацию");
                        EinkNotice.show(ReaderActivity.this, "Синхронизация (очередь)",
                                String.format(Locale.getDefault(),
                                        "Сервер не подтвердил обновление (%s).\nПозиция (Гл. %d, %.1f%%) сохранена локально и поставлена в очередь синхронизации.",
                                        errorMessage != null ? errorMessage : "нет связи", displayCh + 1, displayPct));
                    }
                });
            }
        });
    }

    private void calculateChapterLengths() {
        if (chapters == null || chapters.isEmpty()) {
            chapterLengths = new long[0];
            chapterPageCounts = new int[0];
            chapterPageExact = new boolean[0];
            totalBookLength = 0;
            totalBookPages = 1;
            globalPageIndex = 1;
            return;
        }
        chapterLengths = new long[chapters.size()];
        if (chapterPageCounts == null || chapterPageCounts.length != chapters.size()) {
            chapterPageCounts = new int[chapters.size()];
        }
        if (chapterPageExact == null || chapterPageExact.length != chapters.size()) {
            chapterPageExact = new boolean[chapters.size()];
        }
        totalBookLength = 0;
        for (int i = 0; i < chapters.size(); i++) {
            Chapter ch = chapters.get(i);
            long len = ch.getCharCount();
            if (len <= 0) {
                long fileBytes = cacheManager.getChapterLength(bookUuid, ch.getId());
                if (fileBytes > 0) {
                    len = Math.max(1L, Math.round(fileBytes * 0.52));
                }
            }
            if (len <= 0) {
                len = 10000; // Оценочная длина по умолчанию
            }
            chapterLengths[i] = len;
            totalBookLength += len;
        }

        // Проверяем точный кэш постраничной разбивки для текущих настроек экрана (v1.7.0)
        int[] dims = resolveReaderCanvasDims();
        String sig = buildPrepagSignature(dims[0], dims[1], typographyConfig);
        currentPrepagConfigSig = sig;
        int[] cachedCounts = (cacheManager != null && bookUuid != null)
                ? cacheManager.loadPageCountsCache(bookUuid, sig, chapters.size()) : null;
        if (cachedCounts != null && cachedCounts.length == chapters.size()) {
            for (int i = 0; i < chapters.size(); i++) {
                chapterPageCounts[i] = Math.max(1, cachedCounts[i]);
                chapterPageExact[i] = true;
            }
            updateCalibratedAvgCharsPerPage();
        } else {
            for (int i = 0; i < chapters.size(); i++) {
                chapterPageExact[i] = false;
            }
            // Откладываем фоновый пересчёт всей книги, чтобы он не отбирал CPU/Flash I/O у открытия первой видимой страницы
            scheduleDelayedPrepagination(dims[0], dims[1], sig, 1200L);
        }
        recalculateTotalBookPages();
    }

    private void syncPrepagCacheForRealCanvasDimsIfNeeded() {
        if (readerCanvas == null || chapters == null || chapters.isEmpty() || cacheManager == null || bookUuid == null) {
            return;
        }
        int rw = readerCanvas.getWidth();
        int rh = readerCanvas.getHeight();
        if (rw <= 0 || rh <= 0) return;
        String realSig = buildPrepagSignature(rw, rh, typographyConfig);
        if (realSig.equals(currentPrepagConfigSig)) return;

        currentPrepagConfigSig = realSig;
        int[] cachedCounts = cacheManager.loadPageCountsCache(bookUuid, realSig, chapters.size());
        if (cachedCounts != null && cachedCounts.length == chapters.size()) {
            prepaginationTaskId.incrementAndGet();
            if (pendingPrepagRunnable != null) {
                autoSaveHandler.removeCallbacks(pendingPrepagRunnable);
                pendingPrepagRunnable = null;
            }
            if (chapterPageCounts == null || chapterPageCounts.length != chapters.size()) {
                chapterPageCounts = new int[chapters.size()];
            }
            if (chapterPageExact == null || chapterPageExact.length != chapters.size()) {
                chapterPageExact = new boolean[chapters.size()];
            }
            for (int i = 0; i < chapters.size(); i++) {
                if (i == currentChapterIndex && chapterPageExact[i] && chapterPageCounts[i] > 0) {
                    continue;
                }
                chapterPageCounts[i] = Math.max(1, cachedCounts[i]);
                chapterPageExact[i] = true;
            }
            updateCalibratedAvgCharsPerPage();
            recalculateTotalBookPages();
        } else {
            scheduleDelayedPrepagination(rw, rh, realSig, 1200L);
        }
    }

    private void scheduleDelayedPrepagination(final int screenW, final int screenH, final String sig, long delayMs) {
        prepaginationTaskId.incrementAndGet();
        if (pendingPrepagRunnable != null) {
            autoSaveHandler.removeCallbacks(pendingPrepagRunnable);
            pendingPrepagRunnable = null;
        }
        pendingPrepagRunnable = new Runnable() {
            @Override
            public void run() {
                if (!isFinishing() && sig != null && sig.equals(currentPrepagConfigSig)) {
                    prepaginateBookInBackground(screenW, screenH, sig);
                }
            }
        };
        autoSaveHandler.postDelayed(pendingPrepagRunnable, delayMs);
    }

    private int[] resolveReaderCanvasDims() {
        int w = readerCanvas != null ? readerCanvas.getWidth() : 0;
        int h = readerCanvas != null ? readerCanvas.getHeight() : 0;
        if (w <= 0 || h <= 0) {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            w = dm.widthPixels;
            h = dm.heightPixels;
        }
        return new int[]{Math.max(100, w), Math.max(100, h)};
    }

    private String buildPrepagSignature(int screenW, int screenH, TypographyConfig cfg) {
        if (cfg == null) return screenW + "x" + screenH;
        return screenW + "x" + screenH
                + "|fs=" + cfg.getFontSizeSp()
                + "|ff=" + cfg.getFontFamily()
                + "|ls=" + String.format(Locale.US, "%.2f", cfg.getLineSpacingMultiplier())
                + "|in=" + cfg.getParagraphIndentPx()
                + "|bold=" + (cfg.isBoldText() ? 1 : 0)
                + "|bionic=" + (cfg.isBionicReading() ? 1 : 0)
                + "|hyph=" + (cfg.isHyphenationEnabled() ? 1 : 0)
                + "|align=" + cfg.getTextAlignMode()
                + "|pl=" + cfg.getPaddingLeftPx()
                + "|pr=" + cfg.getPaddingRightPx()
                + "|pt=" + cfg.getPaddingTopPx()
                + "|pb=" + cfg.getPaddingBottomPx()
                + "|fr=" + cfg.getFooterReservedHeightPx()
                + "|epubf=" + (cfg.isUseEpubFonts() ? 1 : 0);
    }

    private void prepaginateBookInBackground(final int screenW, final int screenH, final String sig) {
        if (chapters == null || chapters.isEmpty() || cacheManager == null || bookUuid == null || readerCanvas == null) {
            return;
        }
        final long myTaskId = prepaginationTaskId.incrementAndGet();
        final List<Chapter> chaptersSnap = new ArrayList<>(chapters);
        final TypographyConfig cfgCopy = cloneTypographyConfig(typographyConfig);
        final Paint basePaint = readerCanvas.buildPaintForConfig(cfgCopy);
        final TextPaginator.StyleMeasurer sharedMeasurer = readerCanvas.createStyleMeasurerForConfig(cfgCopy, basePaint);
        final String bookId = bookUuid;

        submitExecutorTask(prepaginationExecutor, new Runnable() {
            @Override
            public void run() {
                int oldPriority = Thread.currentThread().getPriority();
                try {
                    try {
                        Thread.currentThread().setPriority(Thread.MIN_PRIORITY);
                    } catch (Throwable ignored) {}
                    int n = chaptersSnap.size();
                    final int[] exactCounts = new int[n];
                    TextPaginator bgPaginator = new TextPaginator();
                    bgPaginator.setImageDimensionProvider(new TextPaginator.ImageDimensionProvider() {
                        @Override
                        public int[] getImageDimensions(String imagePath) {
                            return (cacheManager != null)
                                    ? cacheManager.getImageDimensionsFromEpub(bookId, imagePath)
                                    : null;
                        }
                    });
                    for (int i = 0; i < n; i++) {
                        while (isPaginating && myTaskId == prepaginationTaskId.get()
                                && !isFinishing() && !isActivityDestroyedCompat()) {
                            try { Thread.sleep(40); } catch (InterruptedException ignored) { break; }
                        }
                        if (myTaskId != prepaginationTaskId.get()) {
                            return;
                        }
                        if (chapterPageExact != null && i < chapterPageExact.length && chapterPageExact[i]
                                && chapterPageCounts != null && i < chapterPageCounts.length && chapterPageCounts[i] > 0) {
                            exactCounts[i] = chapterPageCounts[i];
                            continue;
                        }
                        Chapter ch = chaptersSnap.get(i);
                        String chId = ch.getId();
                        String text = chapterTextMemoryCache.get(i);
                        if (text == null) {
                            text = cacheManager.loadChapter(bookId, chId);
                        }
                        if (text == null) {
                            text = cacheManager.loadChapter(bookId, String.valueOf(i));
                        }
                        if (text == null || text.trim().isEmpty()) {
                            String t = ch.getTitle();
                            text = (t != null && !t.startsWith("ch_") && !t.startsWith("ch-")) ? t : "";
                        }
                        int pageCount = bgPaginator.countPagesOnlyCancellable(
                                text, screenW, screenH, basePaint, sharedMeasurer, cfgCopy, prepaginationTaskId, myTaskId);
                        if (pageCount < 0 || myTaskId != prepaginationTaskId.get()) {
                            return;
                        }
                        exactCounts[i] = Math.max(1, pageCount);
                        if (n > 40 && (i & 3) == 0) {
                            try { Thread.sleep(4); } catch (InterruptedException ignored) { break; }
                        } else {
                            Thread.yield();
                        }
                    }
                    if (myTaskId != prepaginationTaskId.get()) {
                        return;
                    }
                    cacheManager.savePageCountsCache(bookId, sig, exactCounts);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (myTaskId != prepaginationTaskId.get() || !sig.equals(currentPrepagConfigSig)) {
                                return;
                            }
                            if (chapterPageCounts == null || chapterPageCounts.length != exactCounts.length) {
                                chapterPageCounts = new int[exactCounts.length];
                            }
                            if (chapterPageExact == null || chapterPageExact.length != exactCounts.length) {
                                chapterPageExact = new boolean[exactCounts.length];
                            }
                            for (int i = 0; i < exactCounts.length; i++) {
                                chapterPageCounts[i] = exactCounts[i];
                                chapterPageExact[i] = true;
                            }
                            recalculateTotalBookPages();
                            updateMenuControls();
                            if (!currentPages.isEmpty() && currentPageIndex < currentPages.size() && readerCanvas != null) {
                                String title = getActiveChapterTitle();
                                double percent = calculateCurrentGlobalPercent();
                                int totalCh = chapters != null ? chapters.size() : 1;
                                readerCanvas.setPage(
                                        currentPages.get(currentPageIndex),
                                        globalPageIndex,
                                        totalBookPages,
                                        title,
                                        currentChapterIndex,
                                        totalCh,
                                        percent,
                                        currentPageIndex + 1,
                                        currentPages.size()
                                );
                            }
                        }
                    });
                } catch (Throwable ignored) {
                } finally {
                    try {
                        Thread.currentThread().setPriority(oldPriority);
                    } catch (Throwable ignored) {}
                }
            }
        });
    }

    private void updateCalibratedAvgCharsPerPage() {
        if (chapters == null || chapterLengths == null || chapterPageCounts == null || chapterPageExact == null) {
            return;
        }
        int n = Math.min(chapters.size(), Math.min(chapterLengths.length,
                Math.min(chapterPageCounts.length, chapterPageExact.length)));
        long exactChars = 0L;
        int exactPages = 0;
        for (int i = 0; i < n; i++) {
            if (chapterPageExact[i] && chapterPageCounts[i] > 0 && chapterLengths[i] > 0) {
                exactChars += chapterLengths[i];
                exactPages += chapterPageCounts[i];
            }
        }
        if (exactPages > 0 && (exactChars >= 4000L || exactPages >= 6)) {
            double rawAvg = (double) exactChars / (double) exactPages;
            avgCharsPerPage = Math.max(350.0, Math.min(2200.0, rawAvg));
        }
    }

    private void recalculateTotalBookPages() {
        if (chapters == null || chapters.isEmpty()) {
            totalBookPages = 1;
            globalPageIndex = 1;
            return;
        }
        double safeAvgChars = (avgCharsPerPage > 50.0) ? avgCharsPerPage : 750.0;
        int total = 0;
        int preceding = 0;

        for (int i = 0; i < chapters.size(); i++) {
            boolean isExact = (chapterPageExact != null && i < chapterPageExact.length && chapterPageExact[i]);
            int pages = (chapterPageCounts != null && i < chapterPageCounts.length) ? chapterPageCounts[i] : 0;
            if (!isExact) {
                long chLen = (chapterLengths != null && i < chapterLengths.length) ? chapterLengths[i] : 10000;
                pages = Math.max(1, (int) Math.round(chLen / safeAvgChars));
                if (chapterPageCounts != null && i < chapterPageCounts.length) {
                    chapterPageCounts[i] = pages;
                }
            } else if (pages <= 0) {
                pages = 1;
            }
            if (i < currentChapterIndex) {
                preceding += pages;
            }
            total += pages;
        }

        totalBookPages = Math.max(1, total);
        globalPageIndex = Math.max(1, Math.min(totalBookPages, preceding + currentPageIndex + 1));
    }

    private void handleCanvasLinkTap(final String rawTarget, final String rawLabel) {
        if (rawTarget == null || rawTarget.trim().isEmpty()) return;
        final String target = rawTarget.trim();
        final String lower = target.toLowerCase(Locale.US);

        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:")) {
            EinkNotice.showConfirm(this, "Внешняя ссылка",
                    "Открыть внешнюю ссылку во внешнем браузере?\n\n" + target,
                    "Открыть в браузере", "Отмена",
                    new Runnable() {
                        @Override
                        public void run() {
                            try {
                                Intent browserIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
                                startActivity(browserIntent);
                            } catch (Throwable t) {
                                EinkNotice.show(ReaderActivity.this, "Ошибка ссылки", "Не удалось открыть браузер для:\n" + target);
                            }
                        }
                    }, null);
            return;
        }

        final boolean looksLikeFootnoteLabel = rawLabel != null
                && rawLabel.trim().matches("^\\s*[\\[\\(]?[0-9\\*†‡§]+[\\]\\)]?\\s*$");
        final boolean checkTocInBackground = !looksLikeFootnoteLabel && cacheManager != null && bookUuid != null
                && chapters != null && !chapters.isEmpty() && !lower.contains("note") && !lower.contains("fn");
        if (checkTocInBackground) {
            List<EpubParser.TocNode> tocNodes = cachedTocTree;
            if (tocNodes != null && !tocNodes.isEmpty()) {
                EpubParser.TocNode directNode = findTocNodeByTargetHref(tocNodes, target);
                if (directNode != null && directNode.spineIndex >= 0 && directNode.spineIndex < chapters.size()) {
                    openTocNode(directNode);
                    return;
                }
            }
        }

        final String fallbackTitle = (rawLabel != null && !rawLabel.trim().isEmpty())
                ? "Ссылка: " + rawLabel.trim()
                : "Внутренняя ссылка";
        submitExecutorTask(prepaginationExecutor, new Runnable() {
            @Override
            public void run() {
                if (checkTocInBackground && (cachedTocTree == null || cachedTocTree.isEmpty()) && cacheManager != null && bookUuid != null) {
                    try {
                        List<EpubParser.TocNode> loadedToc = cacheManager.loadTocTree(bookUuid);
                        if (loadedToc != null && !loadedToc.isEmpty()) {
                            cachedTocTree = loadedToc;
                            final EpubParser.TocNode directNode = findTocNodeByTargetHref(loadedToc, target);
                            if (directNode != null && directNode.spineIndex >= 0 && chapters != null && directNode.spineIndex < chapters.size()) {
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (!isFinishing()) {
                                            openTocNode(directNode);
                                        }
                                    }
                                });
                                return;
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                String[] preview = null;
                try {
                    File epubFile = (cacheManager != null && bookUuid != null)
                            ? cacheManager.getEpubFile(bookUuid) : null;
                    if (epubFile != null && epubFile.exists() && epubFile.length() > 0) {
                        preview = EpubFormatting.extractInternalLinkPreview(epubFile, target);
                    }
                } catch (Throwable ignored) {}
                final String dialogTitle = (preview != null && preview.length > 0 && preview[0] != null && !preview[0].isEmpty())
                        ? preview[0] : fallbackTitle;
                final String dialogBody = (preview != null && preview.length > 1 && preview[1] != null && !preview[1].isEmpty())
                        ? preview[1]
                        : "Переход по внутренней ссылке: " + target + "\n\nПодробный текст раздела не найден в EPUB.";
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isFinishing()) {
                            EinkNotice.showReadable(ReaderActivity.this, dialogTitle, dialogBody, getReadablePopupTextSizeSp());
                        }
                    }
                });
            }
        });
    }

    private void openTocNode(EpubParser.TocNode clicked) {
        if (clicked == null || chapters == null || chapters.isEmpty()) return;
        userHasInteracted = true;
        pendingInitialCfiForLocalOpen = null;
        pendingDeferredSave = true;
        int targetSpine = clicked.spineIndex;
        int targetOffset = Math.max(0, clicked.charOffset);
        if ((targetSpine < 0 || targetSpine >= chapters.size()) && clicked.title != null) {
            String wantTitle = clicked.title.trim();
            for (int ci = 0; ci < chapters.size(); ci++) {
                String ct = chapters.get(ci).getTitle();
                if (ct != null && ct.trim().equalsIgnoreCase(wantTitle)) {
                    targetSpine = ci;
                    targetOffset = 0;
                    break;
                }
            }
        }
        if (targetSpine < 0 || targetSpine >= chapters.size()) {
            targetSpine = 0;
            targetOffset = 0;
        }
        loadChapterAtCharOffset(targetSpine, targetOffset);
    }

    private double estimatePercentForChapter(int targetChapter) {
        if (chapters == null || chapters.isEmpty() || targetChapter <= 0) return 0.0;
        if (chapterLengths == null || chapterLengths.length != chapters.size()) {
            calculateChapterLengths();
        }
        return ReaderSessionFSM.estimatePercentForChapter(targetChapter, chapters.size(), chapterLengths, totalBookLength);
    }

    private EpubParser.TocNode findTocNodeByTargetHref(List<EpubParser.TocNode> nodes, String rawTarget) {
        if (nodes == null || rawTarget == null || rawTarget.isEmpty()) return null;
        String cleanTarget = rawTarget.trim().replace('\\', '/');
        while (cleanTarget.startsWith("./") || cleanTarget.startsWith("../")) {
            cleanTarget = cleanTarget.startsWith("./") ? cleanTarget.substring(2) : cleanTarget.substring(3);
        }
        String targetFile = cleanTarget.contains("#") ? cleanTarget.substring(0, cleanTarget.indexOf('#')) : cleanTarget;
        String targetAnchor = cleanTarget.contains("#") ? cleanTarget.substring(cleanTarget.indexOf('#') + 1) : "";
        String targetBase = targetFile.contains("/") ? targetFile.substring(targetFile.lastIndexOf('/') + 1) : targetFile;
        EpubParser.TocNode exactMatch = findTocNodeByHrefPass(nodes, cleanTarget, targetFile, targetAnchor, targetBase, true);
        if (exactMatch != null) return exactMatch;
        return findTocNodeByHrefPass(nodes, cleanTarget, targetFile, targetAnchor, targetBase, false);
    }

    private EpubParser.TocNode findTocNodeByHrefPass(
            List<EpubParser.TocNode> nodes, String cleanTarget, String targetFile,
            String targetAnchor, String targetBase, boolean strictPath) {
        if (nodes == null) return null;
        for (EpubParser.TocNode node : nodes) {
            if (node.rawHref != null && !node.rawHref.isEmpty()) {
                String nh = node.rawHref.trim().replace('\\', '/');
                while (nh.startsWith("./") || nh.startsWith("../")) {
                    nh = nh.startsWith("./") ? nh.substring(2) : nh.substring(3);
                }
                String nFile = nh.contains("#") ? nh.substring(0, nh.indexOf('#')) : nh;
                String nAnchor = nh.contains("#") ? nh.substring(nh.indexOf('#') + 1) : "";
                String nBase = nFile.contains("/") ? nFile.substring(nFile.lastIndexOf('/') + 1) : nFile;

                boolean fileExact = !targetFile.isEmpty() && (
                        nFile.equalsIgnoreCase(targetFile)
                        || nFile.toLowerCase(Locale.US).endsWith("/" + targetFile.toLowerCase(Locale.US))
                        || targetFile.toLowerCase(Locale.US).endsWith("/" + nFile.toLowerCase(Locale.US)));
                boolean anchorExact = (!targetAnchor.isEmpty() && targetAnchor.equalsIgnoreCase(nAnchor));
                boolean noAnchorBoth = targetAnchor.isEmpty() && nAnchor.isEmpty();

                if (strictPath) {
                    if (nh.equalsIgnoreCase(cleanTarget) || (fileExact && (anchorExact || noAnchorBoth))) {
                        return node;
                    }
                } else {
                    if (!targetBase.isEmpty() && targetBase.equalsIgnoreCase(nBase) && (anchorExact || noAnchorBoth)) {
                        return node;
                    }
                }
            }
            if (node.children != null && !node.children.isEmpty()) {
                EpubParser.TocNode found = findTocNodeByHrefPass(node.children, cleanTarget, targetFile, targetAnchor, targetBase, strictPath);
                if (found != null) return found;
            }
        }
        return null;
    }

    private void showLoadingOverlay(final String message) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (readerLoadingText != null && message != null) {
                    readerLoadingText.setText(message);
                }
                if (readerLoadingOverlay != null) {
                    readerLoadingOverlay.setVisibility(View.VISIBLE);
                }
            }
        });
    }

    private void hideLoadingOverlay() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (readerLoadingOverlay != null) {
                    readerLoadingOverlay.setVisibility(View.GONE);
                }
            }
        });
    }

    private void loadBookData() {
        if (bookUuid != null && !bookUuid.isEmpty()) {
            loadBookFootnotesAsync();
            if (!isLocalOnlyBook) {
                loadBookQuotesCloudSyncAsync();
                prefetchBookSeriesCacheAsync();
            }
        }
        // Проверяем, есть ли уже главы в локальной БД
        List<Chapter> localChapters = dbHelper.getChapters(bookUuid);
        boolean isCacheValid = false;
        boolean needsBackgroundFormatUpgrade = false;
        if (localChapters != null && !localChapters.isEmpty()) {
            isCacheValid = cacheManager.isChapterCacheValid(bookUuid, localChapters);
            if (isCacheValid && !isLocalOnlyBook && !cacheManager.isFormattedCacheCurrent(bookUuid)) {
                File epubCheck = cacheManager.getEpubFile(bookUuid);
                if (epubCheck != null && epubCheck.exists() && epubCheck.length() > 500) {
                    // Открываем книгу МГНОВЕННО по текущему кэшу глав, а обновление формата (очистку сносок) выполняем тихо в фоне
                    needsBackgroundFormatUpgrade = true;
                }
            }
        }

        if (isCacheValid) {
            // Главы уже в базе данных и валидны: открываем мгновенно без блокировки UI-потока
            chapters = localChapters;
            if (readerCanvas != null && typographyConfig.isUseEpubFonts()) {
                readerCanvas.setEpubFontPaths(cacheManager.loadBookEpubFonts(bookUuid));
            }
            resolveInitialPositionAndOpen();
            if (needsBackgroundFormatUpgrade) {
                cacheManager.reparseInBackgroundIfStale(bookUuid, bookTitle, new CacheManager.BookReadyCallback() {
                    @Override
                    public void onReady(final List<Chapter> upgradedChapters) {
                        if (isFinishing() || isActivityDestroyedCompat() || upgradedChapters == null || upgradedChapters.isEmpty()) return;
                        final int savedCharOffset = (currentPages != null && currentPageIndex >= 0 && currentPageIndex < currentPages.size())
                                ? Math.max(0, currentPages.get(currentPageIndex).startCharOffset) : 0;
                        final int targetIdx = Math.max(0, Math.min(currentChapterIndex, upgradedChapters.size() - 1));
                        chapters = upgradedChapters;
                        chapterPagesMemoryCache.clear();
                        chapterTextMemoryCache.clear();
                        chapterDomBlocksMemoryCache.clear();
                        calculateChapterLengths();
                        submitExecutorTask(prepaginationExecutor, new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    final List<EpubParser.TocNode> tree = cacheManager.loadTocTree(bookUuid);
                                    final java.util.Map<String, String> fns = cacheManager.loadFootnotes(bookUuid);
                                    cachedTocTree = tree;
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (isFinishing() || isActivityDestroyedCompat()) return;
                                            if (readerCanvas != null && fns != null) {
                                                readerCanvas.setFootnotes(fns);
                                            }
                                        }
                                    });
                                } catch (Throwable ignored) {}
                            }
                        });
                        loadChapterAtCharOffset(targetIdx, savedCharOffset);
                    }

                    @Override
                    public void onError(String message) {}
                });
            }
            // Загружаем дерево оглавления и прогреваем размеры изображений в фоне (название главы уже доступно)
            submitExecutorTask(prepaginationExecutor, new Runnable() {
                @Override
                public void run() {
                    try {
                        cacheManager.warmupImageDimensionsFromEpub(bookUuid);
                        final List<EpubParser.TocNode> tree = cacheManager.loadTocTree(bookUuid);
                        cachedTocTree = tree;
                    } catch (Throwable ignored) {}
                }
            });
        } else {
            // Главы еще не извлечены или повреждены предыдущей версией: запускаем парсинг с 60-сек предохранителем
            showLoadingOverlay("Подготовка книги к чтению...");
            final java.util.concurrent.atomic.AtomicBoolean prepFinished = new java.util.concurrent.atomic.AtomicBoolean(false);
            if (pendingReparseWatchdog != null) {
                autoSaveHandler.removeCallbacks(pendingReparseWatchdog);
            }
            pendingReparseWatchdog = new Runnable() {
                @Override
                public void run() {
                    if (prepFinished.compareAndSet(false, true)) {
                        if (cacheManager != null && bookUuid != null) {
                            cacheManager.cancelBookPrep(bookUuid);
                        }
                        hideLoadingOverlay();
                        if (!isFinishing()) {
                            EinkNotice.show(ReaderActivity.this, "Подготовка книги",
                                    "Превышено время подготовки книги. Проверьте подключение и формат файла (EPUB/FB2), затем попробуйте снова.");
                        }
                    }
                }
            };
            autoSaveHandler.postDelayed(pendingReparseWatchdog, 60000L);
            cacheManager.reparseAndSaveBook(bookUuid, bookTitle, new CacheManager.BookReadyCallback() {
                @Override
                public void onReady(List<Chapter> loadedChapters) {
                    if (!prepFinished.compareAndSet(false, true)) return;
                    if (pendingReparseWatchdog != null) {
                        autoSaveHandler.removeCallbacks(pendingReparseWatchdog);
                        pendingReparseWatchdog = null;
                    }
                    hideLoadingOverlay();
                    chapters = loadedChapters;
                    if (readerCanvas != null) {
                        readerCanvas.setEpubFontPaths(cacheManager.loadBookEpubFonts(bookUuid));
                        readerCanvas.setTypographyConfig(typographyConfig);
                    }
                    submitExecutorTask(prepaginationExecutor, new Runnable() {
                        @Override
                        public void run() {
                            try {
                                cachedTocTree = cacheManager.loadTocTree(bookUuid);
                                cacheManager.warmupImageDimensionsFromEpub(bookUuid);
                            } catch (Throwable ignored) {}
                        }
                    });
                    if (!chapters.isEmpty()) {
                        resolveInitialPositionAndOpen();
                        ReadingProgress queued = pendingCloudProgress;
                        pendingCloudProgress = null;
                        if (queued != null) {
                            dispatchCloudProgressSync(queued);
                        }
                    } else {
                        EinkNotice.show(ReaderActivity.this, "Ошибка книги", "Главы книги не найдены.");
                    }
                }

                @Override
                public void onError(String errorMessage) {
                    if (!prepFinished.compareAndSet(false, true)) return;
                    if (pendingReparseWatchdog != null) {
                        autoSaveHandler.removeCallbacks(pendingReparseWatchdog);
                        pendingReparseWatchdog = null;
                    }
                    hideLoadingOverlay();
                    chapters = dbHelper.getChapters(bookUuid);
                    submitExecutorTask(prepaginationExecutor, new Runnable() {
                        @Override
                        public void run() {
                            try {
                                cachedTocTree = cacheManager.loadTocTree(bookUuid);
                            } catch (Throwable ignored) {}
                        }
                    });
                    if (chapters != null && !chapters.isEmpty()) {
                        resolveInitialPositionAndOpen();
                        ReadingProgress queued = pendingCloudProgress;
                        pendingCloudProgress = null;
                        if (queued != null) {
                            dispatchCloudProgressSync(queued);
                        }
                    } else {
                        EinkNotice.show(ReaderActivity.this, "Ошибка книги", "Книга не готова к чтению:\n" + errorMessage);
                    }
                }
            });
        }

        if (isLocalOnlyBook) {
            return;
        }
        // Запрашиваем актуальный прогресс из облака Яндекса только после завершения
        // активной отправки предыдущей сессии (исключает возврат устаревшей позиции при быстром переоткрытии)
        Runnable fetchCloudProgressTask = new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || apiClient == null) return;
                apiClient.getReadingProgress(bookUuid, new YandexBooksApiClient.ApiCallback<ReadingProgress>() {
                    @Override
                    public void onSuccess(final ReadingProgress cloudProgress) {
                        if (cloudProgress == null) return;
                        if (cloudProgress.getLibraryCardId() != null && !cloudProgress.getLibraryCardId().isEmpty()) {
                            dbHelper.updateBookCardId(bookUuid, cloudProgress.getLibraryCardId());
                        }
                        final boolean audioAvailable = cloudProgress.getLinkedAudioUuid() != null
                                && !cloudProgress.getLinkedAudioUuid().isEmpty();
                        if (audioAvailable) {
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    hasLinkedAudio = true;
                                    updateAudioSyncRowVisibility();
                                }
                            });
                        }
                        if (chapters == null || chapters.isEmpty()) {
                            pendingCloudProgress = cloudProgress;
                            return;
                        }
                        dispatchCloudProgressSync(cloudProgress);
                    }

                    @Override
                    public void onError(String errorMessage) {
                        // Офлайн или сбой сети - остаемся на локальном месте
                    }
                });
            }
        };
        SyncOrchestrator.getInstance(ReaderActivity.this).runWhenIdle(fetchCloudProgressTask);
    }

    private void dispatchCloudProgressSync(final ReadingProgress cloudProgress) {
        if (cloudProgress == null || isFinishing()) return;
        final boolean audioAvailable = cloudProgress.getLinkedAudioUuid() != null
                && !cloudProgress.getLinkedAudioUuid().isEmpty();
        if (cloudProgress.getPercent() <= 0 && (cloudProgress.getCfi() == null || cloudProgress.getCfi().isEmpty()) && cloudProgress.getParagraphIndex() <= 0) {
            if (audioAvailable && cloudProgress.getAudioPercent() > 0.0) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        offerAudioSyncIfNewer(cloudProgress);
                    }
                });
            }
            return;
        }
        submitExecutorTask(paginationExecutor, new Runnable() {
            @Override
            public void run() {
                if (cloudProgress.getCfi() != null && !cloudProgress.getCfi().isEmpty()) {
                    resolveCloudCfiTargetSync(cloudProgress.getCfi(), cloudProgress.getChapterIndex(), cloudProgress.getParagraphIndex());
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing()) return;
                        applyCloudProgressIfNewer(cloudProgress);
                        if (audioAvailable && cloudProgress.getAudioPercent() > 0.0) {
                            offerAudioSyncIfNewer(cloudProgress);
                        }
                    }
                });
            }
        });
    }

    private int[] resolveCloudCfiTargetSync(String rawCfi, int fallbackCh, int fallbackPar) {
        int rCh = fallbackCh;
        int rPar = fallbackPar;
        int rCharOff = -1;
        if (rawCfi == null || rawCfi.isEmpty()) {
            return new int[]{rCh, rPar, rCharOff};
        }
        YandexBooksApiClient.CfiPosition cp = YandexBooksApiClient.parseCfiPosition(rawCfi);
        if (cp != null) {
            if (cp.paragraphIndex > 0 || rPar <= 0) rPar = cp.paragraphIndex;
            if (cp.chapterIndex >= 0 || !cp.opfItemId.isEmpty()) rCh = resolveChapterIndexFromCfi(cp);
        }
        try {
            File epubFile = (cacheManager != null && bookUuid != null) ? cacheManager.getEpubFile(bookUuid) : null;
            if (epubFile != null && epubFile.exists() && epubFile.length() > 0 && chapters != null && !chapters.isEmpty()) {
                EpubParser.CfiDomLocation domLoc = EpubParser.resolveCfiInEpub(epubFile, rawCfi);
                if (domLoc != null && domLoc.hasSnippet()) {
                    List<Integer> candChapters = new ArrayList<>();
                    if (!domLoc.opfItemId.isEmpty()) {
                        for (int i = 0; i < chapters.size(); i++) {
                            if (domLoc.opfItemId.equals(chapters.get(i).getOpfItemId())) candChapters.add(i);
                        }
                    }
                    if (candChapters.isEmpty() && rCh >= 0 && rCh < chapters.size()) {
                        candChapters.add(rCh);
                    }
                    for (int idx : candChapters) {
                        String rawTxt = chapterTextMemoryCache.get(idx);
                        if (rawTxt == null && cacheManager != null) {
                            rawTxt = cacheManager.loadChapter(bookUuid, chapters.get(idx).getId());
                            if (rawTxt == null) rawTxt = cacheManager.loadChapter(bookUuid, String.valueOf(idx));
                        }
                        int foundOff = EpubParser.findSnippetOffsetInRawText(rawTxt, domLoc);
                        if (foundOff >= 0) {
                            rCh = idx;
                            rCharOff = foundOff;
                            int parAtOff = 0;
                            if (rawTxt != null) {
                                int lim = Math.min(foundOff, rawTxt.length());
                                for (int k = 0; k < lim; k++) {
                                    if (rawTxt.charAt(k) == '\n') parAtOff++;
                                }
                            }
                            rPar = parAtOff;
                            break;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        int[] res = new int[]{rCh, rPar, rCharOff};
        resolvedCloudCfiTargets.put(rawCfi, res);
        return res;
    }

    private String buildOutgoingCfiForOffset(int chapterIndex, int chapterCharOffset, int parIndex, int localCharOffset) {
        return buildOutgoingCfiForOffset(chapterIndex, chapterCharOffset, parIndex, localCharOffset, true);
    }

    private String buildOutgoingCfiForOffset(int chapterIndex, int chapterCharOffset, int parIndex, int localCharOffset, boolean allowBlockingDomParse) {
        int spineIndex = chapterIndexToSpineIndex(chapterIndex);
        Chapter curCh = (chapters != null && chapterIndex >= 0 && chapterIndex < chapters.size())
                ? chapters.get(chapterIndex) : null;
        String opfItemId = (curCh != null && curCh.getOpfItemId() != null) ? curCh.getOpfItemId() : "";
        List<EpubParser.DomBlockStep> domBlocks = chapterDomBlocksMemoryCache.get(chapterIndex);
        if (allowBlockingDomParse && (domBlocks == null || domBlocks.isEmpty()) && cacheManager != null && bookUuid != null && curCh != null) {
            try {
                File epubFile = cacheManager.getEpubFile(bookUuid);
                if (epubFile != null && epubFile.exists() && epubFile.length() > 0) {
                    domBlocks = EpubParser.extractChapterDomBlocks(epubFile, spineIndex, opfItemId);
                    if (domBlocks != null && !domBlocks.isEmpty()) {
                        chapterDomBlocksMemoryCache.put(chapterIndex, domBlocks);
                    }
                }
            } catch (Throwable ignored) {}
        }
        String rawText = chapterTextMemoryCache.get(chapterIndex);
        if (domBlocks != null && !domBlocks.isEmpty()) {
            try {
                if (rawText != null && !rawText.isEmpty()) {
                    int len = rawText.length();
                    int safeOff = Math.max(0, Math.min(chapterCharOffset, Math.max(0, len - 1)));
                    double chapterFrac = Math.max(0.0, Math.min(1.0, (double) safeOff / (double) Math.max(1, len)));
                    double effectiveFrac = chapterFrac;
                    if (chapters != null && chapters.size() > 1) {
                        int firstSame = chapterIndex;
                        int lastSame = chapterIndex;
                        while (firstSame > 0 && chapterIndexToSpineIndex(firstSame - 1) == spineIndex) firstSame--;
                        while (lastSame + 1 < chapters.size() && chapterIndexToSpineIndex(lastSame + 1) == spineIndex) lastSame++;
                        if (lastSame > firstSame && chapterLengths != null && chapterLengths.length == chapters.size()) {
                            long groupBefore = 0L;
                            long groupTotal = 0L;
                            for (int gi = firstSame; gi <= lastSame; gi++) {
                                if (gi < chapterIndex) groupBefore += chapterLengths[gi];
                                groupTotal += chapterLengths[gi];
                            }
                            if (groupTotal > 0L) {
                                effectiveFrac = Math.max(0.0, Math.min(1.0,
                                        ((double) groupBefore + chapterFrac * (double) chapterLengths[chapterIndex]) / (double) groupTotal));
                            }
                        }
                    }
                    int paraStart = rawText.lastIndexOf('\n', Math.max(0, safeOff - 1)) + 1;
                    int probeStart = paraStart;
                    // Пробуем до 3 ближайших непустых абзацев страницы для точного DOM-совпадения
                    for (int attempt = 0; attempt < 3 && probeStart < len; attempt++) {
                        int paraEnd = rawText.indexOf('\n', probeStart);
                        if (paraEnd < 0) paraEnd = len;
                        String line = rawText.substring(probeStart, paraEnd);
                        String plainLine = EpubParser.normalizeForCfiMatch(line);
                        probeStart = paraEnd + 1;
                        if (plainLine.length() < 4) {
                            attempt--;
                            if (probeStart >= len) break;
                            continue;
                        }
                        String head = plainLine.length() > 42 ? plainLine.substring(0, 42).trim() : plainLine;
                        String headLow = head.toLowerCase(Locale.getDefault());
                        String domPath = null;
                        int approxBlockIdx = (int) Math.round(effectiveFrac * (domBlocks.size() - 1));
                        int bestDist = Integer.MAX_VALUE;
                        for (int bi = 0; bi < domBlocks.size(); bi++) {
                            EpubParser.DomBlockStep blk = domBlocks.get(bi);
                            if (blk.normalizedPrefix == null || blk.normalizedPrefix.isEmpty()) continue;
                            String blkNorm = blk.normalizedPrefix;
                            String blkLow = blkNorm.toLowerCase(Locale.getDefault());
                            boolean matched = blkNorm.startsWith(head) || head.startsWith(blkNorm)
                                    || (head.length() >= 14 && blkNorm.contains(head))
                                    || blkLow.startsWith(headLow) || headLow.startsWith(blkLow)
                                    || (headLow.length() >= 14 && blkLow.contains(headLow));
                            if (matched) {
                                int dist = Math.abs(bi - approxBlockIdx);
                                if (domPath == null || dist < bestDist) {
                                    domPath = blk.cfiElemPath;
                                    bestDist = dist;
                                }
                            }
                        }
                        if (domPath != null) {
                            int effectiveLocalOff = (attempt == 0) ? Math.max(0, localCharOffset) : 0;
                            return YandexBooksApiClient.buildCanonicalCfiWithDomPath(spineIndex, opfItemId, domPath, effectiveLocalOff);
                        }
                    }

                    // Если текстовое совпадение не сработало (картинка/короткая строка/таблица),
                    // интерполируем строго по РЕАЛЬНЫМ DOM-блокам файла — никогда не отправляем выдуманный /4/200!
                    int interpIdx = Math.max(0, Math.min(domBlocks.size() - 1,
                            (int) Math.round(effectiveFrac * (domBlocks.size() - 1))));
                    String safeDomPath = domBlocks.get(interpIdx).cfiElemPath;
                    if (safeDomPath != null && safeDomPath.startsWith("/4/")) {
                        return YandexBooksApiClient.buildCanonicalCfiWithDomPath(spineIndex, opfItemId, safeDomPath, 0);
                    }
                }
                String firstDomPath = domBlocks.get(0).cfiElemPath;
                if (firstDomPath != null && firstDomPath.startsWith("/4/")) {
                    return YandexBooksApiClient.buildCanonicalCfiWithDomPath(spineIndex, opfItemId, firstDomPath, 0);
                }
            } catch (Throwable ignored) {}
        }
        // Безопасный fallback без DOM-таблицы: начало главы /4/2/1:0 (НИКОГДА не выдуманный /4/(parIndex*2+2),
        // так как несуществующий DOM-шаг заставляет Reading Engine Яндекс Книг прыгать на 92-98%!)
        return YandexBooksApiClient.buildCanonicalCfi(spineIndex, opfItemId, 0, 0);
    }

    private boolean hasCoverChapter() {
        return chapters != null && !chapters.isEmpty() && "ch_0_cover".equals(chapters.get(0).getId());
    }

    private int chapterIndexToSpineIndex(int chapterIndex) {
        if (chapters != null && chapterIndex >= 0 && chapterIndex < chapters.size()) {
            int orig = chapters.get(chapterIndex).getOriginalOpfSpineIndex();
            if (orig >= 0) {
                return orig;
            }
        }
        if (hasCoverChapter()) {
            return Math.max(0, chapterIndex - 1);
        }
        return Math.max(0, chapterIndex);
    }

    private int spineIndexToChapterIndex(int spineIndex) {
        if (chapters != null) {
            for (int i = 0; i < chapters.size(); i++) {
                if (chapters.get(i).getOriginalOpfSpineIndex() == spineIndex && spineIndex >= 0) {
                    return i;
                }
            }
        }
        if (hasCoverChapter()) {
            return Math.min(chapters != null ? chapters.size() - 1 : spineIndex + 1, spineIndex + 1);
        }
        return Math.min(chapters != null ? chapters.size() - 1 : spineIndex, spineIndex);
    }

    private int resolveChapterIndexFromCfi(YandexBooksApiClient.CfiPosition cfiPos) {
        if (cfiPos == null) return 0;
        if (chapters != null && cfiPos.opfItemId != null && !cfiPos.opfItemId.isEmpty()) {
            for (int i = 0; i < chapters.size(); i++) {
                if (cfiPos.opfItemId.equals(chapters.get(i).getOpfItemId())) {
                    return i;
                }
            }
        }
        return spineIndexToChapterIndex(cfiPos.chapterIndex);
    }

    private void resolveInitialPositionAndOpen() {
        calculateChapterLengths();

        ReadingProgress p = (dbHelper != null) ? dbHelper.getProgress(bookUuid) : null;
        long resetOverrideTs = (dbHelper != null) ? dbHelper.getBookResetOverrideTimestamp(bookUuid) : 0L;
        // Если пользователь только что сбросил прогресс книги (запись в progress удалена, а флаг сброса активен),
        // открываем строго с самого начала (Глава 1, стр. 1), игнорируя устаревшие intent/CFI с прошлого прочтения.
        if (resetOverrideTs > 0L && p == null) {
            pendingInitialCfiForLocalOpen = null;
            sessionOpenLocalTs = resetOverrideTs;
            sessionOpenLocalPct = 0.0;
            currentChapterIndex = spineIndexToChapterIndex(0);
            currentPageIndex = 0;
            loadChapter(currentChapterIndex, 0);
            return;
        }

        double percent = 0.0;
        int targetChapter = -1;
        int targetPage = 0;
        int targetParagraph = 0;
        pendingInitialCfiForLocalOpen = null;

        double intentPercent = getIntent().getDoubleExtra("book_percent", 0.0);
        int intentChapter = getIntent().getIntExtra("book_chapter", -1);
        int intentParagraph = getIntent().getIntExtra("book_paragraph", 0);

        if (p == null && restoredChapterIndexFromState >= 0) {
            targetChapter = Math.max(0, Math.min(restoredChapterIndexFromState, Math.max(0, chapters.size() - 1)));
            targetPage = Math.max(0, restoredPageIndexFromState);
            currentChapterIndex = targetChapter;
            currentPageIndex = targetPage;
            loadChapter(currentChapterIndex, currentPageIndex);
            return;
        }

        if (p != null) {
            percent = p.getPercent();
            sessionOpenLocalTs = p.getTimestamp();
            sessionOpenLocalPct = percent;
            targetChapter = spineIndexToChapterIndex(p.getChapterIndex());
            targetPage = p.getPageIndex();
            targetParagraph = p.getParagraphIndex();
            com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "resolveInit dbCh=" + p.getChapterIndex()
                    + " uiCh=" + targetChapter + " dbPg=" + targetPage
                    + " dbPar=" + targetParagraph + " pct=" + String.format(Locale.US, "%.2f", percent)
                    + " synced=" + p.isSyncedWithServer() + " hasCfi=" + (p.getCfi() != null && !p.getCfi().isEmpty()));
            // Если в локальной БД уже сохранён точный page_index с этого устройства (> 0),
            // НЕ перезаписываем targetChapter/targetParagraph грубым шагом DOM из CFI!
            if (targetPage <= 0 && p.getCfi() != null && !p.getCfi().isEmpty()) {
                pendingInitialCfiForLocalOpen = p.getCfi();
                YandexBooksApiClient.CfiPosition cfiPos = YandexBooksApiClient.parseCfiPosition(p.getCfi());
                if (cfiPos != null) {
                    if (cfiPos.paragraphIndex > 0 && targetParagraph <= 0) {
                        targetParagraph = cfiPos.paragraphIndex;
                    }
                    if (cfiPos.chapterIndex >= 0 || !cfiPos.opfItemId.isEmpty()) {
                        targetChapter = resolveChapterIndexFromCfi(cfiPos);
                    }
                }
            }
        } else {
            Book b = dbHelper.getBookByUuid(bookUuid);
            if (b != null) {
                percent = b.getPercent();
                sessionOpenLocalTs = (percent > 0.0 || b.getCurrentChapterIndex() > 0) ? b.getLastReadTimestamp() : 0L;
                sessionOpenLocalPct = percent;
                targetChapter = (b.getCurrentChapterIndex() > 0 || percent <= 1.0)
                        ? spineIndexToChapterIndex(b.getCurrentChapterIndex()) : -1;
                targetParagraph = Math.max(0, b.getCurrentParagraphIndex());
                targetPage = 0;
                if (b.getCfi() != null && !b.getCfi().isEmpty()) {
                    pendingInitialCfiForLocalOpen = b.getCfi();
                    YandexBooksApiClient.CfiPosition cfiPos = YandexBooksApiClient.parseCfiPosition(b.getCfi());
                    if (cfiPos != null) {
                        if (cfiPos.paragraphIndex > 0) {
                            targetParagraph = cfiPos.paragraphIndex;
                        }
                        if (cfiPos.chapterIndex >= 0 || !cfiPos.opfItemId.isEmpty()) {
                            targetChapter = resolveChapterIndexFromCfi(cfiPos);
                        }
                    }
                }
            }
        }

        boolean localHasExactPos = (p != null) && (
                (p.getCfi() != null && !p.getCfi().isEmpty())
                || p.getPageIndex() > 0
                || p.getChapterIndex() > 0
                || p.getParagraphIndex() > 0
        );
        boolean savedRecently = SyncOrchestrator.wasBookSavedRecently(bookUuid, 60000L);
        boolean allowIntentOverride = !savedRecently && (p == null || !localHasExactPos
                || (p.isSyncedWithServer() && (intentPercent > percent + 3.5 || intentChapter > 0 || intentParagraph > 0)));
        boolean intentOverrideApplied = false;

        if ((p == null || p.isSyncedWithServer()) && intentPercent > percent && allowIntentOverride) {
            intentOverrideApplied = true;
            percent = intentPercent;
            if (intentChapter > 0 || (intentChapter == 0 && percent <= 1.0)) {
                targetChapter = spineIndexToChapterIndex(intentChapter);
                targetParagraph = Math.max(0, intentParagraph);
            } else {
                // Серверный процент заметно выше локального, но номер главы не передан:
                // сбрасываем устаревший локальный targetChapter/targetParagraph/CFI, чтобы открыть книгу строго по percent
                targetChapter = -1;
                targetParagraph = 0;
                pendingInitialCfiForLocalOpen = null;
            }
            targetPage = 0;
        } else if (percent <= 0.0 && intentPercent > 0.0 && !savedRecently) {
            intentOverrideApplied = true;
            percent = intentPercent;
            if (intentChapter > 0 || (intentChapter == 0 && percent <= 1.0)) {
                targetChapter = spineIndexToChapterIndex(intentChapter);
                targetParagraph = Math.max(0, intentParagraph);
            } else {
                targetChapter = -1;
                targetParagraph = 0;
                pendingInitialCfiForLocalOpen = null;
            }
            targetPage = 0;
        }

        // Защита от ложного 100% (когда глава 0 или книга только открыта)
        if (percent >= 99.0 && targetChapter <= 0) {
            percent = 0.0;
            targetChapter = 0;
            targetPage = 0;
            targetParagraph = 0;
        }

        // Если книга завершена (на полке «Закончено» или >= 99.9%), при повторном открытии для чтения
        // начинаем с первой главы (Глава 0 или Глава 1 при искусственной обложке), чтобы ридер не зависал на странице выходных данных/тиража
        Book openBookRecord = (!isLocalOnlyBook && dbHelper != null && bookUuid != null)
                ? dbHelper.getBookByUuid(bookUuid) : null;
        boolean isDoneShelf = openBookRecord != null && "done".equals(openBookRecord.getShelfType());
        if ((isDoneShelf && percent >= 99.0) || percent >= 99.9) {
            currentChapterIndex = spineIndexToChapterIndex(0);
            currentPageIndex = 0;
            loadChapter(currentChapterIndex, 0);
            return;
        }

        // ПРИОРИТЕТ 1: Точная локальная страница, сохранённая на этом устройстве (0% потерь при выходе и повторном входе)
        if (p != null && !intentOverrideApplied && targetChapter >= 0 && chapters != null && targetChapter < chapters.size() && targetPage > 0) {
            com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "resolveInit P1 exact ch=" + targetChapter + " pg=" + targetPage);
            currentChapterIndex = targetChapter;
            currentPageIndex = targetPage;
            loadChapter(currentChapterIndex, currentPageIndex);
            return;
        }

        // Если есть конкретный абзац и глава в допустимом диапазоне (>= 0)
        if (targetChapter >= 0 && chapters != null && targetChapter < chapters.size() && targetParagraph > 0) {
            currentChapterIndex = targetChapter;
            loadChapterAtParagraph(currentChapterIndex, targetParagraph);
            return;
        }

        // ПРИОРИТЕТ 1b: Точная страница 0 конкретной сохранённой локально главы (например, перешли на начало новой главы и вышли)
        if (p != null && !intentOverrideApplied && p.getTimestamp() > 0L
                && targetChapter >= 0 && chapters != null && targetChapter < chapters.size()
                && targetPage == 0 && (pendingInitialCfiForLocalOpen == null || percent <= 0.5)) {
            currentChapterIndex = targetChapter;
            currentPageIndex = 0;
            loadChapter(currentChapterIndex, 0);
            return;
        }

        // Если процент известен (> 0.5% и < 99.0%) и есть totalBookLength:
        if (percent > 0.5 && percent < 99.0 && totalBookLength > 0 && chapters != null && !chapters.isEmpty()) {
            long targetGlobalOffset = (long) ((percent / 100.0) * totalBookLength);
            long acc = 0;
            int matchedCh = 0;
            long matchedOffset = 0;
            for (int i = 0; i < chapters.size(); i++) {
                long chLen = chapterLengths[i];
                if (targetGlobalOffset <= acc + chLen || i == chapters.size() - 1) {
                    matchedCh = i;
                    matchedOffset = Math.max(0, targetGlobalOffset - acc);
                    break;
                }
                acc += chLen;
            }
            long curChLen = chapterLengths[matchedCh];
            double chapterFraction = (curChLen > 0) ? ((double) matchedOffset / (double) curChLen) : 0.0;

            if (targetChapter >= 0 && targetChapter < chapters.size()) {
                if (Math.abs(targetChapter - matchedCh) <= 1) {
                    currentChapterIndex = targetChapter;
                    if (targetPage > 0) {
                        currentPageIndex = targetPage;
                        loadChapter(currentChapterIndex, currentPageIndex);
                    } else {
                        long tcAcc = 0L;
                        for (int ci = 0; ci < targetChapter; ci++) {
                            tcAcc += chapterLengths[ci];
                        }
                        long tcLen = chapterLengths[targetChapter];
                        long tcOffset = Math.max(0L, targetGlobalOffset - tcAcc);
                        double tcFrac = (tcLen > 0) ? Math.max(0.0, Math.min(1.0, (double) tcOffset / (double) tcLen)) : 0.0;
                        loadChapterWithFraction(targetChapter, tcFrac);
                    }
                    return;
                }
            }
            currentChapterIndex = matchedCh;
            loadChapterWithFraction(currentChapterIndex, chapterFraction);
            return;
        }

        if (targetChapter > 0 && chapters != null && targetChapter < chapters.size()) {
            currentChapterIndex = targetChapter;
            currentPageIndex = Math.max(0, targetPage);
            loadChapter(currentChapterIndex, currentPageIndex);
            return;
        }

        currentChapterIndex = spineIndexToChapterIndex(0);
        currentPageIndex = (targetChapter == currentChapterIndex) ? Math.max(0, targetPage) : 0;
        loadChapter(currentChapterIndex, currentPageIndex);
    }

    private void navigateToResolvedProgress(ReadingProgress cloudProgress, int cloudChapter, int cloudParagraph, double cloudPercent) {
        navigateToResolvedProgress(cloudProgress, cloudChapter, cloudParagraph, cloudPercent, -1);
    }

    private void navigateToResolvedProgress(ReadingProgress cloudProgress, int cloudChapter, int cloudParagraph, double cloudPercent, int resolvedCharOffset) {
        if (chapters == null || chapters.isEmpty()) return;
        double displayPct = (cloudPercent > 0.05 || cloudChapter <= 0)
                ? cloudPercent
                : estimatePercentForChapter(cloudChapter);
        String msgText;
        // Если есть точное DOM-смещение из CFI или конкретный абзац в допустимой главе (>= 0)
        if (cloudChapter >= 0 && cloudChapter < chapters.size() && resolvedCharOffset >= 0) {
            currentChapterIndex = cloudChapter;
            loadChapterAtCharOffset(currentChapterIndex, resolvedCharOffset);
            msgText = String.format(Locale.getDefault(), "Синхронизировано: %.0f%% (Гл. %d, абз. %d)\n[Закладка создана]",
                    displayPct, currentChapterIndex + 1, Math.max(1, cloudParagraph + 1));
        } else if (cloudChapter >= 0 && cloudChapter < chapters.size() && cloudParagraph > 0) {
            currentChapterIndex = cloudChapter;
            loadChapterAtParagraph(currentChapterIndex, cloudParagraph);
            msgText = String.format(Locale.getDefault(), "Синхронизировано: %.0f%% (Гл. %d, абз. %d)\n[Закладка создана]", displayPct, currentChapterIndex + 1, cloudParagraph + 1);
        } else if (cloudChapter >= 0 && cloudChapter < chapters.size()
                && (cloudChapter > 0 || displayPct <= 1.0 || cloudProgress.getPageIndex() > 0)) {
            currentChapterIndex = cloudChapter;
            currentPageIndex = Math.max(0, cloudProgress.getPageIndex());
            loadChapter(currentChapterIndex, currentPageIndex);
            msgText = String.format(Locale.getDefault(), "Синхронизировано: %.0f%% (Гл. %d)\n[Закладка создана]", displayPct, currentChapterIndex + 1);
        } else if (displayPct > 0 && displayPct < 99.0 && totalBookLength > 0) {
            // Если номер главы не указан – маппинг по общей длине
            if (chapterLengths == null || chapterLengths.length != chapters.size()) {
                calculateChapterLengths();
            }
            long targetGlobalOffset = (long) ((displayPct / 100.0) * totalBookLength);
            long acc = 0;
            int matchedCh = 0;
            long matchedOffset = 0;
            for (int i = 0; i < chapters.size(); i++) {
                long chLen = chapterLengths[i];
                if (targetGlobalOffset <= acc + chLen || i == chapters.size() - 1) {
                    matchedCh = i;
                    matchedOffset = Math.max(0, targetGlobalOffset - acc);
                    break;
                }
                acc += chLen;
            }
            long curChLen = chapterLengths[matchedCh];
            double chapterFraction = (curChLen > 0) ? ((double) matchedOffset / (double) curChLen) : 0.0;

            currentChapterIndex = matchedCh;
            loadChapterWithFraction(currentChapterIndex, chapterFraction);
            msgText = String.format(Locale.getDefault(), "Синхронизировано: %.0f%% (Гл. %d)\n[Закладка создана]", displayPct, currentChapterIndex + 1);
        } else {
            return;
        }

        ReadingProgress normalized = new ReadingProgress(
                bookUuid,
                displayPct,
                chapterIndexToSpineIndex(currentChapterIndex),
                Math.max(0, cloudParagraph),
                currentPageIndex,
                cloudProgress.getTimestamp() > 0L
                        ? cloudProgress.getTimestamp()
                        : com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs()
        );
        normalized.setCfi(cloudProgress.getCfi());
        normalized.setLibraryCardId(cloudProgress.getLibraryCardId());
        normalized.setDocumentUuid(cloudProgress.getDocumentUuid());
        normalized.setSyncedWithServer(true);
        dbHelper.saveProgress(normalized);
        sessionOpenLocalTs = normalized.getTimestamp();
        sessionOpenLocalPct = normalized.getPercent();
        lastSavedCloudSignature = "";
        dbHelper.ensureCloudSyncBookmark(bookUuid, currentChapterIndex, currentPageIndex, (float) displayPct);
        EinkNotice.show(ReaderActivity.this, "Синхронизация", msgText);
    }

    private void applyCloudProgressIfNewer(final ReadingProgress cloudProgress) {
        applyCloudProgressIfNewer(cloudProgress, false);
    }

    private void applyCloudProgressIfNewer(final ReadingProgress cloudProgress, final boolean allowDirectJump) {
        if (chapters == null || chapters.isEmpty()) return;

        ReadingProgress local = dbHelper.getProgress(bookUuid);
        double curPercent = calculateCurrentGlobalPercent();
        final double rawCloudPercent = cloudProgress.getPercent();
        int resolvedChapter = cloudProgress.getChapterIndex();
        int resolvedParagraph = cloudProgress.getParagraphIndex();
        int resolvedCharOff = -1;
        if (cloudProgress.getCfi() != null && !cloudProgress.getCfi().isEmpty()) {
            int[] cachedDom = resolvedCloudCfiTargets.get(cloudProgress.getCfi());
            if (cachedDom != null) {
                resolvedChapter = cachedDom[0];
                resolvedParagraph = cachedDom[1];
                resolvedCharOff = cachedDom[2];
            } else {
                YandexBooksApiClient.CfiPosition cfiPos = YandexBooksApiClient.parseCfiPosition(cloudProgress.getCfi());
                if (cfiPos != null) {
                    if (cfiPos.paragraphIndex > 0 || resolvedParagraph <= 0) {
                        resolvedParagraph = cfiPos.paragraphIndex;
                    }
                    if (cfiPos.chapterIndex >= 0 || !cfiPos.opfItemId.isEmpty()) {
                        resolvedChapter = resolveChapterIndexFromCfi(cfiPos);
                    }
                }
            }
        } else if (resolvedChapter == 0 && resolvedParagraph <= 0 && rawCloudPercent > 1.0) {
            // Сервер вернул только процент чтения без CFI и номера главы: не смещаем на главу обложки (1),
            // а передаём -1, чтобы navigateToResolvedProgress открыл позицию по totalBookLength
            resolvedChapter = -1;
        } else if (hasCoverChapter() && resolvedChapter >= 0) {
            resolvedChapter = spineIndexToChapterIndex(resolvedChapter);
        }

        int firstContentChapter = spineIndexToChapterIndex(0);
        boolean cloudIsUntouchedBookStart = (rawCloudPercent <= 1.0)
                && (resolvedChapter <= firstContentChapter + 1)
                && (resolvedParagraph <= 2)
                && (rawCloudPercent <= 0.5 || resolvedCharOff <= 0);
        final double cloudPercent = (rawCloudPercent > 0.05 || resolvedChapter <= firstContentChapter)
                ? rawCloudPercent
                : estimatePercentForChapter(resolvedChapter);

        // Защита от искаженного 100% при 0 главе или завершенной книге
        if (cloudPercent >= 99.0) {
            return;
        }

        long localTs = (local != null) ? local.getTimestamp() : 0L;
        long cloudTs = cloudProgress.getTimestamp();
        int curPar = calculateCurrentParagraphIndex();
        // Если облако указывает на нетронутую первую страницу (/6/2, <=1%, абз. 0), а на ридере уже идёт чтение
        // (даже на 2–6 странице длинной книги, где curPercent ещё < 1.5%), никогда не предлагаем откат на 0%
        if (cloudIsUntouchedBookStart && (curPercent >= 0.3 || currentPageIndex > 0 || curPar > 0 || currentChapterIndex > firstContentChapter)) {
            return;
        }
        // Если прогресс книги был недавно сохранён локально (в пределах 30с) или сброшен вручную,
        // устаревший/безвременный ответ сервера не имеет права откатывать или перезаписывать позицию
        if (SyncOrchestrator.wasBookSavedRecently(bookUuid, 30000L) && local != null && localTs > 0L
                && (cloudTs <= 0L || cloudTs <= localTs + 2000L)) {
            return;
        }
        long resetOverrideTs = (dbHelper != null) ? dbHelper.getBookResetOverrideTimestamp(bookUuid) : 0L;
        if (resetOverrideTs > 0L) {
            boolean cloudAtBookEnd = (cloudPercent >= 95.0)
                    || (chapters != null && chapters.size() > 2 && resolvedChapter >= chapters.size() - 1);
            boolean localReadAfterReset = (local != null && localTs > resetOverrideTs && local.getPercent() > 0.0 && local.getPercent() < 99.0);
            boolean freshCloudReadAfterReset = (!cloudAtBookEnd && !cloudIsUntouchedBookStart
                    && cloudPercent > 0.5 && cloudTs > resetOverrideTs + 10000L);
            // После ручного сброса прогресса:
            // 1) при первом открытии (local == null) остаёмся на начале книги, если на другом устройстве ещё не начали читать заново;
            // 2) игнорируем устаревший облачный CFI конца книги (>=95% или последняя глава), пока книга не дочитана заново;
            // 3) если после сброса чтение продолжилось на смартфоне (freshCloudReadAfterReset и cloudTs > localTs), принимаем штатно.
            if (cloudAtBookEnd || cloudTs <= 0L
                    || (local == null && !freshCloudReadAfterReset)
                    || (!localReadAfterReset && !freshCloudReadAfterReset && cloudTs <= resetOverrideTs + 60000L)
                    || (localReadAfterReset && cloudTs <= localTs)) {
                return;
            }
        }

        final int targetChapter = resolvedChapter;
        final int targetParagraph = resolvedParagraph;
        final int finalCharOff = resolvedCharOff;
        int curPageStartOff = (currentPages != null && currentPageIndex >= 0 && currentPageIndex < currentPages.size())
                ? Math.max(0, currentPages.get(currentPageIndex).startCharOffset) : -1;
        int curPageEndOff = (currentPages != null && currentPageIndex >= 0 && currentPageIndex < currentPages.size())
                ? Math.max(curPageStartOff, currentPages.get(currentPageIndex).endCharOffset) : -1;

        boolean samePageByOffset = (targetChapter == currentChapterIndex && finalCharOff >= 0
                && curPageStartOff >= 0 && finalCharOff >= curPageStartOff && finalCharOff <= curPageEndOff + 80);
        boolean sameCfiString = (local != null && local.getCfi() != null && !local.getCfi().isEmpty()
                && cloudProgress.getCfi() != null && !cloudProgress.getCfi().isEmpty()
                && YandexBooksApiClient.stripEpubCfiWrapper(cloudProgress.getCfi())
                        .equals(YandexBooksApiClient.stripEpubCfiWrapper(local.getCfi())));
        boolean cloudHasNoAnchor = (cloudProgress.getCfi() == null || cloudProgress.getCfi().isEmpty()) && targetChapter < 0;
        boolean localExactSynced = (local != null && local.isSyncedWithServer()
                && ((local.getCfi() != null && !local.getCfi().isEmpty()) || local.getPageIndex() > 0 || currentChapterIndex > 0));

        // Если облако указывает на ту же страницу / тот же CFI, что уже открыт у читателя,
        // не прыгаем из-за расхождения расчёта процентов между ЯК и ЯКЛ!
        if (samePageByOffset || sameCfiString) {
            return;
        }
        if (cloudHasNoAnchor && localExactSynced
                && Math.abs(cloudPercent - curPercent) <= 3.5
                && (cloudTs <= 0 || localTs <= 0 || Math.abs(cloudTs - localTs) <= 120000L)) {
            return;
        }

        boolean sameChapterEarlier = (targetChapter == currentChapterIndex) && (
                (finalCharOff >= 0 && curPageStartOff > 0 && finalCharOff < curPageStartOff)
                || (targetParagraph < curPar)
        );
        // Подавляем ложное срабатывание при минимальной разнице позиций (< 1.5% / 1-2 страницы в той же главе),
        // кроме осознанного отката назад, пришедшего с более свежим серверным timestamp (> +5с)
        boolean deliberateNewerBackward = sameChapterEarlier && cloudTs > localTs + 5000L && localTs > 0L && cloudTs > 0L;
        if (!deliberateNewerBackward
                && Math.abs(cloudPercent - curPercent) < 1.5
                && (targetChapter < 0 || targetChapter == currentChapterIndex)
                && (sameChapterEarlier
                        ? ((curPageStartOff <= 0 || finalCharOff < 0 || (curPageStartOff - finalCharOff) <= 2500)
                                && Math.abs(curPar - targetParagraph) <= 3)
                        : Math.abs(targetParagraph - curPar) <= 2)) {
            com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "applyCloud skip microDelta ch=" + currentChapterIndex
                    + " pg=" + currentPageIndex + " curOff=" + curPageStartOff + " cldOff=" + finalCharOff);
            return;
        }

        boolean isForward = false;
        boolean isBackward = false;

        if ((targetChapter >= 0 && targetChapter > currentChapterIndex)
                || (targetChapter == currentChapterIndex && targetParagraph > curPar + 1)
                || (targetChapter == currentChapterIndex && finalCharOff > curPageEndOff + 120 && curPageEndOff >= 0)
                || cloudPercent > curPercent + 0.5) {
            isForward = true;
        } else if ((targetChapter >= 0 && targetChapter < currentChapterIndex)
                || (targetChapter == currentChapterIndex && targetParagraph + 1 < curPar)
                || sameChapterEarlier
                || cloudPercent < curPercent - 2.0) {
            isBackward = true;
        }

        String targetChapterLabel = "Гл. " + Math.max(1, targetChapter + 1);
        if (chapters != null && targetChapter >= 0 && targetChapter < chapters.size()) {
            String chTitle = chapters.get(targetChapter).getTitle();
            if (chTitle != null && !chTitle.trim().isEmpty()) {
                targetChapterLabel = chTitle.trim();
            }
        }

        // 1. Читатель уже начал листать страницы книги на ридере во время сетевого запроса
        if (!allowDirectJump && userHasInteracted) {
            long refLocalTs = (localTs > 0L && sessionOpenLocalTs > 0L)
                    ? Math.min(localTs, sessionOpenLocalTs)
                    : Math.max(localTs, sessionOpenLocalTs);
            if (isForward && ((cloudTs > refLocalTs && cloudTs > 0) || (cloudTs >= refLocalTs && cloudPercent > curPercent + 1.5))) {
                String msg = String.format(Locale.getDefault(),
                        "На другом устройстве вы остановились дальше:\n%s (%.0f%%)\n\nПерейти к этому месту?",
                        targetChapterLabel, cloudPercent);
                EinkNotice.showConfirm(ReaderActivity.this, "Синхронизация", msg, "Перейти", "Остаться",
                        new Runnable() {
                            @Override
                            public void run() {
                                navigateToResolvedProgress(cloudProgress, targetChapter, targetParagraph, cloudPercent, finalCharOff);
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                lastSavedCloudSignature = "";
                                saveProgress();
                            }
                        });
            } else if (isBackward && cloudTs > refLocalTs && cloudTs > 0) {
                String msg = String.format(Locale.getDefault(),
                        "На другом устройстве открыта более ранняя позиция:\n%s (%.0f%%)\n\nОткатиться назад к этому месту?",
                        targetChapterLabel, cloudPercent);
                EinkNotice.showConfirm(ReaderActivity.this, "Синхронизация", msg, "Откатиться", "Остаться",
                        new Runnable() {
                            @Override
                            public void run() {
                                navigateToResolvedProgress(cloudProgress, targetChapter, targetParagraph, cloudPercent, finalCharOff);
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                lastSavedCloudSignature = "";
                                saveProgress();
                            }
                        });
            }
            return;
        }

        // 2. Защита от случайного отката назад (никогда не откатываемся без более свежего серверного timestamp)
        if (!allowDirectJump && isBackward) {
            if (cloudTs > localTs && localTs > 0 && cloudTs > 0) {
                String msg = String.format(Locale.getDefault(),
                        "На другом устройстве открыта более ранняя позиция:\n%s (%.0f%%)\n\nОткатиться назад к этому месту?",
                        targetChapterLabel, cloudPercent);
                EinkNotice.showConfirm(ReaderActivity.this, "Синхронизация", msg, "Откатиться", "Остаться",
                        new Runnable() {
                            @Override
                            public void run() {
                                navigateToResolvedProgress(cloudProgress, targetChapter, targetParagraph, cloudPercent, finalCharOff);
                            }
                        },
                        new Runnable() {
                            @Override
                            public void run() {
                                lastSavedCloudSignature = "";
                                saveProgress();
                            }
                        });
            }
            return;
        }

        // 3. Бесшовное открытие сохраненной позиции при запуске ридера или возврате из длительного фона
        boolean isNewer = false;
        boolean hasLocalPageOrChapter = (local != null && (local.getPageIndex() > 0 || local.getChapterIndex() > 0))
                || currentPageIndex > 0;
        if (!isBackward && !sameChapterEarlier) {
            if (allowDirectJump && cloudTs > localTs && cloudTs > 0 && isForward) {
                isNewer = true;
            } else if (local == null) {
                isNewer = (cloudPercent > 0.05 || targetChapter > 0 || targetParagraph > 0 || (cloudProgress.getCfi() != null && !cloudProgress.getCfi().isEmpty()));
            } else if (cloudTs > localTs && cloudTs > 0 && (!hasLocalPageOrChapter || isForward)) {
                isNewer = true;
            } else if (isForward && (local.isSyncedWithServer() || (curPercent <= 0.5 && !hasLocalPageOrChapter)) && (cloudTs >= localTs || cloudTs == 0)) {
                isNewer = true;
            }
        }

        if (isNewer) {
            com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "applyCloud jump ch=" + currentChapterIndex
                    + "->" + targetChapter + " par=" + curPar + "->" + targetParagraph
                    + " off=" + finalCharOff + " pct=" + String.format(Locale.US, "%.2f->%.2f", curPercent, cloudPercent));
            navigateToResolvedProgress(cloudProgress, targetChapter, targetParagraph, cloudPercent, finalCharOff);
        } else {
            com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "applyCloud keepLocal ch=" + currentChapterIndex
                    + " pg=" + currentPageIndex + " back=" + isBackward + " sameEar=" + sameChapterEarlier);
        }
    }

    private int cachedQuotesChapterIndex = -1;

    private void invalidateChapterQuotesCache() {
        cachedQuotesChapterIndex = -1;
    }

    private void refreshCanvasChapterQuotes(boolean force) {
        if (readerCanvas == null || dbHelper == null || bookUuid == null || bookUuid.isEmpty()) return;
        if (!force && cachedQuotesChapterIndex == currentChapterIndex) return;
        cachedQuotesChapterIndex = currentChapterIndex;
        List<Quote> qList = dbHelper.getQuotesForChapter(bookUuid, currentChapterIndex);
        readerCanvas.setChapterQuotes(qList);
    }

    private int[] resolveQuotePositionInBookSync(Quote q) {
        if (q == null || chapters == null || chapters.isEmpty() || bookUuid == null || bookUuid.isEmpty()) {
            return null;
        }
        int candCh = q.chapterIndex;
        int hintOff = -1;
        if (q.cfi != null && !q.cfi.isEmpty()) {
            int[] cfiTarget = resolveCloudCfiTargetSync(q.cfi, candCh >= 0 ? candCh : 0, 0);
            if (cfiTarget != null) {
                candCh = cfiTarget[0];
                hintOff = cfiTarget[2];
            }
        }
        List<Integer> order = new ArrayList<>();
        if (candCh >= 0 && candCh < chapters.size()) {
            order.add(candCh);
        }
        for (int i = 0; i < chapters.size(); i++) {
            if (i != candCh) {
                order.add(i);
            }
        }
        if (q.text != null && !q.text.trim().isEmpty()) {
            for (int idx : order) {
                String rawTxt = chapterTextMemoryCache.get(idx);
                if (rawTxt == null && cacheManager != null) {
                    rawTxt = cacheManager.loadChapter(bookUuid, chapters.get(idx).getId());
                    if (rawTxt == null) {
                        rawTxt = cacheManager.loadChapter(bookUuid, String.valueOf(idx));
                    }
                }
                int[] range = EpubParser.findQuoteRangeInRawText(rawTxt, q.text);
                if (range != null && range[1] > range[0]) {
                    q.chapterIndex = idx;
                    q.startOffset = range[0];
                    q.endOffset = range[1];
                    if (dbHelper != null && q.id > 0) {
                        dbHelper.updateQuoteLocation(q.id, idx, range[0], range[1]);
                    }
                    return new int[]{idx, range[0], range[1]};
                }
            }
        }
        if (hintOff >= 0 && candCh >= 0 && candCh < chapters.size()) {
            int endGuess = hintOff + (q.text != null ? Math.max(1, q.text.trim().length()) : 1);
            q.chapterIndex = candCh;
            q.startOffset = hintOff;
            q.endOffset = endGuess;
            if (dbHelper != null && q.id > 0) {
                dbHelper.updateQuoteLocation(q.id, candCh, hintOff, endGuess);
            }
            return new int[]{candCh, hintOff, endGuess};
        }
        return null;
    }

    private void loadBookQuotesCloudSyncAsync() {
        if (bookUuid == null || bookUuid.isEmpty() || apiClient == null || dbHelper == null) return;
        dbHelper.purgeLegacyCloudQuotesIfNeeded(appSettings);
        apiClient.getBookQuotes(bookUuid, new YandexBooksApiClient.ApiCallback<List<Quote>>() {
            @Override
            public void onSuccess(List<Quote> remoteQuotes) {
                if (remoteQuotes != null) {
                    dbHelper.replaceSyncedCloudQuotes(bookUuid, remoteQuotes);
                    invalidateChapterQuotesCache();
                    refreshCanvasChapterQuotes(true);
                    submitExecutorTask(paginationExecutor, new Runnable() {
                        @Override
                        public void run() {
                            List<Quote> stored = dbHelper.getQuotesForBook(bookUuid);
                            boolean resolvedAny = false;
                            for (int i = 0; i < stored.size(); i++) {
                                Quote q = stored.get(i);
                                if (q.endOffset <= q.startOffset && q.text != null && !q.text.trim().isEmpty()) {
                                    if (resolveQuotePositionInBookSync(q) != null) {
                                        resolvedAny = true;
                                    }
                                }
                            }
                            if (resolvedAny) {
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (isFinishing() || isActivityDestroyedCompat()) return;
                                        invalidateChapterQuotesCache();
                                        refreshCanvasChapterQuotes(true);
                                    }
                                });
                            }
                        }
                    });
                }
            }

            @Override
            public void onError(String errorMessage) {
                // Игнорируем ошибку сети, локальные цитаты доступны автономно
            }
        });
    }

    private float getReadablePopupTextSizeSp() {
        int bookSp = (typographyConfig != null) ? typographyConfig.getFontSizeSp() : 18;
        return Math.max(16.0f, Math.min(24.0f, bookSp * 0.85f));
    }

    private static String formatQuotedPreview(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.isEmpty()) return "";
        if ((t.startsWith("«") && t.endsWith("»")) || (t.startsWith("\"") && t.endsWith("\""))) {
            return t;
        }
        return "«" + t + "»";
    }

    private void showTextSelectionActionDialog(final String selectedText, final int startOffset, final int endOffset) {
        if (isFinishing() || isActivityDestroyedCompat() || selectedText == null || selectedText.trim().isEmpty()) {
            if (readerCanvas != null) readerCanvas.clearSelection();
            return;
        }
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);

        final DisplayMetrics dm = getResources().getDisplayMetrics();
        final float density = dm.density;
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int padH = (int) (10 * density);
        int padV = (int) (10 * density);
        root.setPadding(padH, padV, padH, padV);

        TextView titleView = new TextView(this);
        titleView.setText("Выделенный фрагмент");
        titleView.setTextSize(16.5f);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        root.addView(titleView);

        View divider = new View(this);
        divider.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(2, 2 * density));
        divLp.setMargins(0, (int) (5 * density), 0, (int) (7 * density));
        root.addView(divider, divLp);

        // Высококонтрастный превью-блок с вертикальной полосой и крупным чисто-чёрным шрифтом
        LinearLayout previewBox = new LinearLayout(this);
        previewBox.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pbLp.setMargins(0, 0, 0, (int) (8 * density));
        previewBox.setLayoutParams(pbLp);

        View quoteBar = new View(this);
        quoteBar.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams qbLp = new LinearLayout.LayoutParams((int) Math.max(3, 3 * density), ViewGroup.LayoutParams.MATCH_PARENT);
        qbLp.setMargins(0, (int) (2 * density), (int) (8 * density), (int) (2 * density));
        previewBox.addView(quoteBar, qbLp);

        TextView previewView = new TextView(this);
        previewView.setText(formatQuotedPreview(selectedText));
        previewView.setTextSize(Math.max(15.5f, Math.min(20.0f, getReadablePopupTextSizeSp())));
        previewView.setTypeface(null, Typeface.NORMAL);
        previewView.getPaint().setFakeBoldText(true);
        previewView.setTextColor(Color.BLACK);
        previewView.setLineSpacing(2f, 1.22f);
        previewView.setMaxLines(6);
        previewView.setEllipsize(TextUtils.TruncateAt.END);
        previewBox.addView(previewView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        root.addView(previewBox);

        int btnHeight = (int) (40 * density);
        int btnGap = (int) (5 * density);

        Button btnSaveQuote = new Button(this);
        btnSaveQuote.setText("Сохранить цитату");
        btnSaveQuote.setTextSize(14.5f);
        btnSaveQuote.setTypeface(null, Typeface.BOLD);
        btnSaveQuote.setTextColor(Color.BLACK);
        btnSaveQuote.setBackgroundResource(R.drawable.btn_eink_primary);
        btnSaveQuote.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams bLp1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, btnHeight);
        bLp1.setMargins(0, 0, 0, btnGap);
        btnSaveQuote.setLayoutParams(bLp1);
        btnSaveQuote.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                saveSelectedQuote(selectedText.trim(), "", startOffset, endOffset);
            }
        });
        root.addView(btnSaveQuote);

        Button btnAddNote = new Button(this);
        btnAddNote.setText("Сохранить с заметкой");
        btnAddNote.setTextSize(14.5f);
        btnAddNote.setTypeface(null, Typeface.BOLD);
        btnAddNote.setTextColor(Color.BLACK);
        btnAddNote.setBackgroundResource(R.drawable.btn_eink);
        btnAddNote.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams bLp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, btnHeight);
        bLp2.setMargins(0, 0, 0, btnGap);
        btnAddNote.setLayoutParams(bLp2);
        btnAddNote.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                showQuoteNoteDialog(selectedText.trim(), startOffset, endOffset);
            }
        });
        root.addView(btnAddNote);

        Button btnCopy = new Button(this);
        btnCopy.setText("Копировать текст");
        btnCopy.setTextSize(14.5f);
        btnCopy.setTypeface(null, Typeface.BOLD);
        btnCopy.setTextColor(Color.BLACK);
        btnCopy.setBackgroundResource(R.drawable.btn_eink);
        btnCopy.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams bLp3 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, btnHeight);
        bLp3.setMargins(0, 0, 0, btnGap);
        btnCopy.setLayoutParams(bLp3);
        btnCopy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                try {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("quote", selectedText.trim()));
                    }
                    EinkNotice.show(ReaderActivity.this, "Цитаты", "Текст скопирован в буфер обмена.");
                } catch (Throwable ignored) {}
                if (readerCanvas != null) readerCanvas.clearSelection();
            }
        });
        root.addView(btnCopy);

        Button btnCancel = new Button(this);
        btnCancel.setText("Отмена");
        btnCancel.setTextSize(14.5f);
        btnCancel.setTypeface(null, Typeface.BOLD);
        btnCancel.setTextColor(Color.BLACK);
        btnCancel.setBackgroundResource(R.drawable.btn_eink);
        btnCancel.setPadding(0, 0, 0, 0);
        btnCancel.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, btnHeight));
        btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                if (readerCanvas != null) readerCanvas.clearSelection();
            }
        });
        root.addView(btnCancel);

        dialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface d) {
                if (readerCanvas != null) readerCanvas.clearSelection();
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialogs.remove(dialog);
                if (!isFinishing() && !isActivityDestroyedCompat()) {
                    EpdController.requestFullRefresh(ReaderActivity.this, null);
                }
            }
        });

        final int targetW = Math.min((int) (dm.widthPixels * 0.94), (int) (540 * density));
        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(targetW, ViewGroup.LayoutParams.WRAP_CONTENT));
        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        EpdController.requestFullRefresh(ReaderActivity.this, root);
    }

    private void showQuoteNoteDialog(final String selectedText, final int startOffset, final int endOffset) {
        if (isFinishing() || isActivityDestroyedCompat()) return;
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float density = dm.density;
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (10 * density);
        root.setPadding(pad, pad, pad, pad);

        TextView titleView = new TextView(this);
        titleView.setText("Заметка к цитате");
        titleView.setTextSize(16.5f);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setPadding(0, 0, 0, (int) (6 * density));
        root.addView(titleView);

        final EditText input = new EditText(this);
        input.setHint("Введите комментарий...");
        input.setTextSize(15.5f);
        input.setTextColor(Color.BLACK);
        input.setMinLines(2);
        input.setMaxLines(5);
        root.addView(input);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rLp.setMargins(0, (int) (10 * density), 0, 0);
        btnRow.setLayoutParams(rLp);

        Button btnSave = new Button(this);
        btnSave.setText("Сохранить");
        btnSave.setTextSize(14.5f);
        btnSave.setTypeface(null, Typeface.BOLD);
        btnSave.setTextColor(Color.BLACK);
        btnSave.setBackgroundResource(R.drawable.btn_eink_primary);
        btnSave.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(0, (int) (40 * density), 1.0f);
        bLp.setMargins(0, 0, (int) (4 * density), 0);
        btnSave.setLayoutParams(bLp);
        btnSave.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                saveSelectedQuote(selectedText, input.getText().toString().trim(), startOffset, endOffset);
            }
        });
        btnRow.addView(btnSave);

        Button btnCancel = new Button(this);
        btnCancel.setText("Отмена");
        btnCancel.setTextSize(14.5f);
        btnCancel.setTypeface(null, Typeface.BOLD);
        btnCancel.setTextColor(Color.BLACK);
        btnCancel.setBackgroundResource(R.drawable.btn_eink);
        btnCancel.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, (int) (40 * density), 1.0f);
        cLp.setMargins((int) (4 * density), 0, 0, 0);
        btnCancel.setLayoutParams(cLp);
        btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                if (readerCanvas != null) readerCanvas.clearSelection();
            }
        });
        btnRow.addView(btnCancel);
        root.addView(btnRow);

        dialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface d) {
                if (readerCanvas != null) readerCanvas.clearSelection();
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialogs.remove(dialog);
                if (!isFinishing() && !isActivityDestroyedCompat()) {
                    EpdController.requestFullRefresh(ReaderActivity.this, null);
                }
            }
        });

        int targetW = Math.min((int) (dm.widthPixels * 0.94), (int) (540 * density));
        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(targetW, ViewGroup.LayoutParams.WRAP_CONTENT));
        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        EpdController.requestFullRefresh(ReaderActivity.this, root);
    }

    private void saveSelectedQuote(String selectedText, String note, int startOffset, int endOffset) {
        final Quote q = new Quote();
        q.bookUuid = bookUuid;
        q.chapterIndex = currentChapterIndex;
        q.startOffset = Math.max(0, startOffset);
        q.endOffset = Math.max(q.startOffset, endOffset);
        q.text = selectedText;
        q.note = note != null ? note : "";
        q.createdAt = System.currentTimeMillis();
        q.synced = false;

        int parIdx = calculateCurrentParagraphIndex();
        if (chapters != null && currentChapterIndex >= 0 && currentChapterIndex < chapters.size()) {
            String rawChText = chapterTextMemoryCache.get(currentChapterIndex);
            if (rawChText != null && !rawChText.isEmpty() && q.startOffset > 0) {
                int pCount = 0;
                int lim = Math.min(q.startOffset, rawChText.length());
                for (int i = 0; i < lim; i++) {
                    if (rawChText.charAt(i) == '\n') pCount++;
                }
                parIdx = pCount;
            }
            int localOffset = calculateLocalOffsetInParagraph(q.startOffset);
            q.cfi = buildOutgoingCfiForOffset(currentChapterIndex, q.startOffset, parIdx, localOffset);
        }
        q.percent = calculateCurrentGlobalPercent();

        final long localId = dbHelper.insertQuote(q);
        invalidateChapterQuotesCache();
        refreshCanvasChapterQuotes(true);
        if (readerCanvas != null) {
            readerCanvas.clearSelection();
        }
        EinkNotice.show(this, "Цитаты", "Цитата сохранена.");

        if (!isLocalOnlyBook && apiClient != null && localId > 0) {
            apiClient.createBookQuote(q, new YandexBooksApiClient.ApiCallback<String>() {
                @Override
                public void onSuccess(String remoteUuid) {
                    dbHelper.markQuoteSynced(localId, remoteUuid);
                }

                @Override
                public void onError(String errorMessage) {
                    // Сохранена локально
                }
            });
        }
    }

    private void exportBookQuotesToFile(List<Quote> quotesList) {
        if (quotesList == null || quotesList.isEmpty()) {
            EinkNotice.show(this, "Экспорт цитат", "Нет сохраненных цитат для экспорта.");
            return;
        }
        try {
            File extDir = android.os.Environment.getExternalStorageDirectory();
            File quotesDir = (extDir != null && extDir.canWrite())
                    ? new File(extDir, "Books/YandexBooks/Quotes")
                    : new File(getExternalFilesDir(null), "Quotes");
            if (!quotesDir.exists()) {
                quotesDir.mkdirs();
            }
            String safeTitle = (bookTitle != null && !bookTitle.trim().isEmpty())
                    ? bookTitle.replaceAll("[\\\\/:*?\"<>|\\s]+", "_")
                    : bookUuid;
            if (safeTitle.length() > 64) safeTitle = safeTitle.substring(0, 64);
            File outFile = new File(quotesDir, safeTitle + "_quotes.md");

            StringBuilder sb = new StringBuilder();
            sb.append("# Цитаты: ").append(bookTitle != null ? bookTitle : bookUuid).append("\n\n");
            SimpleDateFormat sdf = new SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault());
            for (int i = 0; i < quotesList.size(); i++) {
                Quote q = quotesList.get(i);
                sb.append("## ").append(i + 1).append(". Глава ").append(q.chapterIndex + 1)
                        .append(" (").append(sdf.format(new Date(q.createdAt > 0 ? q.createdAt : System.currentTimeMillis()))).append(")\n");
                sb.append("> ").append(q.text != null ? q.text : "").append("\n\n");
                if (q.note != null && !q.note.trim().isEmpty()) {
                    sb.append("**Заметка:** ").append(q.note.trim()).append("\n\n");
                }
            }
            java.io.FileOutputStream fos = null;
            try {
                fos = new java.io.FileOutputStream(outFile);
                fos.write(sb.toString().getBytes("UTF-8"));
                fos.flush();
            } finally {
                if (fos != null) {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(fos);
                }
            }

            EinkNotice.show(this, "Экспорт цитат", "Сохранено в файл:\n" + outFile.getAbsolutePath());
        } catch (Throwable t) {
            EinkNotice.show(this, "Экспорт цитат", "Ошибка экспорта: " + t.getMessage());
        }
    }

    private void loadBookFootnotesAsync() {
        if (bookUuid == null || bookUuid.isEmpty() || cacheManager == null) return;
        cacheManager.setExtrasReadyListener(bookUuid, new CacheManager.ExtrasReadyListener() {
            @Override
            public void onExtrasReady(final java.util.Map<String, String> footnotes, final java.util.Map<String, String> epubFonts) {
                if (isFinishing() || readerCanvas == null) return;
                if (footnotes != null && !footnotes.isEmpty()) {
                    readerCanvas.setFootnotes(footnotes);
                }
                if (typographyConfig != null && typographyConfig.isUseEpubFonts()
                        && epubFonts != null && !epubFonts.isEmpty()) {
                    readerCanvas.setEpubFontPaths(epubFonts);
                    if (currentChapterIndex >= 0 && chapters != null && currentChapterIndex < chapters.size()) {
                        loadChapter(currentChapterIndex, currentPageIndex);
                    }
                }
            }
        });
        submitExecutorTask(prepaginationExecutor, new Runnable() {
            @Override
            public void run() {
                final Map<String, String> notes = cacheManager.ensureFootnotesExtractedSync(bookUuid);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (readerCanvas != null && notes != null && !notes.isEmpty()) {
                            readerCanvas.setFootnotes(notes);
                        }
                    }
                });
            }
        });
    }

    private void offerAudioSyncIfNewer(final ReadingProgress cloudProgress) {
        if (audioSyncPromptShown || cloudProgress == null || chapters == null || chapters.isEmpty()) return;
        if (cloudProgress.getLinkedAudioUuid() == null || cloudProgress.getLinkedAudioUuid().isEmpty()) return;
        if (!appSettings.isAudioSyncEnabled()) return;

        final double audioPct = cloudProgress.getAudioPercent();
        long audioTs = cloudProgress.getAudioUpdatedAt();
        if (audioPct <= 0.0 || audioPct >= 99.0) return;

        ReadingProgress local = dbHelper.getProgress(bookUuid);
        long localTs = (local != null) ? local.getTimestamp() : 0L;
        double curPercent = calculateCurrentGlobalPercent();
        if (audioTs > 0 && localTs > 0 && audioTs <= localTs) return;
        if (Math.abs(audioPct - curPercent) < 2.0) return;

        audioSyncPromptShown = true;
        String msg = String.format(Locale.getDefault(),
                "Вы слушали аудиоверсию этой книги до %.0f%%.\n\nПерейти к этому месту в тексте?",
                audioPct);
        EinkNotice.showConfirm(ReaderActivity.this, "Синхронизация с аудио", msg, "Перейти к аудио", "Остаться",
                new Runnable() {
                    @Override
                    public void run() {
                        ReadingProgress audioJump = new ReadingProgress(
                                cloudProgress.getBookUuid(),
                                audioPct,
                                -1,
                                0,
                                0,
                                cloudProgress.getAudioUpdatedAt() > 0 ? cloudProgress.getAudioUpdatedAt() : System.currentTimeMillis()
                        );
                        audioJump.setLibraryCardId(cloudProgress.getLibraryCardId());
                        audioJump.setDocumentUuid(cloudProgress.getDocumentUuid());
                        audioJump.setLinkedAudioUuid(cloudProgress.getLinkedAudioUuid());
                        audioJump.setAudioPercent(audioPct);
                        audioJump.setAudioUpdatedAt(cloudProgress.getAudioUpdatedAt());
                        audioJump.setCfi(null);
                        userHasInteracted = true;
                        pendingDeferredSave = true;
                        navigateToResolvedProgress(audioJump, -1, 0, audioPct);
                    }
                },
                null);
    }

    private void loadChapter(final int index) {
        loadChapter(index, 0);
    }

    private void loadChapter(final int index, final int targetPage) {
        loadChapterInternal(index, -1.0, targetPage, -1);
    }

    private void loadChapterWithFraction(final int index, final double anchorFraction) {
        loadChapterInternal(index, anchorFraction, 0, -1);
    }

    private void loadChapterAtCharOffset(final int index, final int targetCharOffset) {
        loadChapterInternal(index, -1.0, 0, targetCharOffset);
    }

    private void loadChapterAtParagraph(final int index, final int targetParagraph) {
        if (chapters == null || chapters.isEmpty()) return;
        if (index < 0 || index >= chapters.size()) return;
        currentChapterIndex = index;
        loadChapterInternal(index, -1.0, 0, -1, targetParagraph);
    }

    private int findParagraphOffset(String rawText, int targetParagraph) {
        if (rawText == null || rawText.isEmpty() || targetParagraph <= 0) return 0;
        int parCount = 0;
        int len = rawText.length();
        for (int i = 0; i < len; i++) {
            if (rawText.charAt(i) == '\n') {
                parCount++;
                if (parCount >= targetParagraph) {
                    return Math.min(i + 1, len - 1);
                }
            }
        }
        return Math.max(0, len - 1);
    }

    private void loadChapterInternal(final int index, final double anchorFraction, final int targetPage, final int targetCharOffset) {
        loadChapterInternal(index, anchorFraction, targetPage, targetCharOffset, -1);
    }

    private void loadChapterInternal(final int index, final double anchorFraction, final int targetPage, final int targetCharOffset, final int targetParagraph) {
        if (chapters == null || chapters.isEmpty()) return;
        if (index < 0 || index >= chapters.size()) return;
        currentChapterIndex = index;

        // 1. ПРОВЕРКА ВНУТРИПАМЯТНОГО КЭША (МГНОВЕННЫЙ ПЕРЕХОД < 5 МС БЕЗ ЗАДЕРЖКИ)
        if (chapterPagesMemoryCache.containsKey(index)) {
            final List<TextPaginator.Page> cachedPages = chapterPagesMemoryCache.get(index);
            final String cachedText = chapterTextMemoryCache.get(index);
            if (cachedPages != null && !cachedPages.isEmpty()) {
                paginationTaskId.incrementAndGet();
                isPaginating = false;
                hideLoadingOverlay();
                currentPages = cachedPages;
                if (chapterPageCounts != null && index < chapterPageCounts.length) {
                    chapterPageCounts[index] = currentPages.size();
                }
                if (chapterPageExact != null && index < chapterPageExact.length) {
                    chapterPageExact[index] = true;
                }
                syncPrepagCacheForRealCanvasDimsIfNeeded();
                updateCalibratedAvgCharsPerPage();
                recalculateTotalBookPages();
                int effectiveCharOffset = targetCharOffset;
                if (effectiveCharOffset < 0 && targetParagraph > 0 && cachedText != null) {
                    effectiveCharOffset = findParagraphOffset(cachedText, targetParagraph);
                }
                resolveTargetPagePosition(targetPage, effectiveCharOffset, anchorFraction, cachedText);
                if (readerCanvas != null) {
                    readerCanvas.setTypographyConfig(typographyConfig);
                }
                renderCurrentPage();
                updateMenuControls();
                isInitialLoading = false;
                if (pendingDeferredGatedSave) {
                    pendingDeferredGatedSave = false;
                    pendingDeferredSave = false;
                    if (userHasInteracted
                            || com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance().getCumulativeBookActiveMs()
                            >= com.onyx.yandexbooks.core.sync.ProgressOutboxController.AUTO_ADD_ACTIVE_MS) {
                        saveProgress();
                    }
                } else if (pendingDeferredSave && userHasInteracted) {
                    pendingDeferredSave = false;
                    saveLocalProgressOnly();
                    scheduleAutoSaveProgress();
                }
                preloadAdjacentChapters(index);
                return;
            }
        }

        isPaginating = true;

        final Chapter ch = chapters.get(index);
        final String chId = ch.getId();
        final String chTitle = ch.getTitle();

        final TypographyConfig configCopy = cloneTypographyConfig(typographyConfig);
        final Paint paint = readerCanvas.buildPaintForConfig(configCopy);
        final TextPaginator.StyleMeasurer styleMeasurer = readerCanvas.createStyleMeasurerForConfig(configCopy, paint);

        int w = readerCanvas.getWidth();
        int h = readerCanvas.getHeight();
        if (w <= 0 || h <= 0) {
            w = getResources().getDisplayMetrics().widthPixels;
            h = getResources().getDisplayMetrics().heightPixels;
        }
        final int screenWidth = w;
        final int screenHeight = h;
        lastPaginatedWidth = w;
        lastPaginatedHeight = h;

        final long taskId = paginationTaskId.incrementAndGet();

        boolean enqueued = submitExecutorTask(paginationExecutor, new Runnable() {
            @Override
            public void run() {
                try {
                    // 1. ЧТЕНИЕ ТЕКСТА ГЛАВЫ ИЗ RAM-КЭША ИЛИ ДИСКА В ФОНОВОМ ПОТОКЕ
                    String text = chapterTextMemoryCache.get(index);
                    if (text == null) {
                        text = cacheManager.loadChapter(bookUuid, chId);
                    }
                    if (text == null) {
                        text = cacheManager.loadChapter(bookUuid, String.valueOf(index));
                    }

                    if (text == null || text.trim().isEmpty()) {
                        String title = chTitle;
                        if (title == null || title.trim().isEmpty() || title.startsWith("ch_") || title.startsWith("ch-")) {
                            title = "";
                        }
                        text = title;
                    }

                    final String rawText = text;
                    chapterTextMemoryCache.put(index, rawText);

                    if (!chapterDomBlocksMemoryCache.containsKey(index) && cacheManager != null && bookUuid != null) {
                        try {
                            File epubFile = cacheManager.getEpubFile(bookUuid);
                            if (epubFile != null && epubFile.exists() && epubFile.length() > 0) {
                                List<EpubParser.DomBlockStep> domBlocks = EpubParser.extractChapterDomBlocks(
                                        epubFile, ch.getOriginalOpfSpineIndex(), ch.getOpfItemId());
                                if (domBlocks != null && !domBlocks.isEmpty()) {
                                    chapterDomBlocksMemoryCache.put(index, domBlocks);
                                }
                            }
                        } catch (Throwable ignored) {}
                    }

                    int cfiCharOffset = targetCharOffset;
                    if (cfiCharOffset < 0 && targetPage <= 0 && pendingInitialCfiForLocalOpen != null) {
                        String initCfi = pendingInitialCfiForLocalOpen;
                        pendingInitialCfiForLocalOpen = null;
                        int[] domTarget = resolveCloudCfiTargetSync(initCfi, index, Math.max(0, targetParagraph));
                        if (domTarget != null) {
                            if (domTarget[0] >= 0 && domTarget[0] != index && domTarget[0] < chapters.size()) {
                                final int switchCh = domTarget[0];
                                final int switchOff = Math.max(0, domTarget[2]);
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (!isFinishing() && taskId == paginationTaskId.get()) {
                                            loadChapterAtCharOffset(switchCh, switchOff);
                                        }
                                    }
                                });
                                return;
                            } else if (domTarget[2] >= 0) {
                                cfiCharOffset = domTarget[2];
                            }
                        }
                    }
                    final int effectiveTargetCharOffset = cfiCharOffset;

                    // 1.5 APPLE-ПОДХОД: для больших глав (> 8 КБ) сначала мгновенно показываем 1 видимую страницу (~10 мс),
                    // пока полная пагинация всей главы дорабатывает в фоне (включая переходы между главами)
                    if (rawText.length() > 8000 && targetPage != -999) {
                        int quickOffset = -1;
                        if (effectiveTargetCharOffset >= 0) {
                            quickOffset = effectiveTargetCharOffset;
                        } else if (targetParagraph > 0) {
                            quickOffset = findParagraphOffset(rawText, targetParagraph);
                        } else if (anchorFraction >= 0.0 && anchorFraction <= 1.0) {
                            quickOffset = mapCleanFractionToRawOffset(rawText, anchorFraction);
                        } else if (targetPage == 0) {
                            quickOffset = 0;
                        }
                        if (quickOffset >= 0 && taskId == paginationTaskId.get()) {
                            final int finalQuickOffset = quickOffset;
                            final TextPaginator.Page firstScreenPage = paginator.paginateSinglePageFromOffset(
                                    rawText, quickOffset, screenWidth, screenHeight, paint, configCopy);
                            if (firstScreenPage != null && taskId == paginationTaskId.get()) {
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (taskId != paginationTaskId.get() || readerCanvas == null) return;
                                        hideLoadingOverlay();
                                        double estCharsPerPage = Math.max(200.0, avgCharsPerPage);
                                        int estChPages = (chapterPageCounts != null && index < chapterPageCounts.length && chapterPageCounts[index] > 0)
                                                ? chapterPageCounts[index]
                                                : Math.max(1, (int) Math.round(rawText.length() / estCharsPerPage));
                                        currentPageIndex = Math.max(0, Math.min(estChPages - 1, (int) Math.round(finalQuickOffset / estCharsPerPage)));
                                        recalculateTotalBookPages();
                                        readerCanvas.setTypographyConfig(typographyConfig);
                                        String title = getActiveChapterTitle();
                                        double percent = calculateStablePercentForChapterPos(
                                                currentChapterIndex,
                                                firstScreenPage.endCharOffset,
                                                rawText.length(),
                                                currentPageIndex,
                                                estChPages
                                        );
                                        int totalCh = chapters != null ? chapters.size() : 1;
                                        readerCanvas.setPage(
                                                firstScreenPage,
                                                globalPageIndex,
                                                totalBookPages,
                                                title,
                                                currentChapterIndex,
                                                totalCh,
                                                percent,
                                                Math.min(currentPageIndex + 1, estChPages),
                                                estChPages
                                        );
                                    }
                                });
                            }
                        }
                    }

                    // 2. ПОЛНАЯ ОТМЕНЯЕМАЯ ПАГИНАЦИЯ ГЛАВЫ В ФОНОВОМ ПОТОКЕ
                    final List<TextPaginator.Page> pages = paginator.paginateCancellable(
                            rawText,
                            screenWidth,
                            screenHeight,
                            paint,
                            styleMeasurer,
                            configCopy,
                            paginationTaskId,
                            taskId
                    );

                    if (pages == null || taskId != paginationTaskId.get()) {
                        return;
                    }

                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (taskId != paginationTaskId.get()) {
                                return;
                            }
                            isPaginating = false;
                            hideLoadingOverlay();
                            currentPages = pages;

                            if (currentPages != null && !currentPages.isEmpty()) {
                                chapterPagesMemoryCache.put(index, pages);
                                chapterTextMemoryCache.put(index, rawText);
                                pruneMemoryCache(index);

                                if (chapterPageCounts != null && currentChapterIndex < chapterPageCounts.length) {
                                    chapterPageCounts[currentChapterIndex] = currentPages.size();
                                }
                                if (chapterPageExact != null && currentChapterIndex < chapterPageExact.length) {
                                    chapterPageExact[currentChapterIndex] = true;
                                }
                                syncPrepagCacheForRealCanvasDimsIfNeeded();
                                updateCalibratedAvgCharsPerPage();
                                recalculateTotalBookPages();
                                int resolvedCharOff = effectiveTargetCharOffset;
                                if (resolvedCharOff < 0 && targetParagraph > 0 && rawText != null) {
                                    resolvedCharOff = findParagraphOffset(rawText, targetParagraph);
                                }
                                resolveTargetPagePosition(targetPage, resolvedCharOff, anchorFraction, rawText);
                            }

                            if (readerCanvas != null) {
                                readerCanvas.setTypographyConfig(typographyConfig);
                            }
                            renderCurrentPage();
                            updateMenuControls();
                            isInitialLoading = false;
                            if (pendingDeferredGatedSave) {
                                pendingDeferredGatedSave = false;
                                pendingDeferredSave = false;
                                if (userHasInteracted
                                        || com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance().getCumulativeBookActiveMs()
                                        >= com.onyx.yandexbooks.core.sync.ProgressOutboxController.AUTO_ADD_ACTIVE_MS) {
                                    saveProgress();
                                }
                            } else if (pendingDeferredSave && userHasInteracted) {
                                pendingDeferredSave = false;
                                saveLocalProgressOnly();
                                scheduleAutoSaveProgress();
                            }
                            preloadAdjacentChapters(index);
                        }
                    });
                } catch (Throwable t) {
                    android.util.Log.e("ReaderActivity", "Pagination background error", t);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            isPaginating = false;
                            hideLoadingOverlay();
                        }
                    });
                }
            }
        });
        if (!enqueued) {
            isPaginating = false;
        }
    }

    private void resolveTargetPagePosition(int targetPage, int targetCharOffset, double anchorFraction, String rawText) {
        if (currentPages == null || currentPages.isEmpty()) {
            currentPageIndex = 0;
            return;
        }
        if (targetPage == -999) {
            currentPageIndex = Math.max(0, currentPages.size() - 1);
        } else if (targetCharOffset >= 0) {
            int resolvedP = 0;
            boolean found = false;
            for (int i = 0; i < currentPages.size(); i++) {
                TextPaginator.Page p = currentPages.get(i);
                boolean inPage = (i == currentPages.size() - 1)
                        ? (targetCharOffset >= p.startCharOffset && targetCharOffset <= p.endCharOffset)
                        : (targetCharOffset >= p.startCharOffset && targetCharOffset < p.endCharOffset);
                if (inPage) {
                    resolvedP = i;
                    found = true;
                    break;
                }
            }
            if (!found) {
                if (targetCharOffset >= currentPages.get(currentPages.size() - 1).endCharOffset) {
                    resolvedP = currentPages.size() - 1;
                } else {
                    resolvedP = 0;
                }
            }
            currentPageIndex = resolvedP;
        } else if (anchorFraction >= 0.0 && rawText != null && rawText.length() > 0) {
            int charOff = mapCleanFractionToRawOffset(rawText, anchorFraction);
            int resolvedP = 0;
            boolean found = false;
            for (int i = 0; i < currentPages.size(); i++) {
                TextPaginator.Page p = currentPages.get(i);
                boolean inPage = (i == currentPages.size() - 1)
                        ? (charOff >= p.startCharOffset && charOff <= p.endCharOffset)
                        : (charOff >= p.startCharOffset && charOff < p.endCharOffset);
                if (inPage) {
                    resolvedP = i;
                    found = true;
                    break;
                }
            }
            if (!found) {
                if (charOff >= currentPages.get(currentPages.size() - 1).endCharOffset) {
                    resolvedP = currentPages.size() - 1;
                } else {
                    resolvedP = 0;
                }
            }
            currentPageIndex = resolvedP;
        } else if (targetPage >= 0) {
            currentPageIndex = Math.min(targetPage, currentPages.size() - 1);
        } else if (currentPageIndex >= currentPages.size()) {
            currentPageIndex = Math.max(0, currentPages.size() - 1);
        }
        if (currentPageIndex < 0) currentPageIndex = 0;
        if (currentPageIndex >= currentPages.size()) currentPageIndex = Math.max(0, currentPages.size() - 1);
    }

    private void preloadAdjacentChapters(final int curIndex) {
        if (chapters == null || chapters.isEmpty() || readerCanvas == null) return;
        final long preloadTaskId = paginationTaskId.get();
        final TypographyConfig cfgSnapshot = cloneTypographyConfig(typographyConfig);
        final Paint paintSnapshot = readerCanvas.buildPaintForConfig(cfgSnapshot);
        final TextPaginator.StyleMeasurer measurerSnapshot = readerCanvas.createStyleMeasurerForConfig(cfgSnapshot, paintSnapshot);
        int wInit = lastPaginatedWidth > 0 ? lastPaginatedWidth : readerCanvas.getWidth();
        int hInit = lastPaginatedHeight > 0 ? lastPaginatedHeight : readerCanvas.getHeight();
        if (wInit <= 0 || hInit <= 0) {
            wInit = getResources().getDisplayMetrics().widthPixels;
            hInit = getResources().getDisplayMetrics().heightPixels;
        }
        final int snapW = wInit;
        final int snapH = hInit;
        final int chaptersSizeSnap = chapters.size();
        final int[] adj = new int[]{curIndex + 1, curIndex - 1};
        for (final int targetIdx : adj) {
            if (targetIdx >= 0 && targetIdx < chaptersSizeSnap) {
                if (!chapterPagesMemoryCache.containsKey(targetIdx)) {
                    final Chapter ch = chapters.get(targetIdx);
                    final String chId = ch.getId();
                    final String chTitle = ch.getTitle();
                    final int opfSpine = ch.getOriginalOpfSpineIndex();
                    final String opfItemId = ch.getOpfItemId();
                    submitExecutorTask(paginationExecutor, new Runnable() {
                        @Override
                        public void run() {
                            try {
                                if (preloadTaskId != paginationTaskId.get() || isFinishing()) return;
                                if (chapterPagesMemoryCache.containsKey(targetIdx)) return;
                                if (cacheManager == null || bookUuid == null) return;
                                String text = cacheManager.loadChapter(bookUuid, chId);
                                if (text == null) text = cacheManager.loadChapter(bookUuid, String.valueOf(targetIdx));
                                if (text == null || text.trim().isEmpty()) {
                                    text = (chTitle != null && !chTitle.startsWith("ch_")) ? chTitle : "";
                                }

                                final List<TextPaginator.Page> pages = paginator.paginateCancellable(
                                        text, snapW, snapH, paintSnapshot, measurerSnapshot, cfgSnapshot, paginationTaskId, preloadTaskId);
                                if (pages != null && !pages.isEmpty() && preloadTaskId == paginationTaskId.get()) {
                                    if (!chapterDomBlocksMemoryCache.containsKey(targetIdx) && preloadTaskId == paginationTaskId.get()) {
                                        try {
                                            File epubFile = cacheManager.getEpubFile(bookUuid);
                                            if (epubFile != null && epubFile.exists() && epubFile.length() > 0) {
                                                List<EpubParser.DomBlockStep> domBlocks = EpubParser.extractChapterDomBlocks(
                                                        epubFile, opfSpine, opfItemId);
                                                if (domBlocks != null && !domBlocks.isEmpty()) {
                                                    chapterDomBlocksMemoryCache.put(targetIdx, domBlocks);
                                                }
                                            }
                                        } catch (Throwable ignored) {}
                                    }
                                    if (preloadTaskId == paginationTaskId.get()) {
                                        chapterTextMemoryCache.put(targetIdx, text);
                                        chapterPagesMemoryCache.put(targetIdx, pages);
                                    }
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (preloadTaskId != paginationTaskId.get() || isFinishing()) return;
                                            if (chapterPageCounts != null && targetIdx < chapterPageCounts.length) {
                                                chapterPageCounts[targetIdx] = pages.size();
                                            }
                                            if (chapterPageExact != null && targetIdx < chapterPageExact.length) {
                                                chapterPageExact[targetIdx] = true;
                                            }
                                        }
                                    });
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                }
            }
        }
    }

    private void pruneMemoryCache(int curIndex) {
        if (chapterPagesMemoryCache.size() > 5) {
            Iterator<Integer> it = chapterPagesMemoryCache.keySet().iterator();
            while (it.hasNext()) {
                int key = it.next();
                if (Math.abs(key - curIndex) > 2) {
                    it.remove();
                    chapterTextMemoryCache.remove(key);
                    chapterDomBlocksMemoryCache.remove(key);
                }
            }
        }
    }

    private void displayChapterText(String rawText, String title) {
        displayChapterText(rawText, title, -1.0, 0, -1);
    }

    private void displayChapterText(final String rawText, final String title, final double anchorFraction, final int targetPage) {
        displayChapterText(rawText, title, anchorFraction, targetPage, -1);
    }

    private void displayChapterText(final String rawText, final String title, final double anchorFraction, final int targetPage, final int targetCharOffset) {
        isPaginating = true;
        // Синхронизируем конфигурацию с холстом
        readerCanvas.setTypographyConfig(typographyConfig);

        final Paint paint = new Paint(readerCanvas.getTextPaint());

        int w = readerCanvas.getWidth();
        int h = readerCanvas.getHeight();
        if (w <= 0 || h <= 0) {
            w = getResources().getDisplayMetrics().widthPixels;
            h = getResources().getDisplayMetrics().heightPixels;
        }
        final int screenWidth = w;
        final int screenHeight = h;

        final TypographyConfig configCopy = cloneTypographyConfig(typographyConfig);
        final TextPaginator.StyleMeasurer styleMeasurer = readerCanvas.createStyleMeasurerForConfig(configCopy, paint);

        final long taskId = paginationTaskId.incrementAndGet();

        boolean enqueued = submitExecutorTask(paginationExecutor, new Runnable() {
            @Override
            public void run() {
                final List<TextPaginator.Page> pages = paginator.paginateCancellable(
                        rawText,
                        screenWidth,
                        screenHeight,
                        paint,
                        styleMeasurer,
                        configCopy,
                        paginationTaskId,
                        taskId
                );

                if (pages == null || taskId != paginationTaskId.get()) {
                    return;
                }

                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (taskId != paginationTaskId.get()) {
                            return;
                        }
                        isPaginating = false;
                        hideLoadingOverlay();
                        currentPages = pages;

                        if (currentPages != null && !currentPages.isEmpty()) {
                            if (chapterPageCounts != null && currentChapterIndex < chapterPageCounts.length) {
                                chapterPageCounts[currentChapterIndex] = currentPages.size();
                            }
                            if (chapterPageExact != null && currentChapterIndex < chapterPageExact.length) {
                                chapterPageExact[currentChapterIndex] = true;
                            }
                            syncPrepagCacheForRealCanvasDimsIfNeeded();
                            updateCalibratedAvgCharsPerPage();
                            recalculateTotalBookPages();

                            if (targetPage == -999) {
                                currentPageIndex = Math.max(0, currentPages.size() - 1);
                            } else if (targetCharOffset >= 0) {
                                int resolvedP = 0;
                                boolean found = false;
                                for (int i = 0; i < currentPages.size(); i++) {
                                    TextPaginator.Page p = currentPages.get(i);
                                    boolean inPage = (i == currentPages.size() - 1)
                                            ? (targetCharOffset >= p.startCharOffset && targetCharOffset <= p.endCharOffset)
                                            : (targetCharOffset >= p.startCharOffset && targetCharOffset < p.endCharOffset);
                                    if (inPage) {
                                        resolvedP = i;
                                        found = true;
                                        break;
                                    }
                                }
                                if (!found) {
                                    if (!currentPages.isEmpty() && targetCharOffset >= currentPages.get(currentPages.size() - 1).endCharOffset) {
                                        resolvedP = currentPages.size() - 1;
                                    } else {
                                        resolvedP = 0;
                                    }
                                }
                                currentPageIndex = resolvedP;
                            } else if (anchorFraction >= 0.0) {
                                int charOff = EpubFormatting.mapCleanFractionToRawOffset(rawText, anchorFraction);
                                int resolvedP = 0;
                                boolean found = false;
                                for (int i = 0; i < currentPages.size(); i++) {
                                    TextPaginator.Page p = currentPages.get(i);
                                    boolean inPage = (i == currentPages.size() - 1)
                                            ? (charOff >= p.startCharOffset && charOff <= p.endCharOffset)
                                            : (charOff >= p.startCharOffset && charOff < p.endCharOffset);
                                    if (inPage) {
                                        resolvedP = i;
                                        found = true;
                                        break;
                                    }
                                }
                                if (!found) {
                                    if (!currentPages.isEmpty() && charOff >= currentPages.get(currentPages.size() - 1).endCharOffset) {
                                        resolvedP = currentPages.size() - 1;
                                    } else {
                                        resolvedP = 0;
                                    }
                                }
                                currentPageIndex = resolvedP;
                            } else if (targetPage >= 0 && targetPage < currentPages.size()) {
                                currentPageIndex = targetPage;
                            } else if (currentPageIndex >= currentPages.size()) {
                                currentPageIndex = Math.max(0, currentPages.size() - 1);
                            }
                        }

                        renderCurrentPage();
                        updateMenuControls();
                        isInitialLoading = false; // Первичная страница представлена пользователю
                    }
                });
            }
        });
        if (!enqueued) {
            isPaginating = false;
        }
    }

    /**
     * Концепция Apple Books: мгновенная визуализация текущей видимой страницы (~5–15 мс)
     * сразу в момент изменения шрифта/настроек, с последующим фоновым пересчётом всей главы и счётчика страниц книги.
     */
    private void renderInstantViewportPreview(int anchorCharOffset) {
        if (readerCanvas == null || paginator == null || chapters == null || chapters.isEmpty()) return;
        String cachedText = chapterTextMemoryCache.get(currentChapterIndex);
        if (cachedText == null || cachedText.isEmpty()) return;
        try {
            int[] dims = resolveReaderCanvasDims();
            TypographyConfig cfgSnap = cloneTypographyConfig(typographyConfig);
            Paint previewPaint = readerCanvas.buildPaintForConfig(cfgSnap);
            TextPaginator.StyleMeasurer previewMeasurer = readerCanvas.createStyleMeasurerForConfig(cfgSnap, previewPaint);
            TextPaginator.Page previewPage = paginator.paginateSinglePageFromOffset(
                    cachedText, Math.max(0, anchorCharOffset), dims[0], dims[1], previewPaint, previewMeasurer, cfgSnap);
            if (previewPage != null) {
                readerCanvas.setTypographyConfig(typographyConfig);
                String title = getActiveChapterTitle();
                double percent = calculateCurrentGlobalPercent();
                int totalCh = chapters.size();
                int chTotal = (currentPages != null && !currentPages.isEmpty()) ? currentPages.size() : 1;
                readerCanvas.setPage(
                        previewPage,
                        globalPageIndex,
                        totalBookPages,
                        title,
                        currentChapterIndex,
                        totalCh,
                        percent,
                        Math.min(currentPageIndex + 1, chTotal),
                        chTotal
                );
            }
        } catch (Throwable ignored) {}
    }

    private void scheduleDebouncedRepaginate() {
        // 1. Немедленно останавливаем фоновый пересчёт всей книги, чтобы не мешал мгновенной отрисовке
        prepaginationTaskId.incrementAndGet();
        if (pendingPrepagRunnable != null) {
            autoSaveHandler.removeCallbacks(pendingPrepagRunnable);
            pendingPrepagRunnable = null;
        }

        // 2. Фиксируем точную позицию чтения (символьное смещение) до серии нажатий +/-
        if (pendingRepagAnchorCharOffset < 0 && currentPages != null && !currentPages.isEmpty() && currentPageIndex < currentPages.size()) {
            pendingRepagAnchorCharOffset = Math.max(0, currentPages.get(currentPageIndex).startCharOffset);
            pendingRepagAnchorFraction = (double) currentPageIndex / (double) Math.max(1, currentPages.size());
        }

        // 3. МГНОВЕННО визуализируем видимую страницу с новым размером шрифта (0 мс задержки!)
        renderInstantViewportPreview(Math.max(0, pendingRepagAnchorCharOffset));

        // 4. Откладываем полный пересчёт текущей главы и всей книги до паузы после нажатий пользователя
        if (pendingRepagRunnable != null) {
            autoSaveHandler.removeCallbacks(pendingRepagRunnable);
            pendingRepagRunnable = null;
        }
        pendingRepagRunnable = new Runnable() {
            @Override
            public void run() {
                pendingRepagRunnable = null;
                if (isFinishing() || isActivityDestroyedCompat()) {
                    return;
                }
                double anchorFrac = pendingRepagAnchorFraction;
                int anchorChar = pendingRepagAnchorCharOffset;
                pendingRepagAnchorFraction = -1.0;
                pendingRepagAnchorCharOffset = -1;
                repaginateCurrentChapterInternal(anchorFrac, anchorChar, true);
            }
        };
        autoSaveHandler.postDelayed(pendingRepagRunnable, 260L);
    }

    private void repaginateCurrentChapter() {
        int anchorChar = -1;
        if (currentPages != null && !currentPages.isEmpty() && currentPageIndex < currentPages.size()) {
            anchorChar = Math.max(0, currentPages.get(currentPageIndex).startCharOffset);
        }
        // Мгновенный отклик видимой страницы и для других настроек (выравнивание, отступ, межстрочный, шрифт)
        if (anchorChar >= 0) {
            renderInstantViewportPreview(anchorChar);
        }
        repaginateCurrentChapterInternal(-1.0, anchorChar, true);
    }

    private void repaginateCurrentChapterInternal(double anchorOverride, int anchorCharOverride, boolean debouncePrepag) {
        if (pendingConfigRepagRunnable != null && readerCanvas != null) {
            readerCanvas.removeCallbacks(pendingConfigRepagRunnable);
            pendingConfigRepagRunnable = null;
        }
        // Очищаем только свёрстанные страницы, сохраняя сырой текст главы в RAM (0 мс чтения диска!)
        chapterPagesMemoryCache.clear();
        double fraction = anchorOverride;
        if (fraction < 0 && currentPages != null && !currentPages.isEmpty() && currentPageIndex < currentPages.size()) {
            fraction = (double) currentPageIndex / (double) Math.max(1, currentPages.size());
        }
        if (chapters != null && !chapters.isEmpty()) {
            final int[] dims = resolveReaderCanvasDims();
            final String sig = buildPrepagSignature(dims[0], dims[1], typographyConfig);
            if (!sig.equals(currentPrepagConfigSig)) {
                currentPrepagConfigSig = sig;
                int[] cachedCounts = (cacheManager != null && bookUuid != null)
                        ? cacheManager.loadPageCountsCache(bookUuid, sig, chapters.size()) : null;
                if (cachedCounts != null && cachedCounts.length == chapters.size()) {
                    if (chapterPageCounts == null || chapterPageCounts.length != chapters.size()) {
                        chapterPageCounts = new int[chapters.size()];
                    }
                    if (chapterPageExact == null || chapterPageExact.length != chapters.size()) {
                        chapterPageExact = new boolean[chapters.size()];
                    }
                    for (int i = 0; i < chapters.size(); i++) {
                        chapterPageCounts[i] = Math.max(1, cachedCounts[i]);
                        chapterPageExact[i] = true;
                    }
                    updateCalibratedAvgCharsPerPage();
                } else {
                    if (chapterPageExact != null) {
                        for (int i = 0; i < chapterPageExact.length; i++) {
                            chapterPageExact[i] = false;
                        }
                    }
                    avgCharsPerPage = 750.0;
                    scheduleDelayedPrepagination(dims[0], dims[1], sig, debouncePrepag ? 1000L : 500L);
                }
            }
        }
        if (chapters != null && currentChapterIndex >= 0 && currentChapterIndex < chapters.size()) {
            if (anchorCharOverride >= 0) {
                loadChapterInternal(currentChapterIndex, fraction, -1, anchorCharOverride, -1);
            } else {
                loadChapterWithFraction(currentChapterIndex, fraction);
            }
        }
    }

    private double calculateStablePercentForChapterPos(int chIdx, int charOffsetInCh, int chRawLen, int pIdx, int pCount) {
        int totalCh = (chapters != null) ? chapters.size() : 0;
        return ReaderSessionFSM.calculateStablePercent(
                chIdx, totalCh, chapterLengths, totalBookLength,
                charOffsetInCh, chRawLen, pIdx, pCount, globalPageIndex, totalBookPages);
    }

    private double calculateCurrentGlobalPercent() {
        if (totalBookLength > 0 && chapterLengths != null && currentChapterIndex >= 0 && currentChapterIndex < chapterLengths.length) {
            int pCount = (currentPages != null) ? currentPages.size() : 0;
            int charEnd = (currentPages != null && currentPageIndex >= 0 && currentPageIndex < pCount)
                    ? currentPages.get(currentPageIndex).endCharOffset : -1;
            String rawTxt = chapterTextMemoryCache.get(currentChapterIndex);
            int rawLen = (rawTxt != null) ? rawTxt.length() : 0;
            return calculateStablePercentForChapterPos(currentChapterIndex, charEnd, rawLen, currentPageIndex, pCount);
        }
        if (totalBookPages <= 0) return 0.0;
        double p = ((double) globalPageIndex / (double) totalBookPages) * 100.0;
        return Math.min(100.0, Math.max(0.0, p));
    }

    private int mapCleanFractionToRawOffset(String rawText, double anchorFraction) {
        return EpubFormatting.mapCleanFractionToRawOffset(rawText, anchorFraction);
    }

    private String getActiveChapterTitle() {
        if (cachedTocTree != null && !cachedTocTree.isEmpty() && currentChapterIndex >= 0) {
            int currentOffset = (currentPages != null && currentPageIndex < currentPages.size())
                    ? currentPages.get(currentPageIndex).startCharOffset : 0;
            String tocTitle = findActiveTocTitle(cachedTocTree, currentChapterIndex, currentOffset);
            if (tocTitle != null && !tocTitle.trim().isEmpty()) {
                return tocTitle;
            }
        }
        if (chapters != null && currentChapterIndex >= 0 && currentChapterIndex < chapters.size()) {
            String chTitle = chapters.get(currentChapterIndex).getTitle();
            if (chTitle != null && !chTitle.trim().isEmpty() && !chTitle.startsWith("ch_") && !chTitle.startsWith("ch-")) {
                return chTitle;
            }
        }
        return bookTitle != null ? bookTitle : "";
    }

    private String findActiveTocTitle(List<EpubParser.TocNode> nodes, int curSpineIndex, int curCharOffset) {
        EpubParser.TocNode best = findActiveTocNode(nodes, curSpineIndex, curCharOffset);
        return best != null ? best.title : null;
    }

    private EpubParser.TocNode findActiveTocNode(List<EpubParser.TocNode> nodes, int curSpineIndex, int curCharOffset) {
        List<EpubParser.TocNode> flat = new ArrayList<>();
        flattenAllTocNodes(nodes, flat);
        EpubParser.TocNode best = null;
        for (EpubParser.TocNode node : flat) {
            if (node.spineIndex < 0) continue;
            boolean validSameSpine = (node.spineIndex == curSpineIndex && node.charOffset <= curCharOffset);
            boolean earlierSpine = (node.spineIndex < curSpineIndex);
            if (!validSameSpine && !earlierSpine) continue;
            if (best == null
                    || best.spineIndex < node.spineIndex
                    || (best.spineIndex == node.spineIndex && best.charOffset <= node.charOffset)) {
                best = node;
            }
        }
        return best;
    }

    private boolean expandAncestorsOfNode(List<EpubParser.TocNode> nodes, EpubParser.TocNode target) {
        if (nodes == null || target == null) return false;
        for (EpubParser.TocNode node : nodes) {
            if (node == target) return true;
            if (node.children != null && !node.children.isEmpty()) {
                if (expandAncestorsOfNode(node.children, target)) {
                    node.isExpanded = true;
                    return true;
                }
            }
        }
        return false;
    }

    private void flattenAllTocNodes(List<EpubParser.TocNode> nodes, List<EpubParser.TocNode> out) {
        if (nodes == null) return;
        for (EpubParser.TocNode n : nodes) {
            out.add(n);
            if (n.children != null && !n.children.isEmpty()) {
                flattenAllTocNodes(n.children, out);
            }
        }
    }

    private void renderCurrentPage() {
        try {
            recalculateTotalBookPages();
            if (!currentPages.isEmpty() && currentPageIndex < currentPages.size()) {
                refreshCanvasChapterQuotes(false);
                String title = getActiveChapterTitle();
                double percent = calculateCurrentGlobalPercent();
                int totalChapters = chapters != null ? chapters.size() : 1;
                readerCanvas.setPage(
                        currentPages.get(currentPageIndex),
                        globalPageIndex,
                        totalBookPages,
                        title,
                        currentChapterIndex,
                        totalChapters,
                        percent,
                        currentPageIndex + 1,
                        currentPages.size()
                );
            }

            if (!hasPerformedInitialRefresh) {
                hasPerformedInitialRefresh = true;
                forceEpdRefresh();
            }

            int refreshInterval = typographyConfig.getEpdFullRefreshInterval();
            if (refreshInterval > 0) {
                if (userHasInteracted) {
                    pageTurnCounter++;
                    if (pageTurnCounter >= refreshInterval) {
                        pageTurnCounter = 0;
                        forceEpdFullCycleRefresh();
                    }
                }
            } else {
                pageTurnCounter = 0;
            }

            if (userHasInteracted) {
                long turnNow = android.os.SystemClock.elapsedRealtime();
                if (lastPageTurnElapsedMs > 0L) {
                    long delta = turnNow - lastPageTurnElapsedMs;
                    if (delta >= 3_000L && delta <= 600_000L) {
                        recentPageDurationsMs.addLast(delta);
                        while (recentPageDurationsMs.size() > 30) {
                            recentPageDurationsMs.removeFirst();
                        }
                        if (readerCanvas != null) {
                            long persisted = appSettings != null ? appSettings.getMedianMsPerPage() : 0L;
                            long blended = ReadingStatsCalculator.blendMedianMsPerPage(
                                    persisted, new ArrayList<>(recentPageDurationsMs));
                            if (blended > 0L) {
                                if (appSettings != null) {
                                    appSettings.setMedianMsPerPage(blended);
                                }
                                readerCanvas.setChapterMedianMsPerPage(blended);
                            }
                        }
                    }
                }
                lastPageTurnElapsedMs = turnNow;
                saveLocalProgressOnly();
                scheduleAutoSaveProgress();
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error in renderCurrentPage", t);
        }
    }

    private void flipPageForward() {
        try {
            if (isPaginating || isInitialLoading
                    || chapters == null || chapters.isEmpty()
                    || currentPages == null || currentPages.isEmpty()
                    || (readerLoadingOverlay != null && readerLoadingOverlay.getVisibility() == View.VISIBLE)) {
                return; // Защита от наложения пагинаций и ложного завершения до загрузки книги
            }
            userHasInteracted = true;
            interactedDuringForegroundSync = true;
            isInitialLoading = false;
            if (currentPageIndex + 1 < currentPages.size()) {
                currentPageIndex++;
                renderCurrentPage();
                updateMenuControls();
            } else if (currentChapterIndex + 1 < chapters.size()) {
                currentChapterIndex++;
                currentPageIndex = 0;
                pendingDeferredSave = true;
                loadChapter(currentChapterIndex, 0);
            } else {
                markBookCompletedAtEnd();
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error in flipPageForward", t);
        }
    }

    private void markBookCompletedAtEnd() {
        try {
            if (isPaginating || isInitialLoading
                    || chapters == null || chapters.isEmpty()
                    || currentPages == null || currentPages.isEmpty()
                    || currentChapterIndex < chapters.size() - 1
                    || currentPageIndex < currentPages.size() - 1) {
                return;
            }
            autoSaveHandler.removeCallbacks(autoSaveRunnable);
            if (isLocalOnlyBook) {
                ReadingProgress localEnd = buildCurrentProgressSnapshot(
                        100.0,
                        com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs());
                if (dbHelper != null) {
                    dbHelper.saveProgress(localEnd);
                }
                EinkNotice.show(this, "Руководство", "Конец руководства.");
                return;
            }
            boolean alreadyDone = false;
            String docUuid = null;
            if (dbHelper != null && bookUuid != null) {
                Book b = dbHelper.getBookByUuid(bookUuid);
                if (b != null) {
                    alreadyDone = "done".equalsIgnoreCase(b.getShelfType()) && b.getPercent() >= 99.5;
                    docUuid = b.getDocumentUuid();
                }
            }
            if (!alreadyDone) {
                long nowCal = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
                int parIndex = calculateCurrentParagraphIndex();
                int spineIndex = chapterIndexToSpineIndex(currentChapterIndex);
                int pageStartChar = (currentPages != null && currentPageIndex >= 0 && currentPageIndex < currentPages.size())
                        ? Math.max(0, currentPages.get(currentPageIndex).startCharOffset) : 0;
                int pageCharOffset = calculateLocalOffsetInParagraph(pageStartChar);
                String startCfi = buildOutgoingCfiForOffset(currentChapterIndex, pageStartChar, parIndex, pageCharOffset);
                String endCfi = YandexBooksApiClient.buildCanonicalCfiEndFromStart(startCfi, spineIndex, null, parIndex, pageCharOffset);

                if (dbHelper != null) {
                    Book existingAtEnd = dbHelper.getBookByUuid(bookUuid);
                    if (existingAtEnd == null) {
                        Book nb = new Book(bookUuid, initialBookTitle, initialBookAuthor, initialBookCover);
                        nb.setDownloaded(true);
                        nb.setDocumentUuid(docUuid);
                        nb.setCfi(startCfi);
                        nb.setPercent(100.0);
                        dbHelper.upsertPendingBookToLibrary(nb, "done");
                    } else {
                        dbHelper.markBookLocalStatus(bookUuid, "done", "pending", nowCal);
                        ReadingProgress endProg = new ReadingProgress(bookUuid, 100.0, spineIndex, parIndex, currentPageIndex, nowCal);
                        if (docUuid != null && !docUuid.isEmpty()) endProg.setDocumentUuid(docUuid);
                        if (existingAtEnd.getLibraryCardId() != null) endProg.setLibraryCardId(existingAtEnd.getLibraryCardId());
                        endProg.setCfi(startCfi);
                        dbHelper.saveProgress(endProg);
                    }
                    lastSavedCloudSignature = bookUuid + "|" + currentChapterIndex + "|" + parIndex + "|" + currentPageIndex + "|" + startCfi + "|100.00";
                    lastCloudPushElapsedMs = android.os.SystemClock.elapsedRealtime();
                    com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance().recordReadingEvent(
                            dbHelper, bookUuid, docUuid, startCfi, endCfi, 100.0, spineIndex, parIndex, currentPageIndex);
                    com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).triggerDirtyPush("end_of_book");
                }
                updateMenuControls();
                Book nextInSeries = findNextBookInSeriesFromCache(bookUuid);
                boolean hasLocalCache = (cacheManager != null && bookUuid != null && cacheManager.isBookDownloaded(bookUuid));
                if (hasLocalCache || nextInSeries != null) {
                    showBookCompletedDialog(
                            "Книга завершена",
                            "Достигнут конец книги: отмечено 100% и перенесено в «Законченные»."
                                    + (nextInSeries != null
                                    ? ("\n\nСледующая книга "
                                        + ((nextInSeries.getSeriesTitle() != null && !nextInSeries.getSeriesTitle().isEmpty())
                                            ? ("«" + nextInSeries.getSeriesTitle() + "»") : "серии")
                                        + ":\n" + nextInSeries.getTitle())
                                    : ""),
                            nextInSeries,
                            hasLocalCache);
                } else {
                    EinkNotice.show(this, "Книга завершена", "Достигнут конец книги: отмечено 100% и перенесено на полку «Законченные».");
                }
            } else {
                Book nextInSeries = findNextBookInSeriesFromCache(bookUuid);
                boolean hasLocalCache = (cacheManager != null && bookUuid != null && cacheManager.isBookDownloaded(bookUuid));
                if (hasLocalCache || nextInSeries != null) {
                    showBookCompletedDialog(
                            "Конец книги",
                            "Достигнут конец книги."
                                    + (nextInSeries != null
                                    ? ("\n\nСледующая книга "
                                        + ((nextInSeries.getSeriesTitle() != null && !nextInSeries.getSeriesTitle().isEmpty())
                                            ? ("«" + nextInSeries.getSeriesTitle() + "»") : "серии")
                                        + ":\n" + nextInSeries.getTitle())
                                    : ""),
                            nextInSeries,
                            hasLocalCache);
                } else {
                    EinkNotice.show(this, "Чтение", "Конец книги.");
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error in markBookCompletedAtEnd", t);
            EinkNotice.show(this, "Чтение", "Конец книги.");
        }
    }

    private void showBookCompletedDialog(String title, String message, final Book nextInSeries, boolean hasLocalCache) {
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);

        final float density = getResources().getDisplayMetrics().density;
        DisplayMetrics dm = getResources().getDisplayMetrics();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = Math.round(16 * density);
        root.setPadding(pad, pad, pad, pad);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextSize(15);
        tvTitle.setTypeface(null, Typeface.BOLD);
        tvTitle.setTextColor(Color.BLACK);
        tvTitle.setGravity(Gravity.CENTER);
        tvTitle.setPadding(0, 0, 0, Math.round(8 * density));
        root.addView(tvTitle);

        View div = new View(this);
        div.setBackgroundColor(Color.BLACK);
        root.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(density))));

        TextView tvMsg = new TextView(this);
        tvMsg.setText(message);
        tvMsg.setTextSize(13.5f);
        tvMsg.setTextColor(Color.BLACK);
        tvMsg.setLineSpacing(3f, 1.18f);
        tvMsg.setPadding(0, Math.round(12 * density), 0, Math.round(12 * density));
        root.addView(tvMsg);

        if (nextInSeries != null) {
            Button btnNext = new Button(this);
            btnNext.setText("Читать следующую →");
            btnNext.setTextSize(12.5f);
            btnNext.setTypeface(null, Typeface.BOLD);
            btnNext.setTextColor(Color.BLACK);
            btnNext.setBackgroundResource(R.drawable.btn_eink_primary);
            LinearLayout.LayoutParams lpNext = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.round(42 * density));
            lpNext.setMargins(0, 0, 0, Math.round(6 * density));
            btnNext.setLayoutParams(lpNext);
            btnNext.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    openNextBookInSeries(nextInSeries);
                }
            });
            root.addView(btnNext);
        }

        if (hasLocalCache) {
            Button btnDeleteCache = new Button(this);
            btnDeleteCache.setText("Удалить файл из памяти");
            btnDeleteCache.setTextSize(12.5f);
            btnDeleteCache.setTypeface(null, Typeface.BOLD);
            btnDeleteCache.setTextColor(Color.BLACK);
            btnDeleteCache.setBackgroundResource(R.drawable.btn_eink);
            LinearLayout.LayoutParams lpDel = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.round(42 * density));
            lpDel.setMargins(0, 0, 0, Math.round(6 * density));
            btnDeleteCache.setLayoutParams(lpDel);
            btnDeleteCache.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    if (cacheManager != null && bookUuid != null) {
                        cacheManager.deleteBookCache(bookUuid, null);
                    }
                    if (dbHelper != null && bookUuid != null) {
                        dbHelper.updateBookDownloaded(bookUuid, false);
                    }
                    EinkNotice.show(ReaderActivity.this, "Память освобождена",
                            "Файл книги удалён из памяти устройства. Книга остаётся на полке «Законченные».",
                            "Закрыть",
                            new Runnable() {
                                @Override
                                public void run() {
                                    finish();
                                }
                            });
                }
            });
            root.addView(btnDeleteCache);
        }

        Button btnClose = new Button(this);
        btnClose.setText("Закрыть");
        btnClose.setTextSize(12.5f);
        btnClose.setTypeface(null, Typeface.BOLD);
        btnClose.setTextColor(Color.BLACK);
        btnClose.setBackgroundResource(R.drawable.btn_eink);
        btnClose.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.round(40 * density)));
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        root.addView(btnClose);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final int targetW = Math.min((int) (dm.widthPixels * 0.90f), Math.round(480 * density));
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialogs.remove(dialog);
                forceEpdRefresh();
            }
        });
        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.WHITE));
            dialog.getWindow().setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        EpdController.requestFullRefresh(this, root);
    }

    private void prefetchBookSeriesCacheAsync() {
        if (dbHelper == null || apiClient == null || bookUuid == null || bookUuid.isEmpty() || !isNetworkAvailable()) {
            return;
        }
        final Book cur = dbHelper.getBookByUuid(bookUuid);
        if (cur == null || cur.isUserBook()) return;
        String sUuid = cur.getSeriesUuid();
        if (sUuid != null && !sUuid.isEmpty()) {
            YandexBooksApiClient.SeriesDetails cached = dbHelper.getSeriesCache(sUuid);
            if (cached == null || cached.parts == null || cached.parts.isEmpty()) {
                apiClient.getSeriesFull(sUuid, new YandexBooksApiClient.ApiCallback<YandexBooksApiClient.SeriesDetails>() {
                    @Override
                    public void onSuccess(YandexBooksApiClient.SeriesDetails details) {
                        if (details != null && dbHelper != null) {
                            dbHelper.saveSeriesCache(details);
                        }
                    }
                    @Override
                    public void onError(String errorMessage) {}
                });
            }
            return;
        }
        apiClient.getBookSeriesInfo(bookUuid, new YandexBooksApiClient.ApiCallback<Book>() {
            @Override
            public void onSuccess(Book enriched) {
                if (enriched == null || dbHelper == null || enriched.getSeriesUuid() == null || enriched.getSeriesUuid().isEmpty()) {
                    return;
                }
                dbHelper.updateBookSeriesAndAuthorMeta(
                        bookUuid, enriched.getSeriesUuid(), enriched.getSeriesTitle(),
                        enriched.getSeriesOrder(), enriched.getSeriesOrderLabel(),
                        enriched.getSeriesTotal(), enriched.getAuthorUuids());
                apiClient.getSeriesFull(enriched.getSeriesUuid(), new YandexBooksApiClient.ApiCallback<YandexBooksApiClient.SeriesDetails>() {
                    @Override
                    public void onSuccess(YandexBooksApiClient.SeriesDetails details) {
                        if (details != null && dbHelper != null) {
                            dbHelper.saveSeriesCache(details);
                        }
                    }
                    @Override
                    public void onError(String errorMessage) {}
                });
            }
            @Override
            public void onError(String errorMessage) {}
        });
    }

    private Book findNextBookInSeriesFromCache(String currentBookUuid) {
        if (dbHelper == null || currentBookUuid == null || currentBookUuid.isEmpty()) return null;
        Book cur = dbHelper.getBookByUuid(currentBookUuid);
        if (cur == null || cur.getSeriesUuid() == null || cur.getSeriesUuid().isEmpty()) return null;
        YandexBooksApiClient.SeriesDetails details = dbHelper.getSeriesCache(cur.getSeriesUuid());
        if (details == null || details.parts == null || details.parts.isEmpty()) return null;
        for (int i = 0; i < details.parts.size(); i++) {
            Book p = details.parts.get(i);
            if (p != null && currentBookUuid.equals(p.getUuid())) {
                if (i + 1 < details.parts.size()) {
                    Book chosen = null;
                    for (int j = i + 1; j < details.parts.size(); j++) {
                        Book cand = details.parts.get(j);
                        if (cand == null || cand.getUuid() == null) continue;
                        Book inDb = dbHelper.getBookByUuid(cand.getUuid());
                        String st = inDb != null ? inDb.getShelfType() : cand.getShelfType();
                        double pct = inDb != null ? inDb.getPercent() : cand.getPercent();
                        if (!"done".equalsIgnoreCase(st) && pct < 99.5) {
                            chosen = cand;
                            break;
                        }
                    }
                    if (chosen == null) {
                        chosen = details.parts.get(i + 1);
                    }
                    if (chosen != null) {
                        chosen.setSeriesUuid(cur.getSeriesUuid());
                        if (details.title != null && !details.title.isEmpty()) {
                            chosen.setSeriesTitle(details.title);
                        }
                        return chosen;
                    }
                }
                break;
            }
        }
        return null;
    }

    private void openNextBookInSeries(final Book nextBook) {
        if (nextBook == null || nextBook.getUuid() == null || nextBook.getUuid().isEmpty()) return;
        try {
            if (!isNetworkAvailable() && !nextBook.isUserBook() && !"user_books".equals(nextBook.getShelfType())
                    && appSettings != null && !appSettings.isOfflineSubscriptionGraceValid(
                            com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs(), false)) {
                EinkNotice.show(this, "Подписка",
                        "Офлайн-период (28 дней) истёк.\nПодключите Wi-Fi для проверки статуса подписки Яндекс Книг.");
                return;
            }
            if (cacheManager != null && cacheManager.isBookDownloaded(nextBook.getUuid())) {
                launchNextSeriesReaderActivity(nextBook);
                return;
            }
            if (!isNetworkAvailable()) {
                EinkNotice.show(this, "Следующая книга",
                        "Книга «" + nextBook.getTitle() + "» ещё не сохранена в памяти ридера.\nПодключите Wi-Fi или скачайте всю серию заранее через «Вся серия →».");
                return;
            }
            if (cacheManager == null) {
                EinkNotice.show(this, "Ошибка книги", "Менеджер кэша недоступен.");
                return;
            }
            showLoadingOverlay("Загрузка следующего тома:\n" + (nextBook.getTitle() != null ? nextBook.getTitle() : ""));
            final String nextUuid = nextBook.getUuid();
            pendingNextSeriesUuid = nextUuid;
            cacheManager.ensureBookReady(nextBook.getUuid(), nextBook.getTitle(), new CacheManager.BookReadyCallback() {
                @Override
                public void onReady(List<Chapter> loadedChapters) {
                    boolean cancelled = !nextUuid.equals(pendingNextSeriesUuid);
                    if (nextUuid.equals(pendingNextSeriesUuid)) {
                        pendingNextSeriesUuid = null;
                    }
                    hideLoadingOverlay();
                    if (cancelled || isFinishing() || isActivityDestroyedCompat()) return;
                    launchNextSeriesReaderActivity(nextBook);
                }

                @Override
                public void onError(String message) {
                    if (nextUuid.equals(pendingNextSeriesUuid)) {
                        pendingNextSeriesUuid = null;
                    }
                    hideLoadingOverlay();
                    if (!isFinishing() && !isActivityDestroyedCompat()) {
                        EinkNotice.show(ReaderActivity.this, "Ошибка загрузки",
                                "Не удалось загрузить следующий том серии: " + (message != null ? message : "проверьте соединение"));
                    }
                }
            }, new CacheManager.PrepStageListener() {
                @Override
                public void onStageChanged(String stageMessage) {
                    if (!isFinishing() && !isActivityDestroyedCompat() && stageMessage != null) {
                        showLoadingOverlay(stageMessage);
                    }
                }
            });
        } catch (Throwable t) {
            hideLoadingOverlay();
            Log.e(TAG, "Error opening next book in series", t);
        }
    }

    private void launchNextSeriesReaderActivity(final Book nextBook) {
        if (nextBook == null || nextBook.getUuid() == null || nextBook.getUuid().isEmpty()) return;
        try {
            nextBook.setDownloaded(true);
            if (dbHelper != null) {
                dbHelper.upsertPendingBookToLibrary(nextBook, "reading");
                if (nextBook.getSeriesUuid() != null && !nextBook.getSeriesUuid().isEmpty()) {
                    dbHelper.updateBookSeriesAndAuthorMeta(
                            nextBook.getUuid(), nextBook.getSeriesUuid(), nextBook.getSeriesTitle(),
                            nextBook.getSeriesOrder(), nextBook.getSeriesOrderLabel(),
                            nextBook.getSeriesTotal(), nextBook.getAuthorUuids());
                }
                com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).triggerDirtyPush("open_next_series_book");
            }
            Intent intent = new Intent(ReaderActivity.this, ReaderActivity.class);
            intent.putExtra("book_uuid", nextBook.getUuid());
            intent.putExtra("book_title", nextBook.getTitle() != null ? nextBook.getTitle() : "");
            if (nextBook.getAuthor() != null) intent.putExtra("book_author", nextBook.getAuthor());
            if (nextBook.getCoverUrl() != null) intent.putExtra("book_cover", nextBook.getCoverUrl());
            intent.putExtra(EXTRA_LOCAL_ONLY_BOOK, false);
            startActivity(intent);
            finish();
        } catch (Throwable t) {
            Log.e(TAG, "Error launching next book in series", t);
        }
    }

    private void flipPageBackward() {
        try {
            if (isPaginating || isInitialLoading
                    || chapters == null || chapters.isEmpty()
                    || currentPages == null || currentPages.isEmpty()
                    || (readerLoadingOverlay != null && readerLoadingOverlay.getVisibility() == View.VISIBLE)) {
                return; // Защита от наложения пагинаций и случайных нажатий во время загрузки
            }
            userHasInteracted = true;
            interactedDuringForegroundSync = true;
            isInitialLoading = false;
            if (currentPageIndex > 0) {
                currentPageIndex--;
                renderCurrentPage();
                updateMenuControls();
                scheduleAutoSaveProgress();
            } else if (chapters != null && currentChapterIndex > 0) {
                currentChapterIndex--;
                pendingDeferredSave = true;
                loadChapter(currentChapterIndex, -999);
            } else {
                EinkNotice.show(this, "Чтение", "Начало книги.");
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error in flipPageBackward", t);
        }
    }

    private void forceEpdRefresh() {
        try {
            EpdController.applyGCOnce(readerCanvas);
            EpdController.requestFullRefresh(this, readerCanvas);
        } catch (Throwable t) {
            Log.e(TAG, "Error in forceEpdRefresh", t);
        }
    }

    /**
     * Универсальная полная очистка экрана E-Ink (работает и в светлой, и в тёмной теме,
     * на всех E-Ink устройствах Onyx Boox / Bigme независимо от наличия проприетарного EPD SDK):
     * кратковременный инверсный кадр + отрисовка чистой страницы + аппаратный GC16-сброс.
     */
    private void forceEpdFullCycleRefresh() {
        try {
            if (readerCanvas != null) {
                readerCanvas.triggerEinkFlashRefresh(new Runnable() {
                    @Override
                    public void run() {
                        if (!isFinishing()) {
                            forceEpdRefresh();
                        }
                    }
                });
            } else {
                forceEpdRefresh();
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error in forceEpdFullCycleRefresh", t);
            forceEpdRefresh();
        }
    }

    private int calculateCurrentParagraphIndex() {
        try {
            if (currentPages == null || currentPageIndex < 0 || currentPageIndex >= currentPages.size()) return 0;
            String rawText = chapterTextMemoryCache.get(currentChapterIndex);
            if (rawText == null || rawText.isEmpty()) return 0;
            int offset = currentPages.get(currentPageIndex).startCharOffset;
            if (offset <= 0) return 0;
            int parCount = 0;
            int len = Math.min(offset, rawText.length());
            for (int i = 0; i < len; i++) {
                if (rawText.charAt(i) == '\n') parCount++;
            }
            return parCount;
        } catch (Throwable t) {
            return 0;
        }
    }

    private int calculateLocalOffsetInParagraph(int chapterCharOffset) {
        try {
            if (chapterCharOffset <= 0) return 0;
            String rawText = chapterTextMemoryCache.get(currentChapterIndex);
            if (rawText == null || rawText.isEmpty()) return 0;
            int safeOff = Math.min(chapterCharOffset, rawText.length());
            int paraStart = rawText.lastIndexOf('\n', Math.max(0, safeOff - 1)) + 1;
            if (safeOff <= paraStart) return 0;
            String slice = rawText.substring(paraStart, safeOff);
            if (!slice.isEmpty() && slice.charAt(0) == EpubFormatting.BLK_START) {
                int blkEnd = slice.indexOf(EpubFormatting.BLK_END);
                if (blkEnd >= 0) {
                    slice = slice.substring(blkEnd + 1);
                } else {
                    return 0;
                }
            }
            int lastLinkStart = slice.lastIndexOf(EpubFormatting.LINK_START);
            int lastLinkEnd = slice.lastIndexOf(EpubFormatting.LINK_END);
            if (lastLinkStart > lastLinkEnd) {
                int sep = slice.indexOf(EpubFormatting.LINK_SEP, lastLinkStart + 1);
                slice = (sep > lastLinkStart)
                        ? (slice.substring(0, lastLinkStart) + slice.substring(sep + 1))
                        : slice.substring(0, lastLinkStart);
            }
            return Math.max(0, EpubFormatting.stripFormattingTokens(slice).length());
        } catch (Throwable t) {
            return 0;
        }
    }

    private long lastCloudPushElapsedMs = 0L;
    private String readingSessionId = YandexBooksApiClient.generateSessionId();
    private long readingStatsAnchorElapsedMs = android.os.SystemClock.elapsedRealtime();

    private void attachReadingSessionStats(ReadingProgress progress, boolean consumeWindow) {
        if (progress == null) return;
        com.onyx.yandexbooks.core.sync.ProgressOutboxController outbox =
                com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance();
        long nowElapsed = android.os.SystemClock.elapsedRealtime();
        String activeSessionId = outbox.getOrRotateSessionIdAt(bookUuid, nowElapsed);
        readingSessionId = activeSessionId;
        progress.setSessionId(activeSessionId);
        if (consumeWindow) {
            long outboxMs = outbox.getAndResetTimespentMs();
            progress.setTimespentMs(outboxMs);
            if (!isLocalOnlyBook && dbHelper != null && bookUuid != null && !bookUuid.isEmpty() && outboxMs > 0L) {
                long nowCal = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
                dbHelper.recordLocalReadingStatsSlice(
                        bookUuid, initialBookTitle, initialBookAuthor, activeSessionId, nowCal, outboxMs);
            }
            readingStatsAnchorElapsedMs = nowElapsed;
        } else {
            progress.setTimespentMs(0L);
        }
    }

    private ReadingProgress buildCurrentProgressSnapshot(double percent, long now) {
        return buildCurrentProgressSnapshot(percent, now, true);
    }

    private ReadingProgress buildCurrentProgressSnapshot(double percent, long now, boolean allowBlockingDomParse) {
        int parIndex = calculateCurrentParagraphIndex();
        int spineIndex = chapterIndexToSpineIndex(currentChapterIndex);
        int pageStartChar = (currentPages != null && currentPageIndex >= 0 && currentPageIndex < currentPages.size())
                ? Math.max(0, currentPages.get(currentPageIndex).startCharOffset) : 0;
        int pageCharOffset = calculateLocalOffsetInParagraph(pageStartChar);
        String cfi = buildOutgoingCfiForOffset(currentChapterIndex, pageStartChar, parIndex, pageCharOffset, allowBlockingDomParse);

        ReadingProgress progress = new ReadingProgress(
                bookUuid,
                percent,
                spineIndex,
                parIndex,
                currentPageIndex,
                now
        );
        progress.setCfi(cfi);
        if (isLocalOnlyBook) {
            progress.setSyncedWithServer(true);
            return progress;
        }

        try {
            Book b = dbHelper.getBookByUuid(bookUuid);
            if (b != null) {
                if (b.getLibraryCardId() != null && !b.getLibraryCardId().isEmpty()) {
                    progress.setLibraryCardId(b.getLibraryCardId());
                }
                if (b.getDocumentUuid() != null && !b.getDocumentUuid().isEmpty()) {
                    progress.setDocumentUuid(b.getDocumentUuid());
                }
            }
        } catch (Exception ignored) {}
        return progress;
    }

    private boolean isProtectedFinishedPreview(double currentPercent) {
        if (isLocalOnlyBook || dbHelper == null || bookUuid == null || bookUuid.isEmpty()) return false;
        Book existing = dbHelper.getBookByUuid(bookUuid);
        String shelf = existing != null ? existing.getShelfType() : null;
        long activeMs = com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance().getCumulativeBookActiveMs();
        return ReaderSessionFSM.isProtectedFinishedPreview(isLocalOnlyBook, shelf, currentPercent, activeMs);
    }

    private void saveLocalProgressOnly() {
        try {
            double percent = calculateCurrentGlobalPercent();
            if (isProtectedFinishedPreview(percent)) {
                return;
            }
            long now = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
            ReadingProgress progress = buildCurrentProgressSnapshot(percent, now, false);
            com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG, "saveLocal ch=" + currentChapterIndex
                    + " pg=" + currentPageIndex + " par=" + progress.getParagraphIndex()
                    + " pct=" + String.format(Locale.US, "%.2f", percent));
            SyncOrchestrator.markBookSavedRecently(bookUuid);
            if (dbHelper != null) {
                dbHelper.saveProgress(progress);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error in saveLocalProgressOnly", t);
        }
    }

    private void checkAndApplyReadingCardTransitions(double currentPercent, long calibratedNowMs, String docUuid, String cfi) {
        if (isLocalOnlyBook || dbHelper == null || bookUuid == null || bookUuid.isEmpty()) return;
        Book existing = dbHelper.getBookByUuid(bookUuid);
        long activeMs = com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance().getCumulativeBookActiveMs();
        ReaderSessionFSM.CardTransitionAction action = ReaderSessionFSM.decideAutoCardTransition(
                isLocalOnlyBook,
                existing != null,
                existing != null ? existing.getShelfType() : null,
                userHasInteracted,
                currentPercent,
                sessionOpenLocalPct,
                activeMs);
        if (action == ReaderSessionFSM.CardTransitionAction.AUTO_ADD_TO_READING) {
            Book nb = new Book(bookUuid, initialBookTitle, initialBookAuthor, initialBookCover);
            nb.setDownloaded(true);
            if (docUuid != null && !docUuid.isEmpty()) nb.setDocumentUuid(docUuid);
            if (cfi != null && !cfi.isEmpty()) nb.setCfi(cfi);
            nb.setPercent(currentPercent);
            dbHelper.upsertPendingBookToLibrary(nb, "reading");
            com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).triggerDirtyPush("auto_add_to_library");
        } else if (action == ReaderSessionFSM.CardTransitionAction.MOVE_TO_IN_PROGRESS) {
            dbHelper.markBookLocalStatus(bookUuid, "reading", "pending", calibratedNowMs);
            com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).triggerDirtyPush("move_to_in_progress");
        } else if (action == ReaderSessionFSM.CardTransitionAction.REOPEN_FINISHED) {
            dbHelper.markBookLocalStatus(bookUuid, "reading", "pending", calibratedNowMs);
            com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).triggerDirtyPush("reopen_finished");
        }
    }

    private void saveProgress() {
        try {
            com.onyx.yandexbooks.core.sync.ProgressOutboxController outbox =
                    com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance();
            if (outbox.isSavingGateLocked()) {
                outbox.markPendingSaveWhileGated();
                return;
            }
            double percent = calculateCurrentGlobalPercent();
            if (isProtectedFinishedPreview(percent)) {
                long previewMs = outbox.getAndResetTimespentMs();
                if (previewMs > 0L && dbHelper != null && bookUuid != null && !bookUuid.isEmpty()) {
                    long previewNow = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
                    dbHelper.recordLocalReadingStatsSlice(
                            bookUuid, initialBookTitle, initialBookAuthor, readingSessionId, previewNow, previewMs);
                }
                return;
            }
            long now = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
            ReadingProgress progress = buildCurrentProgressSnapshot(percent, now, false);

            if (isLocalOnlyBook) {
                if (dbHelper != null) {
                    dbHelper.saveProgress(progress);
                    long localMs = outbox.getAndResetTimespentMs();
                    if (localMs > 0L) {
                        dbHelper.recordLocalReadingStatsSlice(
                                bookUuid, initialBookTitle, initialBookAuthor, readingSessionId, now, localMs);
                    }
                }
                return;
            }

            String sig = bookUuid + "|" + currentChapterIndex + "|" + progress.getParagraphIndex()
                    + "|" + currentPageIndex + "|" + progress.getCfi()
                    + "|" + String.format(Locale.US, "%.2f", percent);
            long elapsedNow = android.os.SystemClock.elapsedRealtime();
            boolean recentDuplicate = sig.equals(lastSavedCloudSignature)
                    && (elapsedNow - lastCloudPushElapsedMs) < 900L;

            if (!recentDuplicate && dbHelper != null) {
                lastSavedCloudSignature = sig;
                lastCloudPushElapsedMs = elapsedNow;
                String startCfi = progress.getCfi();
                String endCfi = YandexBooksApiClient.buildCanonicalCfiEndFromStart(
                        startCfi, progress.getChapterIndex(), null, progress.getParagraphIndex(), 0);
                checkAndApplyReadingCardTransitions(percent, now, progress.getDocumentUuid(), startCfi);
                outbox.recordReadingEvent(
                        dbHelper, bookUuid, progress.getDocumentUuid(), startCfi, endCfi,
                        percent, progress.getChapterIndex(), progress.getParagraphIndex(), currentPageIndex);
            } else if (dbHelper != null) {
                SyncOrchestrator.markBookSavedRecently(bookUuid);
                checkAndApplyReadingCardTransitions(percent, now, progress.getDocumentUuid(), progress.getCfi());
                dbHelper.saveProgress(progress);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error in saveProgress", t);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (appSettings != null) {
            float wanted = appSettings.getUiScale();
            com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(getApplicationContext(), wanted);
            com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(this, wanted);
            if (readerCanvas != null) {
                readerCanvas.setEdgeBrightnessEnabled(appSettings.isEdgeBrightnessSwipeEnabled());
                int[] freshFl = EpdController.readFrontlightPercent(this);
                if (freshFl != null && freshFl.length >= 2) {
                    appSettings.setEdgeFrontlightCold(freshFl[0]);
                    appSettings.setEdgeFrontlightWarm(freshFl[1]);
                }
                readerCanvas.setInitialFrontlightLevels(
                        appSettings.getEdgeFrontlightCold(),
                        appSettings.getEdgeFrontlightWarm()
                );
            }
        }
        EpdController.enableRegalMode(readerCanvas);
        applyOrientation();
        EinkSystemBarsHelper.applyStatusBarTheme(this, typographyConfig != null && typographyConfig.isNightMode());
        forceEpdRefresh();
        lastPageTurnElapsedMs = android.os.SystemClock.elapsedRealtime();
        readingStatsAnchorElapsedMs = lastPageTurnElapsedMs;
        com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance().resumeTracking();

        autoSaveHandler.removeCallbacks(periodicOutboxFlushRunnable);
        if (!isLocalOnlyBook) {
            autoSaveHandler.postDelayed(periodicOutboxFlushRunnable, 60_000L);
            long elapsedNow = android.os.SystemClock.elapsedRealtime();
            if (ReaderSessionFSM.shouldQuickSyncOnResume(elapsedNow, lastBackgroundElapsedMs)
                    && isNetworkAvailable() && dbHelper != null && apiClient != null) {
                triggerForegroundResumeQuickSync();
            }
        }
    }

    private void triggerForegroundResumeQuickSync() {
        if (quickSyncExecutor.isShutdown()) return;
        interactedDuringForegroundSync = false;
        quickSyncExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final com.onyx.yandexbooks.core.sync.ProgressOutboxController outbox =
                        com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance();
                final long gateToken = outbox.acquireSavingGateToken();
                activeSavingGateToken = gateToken;
                boolean postedToUi = false;
                try {
                    final ReadingProgress remote = apiClient.fetchBookCurrentProgressQuickSync(bookUuid);
                    if (remote == null || isFinishing() || isActivityDestroyedCompat()) return;
                    DatabaseHelper.BookProgressV3 localV3 = dbHelper.getBookProgressV3(bookUuid);
                    String localDoc = (localV3 != null && localV3.documentUuid != null && !localV3.documentUuid.isEmpty())
                            ? localV3.documentUuid : dbHelper.getBookDocumentUuid(bookUuid);
                    boolean docMatches = (localDoc == null || localDoc.isEmpty() || localDoc.equals(bookUuid)
                            || remote.getDocumentUuid() == null || remote.getDocumentUuid().isEmpty()
                            || localDoc.equals(remote.getDocumentUuid()));
                    if (!docMatches) return;
                    final String remoteCfi = remote.getCfi();
                    if (remoteCfi == null || remoteCfi.trim().isEmpty()) return;
                    ReadingProgress preSyncProgress = dbHelper.getProgress(bookUuid);
                    String localCfi = (preSyncProgress != null && preSyncProgress.getCfi() != null && !preSyncProgress.getCfi().isEmpty())
                            ? preSyncProgress.getCfi() : (localV3 != null ? localV3.cfiStart : "");
                    if (YandexBooksApiClient.stripEpubCfiWrapper(remoteCfi)
                            .equals(YandexBooksApiClient.stripEpubCfiWrapper(localCfi))) {
                        return;
                    }
                    long localTs = Math.max(
                            localV3 != null ? localV3.readAtMs : 0L,
                            preSyncProgress != null ? preSyncProgress.getTimestamp() : sessionOpenLocalTs);
                    if (remote.getTimestamp() >= localTs && remote.getTimestamp() > 0L) {
                        resolveCloudCfiTargetSync(remoteCfi, remote.getChapterIndex(), remote.getParagraphIndex());
                        postedToUi = autoSaveHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    if (!isFinishing() && !isActivityDestroyedCompat()) {
                                        boolean allowDirectJump = !interactedDuringForegroundSync;
                                        double curLocalPct = calculateCurrentGlobalPercent();
                                        boolean notBehindLocal = (remote.getPercent() >= curLocalPct - 0.1) || (curLocalPct <= 0.5 && currentPageIndex == 0);
                                        if (allowDirectJump && notBehindLocal && dbHelper != null) {
                                            dbHelper.applyRemoteProgressV3(
                                                    bookUuid, remote.getDocumentUuid(), remoteCfi, remoteCfi,
                                                    remote.getPercent(), remote.getTimestamp(), "REMOTE_GQL", true,
                                                    remote.getPercent() >= 99.5);
                                        }
                                        applyCloudProgressIfNewer(remote, allowDirectJump);
                                    }
                                } finally {
                                    outbox.releaseSavingGate(gateToken);
                                    if (activeSavingGateToken == gateToken) {
                                        activeSavingGateToken = 0L;
                                    }
                                    if (outbox.consumePendingSaveWhileGated()
                                            && !isFinishing() && !isActivityDestroyedCompat()
                                            && (userHasInteracted || outbox.getCumulativeBookActiveMs() >= com.onyx.yandexbooks.core.sync.ProgressOutboxController.AUTO_ADD_ACTIVE_MS)) {
                                        if (isPaginating || isInitialLoading) {
                                            pendingDeferredGatedSave = true;
                                        } else {
                                            saveProgress();
                                        }
                                    }
                                }
                            }
                        });
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (!postedToUi) {
                        outbox.releaseSavingGate(gateToken);
                        if (activeSavingGateToken == gateToken) {
                            activeSavingGateToken = 0L;
                        }
                        if (outbox.consumePendingSaveWhileGated()) {
                            boolean flushedOnBg = false;
                            if (!isFinishing() && !isActivityDestroyedCompat()) {
                                flushedOnBg = autoSaveHandler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (isFinishing() || isActivityDestroyedCompat()) return;
                                        if (userHasInteracted || outbox.getCumulativeBookActiveMs() >= com.onyx.yandexbooks.core.sync.ProgressOutboxController.AUTO_ADD_ACTIVE_MS) {
                                            if (isPaginating || isInitialLoading) {
                                                pendingDeferredGatedSave = true;
                                            } else {
                                                saveProgress();
                                            }
                                        }
                                    }
                                });
                            }
                            if (!flushedOnBg) {
                                long leftoverMs = outbox.getAndResetTimespentMs();
                                if (leftoverMs > 0L && dbHelper != null && bookUuid != null && !bookUuid.isEmpty()) {
                                    long nowCal = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
                                    dbHelper.recordLocalReadingStatsSlice(
                                            bookUuid, initialBookTitle, initialBookAuthor, readingSessionId, nowCal, leftoverMs);
                                }
                            }
                        }
                    }
                }
            }
        });
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        if (!isInitialLoading && !isPaginating && userHasInteracted) {
            saveLocalProgressOnly();
        }
        super.onSaveInstanceState(outState);
        if (outState != null) {
            outState.putString("state_book_uuid", bookUuid);
            outState.putString("state_book_title", bookTitle);
            outState.putString("state_book_author", initialBookAuthor);
            outState.putString("state_book_cover", initialBookCover);
            outState.putBoolean("state_local_only", isLocalOnlyBook);
            outState.putInt("state_chapter_index", currentChapterIndex);
            outState.putInt("state_page_index", currentPageIndex);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        lastBackgroundElapsedMs = android.os.SystemClock.elapsedRealtime();
        if (apiClient != null && bookUuid != null) {
            apiClient.cancelQuickProgressCheck(bookUuid);
        }
        com.onyx.yandexbooks.core.sync.ProgressOutboxController outbox =
                com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance();
        outbox.pauseTracking();
        autoSaveHandler.removeCallbacks(periodicOutboxFlushRunnable);
        if (cacheManager != null && bookUuid != null) {
            cacheManager.setExtrasReadyListener(bookUuid, null);
        }
        if (readerCanvas != null) readerCanvas.cancelEinkFlashRefresh();
        autoSaveHandler.removeCallbacks(autoSaveRunnable);
        if ((userHasInteracted && !isPaginating && !isInitialLoading)
                || (!isLocalOnlyBook && !isInitialLoading && !isPaginating
                && outbox.getCumulativeBookActiveMs() >= com.onyx.yandexbooks.core.sync.ProgressOutboxController.AUTO_ADD_ACTIVE_MS)) {
            saveProgress();
        } else if (!isInitialLoading && !isPaginating && dbHelper != null && bookUuid != null && !bookUuid.isEmpty()) {
            Book curBook = !isLocalOnlyBook ? dbHelper.getBookByUuid(bookUuid) : null;
            if (!isLocalOnlyBook && curBook != null && "reading".equals(curBook.getShelfType())
                    && outbox.isSavingGateLocked()) {
                if (!isFinishing()) {
                    outbox.markPendingSaveWhileGated();
                } else {
                    long tailMs = outbox.getAndResetTimespentMs();
                    if (tailMs > 0L) {
                        long nowCal = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
                        dbHelper.recordLocalReadingStatsSlice(
                                bookUuid, initialBookTitle, initialBookAuthor, readingSessionId, nowCal, tailMs);
                    }
                }
            } else if (!isLocalOnlyBook && curBook != null && "reading".equals(curBook.getShelfType())
                    && outbox.getPendingTimespentMs() >= 1_000L) {
                long nowCal = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
                double curPct = calculateCurrentGlobalPercent();
                ReadingProgress snap = buildCurrentProgressSnapshot(curPct, nowCal, false);
                String sCfi = snap.getCfi();
                String eCfi = YandexBooksApiClient.buildCanonicalCfiEndFromStart(
                        sCfi, snap.getChapterIndex(), null, snap.getParagraphIndex(), 0);
                outbox.recordReadingEvent(
                        dbHelper, bookUuid, snap.getDocumentUuid(), sCfi, eCfi,
                        curPct, snap.getChapterIndex(), snap.getParagraphIndex(), currentPageIndex);
            } else if (!outbox.isSavingGateLocked() || isFinishing()) {
                long tailMs = isFinishing()
                        ? outbox.getAndResetTimespentMs()
                        : outbox.consumeStatsAlignedTimespentMs();
                if (tailMs > 0L) {
                    long nowCal = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
                    dbHelper.recordLocalReadingStatsSlice(
                            bookUuid, initialBookTitle, initialBookAuthor, readingSessionId, nowCal, tailMs);
                }
            }
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!isLocalOnlyBook) {
            com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).triggerFlushUpdates("reader_stop");
        }
    }

    @Override
    protected void onDestroy() {
        com.onyx.yandexbooks.core.sync.ProgressOutboxController outbox =
                com.onyx.yandexbooks.core.sync.ProgressOutboxController.getInstance();
        long heldToken = activeSavingGateToken;
        if (heldToken != 0L) {
            activeSavingGateToken = 0L;
            outbox.releaseSavingGate(heldToken);
        }
        outbox.consumePendingSaveWhileGated();
        long leftoverTailMs = outbox.getAndResetTimespentMs();
        if (leftoverTailMs > 0L && dbHelper != null && bookUuid != null && !bookUuid.isEmpty()) {
            long nowCal = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
            dbHelper.recordLocalReadingStatsSlice(
                    bookUuid, initialBookTitle, initialBookAuthor, readingSessionId, nowCal, leftoverTailMs);
        }
        autoSaveHandler.removeCallbacks(periodicOutboxFlushRunnable);
        autoSaveHandler.removeCallbacks(autoSaveRunnable);
        if (pendingRepagRunnable != null) {
            autoSaveHandler.removeCallbacks(pendingRepagRunnable);
            pendingRepagRunnable = null;
        }
        if (pendingPrepagRunnable != null) {
            autoSaveHandler.removeCallbacks(pendingPrepagRunnable);
            pendingPrepagRunnable = null;
        }
        if (pendingConfigRepagRunnable != null && readerCanvas != null) {
            readerCanvas.removeCallbacks(pendingConfigRepagRunnable);
            pendingConfigRepagRunnable = null;
        }
        if (pendingNextSeriesUuid != null && cacheManager != null) {
            cacheManager.cancelBookPrep(pendingNextSeriesUuid);
            pendingNextSeriesUuid = null;
        }
        if (pendingReparseWatchdog != null) {
            autoSaveHandler.removeCallbacks(pendingReparseWatchdog);
            pendingReparseWatchdog = null;
            if (cacheManager != null && bookUuid != null) {
                cacheManager.cancelBookPrep(bookUuid);
            }
        }
        autoSaveHandler.removeCallbacksAndMessages(null);
        if (apiClient != null && bookUuid != null) {
            apiClient.cancelQuickProgressCheck(bookUuid);
        }
        foregroundSyncExecutor.shutdownNow();
        quickSyncExecutor.shutdownNow();
        com.onyx.yandexbooks.core.ui.EinkNotice.dismissForActivity(this);
        for (Dialog d : new ArrayList<>(activeDialogs)) {
            try {
                if (d != null && d.isShowing()) {
                    d.dismiss();
                }
            } catch (Throwable ignored) {}
        }
        activeDialogs.clear();
        if (cacheManager != null && bookUuid != null) {
            cacheManager.setExtrasReadyListener(bookUuid, null);
        }
        if (readerCanvas != null) readerCanvas.cancelEinkFlashRefresh();
        paginationExecutor.shutdownNow();
        prepaginationExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (pendingNextSeriesUuid != null && cacheManager != null) {
            cacheManager.cancelBookPrep(pendingNextSeriesUuid);
            pendingNextSeriesUuid = null;
        }
        if (pendingReparseWatchdog != null) {
            autoSaveHandler.removeCallbacks(pendingReparseWatchdog);
            pendingReparseWatchdog = null;
            if (cacheManager != null && bookUuid != null) {
                cacheManager.cancelBookPrep(bookUuid);
            }
        }
        if (isMenuOverlayVisible()) {
            hideMenuOverlay();
            return;
        }
        autoSaveHandler.removeCallbacks(autoSaveRunnable);
        if (userHasInteracted && !isPaginating && !isInitialLoading) {
            saveProgress();
            if (!isLocalOnlyBook && isNetworkAvailable()) {
                SyncOrchestrator.getInstance(ReaderActivity.this).flushOfflineQueue();
            }
        }
        super.onBackPressed();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event == null) return false;
        try {
            int keyCode = event.getKeyCode();
            if (keyHandler != null && HardwareKeyHandler.isPageKey(keyCode, event)) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    if (event.getRepeatCount() == 0) {
                        try {
                            event.startTracking();
                        } catch (Throwable ignored) {}
                    }
                    keyHandler.setInverted(isSideButtonsInvertedNow());
                    return keyHandler.handleKeyDown(keyCode, event);
                } else if (event.getAction() == KeyEvent.ACTION_UP) {
                    return keyHandler.handleKeyUp(keyCode, event);
                }
                return true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "Error in dispatchKeyEvent", t);
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (event != null && event.getRepeatCount() == 0 && HardwareKeyHandler.isPageKey(keyCode, event)) {
            try { event.startTracking(); } catch (Throwable ignored) {}
        }
        if (keyHandler != null) {
            keyHandler.setInverted(isSideButtonsInvertedNow());
            if (keyHandler.handleKeyDown(keyCode, event)) {
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyHandler != null && keyHandler.handleKeyUp(keyCode, event)) {
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }
}
