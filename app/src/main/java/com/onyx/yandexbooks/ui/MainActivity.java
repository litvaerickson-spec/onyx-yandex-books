package com.onyx.yandexbooks.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.ProgressDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import com.onyx.yandexbooks.core.eink.EinkListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.onyx.yandexbooks.R;
import com.onyx.yandexbooks.ui.library.MainAppearanceController;
import com.onyx.yandexbooks.core.api.YandexBooksApiClient;
import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.api.models.Chapter;
import com.onyx.yandexbooks.core.api.models.ReadingProgress;
import com.onyx.yandexbooks.core.auth.TokenStorage;
import com.onyx.yandexbooks.core.eink.EinkScrollView;
import com.onyx.yandexbooks.core.eink.EpdController;
import com.onyx.yandexbooks.core.eink.HardwareKeyHandler;
import com.onyx.yandexbooks.core.storage.AppSettings;
import com.onyx.yandexbooks.core.storage.CacheManager;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;
import com.onyx.yandexbooks.core.storage.StorageVolumeHelper;
import com.onyx.yandexbooks.core.sync.SyncOrchestrator;
import com.onyx.yandexbooks.core.ui.CoverLoader;
import com.onyx.yandexbooks.core.ui.EinkNotice;
import com.onyx.yandexbooks.core.ui.EinkSystemBarsHelper;
import com.onyx.yandexbooks.core.ui.OrientationHelper;
import com.onyx.yandexbooks.core.update.AppUpdateManager;

import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Главный экран полок и библиотеки с высокой контрастностью для E-Ink Carta.
 */
public class MainActivity extends Activity {

    private static final int REQUEST_AUTH = 1001;

    private EinkListView booksListView;
    private LinearLayout mainHeaderBar, mainTabsBar, shelfFooterBar;
    private TextView mainHeaderTitle;
    private Button tabReadingBtn, tabDoneBtn, tabCatalogBtn, tabSearchBtn;
    private Button btnToggleReaderMode, btnCheckUpdate, btnMainMenu;
    private LinearLayout allFilterBarContainer, subHeaderBarContainer;
    private View allFilterBarDivider, subHeaderBarDivider;
    private Button filterAllBtn, filterToReadBtn, filterReadingBtn, filterDoneBtn, btnLibrarySort;
    private Button btnSubBack, btnSubAction;
    private TextView subHeaderTitle;
    private com.onyx.yandexbooks.core.eink.EinkScrollView myBooksScroll;
    private Button myBooksBtnReading, myBooksBtnAll, myBooksBtnNotReading, myBooksBtnDone;
    private Button myBooksBtnDownloaded, myBooksBtnSeries, myBooksBtnOwnShelves;
    private Button myBooksBtnFollowedShelves, myBooksBtnFollowedAuthors, myBooksBtnUserFiles;
    private LinearLayout catalogBarContainer;
    private View catalogBarDivider;
    private Button btnCatalogCategory, btnCatalogReload;
    private String selectedCatalogShelfUuid = YandexBooksApiClient.AUTO_POPULAR_SHELF_UUID;
    private String selectedCatalogShelfTitle = "Популярное";
    private List<YandexBooksApiClient.CatalogCategory> cachedCatalogCategories = new ArrayList<>();
    private LinearLayout searchBarContainer;
    private View searchBarDivider;
    private EditText searchQueryInput;
    private Button btnSearchSubmit;
    private TextView loadingTextView;
    private View emptyStateContainer;
    private TextView emptyShelfTitleView;
    private TextView emptyShelfHintView;
    private Button btnRefreshShelf;

    private TokenStorage tokenStorage;
    private com.onyx.yandexbooks.core.storage.AppSettings appSettings;
    private YandexBooksApiClient apiClient;
    private DatabaseHelper dbHelper;
    private CacheManager cacheManager;
    private CoverLoader coverLoader;

    private String currentShelf = "reading";
    private String allShelfFilter = "all"; // all | all_to_read | all_reading | all_done
    private String userBooksFilter = "user_books"; // user_books | user_books_to_read | user_books_reading | user_books_done
    private volatile long lastDownloadedReconcileElapsedMs = 0L;
    private String activeCustomShelfUuid = null;
    private String activeCustomShelfTitle = "";
    private String activeCustomShelfKind = "own";
    private boolean activeCustomShelfEditable = false;
    private int cachedOwnShelvesCount = 0;
    private int cachedFollowedShelvesCount = 0;
    private int cachedFollowedAuthorsCount = 0;
    private boolean wasStoppedInBackground = false;
    private final com.onyx.yandexbooks.core.sync.SyncOrchestrator.SyncObserver orchestratorObserver =
            new com.onyx.yandexbooks.core.sync.SyncOrchestrator.SyncObserver() {
                @Override
                public void onSyncCompleted(String mode, boolean libraryChanged, boolean progressChanged) {
                    if (!isActivityAlive()) return;
                    if (activeSyncDialog != null && activeSyncDialog.isShowing()) {
                        return;
                    }
                    boolean isLocalShelf = !"catalog".equals(currentShelf) && !"search".equals(currentShelf)
                            && !"custom_shelf".equals(currentShelf) && !"user_books".equals(currentShelf);
                    if (isLocalShelf && loadingTextView != null && loadingTextView.getVisibility() == View.VISIBLE) {
                        loadingTextView.setVisibility(View.GONE);
                    }
                    if (libraryChanged || progressChanged || "FULL".equals(mode)) {
                        if (!"catalog".equals(currentShelf) && !"search".equals(currentShelf)
                                && !"my_books".equals(currentShelf) && !"custom_shelf".equals(currentShelf)
                                && !"user_books".equals(currentShelf)) {
                            setCurrentBooks(getBooksForCurrentView(getDbShelfKeyForCurrentView()));
                            adapter.notifyDataSetChanged();
                            updateEmptyState();
                            updateShelfFooter();
                            postShelfFooterRefresh();
                        } else if ("my_books".equals(currentShelf)) {
                            updateMyBooksHubCounts();
                        } else if (adapter != null) {
                            adapter.notifyDataSetChanged();
                        }
                        if ("all".equals(currentShelf)) {
                            updateAllFilterButtons();
                        }
                    }
                    updateTabBadges();
                }
            };
    private volatile boolean isCatalogLoading = false;
    private List<Book> currentBooks = new ArrayList<>();
    private final Object currentBooksLock = new Object();
    private BooksAdapter adapter;
    private long lastReaderLaunchElapsedMs = 0L;
    private String lastReaderLaunchUuid = null;
    private long lastDialogOpenElapsedMs = 0L;
    private YandexBooksApiClient.AuthExpiredListener registeredAuthExpiredListener;
    private boolean isAuthLaunching = false;
    private boolean justReturnedFromAuth = false;
    private final java.util.concurrent.atomic.AtomicLong loadBooksSeqId = new java.util.concurrent.atomic.AtomicLong(0L);
    private final Handler mainUiHandler = new Handler(Looper.getMainLooper());
    private final java.util.Set<Dialog> activeDialogs = new java.util.HashSet<Dialog>();
    private long lastNetConnectedSyncElapsedMs = 0L;
    private Dialog activeSyncDialog = null;
    private AlertDialog activeBookLoadingDialog = null;
    private String activeBookLoadingUuid = null;

    private TextView shelfFooterStatus;
    private Button btnShelfPrevPage;
    private Button btnShelfNextPage;
    private TextView shelfPageIndicator;

    private static boolean sUpdateNotifiedThisSession = false;
    private static boolean sUpdateCheckedSuccessfully = false;
    private static long sLastScaleRecreateMs = 0L;
    private boolean waitingStoragePermissionForRestore = false;
    private boolean crashDialogCheckedThisLaunch = false;
    private volatile boolean pendingAuthExpiredPrompt = false;
    private final Runnable deferredAuthExpiredRunnable = new Runnable() {
        @Override
        public void run() {
            if (!pendingAuthExpiredPrompt || !isActivityAlive() || isAuthLaunching) return;
            if (!hasWindowFocus() || hasAnyActiveDialogShowing()) return;
            pendingAuthExpiredPrompt = false;
            showAuthExpiredPrompt();
        }
    };
    private long lastAutoBackupMs = 0L;
    private BroadcastReceiver networkReceiver;

    private final AboutSupportDialogs.DialogRegistry supportDialogRegistry = new AboutSupportDialogs.DialogRegistry() {
        @Override
        public void onDialogCreated(Dialog dialog) {
            registerActiveDialog(dialog);
        }

        @Override
        public void onDialogDismissed(Dialog dialog) {
            activeDialogs.remove(dialog);
        }
    };

    private boolean canOpenDialogNow() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastDialogOpenElapsedMs < 400L) {
            return false;
        }
        lastDialogOpenElapsedMs = now;
        return true;
    }

    private void setCurrentBooks(List<Book> books) {
        synchronized (currentBooksLock) {
            currentBooks = (books != null) ? books : new ArrayList<Book>();
        }
    }

    private void clearCurrentBooks() {
        synchronized (currentBooksLock) {
            currentBooks.clear();
        }
    }

    private List<Book> getCurrentBooksSnapshot() {
        synchronized (currentBooksLock) {
            return new ArrayList<>(currentBooks);
        }
    }

    private int getCurrentBooksCount() {
        synchronized (currentBooksLock) {
            return currentBooks.size();
        }
    }

    private void removeBookFromCurrentBooksByUuid(String uuid) {
        if (uuid == null) return;
        synchronized (currentBooksLock) {
            for (int i = currentBooks.size() - 1; i >= 0; i--) {
                Book cb = currentBooks.get(i);
                if (cb != null && uuid.equals(cb.getUuid())) {
                    currentBooks.remove(i);
                }
            }
        }
    }

    private void scheduleCrashRecoveryDialogIfNeeded() {
        if (crashDialogCheckedThisLaunch) return;
        crashDialogCheckedThisLaunch = true;
        if (!com.onyx.yandexbooks.core.diag.CrashHandler.hasPendingCrash(this)) return;
        mainUiHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isActivityAlive() && !isAuthLaunching) {
                    AboutSupportDialogs.showCrashRecoveryDialog(MainActivity.this, supportDialogRegistry);
                }
            }
        }, 450L);
    }

    @Override
    protected void attachBaseContext(Context newBase) {
        float uiScale = 1.0f;
        try {
            uiScale = new com.onyx.yandexbooks.core.storage.AppSettings(newBase).getUiScale();
        } catch (Throwable ignored) {}
        super.attachBaseContext(com.onyx.yandexbooks.core.ui.UiScaleHelper.wrapBaseContext(newBase, uiScale));
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (wasStoppedInBackground && tokenStorage != null && tokenStorage.isAuthorized()) {
            wasStoppedInBackground = false;
            com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).triggerFlushUpdates("hot_start");
        }
        if (networkReceiver == null) {
            networkReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (isNetworkAvailable()) {
                        long nowElapsed = android.os.SystemClock.elapsedRealtime();
                        if (nowElapsed - lastNetConnectedSyncElapsedMs < 5000L) {
                            return;
                        }
                        lastNetConnectedSyncElapsedMs = nowElapsed;
                        if (!sUpdateCheckedSuccessfully) {
                            checkAppUpdate(false);
                        }
                        if (dbHelper != null && tokenStorage != null && tokenStorage.isAuthorized()) {
                            SyncOrchestrator.getInstance(MainActivity.this).triggerFullSync("wifi_connected");
                            if (!dbHelper.getBooksNeedingCloudReset().isEmpty() || !dbHelper.getUnsyncedProgressList().isEmpty()) {
                                SyncOrchestrator.getInstance(MainActivity.this).flushOfflineQueue();
                            }
                            apiClient.fetchUserUploadedBooks(new YandexBooksApiClient.ApiCallback<List<Book>>() {
                                @Override
                                public void onSuccess(List<Book> userBooks) {
                                    if (!isActivityAlive() || userBooks == null) return;
                                    dbHelper.reconcileUserUploadedBooks(userBooks, apiClient.wasLastUserUploadsComplete());
                                    if ("user_books".equals(currentShelf)) {
                                        refreshBooksFromLocalCache(currentShelf);
                                    }
                                    updateTabBadges();
                                    if ("my_books".equals(currentShelf)) {
                                        updateMyBooksHubCounts();
                                    }
                                }
                                @Override
                                public void onError(String errorMessage) {}
                            });
                        }
                    }
                }
            };
            try {
                registerReceiver(networkReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
            } catch (Exception ignored) {}
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        wasStoppedInBackground = true;
        if (networkReceiver != null) {
            try {
                unregisterReceiver(networkReceiver);
            } catch (Exception ignored) {}
            networkReceiver = null;
        }
    }

    private boolean isActivityAlive() {
        if (isFinishing()) return false;
        if (android.os.Build.VERSION.SDK_INT >= 17 && isDestroyed()) return false;
        return true;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        mainUiHandler.removeCallbacks(deferredAuthExpiredRunnable);
        if (hasFocus && pendingAuthExpiredPrompt && isActivityAlive() && !isAuthLaunching) {
            mainUiHandler.postDelayed(deferredAuthExpiredRunnable, 450L);
        }
    }

    private boolean hasAnyActiveDialogShowing() {
        for (Dialog d : activeDialogs) {
            if (d != null && d.isShowing()) {
                return true;
            }
        }
        if (com.onyx.yandexbooks.core.ui.EinkNotice.isShowingForActivity(this)) {
            return true;
        }
        return com.onyx.yandexbooks.core.update.AppUpdateManager.getInstance().hasActiveDialog();
    }

    private void showAuthExpiredPrompt() {
        EinkNotice.showConfirm(MainActivity.this, "Сессия истекла",
                "Сессия Яндекс Книг истекла (401 / TOKEN_EXPIRED).\nЛокальные книги сохранены. Выполнить повторный вход?",
                "Войти", "Позже", new Runnable() {
                    @Override
                    public void run() {
                        if (isActivityAlive() && !isAuthLaunching) {
                            isAuthLaunching = true;
                            startActivityForResult(new Intent(MainActivity.this, AuthActivity.class), REQUEST_AUTH);
                        }
                    }
                }, null);
    }

    private void registerActiveDialog(final Dialog dialog) {
        if (dialog == null) return;
        java.util.Iterator<Dialog> it = activeDialogs.iterator();
        while (it.hasNext()) {
            Dialog existing = it.next();
            if (existing == null || !existing.isShowing()) {
                it.remove();
            }
        }
        activeDialogs.add(dialog);
    }

    private void applyEinkDialogWindowFlags(Dialog dialog) {
        if (dialog != null && dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setWindowAnimations(0);
        }
    }

    @Override
    protected void onDestroy() {
        com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).removeObserver(orchestratorObserver);
        YandexBooksApiClient.clearAuthExpiredListenerIfSame(registeredAuthExpiredListener);
        registeredAuthExpiredListener = null;
        com.onyx.yandexbooks.core.ui.EinkNotice.dismissForActivity(this);
        mainUiHandler.removeCallbacksAndMessages(null);
        for (Dialog d : new ArrayList<Dialog>(activeDialogs)) {
            try {
                if (d != null && d.isShowing()) {
                    d.dismiss();
                }
            } catch (Throwable ignored) {}
        }
        activeDialogs.clear();
        activeSyncDialog = null;
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (outState != null) {
            outState.putString("state_current_shelf", currentShelf);
            outState.putString("state_all_filter", allShelfFilter);
            outState.putString("state_custom_shelf_uuid", activeCustomShelfUuid);
            outState.putString("state_custom_shelf_title", activeCustomShelfTitle);
            outState.putString("state_custom_shelf_kind", activeCustomShelfKind);
            outState.putBoolean("state_custom_shelf_editable", activeCustomShelfEditable);
            outState.putString("state_catalog_shelf_uuid", selectedCatalogShelfUuid);
            outState.putString("state_catalog_shelf_title", selectedCatalogShelfTitle);
            if (searchQueryInput != null) {
                outState.putString("state_search_query", searchQueryInput.getText().toString());
            }
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean bypassSafeMode = getIntent() != null && getIntent().getBooleanExtra(SafeModeActivity.EXTRA_BYPASS_AUTO_OPEN, false);
        if (!bypassSafeMode && com.onyx.yandexbooks.core.diag.CrashLoopGuard.shouldEnterSafeMode(this)) {
            com.onyx.yandexbooks.core.diag.CrashLoopGuard.markSafeModeEntered();
            com.onyx.yandexbooks.core.diag.DiagLogger.breadcrumb("MAIN", "enter SafeMode");
            startActivity(new Intent(this, SafeModeActivity.class));
            finish();
            return;
        }
        com.onyx.yandexbooks.YandexBooksApp.ensureServicesInitialized(this);
        com.onyx.yandexbooks.core.diag.DiagLogger.breadcrumb("MAIN", "onCreate restored=" + (savedInstanceState != null));
        if (savedInstanceState != null) {
            String savedShelf = savedInstanceState.getString("state_current_shelf");
            if (savedShelf != null && !savedShelf.isEmpty()) {
                currentShelf = savedShelf;
            }
            String savedFilter = savedInstanceState.getString("state_all_filter");
            if (savedFilter != null && !savedFilter.isEmpty()) {
                allShelfFilter = savedFilter;
            }
            activeCustomShelfUuid = savedInstanceState.getString("state_custom_shelf_uuid");
            activeCustomShelfTitle = savedInstanceState.getString("state_custom_shelf_title", "");
            activeCustomShelfKind = savedInstanceState.getString("state_custom_shelf_kind", "own");
            activeCustomShelfEditable = savedInstanceState.getBoolean("state_custom_shelf_editable", false);
            if ("custom_shelf".equals(currentShelf) && (activeCustomShelfUuid == null || activeCustomShelfUuid.isEmpty())) {
                currentShelf = "my_books";
            }
            String savedCatUuid = savedInstanceState.getString("state_catalog_shelf_uuid");
            if (savedCatUuid != null && !savedCatUuid.isEmpty()) {
                selectedCatalogShelfUuid = savedCatUuid;
                selectedCatalogShelfTitle = savedInstanceState.getString("state_catalog_shelf_title", "Популярное");
            }
        }
        appSettings = new com.onyx.yandexbooks.core.storage.AppSettings(this);
        OrientationHelper.applyLibraryOrientation(this, appSettings);
        EinkSystemBarsHelper.applyStatusBarTheme(this, false);
        tokenStorage = new TokenStorage(this);
        dbHelper = DatabaseHelper.getInstance(this);
        // Автоматическое восстановление резервной копии до масштабирования и разметки экрана
        dbHelper.restoreBackupFromPublicStorageIfNeeded(this);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(this, appSettings.getUiScale());
        setContentView(R.layout.activity_main);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyViewTreeScale(findViewById(android.R.id.content), appSettings.getUiScale());

        boolean wasAuthorized = tokenStorage.isAuthorized();
        boolean requestedStorage = requestRuntimeStoragePermissionsIfNeeded();
        waitingStoragePermissionForRestore = !wasAuthorized && requestedStorage;
        apiClient = new YandexBooksApiClient(tokenStorage);
        cacheManager = new CacheManager(this, apiClient);
        coverLoader = CoverLoader.getInstance(this);

        booksListView = (EinkListView) findViewById(R.id.books_list_view);
        EpdController.configureEinkListView(this, booksListView);
        mainHeaderBar = (LinearLayout) findViewById(R.id.main_header_bar);
        mainHeaderTitle = (TextView) findViewById(R.id.main_header_title);
        mainTabsBar = (LinearLayout) findViewById(R.id.main_tabs_bar);
        shelfFooterBar = (LinearLayout) findViewById(R.id.shelf_footer_bar);
        tabReadingBtn = (Button) findViewById(R.id.tab_reading_btn);
        tabDoneBtn = (Button) findViewById(R.id.tab_done_btn);
        tabCatalogBtn = (Button) findViewById(R.id.tab_catalog_btn);
        tabSearchBtn = (Button) findViewById(R.id.tab_search_btn);

        allFilterBarContainer = (LinearLayout) findViewById(R.id.all_filter_bar_container);
        allFilterBarDivider = findViewById(R.id.all_filter_bar_divider);
        filterAllBtn = (Button) findViewById(R.id.filter_all_btn);
        filterToReadBtn = (Button) findViewById(R.id.filter_toread_btn);
        filterReadingBtn = (Button) findViewById(R.id.filter_reading_btn);
        filterDoneBtn = (Button) findViewById(R.id.filter_done_btn);
        btnLibrarySort = (Button) findViewById(R.id.btn_library_sort);

        subHeaderBarContainer = (LinearLayout) findViewById(R.id.sub_header_bar_container);
        subHeaderBarDivider = findViewById(R.id.sub_header_bar_divider);
        btnSubBack = (Button) findViewById(R.id.btn_sub_back);
        subHeaderTitle = (TextView) findViewById(R.id.sub_header_title);
        btnSubAction = (Button) findViewById(R.id.btn_sub_action);

        myBooksScroll = (com.onyx.yandexbooks.core.eink.EinkScrollView) findViewById(R.id.my_books_scroll);
        myBooksBtnReading = (Button) findViewById(R.id.my_books_btn_reading);
        myBooksBtnAll = (Button) findViewById(R.id.my_books_btn_all);
        myBooksBtnNotReading = (Button) findViewById(R.id.my_books_btn_not_reading);
        myBooksBtnDone = (Button) findViewById(R.id.my_books_btn_done);
        myBooksBtnDownloaded = (Button) findViewById(R.id.my_books_btn_downloaded);
        myBooksBtnSeries = (Button) findViewById(R.id.my_books_btn_series);
        myBooksBtnOwnShelves = (Button) findViewById(R.id.my_books_btn_own_shelves);
        myBooksBtnFollowedShelves = (Button) findViewById(R.id.my_books_btn_followed_shelves);
        myBooksBtnFollowedAuthors = (Button) findViewById(R.id.my_books_btn_followed_authors);
        myBooksBtnUserFiles = (Button) findViewById(R.id.my_books_btn_user_files);
        setupMyBooksAndFilters();
        com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).addObserver(orchestratorObserver);
        registeredAuthExpiredListener = new YandexBooksApiClient.AuthExpiredListener() {
            @Override
            public void onAuthExpired() {
                if (!isActivityAlive() || isAuthLaunching) return;
                if (!hasWindowFocus() || hasAnyActiveDialogShowing()) {
                    pendingAuthExpiredPrompt = true;
                    return;
                }
                showAuthExpiredPrompt();
            }
        };
        YandexBooksApiClient.setAuthExpiredListener(registeredAuthExpiredListener);

        catalogBarContainer = (LinearLayout) findViewById(R.id.catalog_bar_container);
        catalogBarDivider = findViewById(R.id.catalog_bar_divider);
        btnCatalogCategory = (Button) findViewById(R.id.btn_catalog_category);
        btnCatalogReload = (Button) findViewById(R.id.btn_catalog_reload);
        if (btnCatalogCategory != null) {
            btnCatalogCategory.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showCatalogCategoryDialog();
                }
            });
        }
        if (btnCatalogReload != null) {
            btnCatalogReload.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    loadCatalog();
                }
            });
        }

        btnToggleReaderMode = (Button) findViewById(R.id.btn_toggle_reader_mode);
        btnCheckUpdate = (Button) findViewById(R.id.btn_check_update);
        btnMainMenu = (Button) findViewById(R.id.btn_main_menu);

        searchBarContainer = (LinearLayout) findViewById(R.id.search_bar_container);
        searchBarDivider = findViewById(R.id.search_bar_divider);
        searchQueryInput = (EditText) findViewById(R.id.search_query_input);
        btnSearchSubmit = (Button) findViewById(R.id.btn_search_submit);

        loadingTextView = (TextView) findViewById(R.id.loading_text);
        emptyStateContainer = findViewById(R.id.empty_state_container);
        emptyShelfTitleView = (TextView) findViewById(R.id.empty_shelf_title_view);
        emptyShelfHintView = (TextView) findViewById(R.id.empty_shelf_hint_view);
        btnRefreshShelf = (Button) findViewById(R.id.btn_refresh_shelf);

        shelfFooterStatus = (TextView) findViewById(R.id.shelf_footer_status);
        btnShelfPrevPage = (Button) findViewById(R.id.btn_shelf_prev_page);
        btnShelfNextPage = (Button) findViewById(R.id.btn_shelf_next_page);
        shelfPageIndicator = (TextView) findViewById(R.id.shelf_page_indicator);

        adapter = new BooksAdapter();
        booksListView.setAdapter(adapter);

        setupTabs();
        setupHeaderActions();
        setupSearchActions();
        setupFooterActions();
        if (savedInstanceState != null && searchQueryInput != null) {
            String savedQuery = savedInstanceState.getString("state_search_query", "");
            if (savedQuery != null && !savedQuery.isEmpty()) {
                searchQueryInput.setText(savedQuery);
            }
        }
        applyMainVisualPreferences();
        updateTabStyles();
        updateTabAccessoryBars();
        updateAllFilterButtons();
        // Автоматическая фоновая очистка устаревших установочных APK прошлых версий
        AppUpdateManager.getInstance().cleanupObsoleteApksAsync(this);

        if (!waitingStoragePermissionForRestore) {
            checkAuthAndLoad();
        }
    }

    private boolean requestRuntimeStoragePermissionsIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            try {
                java.lang.reflect.Method checkSelf = android.content.Context.class.getMethod("checkSelfPermission", String.class);
                Object res = checkSelf.invoke(this, "android.permission.WRITE_EXTERNAL_STORAGE");
                if (res instanceof Integer && ((Integer) res) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    java.lang.reflect.Method reqPerms = android.app.Activity.class.getMethod("requestPermissions", String[].class, int.class);
                    reqPerms.invoke(this, new String[]{
                            "android.permission.WRITE_EXTERNAL_STORAGE",
                            "android.permission.READ_EXTERNAL_STORAGE"
                    }, 1002);
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == 1002) {
            boolean wasWaiting = waitingStoragePermissionForRestore;
            waitingStoragePermissionForRestore = false;
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (granted && dbHelper != null) {
                AppUpdateManager.getInstance().cleanupObsoleteApksAsync(this);
                if (dbHelper.restoreBackupFromPublicStorageIfNeeded(this)) {
                    com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(this, appSettings.getUiScale());
                    applyMainVisualPreferences();
                    updateReaderModeButton();
                    if (!wasWaiting) {
                        refreshBooksFromLocalCache(currentShelf);
                        updateTabBadges();
                    }
                }
            }
            if (wasWaiting) {
                checkAuthAndLoad();
            }
        }
    }

    private void checkAuthAndLoad() {
        checkAuthAndLoad("warm_start");
    }

    private void checkAuthAndLoad(String syncReason) {
        if (!tokenStorage.isAuthorized()) {
            if (!isAuthLaunching) {
                isAuthLaunching = true;
                startActivityForResult(new Intent(this, AuthActivity.class), REQUEST_AUTH);
            }
        } else {
            isAuthLaunching = false;
            if ("my_books".equals(currentShelf)) {
                loadingTextView.setVisibility(View.GONE);
                if (booksListView != null) booksListView.setVisibility(View.GONE);
                if (emptyStateContainer != null) emptyStateContainer.setVisibility(View.GONE);
                updateMyBooksHubCounts();
                updateTabBadges();
                updateTabStyles();
                updateShelfFooter();
                refreshMyBooksCloudCountsAsync();
            } else if ("catalog".equals(currentShelf)) {
                loadCatalog();
            } else if ("search".equals(currentShelf)) {
                loadingTextView.setVisibility(View.GONE);
                clearCurrentBooks();
                adapter.notifyDataSetChanged();
                updateTabBadges();
                updateTabStyles();
                updateEmptyState();
                updateShelfFooter();
                String restoredQ = searchQueryInput != null ? searchQueryInput.getText().toString().trim() : "";
                if (!restoredQ.isEmpty() && isNetworkAvailable()) {
                    executeSearch(restoredQ);
                }
            } else if ("user_books".equals(currentShelf)) {
                loadUserUploadedBooks();
            } else if ("custom_shelf".equals(currentShelf)) {
                if (activeCustomShelfUuid != null && !activeCustomShelfUuid.isEmpty()) {
                    loadCustomBookshelfBooks(activeCustomShelfUuid, activeCustomShelfTitle, activeCustomShelfKind, activeCustomShelfEditable);
                } else {
                    switchTab("my_books");
                }
            } else {
                refreshBooksFromLocalCache(currentShelf);
            }
            if (isNetworkAvailable()) {
                if (loadingTextView != null && currentBooks != null && currentBooks.isEmpty()
                        && !"my_books".equals(currentShelf) && !"catalog".equals(currentShelf)
                        && !"search".equals(currentShelf) && !"downloaded".equals(currentShelf)) {
                    loadingTextView.setText("Загрузка библиотеки...");
                    loadingTextView.setVisibility(View.VISIBLE);
                }
                SyncOrchestrator.getInstance(this).triggerFullSync(syncReason);
                SyncOrchestrator.getInstance(this).flushOfflineQueue();
                com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
                    @Override
                    public void run() {
                        if (dbHelper != null && coverLoader != null) {
                            coverLoader.prefetchLibraryCovers(dbHelper.getBooksByShelf("all"));
                        }
                    }
                });
                apiClient.fetchUserUploadedBooks(new YandexBooksApiClient.ApiCallback<List<Book>>() {
                    @Override
                    public void onSuccess(List<Book> userBooks) {
                        if (!isActivityAlive() || userBooks == null) return;
                        dbHelper.reconcileUserUploadedBooks(userBooks, apiClient.wasLastUserUploadsComplete());
                        updateTabBadges();
                        if ("my_books".equals(currentShelf)) {
                            updateMyBooksHubCounts();
                        }
                    }

                    @Override
                    public void onError(String errorMessage) {}
                });
            }
            checkAppUpdate(false);
            scheduleCrashRecoveryDialogIfNeeded();
            if (com.onyx.yandexbooks.core.storage.SafeDatabaseErrorHandler.consumePendingCorruptionNotice(this)) {
                EinkNotice.show(this, "База данных восстановлена",
                        "Обнаружено повреждение локальной базы SQLite. Данные пересозданы и запущена повторная синхронизация с облаком.");
            }
        }
    }

    private void setupHeaderActions() {
        updateReaderModeButton();

        btnToggleReaderMode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showReaderModeSelectionDialog();
            }
        });
        btnToggleReaderMode.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                showReaderModeSelectionDialog();
                return true;
            }
        });

        if (btnCheckUpdate != null) {
            btnCheckUpdate.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    checkAppUpdate(true);
                }
            });
        }

        if (btnMainMenu != null) {
            btnMainMenu.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showMainMenuDialog();
                }
            });
        }

        if (btnRefreshShelf != null) {
            btnRefreshShelf.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if ("catalog".equals(currentShelf)) {
                        loadCatalog();
                    } else if ("user_books".equals(currentShelf)) {
                        loadUserUploadedBooks();
                    } else if ("custom_shelf".equals(currentShelf) && activeCustomShelfUuid != null) {
                        loadCustomBookshelfBooks(activeCustomShelfUuid, activeCustomShelfTitle, activeCustomShelfKind, activeCustomShelfEditable);
                    } else if ("search".equals(currentShelf)) {
                        String q = searchQueryInput != null ? searchQueryInput.getText().toString().trim() : "";
                        if (!isNetworkAvailable() && !q.isEmpty()) {
                            executeSearch(q);
                        } else {
                            if (searchQueryInput != null) {
                                searchQueryInput.setText("");
                                searchQueryInput.requestFocus();
                            }
                            clearCurrentBooks();
                            adapter.notifyDataSetChanged();
                            updateEmptyState();
                            updateShelfFooter();
                        }
                    } else {
                        refreshBooksFromLocalCache(currentShelf);
                        if (loadingTextView != null && currentBooks != null && currentBooks.isEmpty()
                                && isNetworkAvailable() && !"downloaded".equals(currentShelf)) {
                            loadingTextView.setText("Загрузка библиотеки...");
                            loadingTextView.setVisibility(View.VISIBLE);
                        }
                        com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(MainActivity.this)
                                .triggerFullSync("reload_button");
                    }
                }
            });
        }
    }

    private void setupSearchActions() {
        if (btnSearchSubmit != null && searchQueryInput != null) {
            btnSearchSubmit.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    executeSearch(searchQueryInput.getText().toString().trim());
                }
            });

            searchQueryInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
                @Override
                public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                    if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
                            || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
                        executeSearch(searchQueryInput.getText().toString().trim());
                        return true;
                    }
                    return false;
                }
            });
        }
    }

    private void showMainMenuDialog() {
        if (!isActivityAlive() || !canOpenDialogNow()) return;
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);

        float density = getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = getResources().getDisplayMetrics();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int padH = (int) (14 * density);
        int padV = (int) (12 * density);
        root.setPadding(padH, padV, padH, padV);

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setPadding(0, 0, 0, (int) (6 * density));

        TextView titleView = new TextView(this);
        titleView.setText("Меню приложения");
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding((int) (28 * density), 0, 0, 0);
        headerRow.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        Button btnTopClose = new Button(this);
        btnTopClose.setText("X");
        btnTopClose.setTextSize(12);
        btnTopClose.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnTopClose, false);
        btnTopClose.setPadding(0, 0, 0, 0);
        btnTopClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        headerRow.addView(btnTopClose, new LinearLayout.LayoutParams((int) (30 * density), (int) (28 * density)));
        root.addView(headerRow);

        View divider = new View(this);
        divider.setBackgroundColor(Color.BLACK);
        root.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density)));

        final TextView accountView = new TextView(this);
        String savedLogin = (tokenStorage != null) ? tokenStorage.getUserLogin() : "";
        accountView.setText("Аккаунт: " + ((savedLogin != null && !savedLogin.trim().isEmpty()) ? savedLogin : "определяется..."));
        accountView.setTextSize(12);
        accountView.setTypeface(null, Typeface.BOLD);
        accountView.setTextColor(Color.BLACK);
        accountView.setGravity(Gravity.CENTER);
        accountView.setPadding(0, (int) (4 * density), 0, (int) (2 * density));
        root.addView(accountView);
        if ((savedLogin == null || savedLogin.trim().isEmpty()) && apiClient != null && tokenStorage != null && tokenStorage.isAuthorized()) {
            apiClient.fetchCurrentUserLogin(new YandexBooksApiClient.ApiCallback<String>() {
                @Override
                public void onSuccess(String login) {
                    if (login != null && !login.trim().isEmpty()) {
                        accountView.setText("Аккаунт: " + login);
                    } else {
                        accountView.setText("Аккаунт: авторизован");
                    }
                }
                @Override
                public void onError(String errorMessage) {
                    accountView.setText("Аккаунт: авторизован");
                }
            });
        }

        final com.onyx.yandexbooks.core.eink.EinkScrollView menuScroll = new com.onyx.yandexbooks.core.eink.EinkScrollView(this);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        scrollLp.setMargins(0, (int) (4 * density), 0, (int) (4 * density));
        menuScroll.setLayoutParams(scrollLp);

        LinearLayout listLayout = new LinearLayout(this);
        listLayout.setOrientation(LinearLayout.VERTICAL);
        listLayout.setPadding(0, (int) (2 * density), 0, (int) (2 * density));

        Button btnBatchDownload = createMenuButton("Скачать полку", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                startBatchDownloadCurrentShelf();
            }
        }, density);
        listLayout.addView(btnBatchDownload);

        Button btnSync = createMenuButton("Синхронизация", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                v.setEnabled(false);
                dialog.dismiss();
                startInteractiveSync("menu_manual_sync");
            }
        }, density);
        listLayout.addView(btnSync);

        Button btnReadingStats = createMenuButton("Статистика чтения", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                com.onyx.yandexbooks.ui.library.ReadingStatsDialog.show(
                        MainActivity.this,
                        dbHelper,
                        new com.onyx.yandexbooks.ui.library.ReadingStatsDialog.DialogLifecycleListener() {
                            @Override
                            public void onDialogCreated(Dialog d) {
                                registerActiveDialog(d);
                            }

                            @Override
                            public void onDialogDismissed(Dialog d) {
                                activeDialogs.remove(d);
                            }
                        });
            }
        }, density);
        listLayout.addView(btnReadingStats);

        // Вспомогательный обработчик интерактивной синхронизации полок/библиотеки находится в startInteractiveSync

        Button btnUiScale = createMenuButton("Внешний вид и интерфейс ПО", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                showAppAppearanceDialog();
            }
        }, density);
        listLayout.addView(btnUiScale);

        Button btnStorage = createMenuButton("Хранилище книг", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                showBookStorageDialog();
            }
        }, density);
        listLayout.addView(btnStorage);

        Button btnUpdate = createMenuButton("Обновление ПО", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                checkAppUpdate(true);
            }
        }, density);
        listLayout.addView(btnUpdate);

        Button btnArchive = createMenuButton("Архив версий и откат ПО", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                AppUpdateManager.getInstance().showReleaseArchiveDialog(MainActivity.this);
            }
        }, density);
        listLayout.addView(btnArchive);

        Button btnRefresh = createMenuButton("Очистить экран", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                EpdController.requestFullRefresh(MainActivity.this, null);
            }
        }, density);
        listLayout.addView(btnRefresh);

        Button btnAboutSupport = createMenuButton("О программе / Сообщить об ошибке", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                AboutSupportDialogs.showAboutDialog(MainActivity.this, supportDialogRegistry, new Runnable() {
                    @Override
                    public void run() {
                        showMainMenuDialog();
                    }
                });
            }
        }, density);
        btnAboutSupport.setBackgroundResource(R.drawable.btn_eink_primary);
        listLayout.addView(btnAboutSupport);

        Button btnLogoutItem = createMenuButton("Выйти из аккаунта", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                showLogoutConfirmDialog();
            }
        }, density);
        listLayout.addView(btnLogoutItem);

        menuScroll.addView(listLayout);
        root.addView(menuScroll);

        TextView tvBetaNotice = new TextView(this);
        tvBetaNotice.setText("Яндекс Книги Lite v" + AppUpdateManager.getInstance().getCurrentVersionName(this));
        tvBetaNotice.setTextSize(12);
        tvBetaNotice.setTypeface(null, Typeface.BOLD);
        tvBetaNotice.setTextColor(Color.BLACK);
        tvBetaNotice.setGravity(Gravity.CENTER);
        tvBetaNotice.setPadding(0, (int) (3 * density), 0, (int) (6 * density));
        root.addView(tvBetaNotice);

        LinearLayout bottomBtnRow = new LinearLayout(this);
        bottomBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        bottomBtnRow.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (36 * density)));

        Button btnClose = new Button(this);
        btnClose.setText("Свернуть меню");
        btnClose.setTextSize(11.5f);
        btnClose.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnClose, false);
        btnClose.setPadding((int) (4 * density), 0, (int) (4 * density), 0);
        btnClose.setSingleLine(true);
        btnClose.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lpClose = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        lpClose.setMargins(0, 0, (int) (3 * density), 0);
        btnClose.setLayoutParams(lpClose);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        bottomBtnRow.addView(btnClose);

        Button btnExitApp = new Button(this);
        btnExitApp.setText("Выйти из ПО");
        btnExitApp.setTextSize(11.0f);
        btnExitApp.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnExitApp, false);
        btnExitApp.setPadding((int) (4 * density), 0, (int) (4 * density), 0);
        btnExitApp.setSingleLine(true);
        btnExitApp.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lpExit = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        lpExit.setMargins((int) (3 * density), 0, 0, 0);
        btnExitApp.setLayoutParams(lpExit);
        btnExitApp.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                finish();
            }
        });
        bottomBtnRow.addView(btnExitApp);
        root.addView(bottomBtnRow);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final int targetW = (int) (dm.widthPixels * 0.90);
        final int targetH = Math.min((int) (dm.heightPixels * 0.92), (int) (595 * density));
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                        || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        boolean down = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN);
                        menuScroll.pageScrollEink(down);
                    }
                    return true;
                }
                if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    return true;
                }
                return false;
            }
        });

        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                if (dialog.getWindow() != null) {
                    dialog.getWindow().setLayout(targetW, targetH);
                }
                EpdController.requestFullRefresh(MainActivity.this, root);
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialogs.remove(dialog);
                EpdController.requestFullRefresh(MainActivity.this, null);
            }
        });

        registerActiveDialog(dialog);
        dialog.show();

        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, targetH);
        }
    }

    private void applyMainVisualPreferences() {
        float density = getResources().getDisplayMetrics().density;
        String mode = appSettings.getPanelSizeMode();

        int headerBarDp = 44;
        int headerBtnDp = 34;
        float headerTitleSp = 14f;
        float headerBtnSp = 12.5f;
        int menuMinWDp = 76;
        int tabsBarDp = 40;
        int tabBtnDp = 34;
        float tabSp = 10.5f;
        int footerBarDp = 46;
        int footerBtnDp = 34;
        float footerTextSp = 12.5f;
        float footerBtnSp = 12f;

        float fontScale = 1.0f;
        try {
            fontScale = Math.max(1.0f, getResources().getConfiguration().fontScale);
        } catch (Throwable ignored) {
            fontScale = 1.0f;
        }
        float scaleBoost = 1.0f + Math.max(0f, fontScale - 1.0f) * 0.75f;
        headerBarDp = Math.round(headerBarDp * scaleBoost);
        headerBtnDp = Math.round(headerBtnDp * scaleBoost);
        tabsBarDp = Math.round(tabsBarDp * scaleBoost);
        tabBtnDp = Math.round(tabBtnDp * scaleBoost);
        footerBarDp = Math.round(footerBarDp * scaleBoost);
        footerBtnDp = Math.round(footerBtnDp * scaleBoost);
        if (com.onyx.yandexbooks.core.storage.AppSettings.PANEL_SIZE_COMPACT.equalsIgnoreCase(mode)) {
            headerBarDp = Math.round(38 * scaleBoost);
            headerBtnDp = Math.round(30 * scaleBoost);
            headerTitleSp = 13f; headerBtnSp = 11f; menuMinWDp = 62;
            tabsBarDp = Math.round(38 * scaleBoost);
            tabBtnDp = Math.round(30 * scaleBoost);
            tabSp = 9.5f;
            footerBarDp = Math.round(40 * scaleBoost);
            footerBtnDp = Math.round(30 * scaleBoost);
            footerTextSp = 11.5f; footerBtnSp = 11f;
        } else if (com.onyx.yandexbooks.core.storage.AppSettings.PANEL_SIZE_LARGE.equalsIgnoreCase(mode)) {
            headerBarDp = Math.round(52 * scaleBoost);
            headerBtnDp = Math.round(42 * scaleBoost);
            headerTitleSp = 15.5f; headerBtnSp = 14f; menuMinWDp = 88;
            tabsBarDp = Math.round(48 * scaleBoost);
            tabBtnDp = Math.round(40 * scaleBoost);
            tabSp = 11.5f;
            footerBarDp = Math.round(54 * scaleBoost);
            footerBtnDp = Math.round(40 * scaleBoost);
            footerTextSp = 14f; footerBtnSp = 13.5f;
        } else if (com.onyx.yandexbooks.core.storage.AppSettings.PANEL_SIZE_XLARGE.equalsIgnoreCase(mode)) {
            headerBarDp = Math.round(60 * scaleBoost);
            headerBtnDp = Math.round(48 * scaleBoost);
            headerTitleSp = 17f; headerBtnSp = 15.5f; menuMinWDp = 100;
            tabsBarDp = Math.round(54 * scaleBoost);
            tabBtnDp = Math.round(46 * scaleBoost);
            tabSp = 12.5f;
            footerBarDp = Math.round(62 * scaleBoost);
            footerBtnDp = Math.round(46 * scaleBoost);
            footerTextSp = 15.5f; footerBtnSp = 15f;
        }

        setBarHeightSafe(mainHeaderBar, headerBarDp, headerBtnDp, density);
        if (mainHeaderTitle != null) {
            mainHeaderTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, headerTitleSp);
        }
        stylePanelButton(btnToggleReaderMode, headerBtnDp, 60, headerBtnSp, 10, density);
        stylePanelButton(btnCheckUpdate, headerBtnDp, 60, headerBtnSp, 10, density);
        stylePanelButton(btnMainMenu, headerBtnDp, menuMinWDp, headerBtnSp, 12, density);

        setBarHeightSafe(mainTabsBar, tabsBarDp, tabBtnDp, density);
        float effectiveTabSp = Math.max(9.5f, tabSp);
        Button[] tabs = new Button[]{tabReadingBtn, tabDoneBtn, tabCatalogBtn, tabSearchBtn};
        for (Button t : tabs) {
            stylePanelButton(t, tabBtnDp, 0, effectiveTabSp, 1, density);
        }
        Button[] filterBtns = new Button[]{filterAllBtn, filterToReadBtn, filterReadingBtn, filterDoneBtn, btnLibrarySort};
        int filterBtnDp = Math.max(24, tabBtnDp - 4);
        setBarHeightSafe(allFilterBarContainer, filterBtnDp + 6, filterBtnDp, density);
        for (Button fb : filterBtns) {
            stylePanelButton(fb, filterBtnDp, 0, Math.max(9.0f, effectiveTabSp - 0.5f), 1, density);
        }

        setBarHeightSafe(shelfFooterBar, footerBarDp, footerBtnDp, density);
        if (shelfFooterStatus != null) {
            shelfFooterStatus.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, footerTextSp);
        }
        if (shelfPageIndicator != null) {
            shelfPageIndicator.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, footerTextSp);
        }
        stylePanelButton(btnShelfPrevPage, footerBtnDp, 56, footerBtnSp, 10, density);
        stylePanelButton(btnShelfNextPage, footerBtnDp, 56, footerBtnSp, 10, density);
    }

    private void setViewHeightPx(View v, int heightPx) {
        if (v == null) return;
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null && lp.height != heightPx) {
            lp.height = heightPx;
            v.setLayoutParams(lp);
        }
    }

    private void setBarHeightSafe(View bar, int desiredBarDp, int btnHeightDp, float density) {
        if (bar == null) return;
        int desiredPx = Math.round(desiredBarDp * density);
        int btnPx = Math.round(btnHeightDp * density);
        int padV = bar.getPaddingTop() + bar.getPaddingBottom();
        setViewHeightPx(bar, Math.max(desiredPx, btnPx + padV));
    }

    private void stylePanelButton(Button btn, int heightDp, int minWidthDp, float textSp, int padHDp, float density) {
        if (btn == null) return;
        int hPx = Math.round(heightDp * density);
        ViewGroup.LayoutParams lp = btn.getLayoutParams();
        if (lp != null) {
            lp.height = hPx;
            btn.setLayoutParams(lp);
        }
        btn.setMinHeight(hPx);
        btn.setMinimumHeight(hPx);
        if (minWidthDp > 0) {
            int minW = Math.round(minWidthDp * density);
            btn.setMinWidth(minW);
            btn.setMinimumWidth(minW);
        }
        btn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, textSp);
        int padH = Math.round(padHDp * density);
        btn.setPadding(padH, 0, padH, 0);
    }

    private final MainAppearanceController.Host appearanceHost = new MainAppearanceController.Host() {
        @Override
        public void applyMainVisualPreferences() {
            MainActivity.this.applyMainVisualPreferences();
        }

        @Override
        public void notifyLibraryAdapterChanged() {
            if (adapter != null) adapter.notifyDataSetChanged();
        }

        @Override
        public void refreshBooksAfterVisualChange() {
            if ("catalog".equals(currentShelf) || "search".equals(currentShelf) || "custom_shelf".equals(currentShelf)) {
                if (adapter != null) adapter.notifyDataSetChanged();
                return;
            }
            refreshBooksFromLocalCache(currentShelf);
        }

        @Override
        public void onPrereleaseChannelChanged(boolean enabled) {
            sUpdateCheckedSuccessfully = false;
            sUpdateNotifiedThisSession = false;
            if (btnCheckUpdate != null) {
                btnCheckUpdate.setVisibility(View.GONE);
            }
            if (enabled) {
                checkAppUpdate(false);
            }
        }

        @Override
        public void registerActiveDialog(Dialog dialog) {
            MainActivity.this.registerActiveDialog(dialog);
        }

        @Override
        public void removeActiveDialog(Dialog dialog) {
            activeDialogs.remove(dialog);
        }

        @Override
        public Button createMenuButton(String text, View.OnClickListener listener, float density) {
            return MainActivity.this.createMenuButton(text, listener, density);
        }
    };

    private void showAppAppearanceDialog() {
        MainAppearanceController.showAppAppearanceDialog(this, appSettings, appearanceHost);
    }

    private String getUiScaleLabel() {
        return MainAppearanceController.getUiScaleLabel(appSettings);
    }

    private void showUiScaleDialog() {
        MainAppearanceController.showUiScaleDialog(this, appSettings, appearanceHost);
    }

    private Button createMenuButton(String text, View.OnClickListener listener, float density) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setTextSize(12);
        btn.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btn, false);
        btn.setPadding((int) (8 * density), (int) (3 * density), (int) (8 * density), (int) (3 * density));
        btn.setSingleLine(false);
        btn.setMaxLines(2);
        int minH = (int) (34 * density);
        btn.setMinimumHeight(minH);
        btn.setMinHeight(minH);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, (int) (4 * density));
        btn.setLayoutParams(lp);
        btn.setOnClickListener(listener);
        return btn;
    }

    private void startBatchDownloadCurrentShelf() {
        if ("catalog".equals(currentShelf) || "search".equals(currentShelf) || "my_books".equals(currentShelf)) {
            EinkNotice.show(MainActivity.this, "Пакетное скачивание", "Пакетное скачивание доступно в разделах: «Читаю», «Все» или на выбранной полке.");
            return;
        }

        // Получаем полный актуальный список всех книг текущей полки
        List<Book> shelfBooks = "custom_shelf".equals(currentShelf)
                ? new ArrayList<>(currentBooks)
                : getBooksForCurrentView(getDbShelfKeyForCurrentView());

        if (shelfBooks == null || shelfBooks.isEmpty()) {
            EinkNotice.show(MainActivity.this, "Пакетное скачивание", "На этой полке нет книг для скачивания.");
            return;
        }

        showBatchDownloadDialog(shelfBooks);
    }

    private void showBatchDownloadDialog(final List<Book> allShelfBooks) {
        showBatchDownloadDialog(allShelfBooks, null);
    }

    private void showBatchDownloadDialog(final List<Book> allShelfBooks, final String customLabel) {
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setWindowAnimations(0);
        }

        float density = getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = getResources().getDisplayMetrics();
        final int targetW = (int) (dm.widthPixels * 0.90);

        String shelfName = (customLabel != null && !customLabel.isEmpty()) ? customLabel : "«Читаю»";
        String queryKey = getDbShelfKeyForCurrentView();
        if (customLabel == null || customLabel.isEmpty()) {
            if ("all".equals(queryKey)) shelfName = "«Все»";
            else if ("all_reading".equals(queryKey)) shelfName = "«Все — Читаю»";
            else if ("all_to_read".equals(queryKey) || "to_read".equals(queryKey)) shelfName = "«Хочу прочитать»";
            else if ("all_done".equals(queryKey) || "done".equals(queryKey)) shelfName = "«Законченные»";
            else if ("downloaded".equals(queryKey)) shelfName = "«На устройстве»";
            else if ("user_books".equals(queryKey)) shelfName = "«Мои файлы»";
            else if ("custom_shelf".equals(currentShelf)) shelfName = "«" + activeCustomShelfTitle + "»";
        }

        final int totalOnShelf = allShelfBooks.size();
        final List<Book> neededToDownload = new ArrayList<>();
        for (Book b : allShelfBooks) {
            if (b != null && b.getUuid() != null && !cacheManager.isBookDownloaded(b.getUuid())) {
                neededToDownload.add(b);
            }
        }
        final int inMemoryCount = Math.max(0, totalOnShelf - neededToDownload.size());

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int padH = (int) (14 * density);
        int padV = (int) (12 * density);
        root.setPadding(padH, padV, padH, padV);

        TextView titleView = new TextView(this);
        titleView.setText("Скачивание полки " + shelfName);
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(0, 0, 0, (int) (4 * density));
        root.addView(titleView);

        TextView subtitleView = new TextView(this);
        subtitleView.setText("Всего на полке: " + totalOnShelf + " • В памяти: " + inMemoryCount + " • К загрузке: " + neededToDownload.size());
        subtitleView.setTextSize(11);
        subtitleView.setTextColor(Color.BLACK);
        subtitleView.setGravity(Gravity.CENTER);
        subtitleView.setPadding(0, 0, 0, (int) (6 * density));
        root.addView(subtitleView);

        View divider = new View(this);
        divider.setBackgroundColor(Color.BLACK);
        root.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density)));

        final TextView currentBookText = new TextView(this);
        currentBookText.setTextSize(11);
        currentBookText.setTextColor(Color.BLACK);
        currentBookText.setMinLines(3);
        currentBookText.setMaxLines(5);
        currentBookText.setEllipsize(TextUtils.TruncateAt.END);
        currentBookText.setPadding(0, (int) (8 * density), 0, (int) (6 * density));

        final ProgressBar progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        try {
            progressBar.setProgressDrawable(getResources().getDrawable(R.drawable.progress_eink_bar));
        } catch (Throwable ignored) {}
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (18 * density));
        pbLp.setMargins(0, (int) (4 * density), 0, (int) (8 * density));
        progressBar.setLayoutParams(pbLp);

        final LinearLayout actionContainer = new LinearLayout(this);
        actionContainer.setOrientation(LinearLayout.VERTICAL);

        final Button btnCancel = new Button(this);
        btnCancel.setText("Отмена");
        btnCancel.setTextSize(12);
        btnCancel.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnCancel, false);
        btnCancel.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (34 * density));
        btnLp.setMargins(0, (int) (4 * density), 0, 0);
        btnCancel.setLayoutParams(btnLp);

        final AtomicBoolean isCancelled = new AtomicBoolean(false);
        final AtomicInteger completedCount = new AtomicInteger(0);
        final AtomicInteger errorCount = new AtomicInteger(0);
        final AtomicBoolean isRunning = new AtomicBoolean(false);

        if (neededToDownload.isEmpty()) {
            currentBookText.setText("Все книги с этой полки (" + totalOnShelf + ") уже сохранены в памяти устройства.");
            root.addView(currentBookText);

            Button btnRedownloadAll = createMenuButton("Перекачать все книги (" + totalOnShelf + ")", new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    startBatchExecution(dialog, root, currentBookText, progressBar, actionContainer, btnCancel,
                            allShelfBooks, isCancelled, completedCount, errorCount, isRunning, density);
                }
            }, density);
            actionContainer.addView(btnRedownloadAll);

            btnCancel.setText("Закрыть");
            btnCancel.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                }
            });
            actionContainer.addView(btnCancel);
            root.addView(actionContainer);
        } else {
            currentBookText.setText("К загрузке доступно " + neededToDownload.size() + " новых книг (из " + totalOnShelf + " на полке).");
            root.addView(currentBookText);

            Button btnDownloadMissing = createMenuButton("Скачать недостающие (" + neededToDownload.size() + ")", new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    startBatchExecution(dialog, root, currentBookText, progressBar, actionContainer, btnCancel,
                            neededToDownload, isCancelled, completedCount, errorCount, isRunning, density);
                }
            }, density);
            actionContainer.addView(btnDownloadMissing);

            if (inMemoryCount > 0) {
                Button btnDownloadAll = createMenuButton("Скачать всю полку заново (" + totalOnShelf + ")", new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        startBatchExecution(dialog, root, currentBookText, progressBar, actionContainer, btnCancel,
                                allShelfBooks, isCancelled, completedCount, errorCount, isRunning, density);
                    }
                }, density);
                actionContainer.addView(btnDownloadAll);
            }

            btnCancel.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                }
            });
            actionContainer.addView(btnCancel);
            root.addView(actionContainer);
        }

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setCanceledOnTouchOutside(false);

        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                        || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP
                        || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    return true;
                }
                return false;
            }
        });

        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                if (dialog.getWindow() != null) {
                    dialog.getWindow().setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
                }
                EpdController.requestFullRefresh(MainActivity.this, root);
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialogs.remove(dialog);
                EpdController.requestFullRefresh(MainActivity.this, null);
            }
        });

        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void startBatchExecution(final Dialog dialog, final LinearLayout root,
                                     final TextView currentBookText, final ProgressBar progressBar,
                                     final LinearLayout actionContainer, final Button btnCancel,
                                     final List<Book> queue, final AtomicBoolean isCancelled,
                                     final AtomicInteger completedCount, final AtomicInteger errorCount,
                                     final AtomicBoolean isRunning, float density) {
        if (!isActivityAlive()) return;
        isRunning.set(true);
        actionContainer.removeAllViews();

        progressBar.setMax(queue.size());
        progressBar.setProgress(0);
        if (progressBar.getParent() == null) {
            root.addView(progressBar, root.indexOfChild(currentBookText) + 1);
        }

        currentBookText.setText("Подготовка к скачиванию: 0 из " + queue.size() + "...");
        progressBar.postInvalidate();
        currentBookText.postInvalidate();
        EpdController.requestFullRefresh(MainActivity.this, null);

        btnCancel.setText("Остановить");
        btnCancel.setEnabled(true);
        btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRunning.get()) {
                    isCancelled.set(true);
                    btnCancel.setEnabled(false);
                    currentBookText.setText("Остановка загрузки...");
                    currentBookText.postInvalidate();
                    EpdController.requestFullRefresh(MainActivity.this, null);
                } else {
                    dialog.dismiss();
                    adapter.notifyDataSetChanged();
                    updateShelfFooter();
                    EpdController.requestFullRefresh(MainActivity.this, null);
                }
            }
        });
        actionContainer.addView(btnCancel);

        dialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface d) {
                isCancelled.set(true);
            }
        });

        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().downloads().execute(new Runnable() {
            @Override
            public void run() {
                final int total = queue.size();
                boolean anyAddedToLibrary = false;
                for (int i = 0; i < total; i++) {
                    if (isCancelled.get() || !isActivityAlive()) {
                        break;
                    }
                    final Book book = queue.get(i);
                    final int idx = i + 1;

                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (isActivityAlive() && dialog.isShowing()) {
                                progressBar.setProgress(idx - 1);
                                currentBookText.setText("Загрузка (" + idx + " из " + total + "):\n«" + book.getTitle() + "»");
                                progressBar.postInvalidate();
                                currentBookText.postInvalidate();
                                EpdController.requestFullRefresh(MainActivity.this, null);
                            }
                        }
                    });

                    if (dbHelper != null) {
                        dbHelper.setManuallyRemovedDownload(book.getUuid(), false);
                    }
                    YandexBooksApiClient.DownloadResult res = cacheManager.downloadBookSync(book.getUuid(), book.getTitle());
                    if (res != null && res.success) {
                        book.setDownloaded(true);
                        if (dbHelper != null && dbHelper.getBookByUuid(book.getUuid()) == null) {
                            String bShelf = book.getShelfType();
                            if (bShelf == null || bShelf.isEmpty() || "series".equals(bShelf)
                                    || "catalog".equals(bShelf) || "search".equals(bShelf) || "author".equals(bShelf)) {
                                bShelf = "to_read";
                            }
                            book.setShelfType(bShelf);
                            dbHelper.upsertPendingBookToLibrary(book, bShelf);
                            anyAddedToLibrary = true;
                        }
                        completedCount.incrementAndGet();
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (isActivityAlive() && dialog.isShowing()) {
                                    progressBar.setProgress(idx);
                                    currentBookText.setText("Сохранено (" + idx + " из " + total + "):\n«" + book.getTitle() + "»");
                                    progressBar.postInvalidate();
                                    currentBookText.postInvalidate();
                                    EpdController.requestFullRefresh(MainActivity.this, null);
                                }
                            }
                        });
                    } else {
                        errorCount.incrementAndGet();
                        final String errMsg = (res != null && res.errorMessage != null) ? res.errorMessage : "ошибка сети";
                        Log.e("MainActivity", "Batch download error for uuid=" + book.getUuid() + ": " + errMsg);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (isActivityAlive() && dialog.isShowing()) {
                                    progressBar.setProgress(idx);
                                    currentBookText.setText("Ошибка («" + book.getTitle() + "»): " + errMsg);
                                    progressBar.postInvalidate();
                                    currentBookText.postInvalidate();
                                    EpdController.requestFullRefresh(MainActivity.this, null);
                                }
                            }
                        });
                        try {
                            Thread.sleep(600);
                        } catch (InterruptedException ignored) {}
                    }
                }

                if (anyAddedToLibrary) {
                    com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(MainActivity.this)
                            .triggerDirtyPush("batch_download");
                }
                isRunning.set(false);

                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isActivityAlive() || !dialog.isShowing()) return;
                        btnCancel.setEnabled(true);
                        btnCancel.setText("Готово");
                        int ok = completedCount.get();
                        int err = errorCount.get();
                        if (isCancelled.get()) {
                            progressBar.setVisibility(View.GONE);
                            currentBookText.setText("Загрузка остановлена.\nСкачано: " + ok + " из " + total + " (ошибок: " + err + ")");
                        } else if (err > 0) {
                            progressBar.setProgress(total);
                            currentBookText.setText("Завершено! Успешно скачано: " + ok + " из " + total + " (ошибок: " + err + ")");
                        } else {
                            progressBar.setProgress(total);
                            currentBookText.setText("Успешно! Все выбранные книги (" + ok + ") сохранены в память устройства.");
                        }
                        progressBar.postInvalidate();
                        currentBookText.postInvalidate();
                        updateTabBadges();
                        adapter.notifyDataSetChanged();
                        updateShelfFooter();
                        EpdController.requestFullRefresh(MainActivity.this, null);
                    }
                });
            }
        });
    }

    private void showLogoutConfirmDialog() {
        EinkNotice.showConfirm(
                MainActivity.this,
                getString(R.string.logout_confirm_title),
                getString(R.string.logout_confirm_message),
                getString(R.string.btn_logout),
                getString(R.string.btn_cancel),
                new Runnable() {
                    @Override
                    public void run() {
                        if (dbHelper != null) {
                            dbHelper.clearUserAccountDataOnLogout(MainActivity.this);
                        }
                        clearWebViewSessionCookiesOnLogout();
                        currentShelf = "reading";
                        allShelfFilter = "all";
                        activeCustomShelfUuid = null;
                        activeCustomShelfTitle = "";
                        activeCustomShelfKind = "own";
                        activeCustomShelfEditable = false;
                        cachedOwnShelvesCount = 0;
                        cachedFollowedShelvesCount = 0;
                        cachedFollowedAuthorsCount = 0;
                        clearCurrentBooks();
                        adapter.notifyDataSetChanged();
                        updateTabBadges();
                        updateEmptyState();
                        isAuthLaunching = true;
                        Intent authIntent = new Intent(MainActivity.this, AuthActivity.class);
                        authIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                        startActivityForResult(authIntent, REQUEST_AUTH);
                    }
                },
                null
        );
    }

    private void clearWebViewSessionCookiesOnLogout() {
        AuthWebViewActivity.clearWebViewCookiesAndStorage(this);
    }

    private AlertDialog showEinkLoadingDialog(String title, String message) {
        return showEinkLoadingDialog(title, message, null);
    }

    private AlertDialog showEinkLoadingDialog(String title, String message, final Runnable onCancel) {
        if (!isActivityAlive()) return null;
        final java.util.concurrent.atomic.AtomicBoolean cancelNotified = new java.util.concurrent.atomic.AtomicBoolean(false);
        final Runnable fireCancelOnce = new Runnable() {
            @Override
            public void run() {
                if (cancelNotified.compareAndSet(false, true) && onCancel != null) {
                    try { onCancel.run(); } catch (Throwable ignored) {}
                }
            }
        };
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle(title);
        builder.setMessage(message);
        builder.setCancelable(true);
        builder.setNegativeButton("Отмена", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                fireCancelOnce.run();
                dialog.dismiss();
                EpdController.requestFullRefresh(MainActivity.this, null);
            }
        });
        final AlertDialog dialog = builder.create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface d) {
                fireCancelOnce.run();
            }
        });
        if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        final Runnable timeoutRunnable = new Runnable() {
            @Override
            public void run() {
                if (isActivityAlive() && dialog != null && dialog.isShowing()) {
                    fireCancelOnce.run();
                    com.onyx.yandexbooks.core.util.IoQuietly.dismiss(dialog);
                    EinkNotice.show(MainActivity.this, "Загрузка книги", "Превышено время ожидания загрузки книги. Попробуйте еще раз или режим Onyx.");
                    EpdController.requestFullRefresh(MainActivity.this, null);
                }
            }
        };
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                return HardwareKeyHandler.isPageKey(keyCode, event);
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                mainUiHandler.removeCallbacks(timeoutRunnable);
                activeDialogs.remove(dialog);
            }
        });
        registerActiveDialog(dialog);
        dialog.show();

        // 60-секундный предохранитель для защиты от зависаний (увеличен для крупных книг)
        mainUiHandler.postDelayed(timeoutRunnable, 60000);

        return dialog;
    }

    private void dismissEinkLoadingDialog(Dialog dialog) {
        if (dialog != null) {
            activeDialogs.remove(dialog);
            if (dialog.isShowing()) {
                com.onyx.yandexbooks.core.util.IoQuietly.dismiss(dialog);
                if (isActivityAlive()) {
                    EpdController.requestFullRefresh(MainActivity.this, null);
                }
            }
        }
    }

    private void checkAppUpdate(final boolean userTriggered) {
        final Dialog pd;
        if (userTriggered) {
            pd = showEinkLoadingDialog("Обновление ПО", "Проверка обновлений на GitHub...");
        } else {
            pd = null;
        }

        AppUpdateManager.getInstance().fetchLatestRelease(this, new AppUpdateManager.UpdateCheckCallback() {
            @Override
            public void onResult(boolean updateAvailable, final AppUpdateManager.ReleaseInfo release, String message) {
                dismissEinkLoadingDialog(pd);

                if (updateAvailable && release != null) {
                    sUpdateCheckedSuccessfully = true;
                    if (btnCheckUpdate != null) {
                        btnCheckUpdate.setVisibility(View.VISIBLE);
                        btnCheckUpdate.setText(release.tagName);
                        btnCheckUpdate.setBackgroundResource(R.drawable.btn_eink_primary);
                        btnCheckUpdate.setTextColor(Color.BLACK);
                    }
                    if (userTriggered || !sUpdateNotifiedThisSession) {
                        sUpdateNotifiedThisSession = true;
                        AppUpdateManager.getInstance().showUpdateDialog(MainActivity.this, release);
                    }
                } else {
                    if (message != null && !message.startsWith("Сбой") && !message.startsWith("Не удалось") && !message.startsWith("Ошибка")) {
                        sUpdateCheckedSuccessfully = true;
                    }
                    if (userTriggered) {
                        if (message != null && (message.startsWith("Сбой") || message.startsWith("Не удалось") || message.startsWith("Ошибка"))) {
                            EinkNotice.show(MainActivity.this, "Обновление ПО", "Не удалось проверить обновления.\n" + message);
                        } else {
                            String cur = AppUpdateManager.getInstance().getCurrentVersionName(MainActivity.this);
                            String channelDesc = appSettings.isIncludePrereleasesEnabled()
                                    ? "тестовые и стабильные (pre-release + release)"
                                    : "только стабильные (release)";
                            EinkNotice.show(MainActivity.this, "Обновление ПО",
                                    "У вас установлена последняя версия (v" + cur + ").\n"
                                    + "Канал обновлений: " + channelDesc + ".\n"
                                    + "Включить тестовые версии можно в меню «Внешний вид и интерфейс ПО».");
                        }
                    }
                }
            }
        });
    }

    private void setupTabs() {
        tabReadingBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchTab("reading");
            }
        });

        if (tabDoneBtn != null) {
            tabDoneBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchTab("my_books");
                }
            });
        }

        tabCatalogBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchTab("catalog");
            }
        });

        tabSearchBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchTab("search");
            }
        });
    }

    private void updateTabAccessoryBars() {
        boolean isSearch = "search".equals(currentShelf);
        boolean isCatalog = "catalog".equals(currentShelf);
        boolean isAll = "all".equals(currentShelf);
        boolean isUserBooks = "user_books".equals(currentShelf);
        boolean isSubSection = "done".equals(currentShelf) || "downloaded".equals(currentShelf)
                || isUserBooks || "custom_shelf".equals(currentShelf)
                || "to_read".equals(currentShelf);
        boolean isMyBooks = "my_books".equals(currentShelf);

        if (searchBarContainer != null) {
            searchBarContainer.setVisibility(isSearch ? View.VISIBLE : View.GONE);
        }
        if (searchBarDivider != null) {
            searchBarDivider.setVisibility(isSearch ? View.VISIBLE : View.GONE);
        }
        if (catalogBarContainer != null) {
            catalogBarContainer.setVisibility(isCatalog ? View.VISIBLE : View.GONE);
        }
        if (catalogBarDivider != null) {
            catalogBarDivider.setVisibility(isCatalog ? View.VISIBLE : View.GONE);
        }
        if (allFilterBarContainer != null) {
            allFilterBarContainer.setVisibility((isAll || isUserBooks) ? View.VISIBLE : View.GONE);
        }
        if (allFilterBarDivider != null) {
            allFilterBarDivider.setVisibility((isAll || isUserBooks) ? View.VISIBLE : View.GONE);
        }
        if (subHeaderBarContainer != null) {
            subHeaderBarContainer.setVisibility(isSubSection ? View.VISIBLE : View.GONE);
        }
        if (subHeaderBarDivider != null) {
            subHeaderBarDivider.setVisibility(isSubSection ? View.VISIBLE : View.GONE);
        }
        if (subHeaderTitle != null && isSubSection) {
            if ("done".equals(currentShelf)) subHeaderTitle.setText("Законченные");
            else if ("downloaded".equals(currentShelf)) subHeaderTitle.setText("На устройстве");
            else if ("user_books".equals(currentShelf)) subHeaderTitle.setText("Мои файлы (EPUB / FB2)");
            else if ("to_read".equals(currentShelf)) subHeaderTitle.setText("Хочу прочитать");
            else if ("custom_shelf".equals(currentShelf)) subHeaderTitle.setText("Полка: " + activeCustomShelfTitle);
        }
        if (btnSubAction != null) {
            if ("custom_shelf".equals(currentShelf) && "followed".equals(activeCustomShelfKind)) {
                btnSubAction.setText("Отписаться");
                btnSubAction.setVisibility(View.VISIBLE);
            } else if ("to_read".equals(currentShelf) || "done".equals(currentShelf) || "downloaded".equals(currentShelf)) {
                btnSubAction.setText(getLibrarySortLabel());
                btnSubAction.setVisibility(View.VISIBLE);
            } else {
                btnSubAction.setVisibility(View.GONE);
            }
        }
        if (myBooksScroll != null) {
            myBooksScroll.setVisibility(isMyBooks ? View.VISIBLE : View.GONE);
        }
    }

    private void switchTab(String shelf) {
        loadBooksSeqId.incrementAndGet();
        isCatalogLoading = false;
        currentShelf = shelf;
        updateTabStyles();
        updateTabAccessoryBars();
        updateAllFilterButtons();

        boolean isSearch = "search".equals(shelf);
        boolean isCatalog = "catalog".equals(shelf);

        if (!isSearch) {
            hideSearchKeyboard();
        }

        if ("my_books".equals(shelf)) {
            loadingTextView.setVisibility(View.GONE);
            if (booksListView != null) booksListView.setVisibility(View.GONE);
            if (emptyStateContainer != null) emptyStateContainer.setVisibility(View.GONE);
            updateMyBooksHubCounts();
            updateShelfFooter();
            refreshMyBooksCloudCountsAsync();
        } else if (isSearch) {
            loadingTextView.setVisibility(View.GONE);
            clearCurrentBooks();
            adapter.notifyDataSetChanged();
            if (searchQueryInput != null) searchQueryInput.requestFocus();
            updateEmptyState();
            updateShelfFooter();
        } else if (isCatalog) {
            loadCatalog();
        } else if ("user_books".equals(shelf)) {
            loadUserUploadedBooks();
        } else if ("custom_shelf".equals(shelf) && activeCustomShelfUuid != null) {
            loadCustomBookshelfBooks(activeCustomShelfUuid, activeCustomShelfTitle, activeCustomShelfKind, activeCustomShelfEditable);
        } else {
            refreshBooksFromLocalCache(shelf);
        }
    }

    private boolean isNetworkAvailable() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                android.net.NetworkInfo netInfo = cm.getActiveNetworkInfo();
                return netInfo != null && netInfo.isConnected();
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void showNoInternetDialog(final Runnable onRetry) {
        if (isFinishing()) return;
        EinkNotice.showConfirm(
                this,
                "Нет подключения к интернету",
                "Для работы каталога и поиска книг требуется подключение к сети Wi-Fi.\n\nПожалуйста, включите Wi-Fi на устройстве и попробуйте снова.",
                "Повторить попытку",
                "Закрыть",
                onRetry,
                null
        );
    }

    private void updateCatalogCategoryButtonText() {
        if (btnCatalogCategory != null) {
            btnCatalogCategory.setText("Категория: " + selectedCatalogShelfTitle + " ▼");
        }
    }

    private void showCatalogCategoryDialog() {
        if (cachedCatalogCategories == null || cachedCatalogCategories.isEmpty()) {
            apiClient.getCatalogCategories(new YandexBooksApiClient.ApiCallback<List<YandexBooksApiClient.CatalogCategory>>() {
                @Override
                public void onSuccess(List<YandexBooksApiClient.CatalogCategory> cats) {
                    if (!isActivityAlive() || !"catalog".equals(currentShelf)) return;
                    if (cats != null && !cats.isEmpty()) {
                        cachedCatalogCategories = cats;
                    }
                    showCatalogCategoryPickerDialog();
                }

                @Override
                public void onError(String errorMessage) {
                    if (!isActivityAlive() || !"catalog".equals(currentShelf)) return;
                    showCatalogCategoryPickerDialog();
                }
            });
            return;
        }
        showCatalogCategoryPickerDialog();
    }

    private void showCatalogCategoryPickerDialog() {
        if (!isActivityAlive()) return;
        final List<YandexBooksApiClient.CatalogCategory> list = (cachedCatalogCategories != null && !cachedCatalogCategories.isEmpty())
                ? cachedCatalogCategories
                : java.util.Collections.singletonList(new YandexBooksApiClient.CatalogCategory(YandexBooksApiClient.AUTO_POPULAR_SHELF_UUID, "Популярное"));

        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);

        final DisplayMetrics dm = getResources().getDisplayMetrics();
        final float density = dm.density;
        final int targetW = (int) (dm.widthPixels * 0.90f);
        final int targetH = Math.min((int) (dm.heightPixels * 0.84f), (int) (560 * density));

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int padH = (int) (14 * density);
        int padV = (int) (12 * density);
        root.setPadding(padH, padV, padH, padV);

        TextView tvTitle = new TextView(this);
        tvTitle.setText("Категории каталога");
        tvTitle.setTextSize(17);
        tvTitle.setTypeface(null, Typeface.BOLD);
        tvTitle.setTextColor(Color.BLACK);
        tvTitle.setGravity(Gravity.CENTER);
        tvTitle.setPadding(0, 0, 0, (int) (8 * density));
        root.addView(tvTitle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View topDiv = new View(this);
        topDiv.setBackgroundColor(Color.BLACK);
        root.addView(topDiv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(2, (int) (1.5f * density))));

        final com.onyx.yandexbooks.core.eink.EinkScrollView scrollView = new com.onyx.yandexbooks.core.eink.EinkScrollView(this);
        scrollView.setVerticalScrollBarEnabled(true);
        scrollView.setScrollbarFadingEnabled(false);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        scrollLp.setMargins(0, (int) (6 * density), 0, (int) (8 * density));
        scrollView.setLayoutParams(scrollLp);

        LinearLayout rowsContainer = new LinearLayout(this);
        rowsContainer.setOrientation(LinearLayout.VERTICAL);

        final View[] activeRowHolder = new View[]{null};
        int rowPadH = (int) (10 * density);
        int rowPadV = (int) (10 * density);
        int divH = Math.max(1, (int) density);

        for (int i = 0; i < list.size(); i++) {
            final YandexBooksApiClient.CatalogCategory cat = list.get(i);
            final boolean isActive = cat.uuid.equals(selectedCatalogShelfUuid);

            TextView row = new TextView(this);
            row.setText((isActive ? "● " : "○ ") + cat.title);
            row.setTextSize(15);
            row.setPadding(rowPadH, rowPadV, rowPadH, rowPadV);
            row.setSingleLine(false);
            row.setMaxLines(2);
            if (isActive) {
                row.setBackgroundColor(Color.BLACK);
                row.setTextColor(Color.WHITE);
                row.setTypeface(null, Typeface.BOLD);
                activeRowHolder[0] = row;
            } else {
                row.setBackgroundColor(Color.WHITE);
                row.setTextColor(Color.BLACK);
                row.setTypeface(null, Typeface.NORMAL);
            }
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    selectedCatalogShelfUuid = cat.uuid;
                    selectedCatalogShelfTitle = cat.title;
                    updateCatalogCategoryButtonText();
                    loadCatalog();
                }
            });
            rowsContainer.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            if (i + 1 < list.size()) {
                View rowDiv = new View(this);
                rowDiv.setBackgroundColor(isActive ? Color.BLACK : Color.parseColor("#CCCCCC"));
                rowsContainer.addView(rowDiv, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, divH));
            }
        }

        scrollView.addView(rowsContainer);
        root.addView(scrollView);

        View botDiv = new View(this);
        botDiv.setBackgroundColor(Color.BLACK);
        root.addView(botDiv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(2, (int) (1.5f * density))));

        Button btnClose = new Button(this);
        btnClose.setText("Закрыть");
        btnClose.setTextSize(14);
        btnClose.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnClose, false);
        btnClose.setMinHeight((int) (40 * density));
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        closeLp.setMargins(0, (int) (8 * density), 0, 0);
        btnClose.setLayoutParams(closeLp);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        root.addView(btnClose);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface dlg, int keyCode, KeyEvent event) {
                if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                        || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        boolean down = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN);
                        scrollView.pageScrollEink(down);
                    }
                    return true;
                }
                return false;
            }
        });
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface dlg) {
                if (activeRowHolder[0] != null) {
                    scrollView.post(new Runnable() {
                        @Override
                        public void run() {
                            int targetY = Math.max(0, activeRowHolder[0].getTop() - (scrollView.getHeight() / 3));
                            scrollView.scrollTo(0, targetY);
                            EpdController.requestFullRefresh(MainActivity.this, root);
                        }
                    });
                } else {
                    EpdController.requestFullRefresh(MainActivity.this, root);
                }
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dlg) {
                activeDialogs.remove(dialog);
                EpdController.requestFullRefresh(MainActivity.this, null);
            }
        });
        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, targetH);
        }
    }

    private void loadCatalog() {
        final long reqSeq = loadBooksSeqId.incrementAndGet();
        updateCatalogCategoryButtonText();
        if (!isNetworkAvailable()) {
            isCatalogLoading = false;
            clearCurrentBooks();
            adapter.notifyDataSetChanged();
            loadingTextView.setVisibility(View.GONE);
            updateEmptyState();
            updateShelfFooter();
            showNoInternetDialog(new Runnable() {
                @Override
                public void run() {
                    if ("catalog".equals(currentShelf)) {
                        loadCatalog();
                    }
                }
            });
            return;
        }

        isCatalogLoading = true;
        clearCurrentBooks();
        adapter.notifyDataSetChanged();

        loadingTextView.setText("Загрузка: " + selectedCatalogShelfTitle + "...");
        loadingTextView.setVisibility(View.VISIBLE);
        updateEmptyState();
        updateShelfFooter();

        if (cachedCatalogCategories == null || cachedCatalogCategories.isEmpty()) {
            apiClient.getCatalogCategories(new YandexBooksApiClient.ApiCallback<List<YandexBooksApiClient.CatalogCategory>>() {
                @Override
                public void onSuccess(List<YandexBooksApiClient.CatalogCategory> cats) {
                    if (cats != null && !cats.isEmpty()) {
                        cachedCatalogCategories = cats;
                    }
                }
                @Override
                public void onError(String errorMessage) {}
            });
        }

        apiClient.getCatalogBooksByShelf(selectedCatalogShelfUuid, new YandexBooksApiClient.ApiCallback<List<Book>>() {
            @Override
            public void onSuccess(List<Book> books) {
                if (!isActivityAlive() || reqSeq != loadBooksSeqId.get() || !"catalog".equals(currentShelf)) {
                    return;
                }
                isCatalogLoading = false;
                loadingTextView.setVisibility(View.GONE);
                if (books != null) {
                    enrichBooksWithLocalState(books);
                    setCurrentBooks(books);
                } else {
                    setCurrentBooks(new ArrayList<Book>());
                }
                adapter.notifyDataSetChanged();
                updateEmptyState();
                updateShelfFooter();
                postShelfFooterRefresh();
                EpdController.requestFullRefresh(MainActivity.this, booksListView);
            }

            @Override
            public void onError(String errorMessage) {
                if (!isActivityAlive() || reqSeq != loadBooksSeqId.get() || !"catalog".equals(currentShelf)) {
                    return;
                }
                isCatalogLoading = false;
                loadingTextView.setVisibility(View.GONE);
                updateEmptyState();
                updateShelfFooter();
                if (!isNetworkAvailable()) {
                    showNoInternetDialog(new Runnable() {
                        @Override
                        public void run() {
                            if ("catalog".equals(currentShelf)) {
                                loadCatalog();
                            }
                        }
                    });
                } else {
                    String details = (errorMessage != null && !errorMessage.trim().isEmpty())
                            ? ("\n\n" + errorMessage.trim()) : "";
                    EinkNotice.showConfirm(
                            MainActivity.this,
                            "Каталог временно недоступен",
                            "Не удалось загрузить подборку «" + selectedCatalogShelfTitle + "»." + details,
                            "Повторить",
                            "Закрыть",
                            new Runnable() {
                                @Override
                                public void run() {
                                    if ("catalog".equals(currentShelf)) {
                                        loadCatalog();
                                    }
                                }
                            },
                            null
                    );
                }
            }
        });
    }

    private String getLibrarySortLabel() {
        String s = appSettings != null ? appSettings.getLibrarySort() : AppSettings.LIBRARY_SORT_UPDATED_AT;
        if (AppSettings.LIBRARY_SORT_ADDED_AT.equals(s)) return "Сорт: Добавл.";
        if (AppSettings.LIBRARY_SORT_TITLE.equals(s)) return "Сорт: А-Я";
        return "Сорт: Чтение";
    }

    private void loadUserUploadedBooks() {
        final long reqSeq = loadBooksSeqId.incrementAndGet();
        final String sortMode = appSettings != null ? appSettings.getLibrarySort() : AppSettings.LIBRARY_SORT_UPDATED_AT;
        setCurrentBooks(dbHelper.getBooksByShelf(userBooksFilter, sortMode));
        adapter.notifyDataSetChanged();
        updateAllFilterButtons();
        updateTabBadges();
        updateTabStyles();
        updateEmptyState();
        updateShelfFooter();

        if (currentBooks.isEmpty()) {
            loadingTextView.setText("Загрузка личных файлов...");
            loadingTextView.setVisibility(View.VISIBLE);
        } else {
            loadingTextView.setVisibility(View.GONE);
        }

        apiClient.fetchUserUploadedBooks(new YandexBooksApiClient.ApiCallback<List<Book>>() {
            @Override
            public void onSuccess(List<Book> books) {
                if (!isActivityAlive()) return;
                if (books != null) {
                    dbHelper.reconcileUserUploadedBooks(books, apiClient.wasLastUserUploadsComplete());
                }
                if (reqSeq != loadBooksSeqId.get() || !"user_books".equals(currentShelf)) {
                    updateTabBadges();
                    return;
                }
                loadingTextView.setVisibility(View.GONE);
                String curSort = appSettings != null ? appSettings.getLibrarySort() : AppSettings.LIBRARY_SORT_UPDATED_AT;
                setCurrentBooks(dbHelper.getBooksByShelf(userBooksFilter, curSort));
                adapter.notifyDataSetChanged();
                updateAllFilterButtons();
                updateTabBadges();
                updateEmptyState();
                updateShelfFooter();
                EpdController.requestFullRefresh(MainActivity.this, booksListView);
            }

            @Override
            public void onError(String errorMessage) {
                if (!isActivityAlive() || reqSeq != loadBooksSeqId.get() || !"user_books".equals(currentShelf)) {
                    return;
                }
                loadingTextView.setVisibility(View.GONE);
                updateEmptyState();
                updateShelfFooter();
                if (currentBooks.isEmpty()) {
                    EinkNotice.show(MainActivity.this, "Мои файлы", "Не удалось загрузить личные файлы.\n" + (errorMessage != null ? errorMessage : ""));
                }
            }
        });
    }

    private void hideSearchKeyboard() {
        try {
            if (searchQueryInput != null) {
                searchQueryInput.clearFocus();
                android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null && searchQueryInput.getWindowToken() != null) {
                    imm.hideSoftInputFromWindow(searchQueryInput.getWindowToken(), 0);
                }
            }
        } catch (Exception ignored) {}
    }

    private void enrichBooksWithLocalState(List<Book> books) {
        if (books == null || books.isEmpty() || dbHelper == null) return;
        for (Book b : books) {
            if (b == null || b.getUuid() == null || b.getUuid().isEmpty()) continue;
            Book local = dbHelper.getBookByUuid(b.getUuid());
            if (local != null) {
                if (local.getShelfType() != null && !local.getShelfType().isEmpty()) {
                    b.setShelfType(local.getShelfType());
                }
                if (local.getLibraryCardId() != null && !local.getLibraryCardId().isEmpty()) {
                    b.setLibraryCardId(local.getLibraryCardId());
                }
                if (local.getDocumentUuid() != null && !local.getDocumentUuid().isEmpty()) {
                    b.setDocumentUuid(local.getDocumentUuid());
                }
                if (local.getPercent() > b.getPercent()) {
                    b.setPercent(local.getPercent());
                }
                if ((b.getSeriesUuid() == null || b.getSeriesUuid().isEmpty()) && local.getSeriesUuid() != null) {
                    b.setSeriesUuid(local.getSeriesUuid());
                    b.setSeriesTitle(local.getSeriesTitle());
                    b.setSeriesOrder(local.getSeriesOrder());
                    b.setSeriesOrderLabel(local.getSeriesOrderLabel());
                    b.setSeriesTotal(local.getSeriesTotal());
                }
                if ((b.getAuthorUuids() == null || b.getAuthorUuids().isEmpty()) && local.getAuthorUuids() != null) {
                    b.setAuthorUuids(local.getAuthorUuids());
                }
                b.setDownloaded(local.isDownloaded() || b.isDownloaded());
            }
            ReadingProgress rp = dbHelper.getProgress(b.getUuid());
            if (rp != null && rp.getPercent() > b.getPercent()) {
                b.setPercent(rp.getPercent());
            }
        }
    }

    private void executeSearch(final String query) {
        if (query == null || query.trim().isEmpty()) {
            EinkNotice.show(this, "Поиск", "Введите поисковый запрос.");
            return;
        }

        final long reqSeq = loadBooksSeqId.incrementAndGet();
        try {
            android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && searchQueryInput != null) {
                imm.hideSoftInputFromWindow(searchQueryInput.getWindowToken(), 0);
            }
        } catch (Exception ignored) {}

        if (!isNetworkAvailable()) {
            clearCurrentBooks();
            adapter.notifyDataSetChanged();
            loadingTextView.setVisibility(View.GONE);
            updateEmptyState();
            updateShelfFooter();
            showNoInternetDialog(new Runnable() {
                @Override
                public void run() {
                    if ("search".equals(currentShelf)) {
                        executeSearch(query);
                    }
                }
            });
            return;
        }

        loadingTextView.setText("Поиск «" + query.trim() + "»...");
        loadingTextView.setVisibility(View.VISIBLE);
        updateEmptyState();

        apiClient.searchBooks(query.trim(), new YandexBooksApiClient.ApiCallback<List<Book>>() {
            @Override
            public void onSuccess(List<Book> books) {
                if (!isActivityAlive() || reqSeq != loadBooksSeqId.get() || !"search".equals(currentShelf)) {
                    return;
                }
                loadingTextView.setVisibility(View.GONE);
                if (books != null) {
                    enrichBooksWithLocalState(books);
                    setCurrentBooks(books);
                } else {
                    setCurrentBooks(new ArrayList<Book>());
                }
                adapter.notifyDataSetChanged();
                updateEmptyState();
                updateShelfFooter();
                if (getCurrentBooksCount() == 0) {
                    EinkNotice.show(MainActivity.this, "Поиск", "По запросу «" + query.trim() + "» ничего не найдено.");
                }
                EpdController.requestFullRefresh(MainActivity.this, booksListView);
            }

            @Override
            public void onError(String errorMessage) {
                if (!isActivityAlive() || reqSeq != loadBooksSeqId.get() || !"search".equals(currentShelf)) {
                    return;
                }
                loadingTextView.setVisibility(View.GONE);
                updateEmptyState();
                updateShelfFooter();
                if (!isNetworkAvailable()) {
                    showNoInternetDialog(new Runnable() {
                        @Override
                        public void run() {
                            if ("search".equals(currentShelf)) {
                                executeSearch(query);
                            }
                        }
                    });
                } else {
                    String details = (errorMessage != null && !errorMessage.trim().isEmpty())
                            ? ("\n\n" + errorMessage.trim()) : "";
                    EinkNotice.showConfirm(
                            MainActivity.this,
                            "Поиск временно недоступен",
                            "Не удалось выполнить поиск." + details,
                            "Повторить",
                            "Закрыть",
                            new Runnable() {
                                @Override
                                public void run() {
                                    if ("search".equals(currentShelf)) {
                                        executeSearch(query);
                                    }
                                }
                            },
                            null
                    );
                }
            }
        });
    }

    private void styleShelfTab(Button btn, boolean active) {
        if (btn == null) return;
        btn.setBackgroundResource(active ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
        btn.setTextColor(active ? Color.WHITE : Color.BLACK);
        btn.setTypeface(null, Typeface.BOLD);
    }

    private void updateTabStyles() {
        boolean isReading = "reading".equals(currentShelf);
        boolean isMyBooksSection = "my_books".equals(currentShelf)
                || "all".equals(currentShelf)
                || "done".equals(currentShelf)
                || "downloaded".equals(currentShelf)
                || "user_books".equals(currentShelf)
                || "custom_shelf".equals(currentShelf)
                || "to_read".equals(currentShelf);
        boolean isCatalog = "catalog".equals(currentShelf);
        boolean isSearch = "search".equals(currentShelf);

        styleShelfTab(tabReadingBtn, isReading);
        styleShelfTab(tabDoneBtn, isMyBooksSection);
        styleShelfTab(tabCatalogBtn, isCatalog);
        styleShelfTab(tabSearchBtn, isSearch);
    }

    private void updateTabBadges() {
        int readingCount = dbHelper.getBooksCountByShelf("reading");

        tabReadingBtn.setText("Читаю (" + readingCount + ")");
        if (tabDoneBtn != null) {
            tabDoneBtn.setText("Мои книги");
        }
        tabCatalogBtn.setText("Каталог");
        tabSearchBtn.setText("Поиск");
        updateAllFilterButtons();
        updateMyBooksHubCounts();
    }

    private void setupFooterActions() {
        if (btnShelfPrevPage != null) {
            btnShelfPrevPage.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    scrollShelfBy(-3);
                }
            });
        }

        if (btnShelfNextPage != null) {
            btnShelfNextPage.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    scrollShelfBy(3);
                }
            });
        }

        if (booksListView != null) {
            EpdController.configureEinkListView(this, booksListView, new android.widget.AbsListView.OnScrollListener() {
                @Override
                public void onScrollStateChanged(android.widget.AbsListView view, int scrollState) {
                    if (scrollState == SCROLL_STATE_IDLE) {
                        updateShelfFooter();
                    }
                }
                @Override
                public void onScroll(android.widget.AbsListView view, int firstVisibleItem, int visibleItemCount, int totalItemCount) {
                }
            });
        }
    }

    private void updateShelfFooter() {
        if (shelfFooterStatus == null || shelfPageIndicator == null) return;
        String curVer = AppUpdateManager.getInstance().getCurrentVersionName(this);
        if ("my_books".equals(currentShelf)) {
            int allCnt = dbHelper.getBooksCountByShelf("all");
            shelfFooterStatus.setText("Мои книги (" + allCnt + ") • v" + curVer);
            shelfFooterStatus.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    checkAppUpdate(true);
                }
            });
            shelfPageIndicator.setText(" 1/1 ");
            return;
        }
        String title = "Читаю";
        if ("all".equals(currentShelf)) title = "Все";
        else if ("to_read".equals(currentShelf)) title = "Хочу прочитать";
        else if ("done".equals(currentShelf)) title = "Законченные";
        else if ("downloaded".equals(currentShelf)) title = "На устройстве";
        else if ("user_books".equals(currentShelf)) title = "Мои файлы";
        else if ("custom_shelf".equals(currentShelf)) title = activeCustomShelfTitle;
        else if ("catalog".equals(currentShelf)) title = "Каталог";
        else if ("search".equals(currentShelf)) title = "Поиск";

        int totalBooksCount = getCurrentBooksCount();
        shelfFooterStatus.setText(title + ": " + totalBooksCount + " • v" + curVer);
        shelfFooterStatus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                checkAppUpdate(true);
            }
        });

        if (totalBooksCount == 0 || booksListView == null) {
            shelfPageIndicator.setText(" 0/0 ");
        } else {
            int totalItems = totalBooksCount;
            int firstPos = Math.max(0, booksListView.getFirstVisiblePosition());
            int lastPos = booksListView.getLastVisiblePosition();
            int childCount = booksListView.getChildCount();
            int listTop = booksListView.getPaddingTop();
            int listBottom = booksListView.getHeight() - booksListView.getPaddingBottom();
            View firstChild = childCount > 0 ? booksListView.getChildAt(0) : null;
            View lastChild = childCount > 0 ? booksListView.getChildAt(childCount - 1) : null;

            boolean allFitOnSinglePage = (childCount > 0 && firstPos == 0 && lastPos >= totalItems - 1
                    && firstChild != null && firstChild.getTop() >= listTop
                    && lastChild != null && lastChild.getBottom() <= listBottom);

            if (allFitOnSinglePage || totalItems <= 1) {
                shelfPageIndicator.setText(" 1/1 ");
            } else {
                int perPage = 3;
                int vpH = Math.max(1, listBottom - listTop);
                if (childCount > 0 && firstChild != null && lastChild != null && listBottom > listTop) {
                    int span = Math.max(1, (lastChild.getBottom() - firstChild.getTop()) + booksListView.getDividerHeight());
                    int avgPitch = Math.max(1, span / childCount);
                    perPage = Math.max(1, vpH / avgPitch);
                    if (perPage >= totalItems) {
                        perPage = Math.max(1, totalItems - 1);
                    }
                }
                int totalPages = Math.max(2, (int) Math.ceil((double) totalItems / (double) perPage));
                int currentPage;
                boolean atTop = (firstPos == 0 && (firstChild == null || firstChild.getTop() >= listTop));
                boolean atBottom = (lastPos >= totalItems - 1 && (lastChild == null || lastChild.getBottom() <= listBottom));
                if (atTop) {
                    currentPage = 1;
                } else if (atBottom) {
                    currentPage = totalPages;
                } else {
                    int effFirst = firstPos + ((firstChild != null && firstChild.getTop() < listTop) ? 1 : 0);
                    currentPage = Math.min(totalPages, Math.max(1, (effFirst / perPage) + 1));
                }
                shelfPageIndicator.setText(" " + currentPage + "/" + totalPages + " ");
            }
            if (childCount == 0) {
                booksListView.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isActivityAlive() && booksListView != null && booksListView.getChildCount() > 0) {
                            updateShelfFooter();
                        }
                    }
                });
            }
        }
    }

    private void updateEmptyState() {
        if ("my_books".equals(currentShelf)) {
            emptyStateContainer.setVisibility(View.GONE);
            booksListView.setVisibility(View.GONE);
            updateShelfFooter();
            return;
        }
        if (currentBooks.isEmpty()) {
            emptyStateContainer.setVisibility(View.VISIBLE);
            booksListView.setVisibility(View.GONE);

            if (emptyShelfTitleView != null && emptyShelfHintView != null) {
                boolean isLoadingNow = isCatalogLoading
                        || (loadingTextView != null && loadingTextView.getVisibility() == View.VISIBLE);
                if ("catalog".equals(currentShelf)) {
                    if (isLoadingNow) {
                        emptyShelfTitleView.setText("Загрузка каталога...");
                        emptyShelfHintView.setText("Подборка «" + selectedCatalogShelfTitle + "» загружается.\nПожалуйста, подождите...");
                        if (btnRefreshShelf != null) btnRefreshShelf.setVisibility(View.GONE);
                    } else if (!isNetworkAvailable()) {
                        emptyShelfTitleView.setText("Нет подключения к интернету");
                        emptyShelfHintView.setText("Каталог и рекомендации доступны онлайн.\nПодключитесь к Wi-Fi и нажмите кнопку ниже.");
                        if (btnRefreshShelf != null) {
                            btnRefreshShelf.setVisibility(View.VISIBLE);
                            btnRefreshShelf.setText("Повторить попытку");
                        }
                    } else {
                        emptyShelfTitleView.setText("Каталог пуст");
                        emptyShelfHintView.setText("Не удалось загрузить рекомендации книг.\nНажмите кнопку ниже для повторной загрузки.");
                        if (btnRefreshShelf != null) {
                            btnRefreshShelf.setVisibility(View.VISIBLE);
                            btnRefreshShelf.setText("Обновить каталог");
                        }
                    }
                } else if ("search".equals(currentShelf)) {
                    if (isLoadingNow) {
                        emptyShelfTitleView.setText("Идёт поиск...");
                        emptyShelfHintView.setText("Пожалуйста, подождите, ищем книги в каталоге.");
                        if (btnRefreshShelf != null) btnRefreshShelf.setVisibility(View.GONE);
                    } else if (!isNetworkAvailable()) {
                        emptyShelfTitleView.setText("Нет подключения к интернету");
                        emptyShelfHintView.setText("Для поиска книг требуется подключение к сети Wi-Fi.");
                        if (btnRefreshShelf != null) {
                            btnRefreshShelf.setVisibility(View.VISIBLE);
                            btnRefreshShelf.setText("Повторить поиск");
                        }
                    } else {
                        emptyShelfTitleView.setText("Ничего не найдено");
                        String qNow = searchQueryInput != null ? searchQueryInput.getText().toString().trim() : "";
                        if (qNow.isEmpty()) {
                            emptyShelfTitleView.setText("Поиск по каталогу");
                            emptyShelfHintView.setText("Введите название книги или имя автора и нажмите «Найти».");
                            if (btnRefreshShelf != null) btnRefreshShelf.setVisibility(View.GONE);
                        } else {
                            emptyShelfHintView.setText("Попробуйте изменить поисковый запрос или имя автора.");
                            if (btnRefreshShelf != null) {
                                btnRefreshShelf.setVisibility(View.VISIBLE);
                                btnRefreshShelf.setText("Очистить поиск");
                            }
                        }
                    }
                } else if ("done".equals(currentShelf)) {
                    emptyShelfTitleView.setText("Нет законченных книг");
                    emptyShelfHintView.setText("Завершённые книги появятся здесь автоматически после 100% чтения или отметки «Закончена».");
                    if (btnRefreshShelf != null) {
                        btnRefreshShelf.setVisibility(View.VISIBLE);
                        btnRefreshShelf.setText("Обновить список");
                    }
                } else if ("downloaded".equals(currentShelf)) {
                    emptyShelfTitleView.setText("На устройстве нет книг");
                    emptyShelfHintView.setText("Скачайте книги в разделе «Все» или «О книге», чтобы читать их офлайн без Wi-Fi.");
                    if (btnRefreshShelf != null) {
                        btnRefreshShelf.setVisibility(View.GONE);
                    }
                } else if ("custom_shelf".equals(currentShelf)) {
                    emptyShelfTitleView.setText("На полке нет текстовых книг");
                    emptyShelfHintView.setText("Аудиокниги и комиксы скрыты. Вы можете добавить текстовую книгу через кнопку «На полку...» в диалоге «О книге».");
                    if (btnRefreshShelf != null) {
                        btnRefreshShelf.setVisibility(View.VISIBLE);
                        btnRefreshShelf.setText("Обновить полку");
                    }
                } else if ("user_books".equals(currentShelf)) {
                    if (isLoadingNow) {
                        emptyShelfTitleView.setText("Загрузка личных файлов...");
                        emptyShelfHintView.setText("Пожалуйста, подождите...");
                        if (btnRefreshShelf != null) btnRefreshShelf.setVisibility(View.GONE);
                    } else {
                        emptyShelfTitleView.setText("Личные файлы отсутствуют");
                        emptyShelfHintView.setText("Здесь отображаются книги (EPUB/FB2), загруженные вами в профиль Яндекс Книг / Букмейта.");
                        if (btnRefreshShelf != null) {
                            btnRefreshShelf.setVisibility(View.VISIBLE);
                            btnRefreshShelf.setText("Обновить «Мои файлы»");
                        }
                    }
                } else {
                    emptyShelfTitleView.setText(R.string.empty_shelf_title);
                    emptyShelfHintView.setText(R.string.empty_shelf_hint);
                    if (btnRefreshShelf != null) {
                        btnRefreshShelf.setVisibility(View.VISIBLE);
                        btnRefreshShelf.setText("Обновить список книг");
                    }
                }
            }
        } else {
            emptyStateContainer.setVisibility(View.GONE);
            booksListView.setVisibility(View.VISIBLE);
        }
        updateShelfFooter();
    }

    private void loadBooks(final String shelf) {
        loadBooksWithCallback(shelf, null, null);
    }

    private String getDbShelfKeyForCurrentView() {
        if ("all".equals(currentShelf)) {
            return allShelfFilter;
        }
        if ("user_books".equals(currentShelf)) {
            return userBooksFilter;
        }
        return currentShelf;
    }

    private List<Book> getBooksForCurrentView(String shelfKey) {
        String sortMode = (appSettings != null)
                ? appSettings.getLibrarySort()
                : com.onyx.yandexbooks.core.storage.AppSettings.LIBRARY_SORT_UPDATED_AT;
        if ("downloaded".equals(shelfKey)) {
            return getDownloadedBooksUnified(sortMode);
        }
        return dbHelper.getBooksByShelf(shelfKey, sortMode);
    }

    private List<Book> getDownloadedBooksUnified() {
        String sortMode = (appSettings != null)
                ? appSettings.getLibrarySort()
                : com.onyx.yandexbooks.core.storage.AppSettings.LIBRARY_SORT_UPDATED_AT;
        return getDownloadedBooksUnified(sortMode);
    }

    private List<Book> getDownloadedBooksUnified(String sortMode) {
        // Мгновенное чтение из SQLite (< 5 мс, без дискового I/O и ANR на microSD / Android 13)
        List<Book> result = dbHelper.getBooksByShelf("downloaded", sortMode);
        triggerAsyncDownloadedReconcile();
        return result != null ? result : new ArrayList<Book>();
    }

    private void triggerAsyncDownloadedReconcile() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastDownloadedReconcileElapsedMs < 8_000L) {
            return;
        }
        lastDownloadedReconcileElapsedMs = now;
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    java.util.Set<String> onDiskDirs = StorageVolumeHelper.scanDownloadedBookDirNames(MainActivity.this);
                    List<Book> all = dbHelper.getBooksByShelf("all");
                    if (all == null) return;
                    boolean anyChanged = false;
                    for (int i = 0; i < all.size(); i++) {
                        Book b = all.get(i);
                        if (b == null || b.getUuid() == null) continue;
                        String safeName = b.getUuid().replaceAll("[^A-Za-z0-9._-]", "_");
                        boolean onDisk = onDiskDirs.contains(safeName);
                        if (onDisk != b.isDownloaded()) {
                            dbHelper.updateBookDownloaded(b.getUuid(), onDisk);
                            anyChanged = true;
                        }
                    }
                    if (anyChanged) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (!isActivityAlive()) return;
                                if ("downloaded".equals(currentShelf)) {
                                    String sm = appSettings != null ? appSettings.getLibrarySort() : AppSettings.LIBRARY_SORT_UPDATED_AT;
                                    setCurrentBooks(dbHelper.getBooksByShelf("downloaded", sm));
                                    adapter.notifyDataSetChanged();
                                    updateEmptyState();
                                    updateShelfFooter();
                                }
                                if ("my_books".equals(currentShelf)) {
                                    updateMyBooksHubCounts();
                                }
                            }
                        });
                    }
                } catch (Throwable t) {
                    com.onyx.yandexbooks.core.diag.DiagLogger.w("MainActivity", "Async downloaded reconcile failed: " + t.getMessage());
                }
            }
        });
    }

    private void postShelfFooterRefresh() {
        if (booksListView == null) return;
        booksListView.post(new Runnable() {
            @Override
            public void run() {
                if (isActivityAlive()) {
                    updateShelfFooter();
                }
            }
        });
    }

    private void refreshBooksFromLocalCache(final String shelf) {
        loadBooksSeqId.incrementAndGet();
        final String dbQueryKey = "all".equals(shelf) ? allShelfFilter : shelf;
        if (!"my_books".equals(dbQueryKey) && !"custom_shelf".equals(dbQueryKey)) {
            setCurrentBooks(getBooksForCurrentView(dbQueryKey));
            adapter.notifyDataSetChanged();
            updateTabBadges();
            updateTabStyles();
            updateEmptyState();
            updateShelfFooter();
            postShelfFooterRefresh();
            loadingTextView.setVisibility(View.GONE);
        } else {
            updateTabBadges();
            updateTabStyles();
            if ("my_books".equals(dbQueryKey)) {
                if (booksListView != null) booksListView.setVisibility(View.GONE);
                updateEmptyState();
                updateMyBooksHubCounts();
            }
            updateShelfFooter();
        }
    }

    private void loadBooksWithCallback(final String shelf, final Runnable onCloudSuccess, final Runnable onCloudError) {
        final long reqSeq = loadBooksSeqId.incrementAndGet();
        final String dbQueryKey = "all".equals(shelf) ? allShelfFilter : shelf;
        if (!"my_books".equals(dbQueryKey) && !"custom_shelf".equals(dbQueryKey)) {
            // 1. Мгновенно отображаем книги из локальной БД SQLite
            setCurrentBooks(getBooksForCurrentView(dbQueryKey));
            adapter.notifyDataSetChanged();
            updateTabBadges();
            updateTabStyles();
            updateEmptyState();
            updateShelfFooter();

            if (currentBooks.isEmpty()) {
                loadingTextView.setVisibility(View.VISIBLE);
            }
        }

        // 2. Фоновая загрузка актуальной библиотеки из облака Яндекса
        final java.util.concurrent.atomic.AtomicBoolean isCompleteSnapshot = new java.util.concurrent.atomic.AtomicBoolean(false);
        apiClient.getAllUserBooks(new YandexBooksApiClient.ApiCallback<List<Book>>() {
            @Override
            public void onSuccess(List<Book> allBooks) {
                if (!isActivityAlive()) return;
                if (isCompleteSnapshot.get()) {
                    java.util.List<String[]> pruned = dbHelper.reconcileCloudCatalogBooks(
                            allBooks != null ? allBooks : java.util.Collections.<Book>emptyList());
                    for (String[] item : pruned) {
                        cacheManager.deleteBookCache(item[0], item[1]);
                    }
                    SyncOrchestrator.getInstance(MainActivity.this).flushOfflineQueue();
                } else if (allBooks != null && !allBooks.isEmpty()) {
                    dbHelper.saveAllBooks(allBooks);
                    SyncOrchestrator.getInstance(MainActivity.this).flushOfflineQueue();
                }
                if (reqSeq == loadBooksSeqId.get()
                        && !"catalog".equals(currentShelf) && !"search".equals(currentShelf)
                        && !"user_books".equals(currentShelf) && !"my_books".equals(currentShelf)
                        && !"custom_shelf".equals(currentShelf)) {
                    loadingTextView.setVisibility(View.GONE);
                    setCurrentBooks(getBooksForCurrentView(getDbShelfKeyForCurrentView()));
                    adapter.notifyDataSetChanged();
                    updateEmptyState();
                    updateShelfFooter();
                }
                updateTabBadges();
                // Тихо обновляем метаданные личных файлов (/profile/uploads), чтобы счётчик «Мои файлы (N)» в Меню был актуален
                apiClient.fetchUserUploadedBooks(new YandexBooksApiClient.ApiCallback<List<Book>>() {
                    @Override
                    public void onSuccess(List<Book> userBooks) {
                        if (!isActivityAlive() || userBooks == null) return;
                        int removed = dbHelper.reconcileUserUploadedBooks(userBooks, apiClient.wasLastUserUploadsComplete());
                        if (removed > 0 && !"catalog".equals(currentShelf) && !"search".equals(currentShelf)
                                && !"user_books".equals(currentShelf) && !"my_books".equals(currentShelf)
                                && !"custom_shelf".equals(currentShelf)) {
                            setCurrentBooks(getBooksForCurrentView(getDbShelfKeyForCurrentView()));
                            adapter.notifyDataSetChanged();
                            updateEmptyState();
                            updateShelfFooter();
                        }
                        updateTabBadges();
                    }

                    @Override
                    public void onError(String errorMessage) {}
                });
                if (onCloudSuccess != null) {
                    onCloudSuccess.run();
                }
            }

            @Override
            public void onError(String errorMessage) {
                if (!isActivityAlive()) return;
                if (reqSeq == loadBooksSeqId.get()) {
                    loadingTextView.setVisibility(View.GONE);
                    updateEmptyState();
                    updateShelfFooter();
                }
                if (onCloudError != null) {
                    onCloudError.run();
                }
                if (errorMessage != null && (errorMessage.contains("401") || errorMessage.contains("not_authenticated"))) {
                    EinkNotice.show(MainActivity.this, "Сессия истекла", "Сессия авторизации истекла (401).\nЛокальные книги сохранены. Пожалуйста, войдите снова.", "ОК", new Runnable() {
                        @Override
                        public void run() {
                            if (isActivityAlive() && !isAuthLaunching) {
                                isAuthLaunching = true;
                                startActivityForResult(new Intent(MainActivity.this, AuthActivity.class), REQUEST_AUTH);
                            }
                        }
                    });
                } else if (reqSeq == loadBooksSeqId.get() && onCloudError == null && currentBooks.isEmpty()
                        && !"my_books".equals(currentShelf) && !"custom_shelf".equals(currentShelf)) {
                    EinkNotice.show(MainActivity.this, "Ошибка сети", "Не удалось загрузить книги: " + errorMessage);
                }
            }
        }, isCompleteSnapshot);
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (appSettings != null) {
            float wanted = appSettings.getUiScale();
            com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(getApplicationContext(), wanted);
            com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(this, wanted);
        }
        if (booksListView != null) {
            EpdController.requestFullRefresh(this, booksListView);
        }
        EinkSystemBarsHelper.applyStatusBarTheme(this, false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (appSettings != null) {
            OrientationHelper.applyLibraryOrientation(this, appSettings);
            EinkSystemBarsHelper.applyStatusBarTheme(this, false);
            float wantedScale = appSettings.getUiScale();
            boolean drifted = com.onyx.yandexbooks.core.ui.UiScaleHelper.hasScaleDrifted(this, wantedScale);
            com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(getApplicationContext(), wantedScale);
            com.onyx.yandexbooks.core.ui.UiScaleHelper.applyScale(this, wantedScale);
            long nowElapsed = android.os.SystemClock.elapsedRealtime();
            if (drifted && (nowElapsed - sLastScaleRecreateMs) > 3000L) {
                sLastScaleRecreateMs = nowElapsed;
                if (android.os.Build.VERSION.SDK_INT >= 11) {
                    recreate();
                    return;
                }
            }
        }
        final boolean skipDuplicateAuthLoad = justReturnedFromAuth;
        justReturnedFromAuth = false;

        if (tokenStorage.isAuthorized()) {
            // Перезагружаем прогресс после возврата из ридера (не затирая результаты поиска, каталога и полки)
                if (!"catalog".equals(currentShelf) && !"search".equals(currentShelf)
                    && !"my_books".equals(currentShelf) && !"custom_shelf".equals(currentShelf)) {
                setCurrentBooks(getBooksForCurrentView(getDbShelfKeyForCurrentView()));
                adapter.notifyDataSetChanged();
            } else if ("my_books".equals(currentShelf)) {
                updateMyBooksHubCounts();
            }
            updateTabBadges();
            updateShelfFooter();
            if (!skipDuplicateAuthLoad) {
                // Сначала дожидаемся завершения активных и отложенных отправок прогресса в облако,
                // и только затем подтягиваем полки с сервера, чтобы исключить гонку старого процента
                final long resumeSeq = loadBooksSeqId.get();
                final String resumeShelf = currentShelf;
                SyncOrchestrator.getInstance(MainActivity.this).runWhenIdle(new Runnable() {
                    @Override
                    public void run() {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (!isActivityAlive()) return;
                                SyncOrchestrator.getInstance(MainActivity.this).flushOfflineQueue(new SyncOrchestrator.SyncCompleteCallback() {
                                    @Override
                                    public void onSyncFinished(final int syncedCount) {
                                        mainUiHandler.postDelayed(new Runnable() {
                                            @Override
                                            public void run() {
                                                if (isActivityAlive()
                                                        && loadBooksSeqId.get() == resumeSeq
                                                        && resumeShelf.equals(currentShelf)
                                                        && !"catalog".equals(currentShelf) && !"search".equals(currentShelf)) {
                                                    if ("user_books".equals(currentShelf)) {
                                                        loadUserUploadedBooks();
                                                    } else if ("custom_shelf".equals(currentShelf) && activeCustomShelfUuid != null) {
                                                        loadCustomBookshelfBooks(activeCustomShelfUuid, activeCustomShelfTitle, activeCustomShelfKind, activeCustomShelfEditable);
                                                    } else {
                                                        refreshBooksFromLocalCache(currentShelf);
                                                    }
                                                }
                                            }
                                        }, syncedCount > 0 ? 450L : 200L);
                                    }
                                });
                            }
                        });
                    }
                });
            }

            // Автоматическая фоновая проверка обновлений при появлении интернета
            if (!sUpdateCheckedSuccessfully && isNetworkAvailable()) {
                checkAppUpdate(false);
            }
        }
        // Очищаем экран при возвращении в библиотеку от возможных остаточных артефактов
        EpdController.requestFullRefresh(this, booksListView);
    }

    @Override
    protected void onPause() {
        super.onPause();
        long now = System.currentTimeMillis();
        if (tokenStorage != null && tokenStorage.isAuthorized() && dbHelper != null && (now - lastAutoBackupMs > 300000L)) {
            lastAutoBackupMs = now;
            final Context appCtx = getApplicationContext();
            com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        DatabaseHelper.getInstance(appCtx).exportBackupToPublicStorage(appCtx);
                    } catch (Throwable ignored) {}
                }
            });
        }
    }

    private void scrollShelfBy(int delta) {
        if ("my_books".equals(currentShelf) && myBooksScroll != null) {
            myBooksScroll.pageScrollEink(delta > 0);
            EpdController.requestFullRefresh(MainActivity.this, myBooksScroll);
            return;
        }
        int total = getCurrentBooksCount();
        if (booksListView != null && total > 0) {
            boolean scrolled = booksListView.pageScrollEink(delta > 0);
            if (!scrolled) {
                if (booksListView.getChildCount() > 0) {
                    return;
                }
                int current = booksListView.getFirstVisiblePosition();
                int target = (delta > 0)
                        ? Math.min(total - 1, current + delta)
                        : Math.max(0, current + delta);
                if (target == current) {
                    return;
                }
                booksListView.setSelection(target);
            }
            booksListView.post(new Runnable() {
                @Override
                public void run() {
                    updateShelfFooter();
                }
            });
            EpdController.requestFullRefresh(MainActivity.this, booksListView);
        }
    }

    private boolean shouldAllowFocusedEditNavigation(int keyCode) {
        View focused = getCurrentFocus();
        if (!(focused instanceof EditText)) return false;
        return keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_DPAD_UP
                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN;
    }

    private boolean isShelfPageForwardKey(int keyCode) {
        boolean rawForward = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == 93 || keyCode == 167 || keyCode == 261);
        boolean inv = OrientationHelper.shouldInvertSideButtons(
                appSettings != null ? appSettings.getSideButtonsMode() : AppSettings.SIDE_BUTTONS_STANDARD,
                OrientationHelper.getDisplayRotation(this));
        return inv ? !rawForward : rawForward;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event == null) return false;
        int keyCode = event.getKeyCode();
        if (HardwareKeyHandler.isPageKey(keyCode, event) && !shouldAllowFocusedEditNavigation(keyCode)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    if (isShelfPageForwardKey(keyCode)) {
                        scrollShelfBy(3);
                    } else {
                        scrollShelfBy(-3);
                    }
                }
                return true;
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                return true;
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (HardwareKeyHandler.isPageKey(keyCode, event) && !shouldAllowFocusedEditNavigation(keyCode)) {
            if (event != null && event.getRepeatCount() > 0) {
                return true;
            }
            if (isShelfPageForwardKey(keyCode)) {
                scrollShelfBy(3);
            } else {
                scrollShelfBy(-3);
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (HardwareKeyHandler.isPageKey(keyCode, event) && !shouldAllowFocusedEditNavigation(keyCode)) {
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    private void updateReaderModeButton() {
        if (btnToggleReaderMode != null) {
            String mode = appSettings.getReaderMode();
            if (com.onyx.yandexbooks.core.storage.AppSettings.READER_MODE_LITE.equalsIgnoreCase(mode)) {
                btnToggleReaderMode.setText("Lite");
            } else if (com.onyx.yandexbooks.core.storage.AppSettings.READER_MODE_ALREADER.equalsIgnoreCase(mode)) {
                btnToggleReaderMode.setText("AlReader");
            } else if (com.onyx.yandexbooks.core.storage.AppSettings.READER_MODE_CHOOSER.equalsIgnoreCase(mode)) {
                btnToggleReaderMode.setText("Выбор");
            } else {
                btnToggleReaderMode.setText("NeoReader");
            }
        }
    }

    private void showBookStorageDialog() {
        if (!isActivityAlive() || !canOpenDialogNow() || appSettings == null) return;
        StorageVolumeHelper.invalidateCache();
        final List<StorageVolumeHelper.StorageOption> options = StorageVolumeHelper.listStorageOptions(this);
        final File activeRoot = StorageVolumeHelper.resolveActiveBooksRoot(this, appSettings);
        final String activeCanon = StorageVolumeHelper.canonicalOrAbs(activeRoot);

        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);
        final float density = getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = getResources().getDisplayMetrics();

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (14 * density);
        root.setPadding(pad, pad, pad, pad);

        TextView titleView = new TextView(this);
        titleView.setText("Хранилище скачанных книг");
        titleView.setTextSize(14.5f);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        root.addView(titleView);

        final TextView infoView = new TextView(this);
        infoView.setText("База данных и обложки всегда хранятся во внутренней памяти для надёжности.\nПодсчёт скачанных книг...");
        infoView.setTextSize(12f);
        infoView.setTextColor(Color.BLACK);
        infoView.setPadding(0, (int) (6 * density), 0, (int) (6 * density));
        root.addView(infoView);

        View div = new View(this);
        div.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density));
        dlp.setMargins(0, 0, 0, (int) (6 * density));
        root.addView(div, dlp);

        final List<Button> optButtons = new ArrayList<>();
        final int[] activeOptIdx = new int[]{-1};
        for (int i = 0; i < options.size(); i++) {
            final StorageVolumeHelper.StorageOption opt = options.get(i);
            final boolean isSelected = StorageVolumeHelper.canonicalOrAbs(opt.booksRoot).equals(activeCanon);
            if (isSelected) activeOptIdx[0] = i;
            String shortPath = StorageVolumeHelper.formatShortPath(opt.booksRoot);
            String label = (isSelected ? "● " : "○ ") + opt.label
                    + "\nСвободно: " + StorageVolumeHelper.formatBytesHuman(opt.freeBytes)
                    + "\nПапка: " + shortPath;
            Button btn = new Button(this);
            btn.setText(label);
            btn.setTextSize(12f);
            btn.setTypeface(null, Typeface.BOLD);
            btn.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            btn.setTextColor(isSelected ? Color.WHITE : Color.BLACK);
            btn.setBackgroundResource(isSelected ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
            int bpH = (int) (10 * density);
            int bpV = (int) (8 * density);
            btn.setPadding(bpH, bpV, bpH, bpV);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.setMargins(0, 0, 0, (int) (6 * density));
            btn.setLayoutParams(blp);
            btn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    if (!isSelected) {
                        confirmAndSwitchBookStorage(activeRoot, opt);
                    }
                }
            });
            optButtons.add(btn);
            root.addView(btn);
        }

        if (options.size() == 1) {
            TextView noSdTv = new TextView(this);
            noSdTv.setText(android.os.Build.VERSION.SDK_INT < 19
                    ? "На Android 4.2–4.3 выбор SD-карты недоступен системой. Используется внутренняя память."
                    : "Карта памяти (microSD) не обнаружена или недоступна для записи. Используется внутренняя память.");
            noSdTv.setTextSize(11.5f);
            noSdTv.setTextColor(Color.BLACK);
            noSdTv.setPadding(0, (int) (2 * density), 0, (int) (6 * density));
            root.addView(noSdTv);
        }

        Button btnClose = createMenuButton("Закрыть", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        }, density);
        root.addView(btnClose);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root);
        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout((int) (dm.widthPixels * 0.90), ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        // Подсчёт объёма книг на каждом носителе строго в фоне (защита от ANR на FUSE SD-карте)
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
            @Override
            public void run() {
                final long[][] allStats = new long[options.size()][];
                for (int i = 0; i < options.size(); i++) {
                    allStats[i] = StorageVolumeHelper.measureBooksRoot(options.get(i).booksRoot);
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isActivityAlive() || !dialog.isShowing()) return;
                        int aIdx = activeOptIdx[0];
                        if (aIdx >= 0 && aIdx < allStats.length) {
                            infoView.setText("База данных и обложки всегда хранятся во внутренней памяти для надёжности.\nСейчас в активном хранилище: "
                                    + allStats[aIdx][0] + " кн. (" + StorageVolumeHelper.formatBytesHuman(allStats[aIdx][1]) + ").");
                        }
                        for (int i = 0; i < options.size() && i < optButtons.size(); i++) {
                            StorageVolumeHelper.StorageOption opt = options.get(i);
                            boolean sel = (i == aIdx);
                            long[] st = allStats[i];
                            String shortPath = StorageVolumeHelper.formatShortPath(opt.booksRoot);
                            String lbl = (sel ? "● " : "○ ") + opt.label
                                    + "\nСвободно: " + StorageVolumeHelper.formatBytesHuman(opt.freeBytes)
                                    + (st[0] > 0 ? (" · Книг: " + st[0] + " шт. (" + StorageVolumeHelper.formatBytesHuman(st[1]) + ")") : " · Книг: 0")
                                    + "\nПапка: " + shortPath;
                            optButtons.get(i).setText(lbl);
                        }
                    }
                });
            }
        });
    }

    private void confirmAndSwitchBookStorage(
            final File srcRoot,
            final StorageVolumeHelper.StorageOption targetOpt) {
        final long[] stats = StorageVolumeHelper.measureBooksRoot(srcRoot);
        if (stats[0] <= 0L) {
            applyBookStorageChoice(targetOpt);
            EinkNotice.show(this, "Хранилище книг",
                    "Выбрано: " + targetOpt.label + ".\nНовые скачанные книги будут сохраняться туда.");
            return;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this);
        b.setTitle("Перенос скачанных книг");
        b.setMessage("Выбран носитель: " + targetOpt.label
                + ".\nВ старом хранилище найдено книг: " + stats[0]
                + " (" + StorageVolumeHelper.formatBytesHuman(stats[1]) + ").\n\n"
                + "Перенести их сейчас на новый носитель?");
        b.setPositiveButton("Перенести сейчас", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface d, int which) {
                applyBookStorageChoice(targetOpt);
                startBookStorageMigration(srcRoot, targetOpt.booksRoot, (int) stats[0]);
            }
        });
        b.setNeutralButton("Только для новых", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface d, int which) {
                applyBookStorageChoice(targetOpt);
                EinkNotice.show(MainActivity.this, "Хранилище книг",
                        "Выбрано: " + targetOpt.label
                                + ".\nРанее скачанные книги останутся доступны с прежнего носителя.");
            }
        });
        b.setNegativeButton("Отмена", null);
        AlertDialog alert = b.create();
        alert.show();
    }

    private void applyBookStorageChoice(StorageVolumeHelper.StorageOption opt) {
        if (appSettings == null || opt == null) return;
        appSettings.setBookStorageMode(opt.id);
        appSettings.setBookStorageSdPath(opt.removable ? StorageVolumeHelper.canonicalOrAbs(opt.booksRoot) : "");
        StorageVolumeHelper.invalidateCache();
    }

    private void startBookStorageMigration(final File srcRoot, final File dstRoot, final int expectedTotal) {
        final ProgressDialog progress = new ProgressDialog(this);
        progress.setTitle("Перенос книг");
        progress.setMessage("Подготовка переноса (0 из " + expectedTotal + ")...");
        progress.setCancelable(false);
        progress.show();

        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
            @Override
            public void run() {
                final StorageVolumeHelper.MigrationResult res = StorageVolumeHelper.migrateBooksCache(
                        srcRoot, dstRoot, new StorageVolumeHelper.MigrationProgressListener() {
                            @Override
                            public void onProgress(final int doneBooks, final int totalBooks) {
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (isActivityAlive() && progress.isShowing()) {
                                            progress.setMessage("Перенесено " + doneBooks + " из " + totalBooks + "...");
                                        }
                                    }
                                });
                            }
                        });
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (progress.isShowing()) {
                            try { progress.dismiss(); } catch (Throwable ignored) { /* dialog already closed */ }
                        }
                        if (!isActivityAlive()) return;
                        StringBuilder msg = new StringBuilder();
                        msg.append("Перенесено книг: ").append(res.movedBooks)
                                .append(" (").append(StorageVolumeHelper.formatBytesHuman(res.movedBytes)).append(").");
                        if (res.skippedBooks > 0) {
                            msg.append("\nУже были на новом носителе: ").append(res.skippedBooks).append(".");
                        }
                        if (res.failedBooks > 0) {
                            msg.append("\nНе удалось перенести: ").append(res.failedBooks)
                                    .append(" (остались на прежнем носителе).");
                        }
                        EinkNotice.show(MainActivity.this, "Перенос завершён", msg.toString());
                    }
                });
            }
        });
    }

    private void showReaderModeSelectionDialog() {
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setWindowAnimations(0);
        }
        float density = getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = getResources().getDisplayMetrics();

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (14 * density);
        root.setPadding(pad, pad, pad, pad);

        TextView titleView = new TextView(this);
        titleView.setText("Выбор основного приложения для чтения");
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(0, 0, 0, (int) (6 * density));
        root.addView(titleView);

        View div = new View(this);
        div.setBackgroundColor(Color.BLACK);
        root.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density)));

        LinearLayout opts = new LinearLayout(this);
        opts.setOrientation(LinearLayout.VERTICAL);
        opts.setPadding(0, (int) (6 * density), 0, (int) (6 * density));

        final String[] modes = new String[]{
                com.onyx.yandexbooks.core.storage.AppSettings.READER_MODE_LITE,
                com.onyx.yandexbooks.core.storage.AppSettings.READER_MODE_NEOREADER,
                com.onyx.yandexbooks.core.storage.AppSettings.READER_MODE_ALREADER,
                com.onyx.yandexbooks.core.storage.AppSettings.READER_MODE_CHOOSER
        };
        final String[] titles = new String[]{
                "Встроенный Lite (синхронизация с Яндекс)",
                "Onyx NeoReader (системный ридер)",
                "AlReader / AlReaderX (прямой запуск)",
                "Всегда спрашивать (системный выбор)"
        };

        String cur = appSettings.getReaderMode();
        for (int i = 0; i < modes.length; i++) {
            final String m = modes[i];
            boolean sel = m.equalsIgnoreCase(cur) || (i == 1 && com.onyx.yandexbooks.core.storage.AppSettings.READER_MODE_ONYX.equalsIgnoreCase(cur));
            Button b = createMenuButton((sel ? "• " : "  ") + titles[i], new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    appSettings.setReaderMode(m);
                    updateReaderModeButton();
                    adapter.notifyDataSetChanged();
                }
            }, density);
            if (sel) {
                b.setBackgroundResource(R.drawable.tab_eink_active);
                b.setTextColor(Color.WHITE);
                b.setTypeface(null, Typeface.BOLD);
            }
            opts.addView(b);
        }
        root.addView(opts);

        Button btnClose = createMenuButton("Закрыть", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        }, density);
        root.addView(btnClose);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root);
        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout((int) (dm.widthPixels * 0.88), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private boolean checkOfflineSubscriptionGraceOrPrompt(final Book book) {
        if (book == null) return false;
        boolean isUserBook = book.isUserBook()
                || "user_books".equals(book.getShelfType())
                || "user_books".equals(currentShelf);
        if (!isNetworkAvailable() && !isUserBook
                && appSettings != null && !appSettings.isOfflineSubscriptionGraceValid(
                        com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs(), false)) {
            EinkNotice.show(this, "Подписка", "Офлайн-период (28 дней) истёк.\nПодключите Wi-Fi для проверки статуса подписки Яндекс Книг.");
            return false;
        }
        return true;
    }

    private void openBookInBuiltInLiteReader(final Book book) {
        boolean isUnloadedUserBook = (book.isUserBook() || "user_books".equals(book.getShelfType()) || "user_books".equals(currentShelf))
                && !cacheManager.isBookReadyForInstantOpen(book.getUuid());
        if (isUnloadedUserBook) {
            // Не переносим личный файл на полку «Читаю», пока он реально не скачался и не разобрался
            openInLiteReader(book, true);
            return;
        }
        Book localMeta = dbHelper.getBookByUuid(book.getUuid());
        String shelf = (localMeta != null && localMeta.getShelfType() != null)
                ? localMeta.getShelfType() : book.getShelfType();
        if (localMeta == null || shelf == null || shelf.isEmpty() || "to_read".equals(shelf)
                || "catalog".equals(shelf) || "search".equals(shelf) || "series".equals(shelf) || "author".equals(shelf)) {
            if (book.getPercent() > 0.0 && book.getPercent() < 99.0) {
                dbHelper.ensureCloudSyncBookmark(book.getUuid(), book.getCurrentChapterIndex(), 0, book.getPercent());
            }
            openInLiteReader(book, false);
            return;
        }
        ensureBookOnReadingShelf(book, new Runnable() {
            @Override
            public void run() {
                openInLiteReader(book, false);
            }
        });
    }

    private void openBook(final Book book) {
        if (book == null || book.getUuid() == null || book.getUuid().isEmpty()) {
            return;
        }
        if (book.isSeriesEntry()) {
            showSeriesDetailDialog(book.getSeriesUuid(), book.getTitle(), book.getAuthor());
            return;
        }
        if (book.isPersonEntry()) {
            showAuthorBooksDialog(book.getAuthorUuids(), book.getTitle());
            return;
        }
        if (!checkOfflineSubscriptionGraceOrPrompt(book)) {
            return;
        }
        if (!appSettings.isOnyxReaderPreferred()) {
            openBookInBuiltInLiteReader(book);
            return;
        }
        ensureBookOnReadingShelf(book, new Runnable() {
            @Override
            public void run() {
                openInOnyxReader(book);
            }
        });
    }

    private void ensureBookSavedForDownload(final Book book, final Runnable onReady) {
        dbHelper.unhideBook(book.getUuid());
        Book existing = dbHelper.getBookByUuid(book.getUuid());
        String targetShelf = (existing != null && existing.getShelfType() != null)
                ? existing.getShelfType()
                : book.getShelfType();
        if (targetShelf == null || "catalog".equals(targetShelf) || "search".equals(targetShelf)) {
            targetShelf = "to_read";
        }
        book.setShelfType(targetShelf);
        if (existing != null && (book.getLibraryCardId() == null || book.getLibraryCardId().isEmpty())) {
            book.setLibraryCardId(existing.getLibraryCardId());
        }
        if (existing == null) {
            dbHelper.upsertPendingBookToLibrary(book, targetShelf);
            com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).triggerDirtyPush("download_add_to_library");
        }
        updateTabBadges();
        if (onReady != null) {
            onReady.run();
        }
    }

    private void ensureBookOnReadingShelf(final Book book, final Runnable onReady) {
        dbHelper.unhideBook(book.getUuid());
        Book existing = dbHelper.getBookByUuid(book.getUuid());
        String existingShelf = (existing != null && existing.getShelfType() != null)
                ? existing.getShelfType() : book.getShelfType();
        boolean needsPromotionToReading = (existing == null)
                || "to_read".equals(existingShelf)
                || "user_books".equals(existingShelf)
                || "catalog".equals(existingShelf)
                || "search".equals(existingShelf)
                || existingShelf == null
                || existingShelf.isEmpty();

        if ("user_books".equals(existingShelf) || (existing != null && existing.isUserBook())) {
            book.setUserBook(true);
        }

        if (existing != null && (book.getLibraryCardId() == null || book.getLibraryCardId().isEmpty())) {
            book.setLibraryCardId(existing.getLibraryCardId());
        }

        if (needsPromotionToReading) {
            book.setShelfType("reading");
            if (existing == null) {
                dbHelper.saveBooks(java.util.Collections.singletonList(book), "reading");
            } else {
                dbHelper.updateBookShelf(book.getUuid(), "reading");
            }

            loadBooksSeqId.incrementAndGet();
            currentShelf = "reading";
            updateTabStyles();
            updateTabAccessoryBars();
            updateTabBadges();
            setCurrentBooks(getBooksForCurrentView(getDbShelfKeyForCurrentView()));
            adapter.notifyDataSetChanged();
            updateEmptyState();
            updateShelfFooter();

            dbHelper.markBookLocalStatus(book.getUuid(), "reading", "pending",
                    com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs());
            dbHelper.enqueuePendingShelfMove(book.getUuid(), book.getLibraryCardId(), "reading");
            if (!book.isUserBook() || (book.getLibraryCardId() != null && !book.getLibraryCardId().isEmpty())) {
                com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).triggerDirtyPush("open_book_reading");
            }
        } else {
            book.setShelfType(existingShelf);
        }

        // Автоматическая полусинхронизация: если есть облачный прогресс, гарантируем создание закладки
        if (book.getPercent() > 0.0 && book.getPercent() < 99.0) {
            dbHelper.ensureCloudSyncBookmark(book.getUuid(), book.getCurrentChapterIndex(), 0, book.getPercent());
        }

        if (onReady != null) {
            onReady.run();
        }
    }

    private void moveBookToShelf(final Book book, final String targetShelf, final Runnable onDone) {
        dbHelper.unhideBook(book.getUuid());
        book.setShelfType(targetShelf);
        Book existing = dbHelper.getBookByUuid(book.getUuid());
        if (existing == null) {
            dbHelper.saveBooks(java.util.Collections.singletonList(book), targetShelf);
        } else {
            dbHelper.updateBookShelf(book.getUuid(), targetShelf);
        }
        SyncOrchestrator.markBookSavedRecently(book.getUuid());
        dbHelper.markBookLocalStatus(book.getUuid(), targetShelf, "pending",
                com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs());
        dbHelper.enqueuePendingShelfMove(book.getUuid(), book.getLibraryCardId(), targetShelf);
        com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).triggerDirtyPush("book_state_changed");
        updateTabBadges();

        // Если мы находимся на полке, с которой книга перемещена, убираем ее из текущего списка (но во «Все (all)» оставляем)
        if (!"catalog".equals(currentShelf) && !"search".equals(currentShelf)
                && !"custom_shelf".equals(currentShelf) && !"my_books".equals(currentShelf)) {
            if ("all".equals(currentShelf)) {
                setCurrentBooks(getBooksForCurrentView(getDbShelfKeyForCurrentView()));
                adapter.notifyDataSetChanged();
                updateEmptyState();
                updateShelfFooter();
            } else if (!currentShelf.equals(targetShelf) && !"downloaded".equals(currentShelf)) {
                removeBookFromCurrentBooksByUuid(book.getUuid());
                adapter.notifyDataSetChanged();
                updateEmptyState();
                updateShelfFooter();
            } else {
                adapter.notifyDataSetChanged();
                updateShelfFooter();
            }
        } else if ("my_books".equals(currentShelf)) {
            updateMyBooksHubCounts();
        }

        if (onDone != null) {
            onDone.run();
        }
    }

    private void removeBookFromLibraryAndDevice(final Book book, final Runnable onDone) {
        boolean isUserBook = book.isUserBook()
                || "user_books".equals(book.getShelfType())
                || "user_books".equals(currentShelf);
        if (isUserBook) {
            dbHelper.removeBook(book.getUuid());
        } else {
            dbHelper.markBookPendingDelete(book.getUuid());
        }
        cacheManager.deleteBookCache(book.getUuid(), book.getTitle());
        updateTabBadges();

        if (!"catalog".equals(currentShelf) && !"search".equals(currentShelf)) {
            removeBookFromCurrentBooksByUuid(book.getUuid());
            adapter.notifyDataSetChanged();
            updateEmptyState();
            updateShelfFooter();
        }

        if (!isUserBook) {
            com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(this).triggerDirtyPush("book_removed");
            EinkNotice.show(MainActivity.this, "Полка", "Книга «" + book.getTitle() + "» убрана с полки.");
            if (onDone != null) onDone.run();
            return;
        }
        apiClient.removeBookFromLibrary(book.getUuid(), book.getLibraryCardId(), true, new YandexBooksApiClient.ApiCallback<Boolean>() {
            @Override
            public void onSuccess(Boolean result) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        EinkNotice.show(MainActivity.this, "Полка", "Книга «" + book.getTitle() + "» убрана с полки.");
                        if (onDone != null) onDone.run();
                    }
                });
            }

            @Override
            public void onError(String errorMessage) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        EinkNotice.show(MainActivity.this, "Полка", "Удалено с устройства (сервер: " + errorMessage + ")");
                        if (onDone != null) onDone.run();
                    }
                });
            }
        });
    }

    private void resetBookProgressAndMoveToPlans(final Book book, final Runnable onDone) {
        Book existing = dbHelper.getBookByUuid(book.getUuid());
        if (existing == null) {
            dbHelper.saveBooks(java.util.Collections.singletonList(book), "to_read");
        }
        dbHelper.resetReadingProgress(book.getUuid());
        SyncOrchestrator.markBookSavedRecently(book.getUuid());
        long calibratedNow = com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs();
        book.setPercent(0.0);
        book.setCurrentChapterIndex(0);
        book.setCurrentParagraphIndex(0);
        book.setCfi("");
        book.setLastReadTimestamp(calibratedNow);
        book.setShelfType("to_read");
        updateTabBadges();

        if (!"catalog".equals(currentShelf) && !"search".equals(currentShelf) && !"my_books".equals(currentShelf)) {
            if ("all".equals(currentShelf)) {
                setCurrentBooks(getBooksForCurrentView(getDbShelfKeyForCurrentView()));
                adapter.notifyDataSetChanged();
                updateEmptyState();
                updateShelfFooter();
            } else if (!"to_read".equals(currentShelf) && !"downloaded".equals(currentShelf) && !"custom_shelf".equals(currentShelf)) {
                removeBookFromCurrentBooksByUuid(book.getUuid());
                adapter.notifyDataSetChanged();
                updateEmptyState();
                updateShelfFooter();
            } else {
                adapter.notifyDataSetChanged();
                updateShelfFooter();
            }
        } else if ("my_books".equals(currentShelf)) {
            updateMyBooksHubCounts();
        }

        // Последовательно отправляем в облако сброс на «В планах» (want_to_read) и сброс CFI в начало книги
        ReadingProgress zeroProg = new ReadingProgress(book.getUuid(), 0.0, 0, 0, 0, calibratedNow);
        zeroProg.setLibraryCardId(book.getLibraryCardId());
        zeroProg.setDocumentUuid(book.getDocumentUuid());
        zeroProg.setCfi("epubcfi(/6/2!/4/2/1:0)");
        apiClient.sendReadingProgress(zeroProg, "want_to_read", new YandexBooksApiClient.ApiCallback<Boolean>() {
            @Override
            public void onSuccess(Boolean result) {
                if (dbHelper != null) {
                    dbHelper.markCloudResetSynced(book.getUuid());
                }
            }
            @Override
            public void onError(String errorMessage) {
                com.onyx.yandexbooks.core.sync.SyncOrchestrator.getInstance(MainActivity.this)
                        .triggerDirtyPush("book_reset");
            }
        });

        EinkNotice.show(MainActivity.this, "Прогресс", "Прогресс книги «" + book.getTitle() + "» сброшен.");
        if (onDone != null) {
            onDone.run();
        }
    }

    private void updateShelfButtonStyles(Button btnReading, Button btnToRead, Button btnDone, String activeShelf) {
        boolean isReading = "reading".equals(activeShelf);
        boolean isToRead = "to_read".equals(activeShelf);
        boolean isDone = "done".equals(activeShelf);

        btnReading.setBackgroundResource(isReading ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
        btnReading.setTextColor(isReading ? Color.WHITE : Color.BLACK);
        btnReading.setTypeface(null, Typeface.BOLD);
        btnReading.setText(isReading ? "• Читаю" : "Читаю");
        btnReading.setPadding(0, 0, 0, 0);
        btnReading.setSingleLine(true);

        btnToRead.setBackgroundResource(isToRead ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
        btnToRead.setTextColor(isToRead ? Color.WHITE : Color.BLACK);
        btnToRead.setTypeface(null, Typeface.BOLD);
        btnToRead.setText(isToRead ? "• Хочу прочитать" : "Хочу прочитать");
        btnToRead.setPadding(0, 0, 0, 0);
        btnToRead.setSingleLine(true);

        btnDone.setBackgroundResource(isDone ? R.drawable.tab_eink_active : R.drawable.tab_eink_inactive);
        btnDone.setTextColor(isDone ? Color.WHITE : Color.BLACK);
        btnDone.setTypeface(null, Typeface.BOLD);
        btnDone.setText(isDone ? "• Законченные" : "Законченные");
        btnDone.setPadding(0, 0, 0, 0);
        btnDone.setSingleLine(true);
    }

    private void openInOnyxReader(final Book book) {
        openInExternalReaderWithMode(book, appSettings.getReaderMode());
    }

    private void openInExternalReaderWithMode(final Book book, final String readerMode) {
        File epub = cacheManager.ensurePublicEpubFile(book.getUuid(), book.getTitle());
        if (epub != null && epub.exists() && epub.length() > 0) {
            if (book.getPercent() > 0.0 && book.getPercent() < 99.0) {
                dbHelper.ensureCloudSyncBookmark(book.getUuid(), book.getCurrentChapterIndex(), 0, book.getPercent());
            }
            boolean ok = CacheManager.openInSystemReader(this, epub, book.getPercent(), book.getCurrentChapterIndex(), readerMode);
            if (!ok) {
                EinkNotice.show(this, "Ридер", "Внешний ридер не найден. Открываем во встроенном ридере...");
                openInLiteReader(book);
            }
            return;
        }

        // Если книга уже скачана во внутренний кэш, открываем её напрямую через LocalFileProvider (content://)
        if (cacheManager.isBookDownloaded(book.getUuid())) {
            File privateEpub = cacheManager.getEpubFile(book.getUuid());
            if (privateEpub != null && privateEpub.exists() && privateEpub.length() > 0) {
                if (book.getPercent() > 0.0 && book.getPercent() < 99.0) {
                    dbHelper.ensureCloudSyncBookmark(book.getUuid(), book.getCurrentChapterIndex(), 0, book.getPercent());
                }
                if (CacheManager.openInSystemReader(this, privateEpub, book.getPercent(), book.getCurrentChapterIndex(), readerMode)) {
                    return;
                }
            }
            requestRuntimeStoragePermissionsIfNeeded();
            EinkNotice.show(this, "Ридер", "Внешний ридер не найден. Открываем во встроенном ридере...");
            openInLiteReader(book);
            return;
        }

        final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        final Dialog dialog = showEinkLoadingDialog("Яндекс Книги", "Загрузка EPUB в /sdcard/Books/ для внешнего ридера...", new Runnable() {
            @Override
            public void run() {
                cancelled.set(true);
                apiClient.cancelBookDownloads(book.getUuid());
            }
        });

        cacheManager.downloadBookAsync(book.getUuid(), book.getTitle(), new CacheManager.DownloadProgressCallback() {
            @Override
            public void onProgress(int downloadedCount, int totalCount) {}

            @Override
            public void onComplete() {
                if (cancelled.get() || !isActivityAlive()) {
                    dismissEinkLoadingDialog(dialog);
                    return;
                }
                dismissEinkLoadingDialog(dialog);
                adapter.notifyDataSetChanged();
                if (book.getPercent() > 0.0 && book.getPercent() < 99.0) {
                    dbHelper.ensureCloudSyncBookmark(book.getUuid(), book.getCurrentChapterIndex(), 0, book.getPercent());
                }
                File readyEpub = cacheManager.ensurePublicEpubFile(book.getUuid(), book.getTitle());
                if (readyEpub == null || !readyEpub.exists()) {
                    readyEpub = cacheManager.getEpubFile(book.getUuid());
                }
                if (readyEpub != null && readyEpub.exists()) {
                    boolean ok = CacheManager.openInSystemReader(MainActivity.this, readyEpub, book.getPercent(), book.getCurrentChapterIndex(), readerMode);
                    if (!ok) {
                        openInLiteReader(book);
                    }
                } else {
                    openInLiteReader(book);
                }
            }

            @Override
            public void onError(String message) {
                dismissEinkLoadingDialog(dialog);
                if (cancelled.get() || !isActivityAlive()) {
                    return;
                }
                EinkNotice.show(MainActivity.this, "Ошибка скачивания", "Ошибка скачивания: " + message + ".\nОткрываем во встроенном ридере.");
                openInLiteReader(book);
            }
        });
    }

    private void openInLiteReader(final Book book) {
        openInLiteReader(book, false);
    }

    private void openInLiteReader(final Book book, final boolean promoteToReadingOnReady) {
        if (book == null || book.getUuid() == null || book.getUuid().isEmpty()) {
            return;
        }
        if (cacheManager.isBookReadyForInstantOpen(book.getUuid())) {
            if (promoteToReadingOnReady) {
                ensureBookOnReadingShelf(book, new Runnable() {
                    @Override
                    public void run() {
                        launchReader(book);
                    }
                });
            } else {
                launchReader(book);
            }
            return;
        }

        // Защита от двойного нажатия на E-Ink: не накладываем второй диалог загрузки поверх уже открытого
        if (activeBookLoadingDialog != null && activeBookLoadingDialog.isShowing()) {
            if (book.getUuid().equals(activeBookLoadingUuid)) {
                return;
            }
            dismissEinkLoadingDialog(activeBookLoadingDialog);
            activeBookLoadingDialog = null;
            activeBookLoadingUuid = null;
        }

        final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        final AlertDialog dialog = showEinkLoadingDialog("Яндекс Книги", "Загрузка и подготовка книги к чтению...", new Runnable() {
            @Override
            public void run() {
                cancelled.set(true);
                if (activeBookLoadingDialog != null && book.getUuid().equals(activeBookLoadingUuid)) {
                    activeBookLoadingDialog = null;
                    activeBookLoadingUuid = null;
                }
                com.onyx.yandexbooks.core.diag.DiagLogger.i("MainActivity", "Book prep cancelled by user");
                cacheManager.cancelBookPrep(book.getUuid());
            }
        });
        activeBookLoadingDialog = dialog;
        activeBookLoadingUuid = book.getUuid();

        cacheManager.ensureBookReady(book.getUuid(), book.getTitle(), new CacheManager.BookReadyCallback() {
            @Override
            public void onReady(List<Chapter> chapters) {
                if (activeBookLoadingDialog == dialog) {
                    activeBookLoadingDialog = null;
                    activeBookLoadingUuid = null;
                }
                dismissEinkLoadingDialog(dialog);
                if (cancelled.get() || !isActivityAlive()) {
                    return;
                }
                book.setDownloaded(true);
                if (promoteToReadingOnReady) {
                    ensureBookOnReadingShelf(book, new Runnable() {
                        @Override
                        public void run() {
                            adapter.notifyDataSetChanged();
                            launchReader(book);
                        }
                    });
                } else {
                    adapter.notifyDataSetChanged();
                    launchReader(book);
                }
            }

            @Override
            public void onError(String message) {
                if (activeBookLoadingDialog == dialog) {
                    activeBookLoadingDialog = null;
                    activeBookLoadingUuid = null;
                }
                dismissEinkLoadingDialog(dialog);
                if (cancelled.get() || !isActivityAlive()) {
                    return;
                }
                EinkNotice.show(MainActivity.this, "Ошибка книги", "Не удалось открыть книгу: " + message);
            }
        }, new CacheManager.PrepStageListener() {
            @Override
            public void onStageChanged(String stageMessage) {
                if (!cancelled.get() && isActivityAlive() && dialog != null && dialog.isShowing() && stageMessage != null) {
                    try {
                        dialog.setMessage(stageMessage);
                    } catch (Throwable ignored) {}
                }
            }
        });
    }

    private void launchReader(Book book) {
        if (book == null || book.getUuid() == null || !isActivityAlive()) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (book.getUuid().equals(lastReaderLaunchUuid) && (now - lastReaderLaunchElapsedMs) < 800L) {
            return;
        }
        lastReaderLaunchUuid = book.getUuid();
        lastReaderLaunchElapsedMs = now;
        Book fresh = (dbHelper != null) ? dbHelper.getBookByUuid(book.getUuid()) : null;
        Book src = (fresh != null) ? fresh : book;
        Intent intent = new Intent(MainActivity.this, ReaderActivity.class);
        intent.putExtra("book_uuid", src.getUuid());
        intent.putExtra("book_title", src.getTitle());
        if (src.getAuthor() != null) intent.putExtra("book_author", src.getAuthor());
        if (src.getCoverUrl() != null) intent.putExtra("book_cover", src.getCoverUrl());
        intent.putExtra("book_percent", src.getPercent());
        intent.putExtra("book_chapter", src.getCurrentChapterIndex());
        intent.putExtra("book_paragraph", src.getCurrentParagraphIndex());
        if (src.getLinkedAudioUuid() != null && !src.getLinkedAudioUuid().isEmpty()) {
            intent.putExtra("linked_audio_uuid", src.getLinkedAudioUuid());
            intent.putExtra("audio_percent", src.getAudioPercent());
            intent.putExtra("audio_updated_at", src.getAudioUpdatedAt());
        }
        startActivity(intent);
    }

    private static class BookRowViewHolder {
        ImageView cover;
        TextView title;
        TextView author;
        TextView annotation;
        TextView progress;
        TextView statusTag;
        ProgressBar progressBar;
        Button readBtn;
        Button downloadBtn;
    }

    private class BooksAdapter extends BaseAdapter {
        private final java.util.Map<String, Boolean> downloadedStatusCache = new java.util.HashMap<String, Boolean>();

        @Override
        public void notifyDataSetChanged() {
            downloadedStatusCache.clear();
            super.notifyDataSetChanged();
        }

        private boolean isBookDownloadedCached(String uuid) {
            if (uuid == null || uuid.isEmpty()) return false;
            Boolean cached = downloadedStatusCache.get(uuid);
            if (cached != null) return cached;
            boolean actual = cacheManager.isBookDownloaded(uuid);
            downloadedStatusCache.put(uuid, actual);
            return actual;
        }

        @Override
        public int getCount() {
            return getCurrentBooksCount();
        }
        @Override
        public Object getItem(int position) {
            synchronized (currentBooksLock) {
                return (position >= 0 && position < currentBooks.size()) ? currentBooks.get(position) : null;
            }
        }
        @Override
        public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            BookRowViewHolder holder;
            if (convertView == null) {
                convertView = LayoutInflater.from(MainActivity.this).inflate(R.layout.item_book, parent, false);
                holder = new BookRowViewHolder();
                holder.cover = (ImageView) convertView.findViewById(R.id.book_cover);
                holder.title = (TextView) convertView.findViewById(R.id.book_title);
                holder.author = (TextView) convertView.findViewById(R.id.book_author);
                holder.annotation = (TextView) convertView.findViewById(R.id.book_annotation);
                holder.progress = (TextView) convertView.findViewById(R.id.book_progress);
                holder.statusTag = (TextView) convertView.findViewById(R.id.book_status_tag);
                holder.progressBar = (ProgressBar) convertView.findViewById(R.id.book_progress_bar);
                holder.readBtn = (Button) convertView.findViewById(R.id.book_read_btn);
                holder.downloadBtn = (Button) convertView.findViewById(R.id.book_download_btn);
                convertView.setTag(holder);
            } else {
                holder = (BookRowViewHolder) convertView.getTag();
            }

            final Book book;
            synchronized (currentBooksLock) {
                book = (position >= 0 && position < currentBooks.size()) ? currentBooks.get(position) : null;
            }
            if (book == null) {
                return convertView;
            }

            if (book.isSeriesEntry()) {
                holder.title.setText("Серия: " + book.getTitle());
                String aTxt = book.getAuthor() != null && !book.getAuthor().isEmpty() ? book.getAuthor() : "Серия книг";
                holder.author.setText(aTxt);
                holder.progressBar.setProgress(0);
                holder.progress.setText(book.getSeriesTotal() > 0 ? (book.getSeriesTotal() + " кн.") : "Серия");
                if (holder.statusTag != null) {
                    holder.statusTag.setText(" • Все тома");
                }
                coverLoader.loadCover(holder.cover, book.getUuid(), book.getCoverUrl(), book.getTitle());
                applyCardDensityToRow(convertView, holder.cover, holder.title, holder.author,
                        holder.progress, holder.statusTag, holder.readBtn, holder.downloadBtn);
                holder.readBtn.setText("Тома");
                holder.downloadBtn.setText("Вся серия");
                View.OnClickListener openSeriesClick = new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showSeriesDetailDialog(book.getSeriesUuid(), book.getTitle(), book.getAuthor());
                    }
                };
                holder.readBtn.setOnClickListener(openSeriesClick);
                holder.downloadBtn.setOnClickListener(openSeriesClick);
                convertView.setOnClickListener(openSeriesClick);
                convertView.setOnLongClickListener(null);
                return convertView;
            }

            if (book.isPersonEntry()) {
                holder.title.setText("Автор: " + book.getTitle());
                holder.author.setText(book.getAuthor());
                holder.progressBar.setProgress(0);
                holder.progress.setText("Автор");
                if (holder.statusTag != null) {
                    holder.statusTag.setText(" • Книги автора");
                }
                coverLoader.loadCover(holder.cover, book.getUuid(), book.getCoverUrl(), book.getTitle());
                applyCardDensityToRow(convertView, holder.cover, holder.title, holder.author,
                        holder.progress, holder.statusTag, holder.readBtn, holder.downloadBtn);
                holder.readBtn.setText("Книги");
                holder.downloadBtn.setText("Все книги");
                View.OnClickListener openAuthorClick = new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showAuthorBooksDialog(book.getAuthorUuids(), book.getTitle());
                    }
                };
                holder.readBtn.setOnClickListener(openAuthorClick);
                holder.downloadBtn.setOnClickListener(openAuthorClick);
                convertView.setOnClickListener(openAuthorClick);
                convertView.setOnLongClickListener(null);
                return convertView;
            }

            holder.readBtn.setText("Читать");
            holder.title.setText(book.getTitle());
            holder.author.setText(book.getAuthor());

            if (holder.annotation != null) {
                holder.annotation.setVisibility(View.GONE);
            }

            final boolean downloaded = isBookDownloadedCached(book.getUuid());
            if (holder.statusTag != null) {
                String serHint = (book.getSeriesTitle() != null && !book.getSeriesTitle().isEmpty())
                        ? (" • Серия" + (book.getSeriesOrder() > 0 ? " #" + book.getSeriesOrder() : ""))
                        : "";
                holder.statusTag.setText((downloaded ? " • В памяти" : " • Онлайн") + serHint);
            }

            double pct = book.getPercent();
            holder.progressBar.setProgress((int) Math.round(pct));
            if (pct > 0.0) {
                holder.progress.setText(String.format("%.0f%%", pct));
            } else {
                holder.progress.setText("0%");
            }

            coverLoader.loadCover(holder.cover, book.getUuid(), book.getCoverUrl(), book.getTitle());

            applyCardDensityToRow(convertView, holder.cover, holder.title, holder.author,
                    holder.progress, holder.statusTag, holder.readBtn, holder.downloadBtn);

            holder.downloadBtn.setText("О книге");
            holder.downloadBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showBookDetailsDialog(book);
                }
            });

            holder.readBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openBook(book);
                }
            });

            convertView.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openBook(book);
                }
            });

            convertView.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    showBookDetailsDialog(book);
                    return true;
                }
            });

            return convertView;
        }
    }

    private void applyCardDensityToRow(View row, ImageView cover, TextView title, TextView author,
                                       TextView progress, TextView statusTag, Button readBtn, Button downloadBtn) {
        float density = getResources().getDisplayMetrics().density;
        String mode = appSettings != null ? appSettings.getCardDensityMode()
                : com.onyx.yandexbooks.core.storage.AppSettings.CARD_DENSITY_NORMAL;

        int padV = 9;
        int coverW = 64;
        int coverH = 92;
        float titleSp = 13.5f;
        float authorSp = 11.5f;
        float metaSp = 10.5f;
        int readH = 34;
        int detailsH = 28;
        int btnMinW = 78;
        float btnReadSp = 12f;
        float btnDetSp = 11f;

        if (com.onyx.yandexbooks.core.storage.AppSettings.CARD_DENSITY_COMPACT.equalsIgnoreCase(mode)) {
            padV = 6; coverW = 50; coverH = 72;
            titleSp = 12f; authorSp = 10.5f; metaSp = 9.5f;
            readH = 28; detailsH = 24; btnMinW = 70; btnReadSp = 11f; btnDetSp = 10f;
        } else if (com.onyx.yandexbooks.core.storage.AppSettings.CARD_DENSITY_LARGE.equalsIgnoreCase(mode)) {
            padV = 12; coverW = 76; coverH = 110;
            titleSp = 15f; authorSp = 12.5f; metaSp = 11.5f;
            readH = 40; detailsH = 34; btnMinW = 88; btnReadSp = 13.5f; btnDetSp = 12.5f;
        }

        int pH = Math.round(10 * density);
        int pV = Math.round(padV * density);
        row.setPadding(pH, pV, pH, pV);

        if (cover != null && cover.getLayoutParams() != null) {
            ViewGroup.LayoutParams clp = cover.getLayoutParams();
            int cw = Math.round(coverW * density);
            int ch = Math.round(coverH * density);
            if (clp.width != cw || clp.height != ch) {
                clp.width = cw;
                clp.height = ch;
                cover.setLayoutParams(clp);
            }
        }
        if (title != null) title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, titleSp);
        if (author != null) {
            author.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, authorSp);
            author.getPaint().setFakeBoldText(true);
        }
        if (progress != null) progress.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, metaSp);
        if (statusTag != null) {
            statusTag.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, metaSp);
            statusTag.setTypeface(null, Typeface.BOLD);
        }

        stylePanelButton(readBtn, readH, btnMinW, btnReadSp, 10, density);
        stylePanelButton(downloadBtn, detailsH, btnMinW, btnDetSp, 10, density);
    }

    private void showBookDetailsDialog(final Book book) {
        if (book == null || !isActivityAlive() || !canOpenDialogNow()) return;
        final boolean isDownloaded = cacheManager.isBookDownloaded(book.getUuid());

        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);

        float density = getResources().getDisplayMetrics().density;
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int screenHeight = getResources().getDisplayMetrics().heightPixels;

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int padH = (int) (14 * density);
        int padV = (int) (12 * density);
        root.setPadding(padH, padV, padH, padV);

        // 1. Полный заголовок книги без обрезки
        TextView titleView = new TextView(this);
        titleView.setText(book.getTitle());
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        root.addView(titleView);

        // 2. Метаданные (Автор + кнопка книг автора, Серия + кнопка всей серии, Прогресс/Статус)
        LinearLayout metaLayout = new LinearLayout(this);
        metaLayout.setOrientation(LinearLayout.VERTICAL);
        metaLayout.setPadding(0, (int) (2 * density), 0, (int) (4 * density));

        LinearLayout authorRow = new LinearLayout(this);
        authorRow.setOrientation(LinearLayout.HORIZONTAL);
        authorRow.setGravity(Gravity.CENTER_VERTICAL);
        final TextView authorView = new TextView(this);
        authorView.setText("Автор: " + (book.getAuthor() != null ? book.getAuthor() : "Не указан"));
        authorView.setTextSize(13);
        authorView.setTypeface(null, Typeface.NORMAL);
        authorView.getPaint().setFakeBoldText(true);
        authorView.setTextColor(Color.BLACK);
        authorRow.addView(authorView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        final Button btnAuthorBooks = new Button(this);
        btnAuthorBooks.setText("Все книги →");
        btnAuthorBooks.setTextSize(10.5f);
        btnAuthorBooks.setTypeface(null, Typeface.BOLD);
        btnAuthorBooks.setTextColor(Color.BLACK);
        btnAuthorBooks.setBackgroundResource(R.drawable.btn_eink);
        btnAuthorBooks.setPadding((int) (8 * density), 0, (int) (8 * density), 0);
        btnAuthorBooks.setSingleLine(true);
        String initAuthorUuid = extractPrimaryAuthorUuid(book.getAuthorUuids());
        btnAuthorBooks.setVisibility(!initAuthorUuid.isEmpty() ? View.VISIBLE : View.GONE);
        btnAuthorBooks.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String aUuid = extractPrimaryAuthorUuid(book.getAuthorUuids());
                if (!aUuid.isEmpty()) {
                    dialog.dismiss();
                    showAuthorBooksDialog(aUuid, book.getAuthor());
                }
            }
        });
        authorRow.addView(btnAuthorBooks, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (int) (26 * density)));
        metaLayout.addView(authorRow);

        final LinearLayout seriesRow = new LinearLayout(this);
        seriesRow.setOrientation(LinearLayout.HORIZONTAL);
        seriesRow.setGravity(Gravity.CENTER_VERTICAL);
        seriesRow.setPadding(0, (int) (3 * density), 0, (int) (2 * density));
        final TextView seriesView = new TextView(this);
        seriesView.setTextSize(12);
        seriesView.setTypeface(null, Typeface.BOLD);
        seriesView.setTextColor(Color.BLACK);
        seriesRow.addView(seriesView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        final Button btnOpenSeries = new Button(this);
        btnOpenSeries.setText("Вся серия →");
        btnOpenSeries.setTextSize(10.5f);
        btnOpenSeries.setTypeface(null, Typeface.BOLD);
        btnOpenSeries.setTextColor(Color.BLACK);
        btnOpenSeries.setBackgroundResource(R.drawable.btn_eink_primary);
        btnOpenSeries.setPadding((int) (8 * density), 0, (int) (8 * density), 0);
        btnOpenSeries.setSingleLine(true);
        btnOpenSeries.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (book.getSeriesUuid() != null && !book.getSeriesUuid().isEmpty()) {
                    dialog.dismiss();
                    showSeriesDetailDialog(book.getSeriesUuid(), book.getSeriesTitle(), book.getAuthor());
                }
            }
        });
        seriesRow.addView(btnOpenSeries, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (int) (26 * density)));
        metaLayout.addView(seriesRow);

        Runnable refreshSeriesAndAuthorRow = new Runnable() {
            @Override
            public void run() {
                String au = extractPrimaryAuthorUuid(book.getAuthorUuids());
                btnAuthorBooks.setVisibility(!au.isEmpty() ? View.VISIBLE : View.GONE);
                if (book.getSeriesUuid() != null && !book.getSeriesUuid().isEmpty()) {
                    String sTitle = (book.getSeriesTitle() != null && !book.getSeriesTitle().isEmpty()) ? book.getSeriesTitle() : "Серия";
                    String ord = book.getSeriesOrder() > 0 ? (" (книга " + book.getSeriesOrder() + ")") : "";
                    seriesView.setText("Серия: " + sTitle + ord);
                    seriesRow.setVisibility(View.VISIBLE);
                } else {
                    seriesRow.setVisibility(View.GONE);
                }
            }
        };
        refreshSeriesAndAuthorRow.run();

        if (!book.isUserBook() && ((book.getSeriesUuid() == null || book.getSeriesUuid().isEmpty())
                || (book.getAuthorUuids() == null || book.getAuthorUuids().isEmpty())) && isNetworkAvailable()) {
            final Runnable bindRow = refreshSeriesAndAuthorRow;
            apiClient.getBookSeriesInfo(book.getUuid(), new YandexBooksApiClient.ApiCallback<Book>() {
                @Override
                public void onSuccess(Book enriched) {
                    if (enriched == null || !dialog.isShowing()) return;
                    if (enriched.getSeriesUuid() != null && !enriched.getSeriesUuid().isEmpty()) {
                        book.setSeriesUuid(enriched.getSeriesUuid());
                        book.setSeriesTitle(enriched.getSeriesTitle());
                        book.setSeriesOrder(enriched.getSeriesOrder());
                        book.setSeriesOrderLabel(enriched.getSeriesOrderLabel());
                        book.setSeriesTotal(enriched.getSeriesTotal());
                    }
                    if (enriched.getAuthorUuids() != null && !enriched.getAuthorUuids().isEmpty()) {
                        book.setAuthorUuids(enriched.getAuthorUuids());
                    }
                    dbHelper.updateBookSeriesAndAuthorMeta(
                            book.getUuid(), book.getSeriesUuid(), book.getSeriesTitle(),
                            book.getSeriesOrder(), book.getSeriesOrderLabel(),
                            book.getSeriesTotal(), book.getAuthorUuids());
                    bindRow.run();
                }
                @Override
                public void onError(String errorMessage) {}
            });
        }

        final TextView progressView = new TextView(this);
        final Runnable refreshProgressHeader = new Runnable() {
            @Override
            public void run() {
                double pct = book.getPercent();
                String progStr = pct > 0 ? String.format("%.0f%%", pct) : "0%";
                ReadingProgress curProg = dbHelper.getProgress(book.getUuid());
                boolean curSynced = (curProg == null || curProg.isSyncedWithServer());
                String syncNotice = curSynced ? "" : " • Не синхр.";
                progressView.setText("Прогресс: " + progStr + syncNotice + "  •  Статус: " + (isDownloaded ? "В памяти" : "В сети"));
            }
        };
        refreshProgressHeader.run();
        progressView.setTextSize(12);
        progressView.setTypeface(null, Typeface.BOLD);
        progressView.setTextColor(Color.BLACK);
        metaLayout.addView(progressView);

        root.addView(metaLayout);

        // 3. Тонкий 1px разделитель
        View divider = new View(this);
        divider.setBackgroundColor(Color.BLACK);
        root.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density)));

        // 4. Аннотация книги (ГЛАВНАЯ ЧАСТЬ - занимает более 60% высоты окна!)
        final EinkScrollView scrollView = new EinkScrollView(this);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        scrollLp.setMargins(0, (int) (6 * density), 0, (int) (6 * density));
        scrollView.setLayoutParams(scrollLp);

        TextView annView = new TextView(this);
        String ann = book.getAnnotation();
        if (ann == null || ann.trim().isEmpty()) {
            ann = "Описание книги не предоставлено сервисом.";
        }
        annView.setText(ann);
        annView.setTextSize(14);
        annView.setTextColor(Color.BLACK);
        annView.getPaint().setFakeBoldText(true);
        annView.setLineSpacing(3f, 1.2f);
        scrollView.addView(annView);
        root.addView(scrollView);

        // 5. Тонкий разделитель над кнопками
        View divider2 = new View(this);
        divider2.setBackgroundColor(Color.BLACK);
        root.addView(divider2, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density)));

        // 6. Компактный блок кнопок действий
        LinearLayout buttonContainer = new LinearLayout(this);
        buttonContainer.setOrientation(LinearLayout.VERTICAL);
        buttonContainer.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        buttonContainer.setPadding(0, (int) (6 * density), 0, 0);

        int row1Height = (int) (36 * density);
        int row2Height = (int) (32 * density);

        // Строка 1: Кнопки чтения [ NeoReader ] [ AlReader ] [ Ридер Lite ] бок о бок
        LinearLayout readRow = new LinearLayout(this);
        readRow.setOrientation(LinearLayout.HORIZONTAL);
        readRow.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, row1Height));

        Button btnOnyx = new Button(this);
        btnOnyx.setText("NeoReader");
        btnOnyx.setTextSize(10.5f);
        btnOnyx.setTypeface(null, Typeface.BOLD);
        btnOnyx.setTextColor(Color.BLACK);
        btnOnyx.setBackgroundResource(R.drawable.btn_eink_primary);
        btnOnyx.setPadding(0, 0, 0, 0);
        btnOnyx.setSingleLine(true);
        LinearLayout.LayoutParams lpOnyx = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        lpOnyx.setMargins(0, 0, (int) (3 * density), 0);
        btnOnyx.setLayoutParams(lpOnyx);
        btnOnyx.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!checkOfflineSubscriptionGraceOrPrompt(book)) return;
                dialog.dismiss();
                ensureBookOnReadingShelf(book, new Runnable() {
                    @Override
                    public void run() {
                        openInExternalReaderWithMode(book, com.onyx.yandexbooks.core.storage.AppSettings.READER_MODE_NEOREADER);
                    }
                });
            }
        });
        readRow.addView(btnOnyx);

        Button btnAlReader = new Button(this);
        btnAlReader.setText("AlReader");
        btnAlReader.setTextSize(10.5f);
        btnAlReader.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnAlReader, false);
        btnAlReader.setPadding(0, 0, 0, 0);
        btnAlReader.setSingleLine(true);
        LinearLayout.LayoutParams lpAl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        lpAl.setMargins((int) (2 * density), 0, (int) (2 * density), 0);
        btnAlReader.setLayoutParams(lpAl);
        btnAlReader.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!checkOfflineSubscriptionGraceOrPrompt(book)) return;
                dialog.dismiss();
                ensureBookOnReadingShelf(book, new Runnable() {
                    @Override
                    public void run() {
                        openInExternalReaderWithMode(book, com.onyx.yandexbooks.core.storage.AppSettings.READER_MODE_ALREADER);
                    }
                });
            }
        });
        readRow.addView(btnAlReader);

        Button btnLite = new Button(this);
        btnLite.setText("Ридер Lite");
        btnLite.setTextSize(10.5f);
        btnLite.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnLite, false);
        btnLite.setPadding(0, 0, 0, 0);
        btnLite.setSingleLine(true);
        LinearLayout.LayoutParams lpLite = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        lpLite.setMargins((int) (3 * density), 0, 0, 0);
        btnLite.setLayoutParams(lpLite);
        btnLite.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!checkOfflineSubscriptionGraceOrPrompt(book)) return;
                dialog.dismiss();
                openBookInBuiltInLiteReader(book);
            }
        });
        readRow.addView(btnLite);
        buttonContainer.addView(readRow);

        // Определение актуальной полки книги
        Book dbBook = dbHelper.getBookByUuid(book.getUuid());
        final String[] curShelfRef = new String[]{
                (dbBook != null && dbBook.getShelfType() != null) ? dbBook.getShelfType() : book.getShelfType()
        };

        // Строка 2: Переключение разделов [ Читаю ] [ Хочу прочитать ] [ Законченные ]
        LinearLayout shelfRow = new LinearLayout(this);
        shelfRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lpShelfRow = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, row2Height);
        lpShelfRow.setMargins(0, (int) (4 * density), 0, 0);
        shelfRow.setLayoutParams(lpShelfRow);

        final Button btnShelfReading = new Button(this);
        btnShelfReading.setTextSize(10.5f);
        btnShelfReading.setTypeface(null, Typeface.BOLD);
        btnShelfReading.setPadding(0, 0, 0, 0);
        btnShelfReading.setSingleLine(true);
        btnShelfReading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lpSR = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.76f);
        lpSR.setMargins(0, 0, (int) (2 * density), 0);
        btnShelfReading.setLayoutParams(lpSR);

        final Button btnShelfToRead = new Button(this);
        btnShelfToRead.setTextSize(10.5f);
        btnShelfToRead.setTypeface(null, Typeface.BOLD);
        btnShelfToRead.setPadding(0, 0, 0, 0);
        btnShelfToRead.setSingleLine(true);
        btnShelfToRead.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lpST = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.34f);
        lpST.setMargins((int) (2 * density), 0, (int) (2 * density), 0);
        btnShelfToRead.setLayoutParams(lpST);

        final Button btnShelfDone = new Button(this);
        btnShelfDone.setTextSize(10.5f);
        btnShelfDone.setTypeface(null, Typeface.BOLD);
        btnShelfDone.setPadding(0, 0, 0, 0);
        btnShelfDone.setSingleLine(true);
        btnShelfDone.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lpSD = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.12f);
        lpSD.setMargins((int) (2 * density), 0, 0, 0);
        btnShelfDone.setLayoutParams(lpSD);

        updateShelfButtonStyles(btnShelfReading, btnShelfToRead, btnShelfDone, curShelfRef[0]);

        btnShelfReading.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if ("reading".equals(curShelfRef[0])) {
                    EinkNotice.show(MainActivity.this, "Полка", "Книга уже в разделе «Читаю».");
                    return;
                }
                btnShelfReading.setEnabled(false);
                moveBookToShelf(book, "reading", new Runnable() {
                    @Override
                    public void run() {
                        btnShelfReading.setEnabled(true);
                        curShelfRef[0] = "reading";
                        updateShelfButtonStyles(btnShelfReading, btnShelfToRead, btnShelfDone, "reading");
                        refreshProgressHeader.run();
                        EinkNotice.show(MainActivity.this, "Полка", "«" + book.getTitle() + "» перенесена в раздел «Читаю».");
                        adapter.notifyDataSetChanged();
                    }
                });
            }
        });

        btnShelfToRead.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if ("to_read".equals(curShelfRef[0])) {
                    EinkNotice.show(MainActivity.this, "Полка", "Книга уже в разделе «Хочу прочитать».");
                    return;
                }
                btnShelfToRead.setEnabled(false);
                moveBookToShelf(book, "to_read", new Runnable() {
                    @Override
                    public void run() {
                        btnShelfToRead.setEnabled(true);
                        curShelfRef[0] = "to_read";
                        updateShelfButtonStyles(btnShelfReading, btnShelfToRead, btnShelfDone, "to_read");
                        refreshProgressHeader.run();
                        EinkNotice.show(MainActivity.this, "Полка", "«" + book.getTitle() + "» перенесена в раздел «Хочу прочитать».");
                        adapter.notifyDataSetChanged();
                    }
                });
            }
        });

        btnShelfDone.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if ("done".equals(curShelfRef[0]) && book.getPercent() >= 99.5) {
                    EinkNotice.show(MainActivity.this, "Полка", "Книга уже в разделе «Законченные».");
                    return;
                }
                btnShelfDone.setEnabled(false);
                book.setPercent(100.0);
                ReadingProgress doneProg = new ReadingProgress(
                        book.getUuid(),
                        100.0,
                        Math.max(0, book.getCurrentChapterIndex()),
                        0,
                        0,
                        com.onyx.yandexbooks.core.network.ServerTimeClock.getInstance().calibratedNowMs()
                );
                if (book.getLibraryCardId() != null) doneProg.setLibraryCardId(book.getLibraryCardId());
                if (book.getDocumentUuid() != null) doneProg.setDocumentUuid(book.getDocumentUuid());
                dbHelper.saveProgress(doneProg);
                moveBookToShelf(book, "done", new Runnable() {
                    @Override
                    public void run() {
                        btnShelfDone.setEnabled(true);
                        curShelfRef[0] = "done";
                        updateShelfButtonStyles(btnShelfReading, btnShelfToRead, btnShelfDone, "done");
                        refreshProgressHeader.run();
                        EinkNotice.show(MainActivity.this, "Полка", "«" + book.getTitle() + "» отмечена на 100% и перенесена в «Законченные».");
                        adapter.notifyDataSetChanged();
                    }
                });
            }
        });

        shelfRow.addView(btnShelfReading);
        shelfRow.addView(btnShelfToRead);
        shelfRow.addView(btnShelfDone);
        buttonContainer.addView(shelfRow);

        // Строка 3: [ Скачать / Удалить ] и [ Сбросить ]
        LinearLayout actionRow1 = new LinearLayout(this);
        actionRow1.setOrientation(LinearLayout.HORIZONTAL);
        actionRow1.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lpActionRow1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, row2Height);
        lpActionRow1.setMargins(0, (int) (4 * density), 0, 0);
        actionRow1.setLayoutParams(lpActionRow1);

        final Button btnDownloadOrDelete = new Button(this);
        btnDownloadOrDelete.setTextSize(11);
        btnDownloadOrDelete.setTypeface(null, Typeface.BOLD);
        btnDownloadOrDelete.setTextColor(Color.BLACK);
        btnDownloadOrDelete.setBackgroundResource(R.drawable.btn_eink);
        btnDownloadOrDelete.setPadding(0, 0, 0, 0);
        btnDownloadOrDelete.setSingleLine(true);
        LinearLayout.LayoutParams lpDown = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        lpDown.setMargins(0, 0, (int) (2 * density), 0);
        btnDownloadOrDelete.setLayoutParams(lpDown);

        if (!isDownloaded) {
            btnDownloadOrDelete.setText("Скачать");
            btnDownloadOrDelete.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    btnDownloadOrDelete.setEnabled(false);
                    btnDownloadOrDelete.setText("Загрузка...");
                    dbHelper.setManuallyRemovedDownload(book.getUuid(), false);
                    ensureBookSavedForDownload(book, new Runnable() {
                        @Override
                        public void run() {
                            cacheManager.downloadBookAsync(book.getUuid(), book.getTitle(), new CacheManager.DownloadProgressCallback() {
                                @Override
                                public void onProgress(int downloadedCount, int totalCount) {}

                                @Override
                                public void onComplete() {
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (!isActivityAlive()) return;
                                            EinkNotice.show(MainActivity.this, "Память", "Книга «" + book.getTitle() + "» успешно сохранена в памяти устройства!");
                                            updateTabBadges();
                                            if ("my_books".equals(currentShelf)) updateMyBooksHubCounts();
                                            adapter.notifyDataSetChanged();
                                            if (dialog.isShowing()) dialog.dismiss();
                                        }
                                    });
                                }

                                @Override
                                public void onError(final String message) {
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (!isActivityAlive()) return;
                                            EinkNotice.show(MainActivity.this, "Ошибка скачивания", "Ошибка скачивания: " + message);
                                            if (dialog.isShowing()) {
                                                btnDownloadOrDelete.setEnabled(true);
                                                btnDownloadOrDelete.setText("Скачать");
                                            }
                                        }
                                    });
                                }
                            });
                        }
                    });
                }
            });
        } else {
            btnDownloadOrDelete.setText("Удалить");
            btnDownloadOrDelete.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    EinkNotice.showConfirm(
                            MainActivity.this,
                            "Удалить файл",
                            "Удалить загруженный файл «" + book.getTitle() + "» из памяти устройства?\n(Книга на полке и прогресс сохранятся)",
                            "Удалить",
                            new Runnable() {
                                @Override
                                public void run() {
                                    cacheManager.deleteBookCache(book.getUuid(), book.getTitle());
                                    dbHelper.setManuallyRemovedDownload(book.getUuid(), true);
                                    book.setDownloaded(false);
                                    boolean stillPresent = cacheManager.isBookDownloaded(book.getUuid());
                                    synchronized (currentBooksLock) {
                                        for (int i = currentBooks.size() - 1; i >= 0; i--) {
                                            Book cb = currentBooks.get(i);
                                            if (cb != null && book.getUuid().equals(cb.getUuid())) {
                                                if ("downloaded".equals(currentShelf) && !stillPresent) {
                                                    currentBooks.remove(i);
                                                } else {
                                                    cb.setDownloaded(false);
                                                }
                                            }
                                        }
                                    }
                                    adapter.notifyDataSetChanged();
                                    updateEmptyState();
                                    updateTabBadges();
                                    updateShelfFooter();
                                    if ("my_books".equals(currentShelf)) updateMyBooksHubCounts();
                                    if (stillPresent) {
                                        EinkNotice.show(MainActivity.this, "Память", "Не удалось полностью удалить файл книги «" + book.getTitle() + "». Проверьте права доступа к памяти.");
                                    } else {
                                        EinkNotice.show(MainActivity.this, "Память", "Файл книги «" + book.getTitle() + "» полностью удален из памяти устройства.");
                                    }
                                    if (dialog.isShowing()) dialog.dismiss();
                                    EpdController.requestFullRefresh(MainActivity.this, booksListView);
                                }
                            }
                    );
                }
            });
        }
        actionRow1.addView(btnDownloadOrDelete);

        Button btnResetProgress = new Button(this);
        btnResetProgress.setText("Сбросить");
        btnResetProgress.setTextSize(11);
        btnResetProgress.setTypeface(null, Typeface.BOLD);
        btnResetProgress.setTextColor(Color.BLACK);
        btnResetProgress.setBackgroundResource(R.drawable.btn_eink);
        btnResetProgress.setPadding(0, 0, 0, 0);
        btnResetProgress.setSingleLine(true);
        LinearLayout.LayoutParams lpReset = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        lpReset.setMargins((int) (2 * density), 0, 0, 0);
        btnResetProgress.setLayoutParams(lpReset);
        btnResetProgress.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                EinkNotice.showConfirm(
                        MainActivity.this,
                        "Сбросить чтение",
                        "Сбросить прогресс чтения книги «" + book.getTitle() + "» до 0% и перенести её в раздел «Хочу прочитать»?",
                        "Сбросить",
                        new Runnable() {
                            @Override
                            public void run() {
                                resetBookProgressAndMoveToPlans(book, new Runnable() {
                                    @Override
                                    public void run() {
                                        dialog.dismiss();
                                        EpdController.requestFullRefresh(MainActivity.this, booksListView);
                                    }
                                });
                            }
                        }
                );
            }
        });
        actionRow1.addView(btnResetProgress);

        if (!book.isUserBook()) {
            Button btnToShelf = new Button(this);
            btnToShelf.setText("На полку...");
            btnToShelf.setTextSize(10.5f);
            btnToShelf.setTypeface(null, Typeface.BOLD);
            btnToShelf.setTextColor(Color.BLACK);
            btnToShelf.setBackgroundResource(R.drawable.btn_eink);
            btnToShelf.setPadding(0, 0, 0, 0);
            btnToShelf.setSingleLine(true);
            LinearLayout.LayoutParams lpAddShelf = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
            lpAddShelf.setMargins((int) (2 * density), 0, 0, 0);
            btnToShelf.setLayoutParams(lpAddShelf);
            btnToShelf.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showAddToBookshelfDialog(book);
                }
            });
            actionRow1.addView(btnToShelf);
        }
        buttonContainer.addView(actionRow1);

        final ReadingProgress dbProg = dbHelper.getProgress(book.getUuid());
        final boolean isSynced = (dbProg == null || dbProg.isSyncedWithServer());
        if (!isSynced && dbProg != null) {
            Button btnSyncDirect = new Button(this);
            btnSyncDirect.setText("Синхронизировать прогресс с облаком");
            btnSyncDirect.setTextSize(11);
            btnSyncDirect.setTypeface(null, Typeface.BOLD);
            btnSyncDirect.setTextColor(Color.BLACK);
            btnSyncDirect.setBackgroundResource(R.drawable.btn_eink_primary);
            btnSyncDirect.setPadding(0, 0, 0, 0);
            btnSyncDirect.setSingleLine(true);
            LinearLayout.LayoutParams lpSync = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, row2Height);
            lpSync.setMargins(0, (int) (4 * density), 0, 0);
            btnSyncDirect.setLayoutParams(lpSync);
            final ReadingProgress finalProg = dbProg;
            btnSyncDirect.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    SyncOrchestrator.getInstance(MainActivity.this).saveAndSyncProgress(finalProg, true, new SyncOrchestrator.ConflictResolutionCallback() {
                        @Override
                        public void onProgressUpdated(ReadingProgress progress) {
                            runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    EinkNotice.show(MainActivity.this, "Синхронизация", "Прогресс книги «" + book.getTitle() + "» синхронизирован с облаком!");
                                    dialog.dismiss();
                                    if (!"catalog".equals(currentShelf) && !"search".equals(currentShelf)
                                            && !"custom_shelf".equals(currentShelf) && !"my_books".equals(currentShelf)) {
                                        refreshBooksFromLocalCache(currentShelf);
                                    }
                                }
                            });
                        }
                        @Override
                        public void onConflictDetected(ReadingProgress local, ReadingProgress remote) {}
                    });
                }
            });
            buttonContainer.addView(btnSyncDirect);
        }

        // Строка 4: [ Убрать ] и [ Закрыть ]
        LinearLayout actionRow2 = new LinearLayout(this);
        actionRow2.setOrientation(LinearLayout.HORIZONTAL);
        actionRow2.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lpActionRow2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, row2Height);
        lpActionRow2.setMargins(0, (int) (4 * density), 0, 0);
        actionRow2.setLayoutParams(lpActionRow2);

        Button btnRemoveShelf = new Button(this);
        btnRemoveShelf.setText("Убрать");
        btnRemoveShelf.setTextSize(11);
        btnRemoveShelf.setTypeface(null, Typeface.BOLD);
        btnRemoveShelf.setTextColor(Color.BLACK);
        btnRemoveShelf.setBackgroundResource(R.drawable.btn_eink);
        btnRemoveShelf.setPadding(0, 0, 0, 0);
        btnRemoveShelf.setSingleLine(true);
        LinearLayout.LayoutParams lpRemove = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        lpRemove.setMargins(0, 0, (int) (2 * density), 0);
        btnRemoveShelf.setLayoutParams(lpRemove);
        final boolean isEditableCustomShelf = "custom_shelf".equals(currentShelf)
                && activeCustomShelfEditable && activeCustomShelfUuid != null;
        btnRemoveShelf.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String confirmMsg = isEditableCustomShelf
                        ? ("Убрать книгу «" + book.getTitle() + "» с полки «" + activeCustomShelfTitle + "»?")
                        : ("Убрать книгу «" + book.getTitle() + "» из библиотеки и удалить с устройства?");
                EinkNotice.showConfirm(
                        MainActivity.this,
                        "Убрать с полки",
                        confirmMsg,
                        "Убрать",
                        new Runnable() {
                            @Override
                            public void run() {
                                if (isEditableCustomShelf) {
                                    apiClient.removeBookFromBookshelf(activeCustomShelfUuid, book.getUuid(), new YandexBooksApiClient.ApiCallback<Boolean>() {
                                        @Override
                                        public void onSuccess(Boolean res) {
                                            if (!isActivityAlive()) return;
                                            removeBookFromCurrentBooksByUuid(book.getUuid());
                                            adapter.notifyDataSetChanged();
                                            updateEmptyState();
                                            updateShelfFooter();
                                            EinkNotice.show(MainActivity.this, "Полка", "Книга убрана с полки «" + activeCustomShelfTitle + "».");
                                            if (dialog.isShowing()) dialog.dismiss();
                                            EpdController.requestFullRefresh(MainActivity.this, booksListView);
                                        }
                                        @Override
                                        public void onError(String err) {
                                            if (!isActivityAlive()) return;
                                            EinkNotice.show(MainActivity.this, "Полка", "Не удалось убрать с полки: " + err);
                                        }
                                    });
                                    return;
                                }
                                removeBookFromLibraryAndDevice(book, new Runnable() {
                                    @Override
                                    public void run() {
                                        if (dialog.isShowing()) dialog.dismiss();
                                        EpdController.requestFullRefresh(MainActivity.this, booksListView);
                                    }
                                });
                            }
                        }
                );
            }
        });
        actionRow2.addView(btnRemoveShelf);

        Button btnClose = new Button(this);
        btnClose.setText("Закрыть");
        btnClose.setTextSize(11);
        btnClose.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnClose, false);
        btnClose.setPadding(0, 0, 0, 0);
        btnClose.setSingleLine(true);
        LinearLayout.LayoutParams lpClose = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        lpClose.setMargins((int) (2 * density), 0, 0, 0);
        btnClose.setLayoutParams(lpClose);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        actionRow2.addView(btnClose);
        buttonContainer.addView(actionRow2);

        root.addView(buttonContainer);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final int targetW = (int) (screenWidth * 0.92);
        final int targetH = (int) (screenHeight * 0.85);

        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                        || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP
                        || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        boolean down = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_DOWN);
                        scrollView.pageScrollEink(down);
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
                    dialog.getWindow().setLayout(targetW, targetH);
                }
                EpdController.requestFullRefresh(MainActivity.this, root);
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialogs.remove(dialog);
                EpdController.requestFullRefresh(MainActivity.this, null);
            }
        });

        registerActiveDialog(dialog);
        dialog.show();

        // Гарантируем размер окна диалога 92% ширины и 85% высоты дисплея
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(targetW, targetH);
        }
    }

    private void startInteractiveSync(final String reason) {
        if (!isNetworkAvailable()) {
            EinkNotice.show(MainActivity.this, "Синхронизация",
                    "Нет подключения к интернету.\nВесь прогресс сохранён локально и автоматически отправится в облако при подключении к Wi-Fi.");
            return;
        }
        if (activeSyncDialog != null && activeSyncDialog.isShowing()) {
            return;
        }
        com.onyx.yandexbooks.core.ui.EinkNotice.dismissForActivity(MainActivity.this);
        final Dialog syncDialog = new Dialog(MainActivity.this);
        syncDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(syncDialog);
        final float density = getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = getResources().getDisplayMetrics();
        final int targetW = (int) (dm.widthPixels * 0.88);
        final boolean[] syncFinishedSuccess = new boolean[]{false};

        final LinearLayout root = new LinearLayout(MainActivity.this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (14 * density);
        root.setPadding(pad, pad, pad, pad);

        final TextView titleView = new TextView(MainActivity.this);
        titleView.setText("Синхронизация");
        titleView.setTextSize(15);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        titleView.setPadding(0, 0, 0, (int) (6 * density));
        root.addView(titleView);

        View div = new View(MainActivity.this);
        div.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density));
        dlp.setMargins(0, 0, 0, (int) (8 * density));
        root.addView(div, dlp);

        final TextView msgView = new TextView(MainActivity.this);
        msgView.setText("Запуск синхронизации с Яндекс Книгами...\n• Отправка локальных изменений в облако...");
        msgView.setTextSize(13f);
        msgView.setTextColor(Color.BLACK);
        msgView.setLineSpacing(0f, 1.25f);
        msgView.setMinLines(5);
        msgView.setPadding(0, 0, 0, (int) (12 * density));
        root.addView(msgView);

        final Button actionBtn = new Button(MainActivity.this);
        actionBtn.setText("Скрыть");
        actionBtn.setTextSize(13);
        actionBtn.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(actionBtn, false);
        actionBtn.setMinHeight((int) (38 * density));
        actionBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                syncDialog.dismiss();
            }
        });
        root.addView(actionBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        syncDialog.setContentView(root, new ViewGroup.LayoutParams(targetW, ViewGroup.LayoutParams.WRAP_CONTENT));
        syncDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialogs.remove(syncDialog);
                if (activeSyncDialog == syncDialog) {
                    activeSyncDialog = null;
                }
                if (isActivityAlive()) {
                    if (syncFinishedSuccess[0]) {
                        refreshAfterInteractiveSync();
                    }
                    mainUiHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (isActivityAlive()) {
                                EpdController.requestFullRefresh(MainActivity.this, null);
                            }
                        }
                    }, 60L);
                }
            }
        });
        activeSyncDialog = syncDialog;
        registerActiveDialog(syncDialog);
        syncDialog.show();
        if (syncDialog.getWindow() != null) {
            syncDialog.getWindow().setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        mainUiHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isActivityAlive() && syncDialog.isShowing()) {
                    EpdController.requestFullRefresh(MainActivity.this, root);
                }
            }
        }, 60L);

        final SyncOrchestrator orch = SyncOrchestrator.getInstance(MainActivity.this);
        orch.runWhenIdle(new Runnable() {
            @Override
            public void run() {
                orch.flushOfflineQueue(new SyncOrchestrator.SyncCompleteCallback() {
                    @Override
                    public void onSyncFinished(final int flushedPreCount) {
                        orch.runInteractiveManualSync(reason, new SyncOrchestrator.ManualSyncListener() {
                            @Override
                            public void onStageChanged(final String stageMessage) {
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (!isActivityAlive() || !syncDialog.isShowing()) return;
                                        msgView.setText("Выполняется синхронизация...\n• " + stageMessage);
                                        EpdController.invalidateViewTree(msgView);
                                    }
                                });
                            }

                            @Override
                            public void onCompleted(final SyncOrchestrator.SyncSummary summary) {
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (!isActivityAlive()) return;
                                        syncFinishedSuccess[0] = (summary != null && summary.success);
                                        if (!syncDialog.isShowing()) {
                                            refreshAfterInteractiveSync();
                                            return;
                                        }
                                        actionBtn.setText("ОК");
                                        if (summary != null && summary.success) {
                                            titleView.setText("Синхронизация завершена");
                                            int totalPushed = Math.max(0, flushedPreCount + summary.localPushedCount);
                                            StringBuilder sb = new StringBuilder();
                                            sb.append("Данные обновлены с сервера Яндекс Книг.\n\n");
                                            sb.append("• Всего книг в библиотеке: ").append(summary.totalLibraryBooks).append("\n");
                                            sb.append("• Читаю: ").append(summary.readingCount)
                                              .append(" · Хочу прочитать: ").append(summary.toReadCount)
                                              .append(" · Законченные: ").append(summary.doneCount).append("\n");
                                            sb.append("• Мои полки: ").append(summary.ownShelvesCount)
                                              .append(" · Серии: ").append(summary.followedSeriesCount)
                                              .append(" · Авторы: ").append(summary.followedAuthorsCount).append("\n");
                                            sb.append("• Обновлено карточек: ").append(summary.cardsApplied)
                                              .append(" · позиций чтения: ").append(summary.progressApplied);
                                            if (totalPushed > 0) {
                                                sb.append("\n• Отправлено в облако: ").append(totalPushed);
                                            }
                                            msgView.setText(sb.toString());
                                        } else {
                                            titleView.setText("Ошибка синхронизации");
                                            String err = (summary != null && !summary.errorMessage.isEmpty())
                                                    ? summary.errorMessage
                                                    : "Не удалось завершить обмен с сервером.";
                                            msgView.setText(err + "\n\nЛокальные книги и прогресс сохранены.");
                                        }
                                        root.requestLayout();
                                        if (syncDialog.getWindow() != null) {
                                            syncDialog.getWindow().setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
                                        }
                                        mainUiHandler.postDelayed(new Runnable() {
                                            @Override
                                            public void run() {
                                                if (!isActivityAlive()) return;
                                                refreshAfterInteractiveSync();
                                                if (syncDialog.isShowing()) {
                                                    EpdController.requestFullRefresh(MainActivity.this, null);
                                                    EpdController.requestFullRefresh(MainActivity.this, root);
                                                }
                                            }
                                        }, 90L);
                                    }
                                });
                            }
                        });
                    }
                });
            }
        });
    }

    private void refreshAfterInteractiveSync() {
        if (!isActivityAlive()) return;
        if (!"catalog".equals(currentShelf) && !"search".equals(currentShelf)) {
            refreshBooksFromLocalCache(currentShelf);
            if ("custom_shelf".equals(currentShelf) && currentBooks != null && !currentBooks.isEmpty()) {
                enrichBooksWithLocalState(currentBooks);
                if (adapter != null) {
                    adapter.notifyDataSetChanged();
                }
                updateShelfFooter();
            }
        }
        refreshMyBooksCloudCountsAsync();
        updateMyBooksHubCounts();
        updateTabBadges();
        updateShelfFooter();
    }

    private void setupMyBooksAndFilters() {
        if (filterAllBtn != null) {
            filterAllBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyAllShelfFilter("all");
                }
            });
        }
        if (filterToReadBtn != null) {
            filterToReadBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyAllShelfFilter("all_to_read");
                }
            });
        }
        if (filterReadingBtn != null) {
            filterReadingBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyAllShelfFilter("all_reading");
                }
            });
        }
        if (filterDoneBtn != null) {
            filterDoneBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyAllShelfFilter("all_done");
                }
            });
        }
        if (btnLibrarySort != null) {
            btnLibrarySort.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    toggleLibrarySort();
                }
            });
        }
        if (btnSubBack != null) {
            btnSubBack.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchTab("my_books");
                }
            });
        }
        if (btnSubAction != null) {
            btnSubAction.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if ("custom_shelf".equals(currentShelf) && "followed".equals(activeCustomShelfKind) && activeCustomShelfUuid != null) {
                        btnSubAction.setEnabled(false);
                        final String unfollowUuid = activeCustomShelfUuid;
                        final String unfollowTitle = activeCustomShelfTitle;
                        apiClient.setBookshelfFollowing(unfollowUuid, false, new YandexBooksApiClient.ApiCallback<Boolean>() {
                            @Override
                            public void onSuccess(Boolean res) {
                                if (!isActivityAlive()) return;
                                btnSubAction.setEnabled(true);
                                List<YandexBooksApiClient.BookshelfInfo> followed = dbHelper.getBookshelvesByKind("followed");
                                List<YandexBooksApiClient.BookshelfInfo> updated = new ArrayList<>();
                                for (YandexBooksApiClient.BookshelfInfo s : followed) {
                                    if (s != null && !unfollowUuid.equals(s.uuid)) updated.add(s);
                                }
                                dbHelper.saveBookshelvesByKind("followed", updated);
                                cachedFollowedShelvesCount = updated.size();
                                updateMyBooksHubCounts();
                                EinkNotice.show(MainActivity.this, "Полки", "Подписка на полку «" + unfollowTitle + "» отменена.");
                                switchTab("my_books");
                            }
                            @Override
                            public void onError(String err) {
                                if (!isActivityAlive()) return;
                                btnSubAction.setEnabled(true);
                                EinkNotice.show(MainActivity.this, "Полки", "Не удалось отписаться: " + err);
                            }
                        });
                    } else if ("to_read".equals(currentShelf) || "done".equals(currentShelf) || "downloaded".equals(currentShelf)) {
                        toggleLibrarySort();
                    }
                }
            });
        }
        if (myBooksBtnReading != null) {
            myBooksBtnReading.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchTab("reading");
                }
            });
        }
        if (myBooksBtnAll != null) {
            myBooksBtnAll.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    allShelfFilter = "all";
                    switchTab("all");
                }
            });
        }
        if (myBooksBtnNotReading != null) {
            myBooksBtnNotReading.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchTab("to_read");
                }
            });
        }
        if (myBooksBtnDone != null) {
            myBooksBtnDone.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchTab("done");
                }
            });
        }
        if (myBooksBtnDownloaded != null) {
            myBooksBtnDownloaded.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchTab("downloaded");
                }
            });
        }
        if (myBooksBtnSeries != null) {
            myBooksBtnSeries.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showSeriesHubDialog();
                }
            });
        }
        if (myBooksBtnOwnShelves != null) {
            myBooksBtnOwnShelves.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showBookshelvesDialog("own");
                }
            });
        }
        if (myBooksBtnFollowedShelves != null) {
            myBooksBtnFollowedShelves.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showBookshelvesDialog("followed");
                }
            });
        }
        if (myBooksBtnFollowedAuthors != null) {
            myBooksBtnFollowedAuthors.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showFollowedAuthorsDialog();
                }
            });
        }
        if (myBooksBtnUserFiles != null) {
            myBooksBtnUserFiles.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchTab("user_books");
                }
            });
        }
    }

    private void toggleLibrarySort() {
        if (appSettings == null) return;
        String cur = appSettings.getLibrarySort();
        String nextSort;
        if (AppSettings.LIBRARY_SORT_UPDATED_AT.equals(cur)) {
            nextSort = AppSettings.LIBRARY_SORT_ADDED_AT;
        } else if (AppSettings.LIBRARY_SORT_ADDED_AT.equals(cur)) {
            nextSort = AppSettings.LIBRARY_SORT_TITLE;
        } else {
            nextSort = AppSettings.LIBRARY_SORT_UPDATED_AT;
        }
        appSettings.setLibrarySort(nextSort);
        updateAllFilterButtons();
        updateTabAccessoryBars();
        if (!"catalog".equals(currentShelf) && !"search".equals(currentShelf)
                && !"my_books".equals(currentShelf) && !"custom_shelf".equals(currentShelf)) {
            setCurrentBooks(getBooksForCurrentView(getDbShelfKeyForCurrentView()));
            adapter.notifyDataSetChanged();
            updateEmptyState();
            updateShelfFooter();
        }
    }

    private void applyAllShelfFilter(String filterKey) {
        if ("user_books".equals(currentShelf)) {
            if ("all_to_read".equals(filterKey)) userBooksFilter = "user_books_to_read";
            else if ("all_reading".equals(filterKey)) userBooksFilter = "user_books_reading";
            else if ("all_done".equals(filterKey)) userBooksFilter = "user_books_done";
            else userBooksFilter = "user_books";
            updateAllFilterButtons();
            loadBooksSeqId.incrementAndGet();
            loadingTextView.setVisibility(View.GONE);
            setCurrentBooks(getBooksForCurrentView(userBooksFilter));
            adapter.notifyDataSetChanged();
            updateEmptyState();
            updateShelfFooter();
            postShelfFooterRefresh();
            return;
        }
        allShelfFilter = filterKey;
        updateAllFilterButtons();
        if (!"all".equals(currentShelf)) return;
        loadBooksSeqId.incrementAndGet();
        loadingTextView.setVisibility(View.GONE);
        setCurrentBooks(getBooksForCurrentView(allShelfFilter));
        adapter.notifyDataSetChanged();
        updateEmptyState();
        updateShelfFooter();
        postShelfFooterRefresh();
    }

    private void updateAllFilterButtons() {
        if (filterAllBtn == null || dbHelper == null) return;
        boolean isUserBooks = "user_books".equals(currentShelf);
        int allCnt = dbHelper.getBooksCountByShelf(isUserBooks ? "user_books" : "all");
        int toReadCnt = dbHelper.getBooksCountByShelf(isUserBooks ? "user_books_to_read" : "to_read");
        int readingCnt = dbHelper.getBooksCountByShelf(isUserBooks ? "user_books_reading" : "reading");
        int doneCnt = dbHelper.getBooksCountByShelf(isUserBooks ? "user_books_done" : "done");

        filterAllBtn.setText("Все (" + allCnt + ")");
        if (filterToReadBtn != null) filterToReadBtn.setText("Хочу (" + toReadCnt + ")");
        if (filterReadingBtn != null) filterReadingBtn.setText("Читаю (" + readingCnt + ")");
        if (filterDoneBtn != null) filterDoneBtn.setText("Законч. (" + doneCnt + ")");
        if (btnLibrarySort != null && appSettings != null) {
            btnLibrarySort.setText(getLibrarySortLabel());
        }

        if (isUserBooks) {
            styleShelfTab(filterAllBtn, "user_books".equals(userBooksFilter));
            styleShelfTab(filterToReadBtn, "user_books_to_read".equals(userBooksFilter));
            styleShelfTab(filterReadingBtn, "user_books_reading".equals(userBooksFilter));
            styleShelfTab(filterDoneBtn, "user_books_done".equals(userBooksFilter));
        } else {
            styleShelfTab(filterAllBtn, "all".equals(allShelfFilter));
            styleShelfTab(filterToReadBtn, "all_to_read".equals(allShelfFilter));
            styleShelfTab(filterReadingBtn, "all_reading".equals(allShelfFilter));
            styleShelfTab(filterDoneBtn, "all_done".equals(allShelfFilter));
        }
    }

    private void updateMyBooksHubCounts() {
        if (dbHelper == null) return;
        int readingCnt = dbHelper.getBooksCountByShelf("reading");
        int allCnt = dbHelper.getBooksCountByShelf("all");
        int notReadingCnt = dbHelper.getBooksCountByShelf("to_read");
        int doneCnt = dbHelper.getBooksCountByShelf("done");
        int downCnt = dbHelper.getBooksCountByShelf("downloaded");
        int seriesCnt = dbHelper.getBooksCountByShelf("series_count");
        int filesCnt = dbHelper.getBooksCountByShelf("user_books");
        cachedOwnShelvesCount = dbHelper.getBookshelvesByKind("own").size();
        cachedFollowedShelvesCount = dbHelper.getBookshelvesByKind("followed").size();
        cachedFollowedAuthorsCount = dbHelper.getBooksCountByShelf("followed_authors");

        if (myBooksBtnReading != null) myBooksBtnReading.setText("Ещё читаю (" + readingCnt + ")");
        if (myBooksBtnAll != null) myBooksBtnAll.setText("Все (" + allCnt + ")");
        if (myBooksBtnNotReading != null) myBooksBtnNotReading.setText("Хочу прочитать (" + notReadingCnt + ")");
        if (myBooksBtnDone != null) myBooksBtnDone.setText("Законченные (" + doneCnt + ")");
        if (myBooksBtnDownloaded != null) myBooksBtnDownloaded.setText("На устройстве (" + downCnt + ")");
        if (myBooksBtnSeries != null) myBooksBtnSeries.setText("Серии книг (" + seriesCnt + ")");
        if (myBooksBtnOwnShelves != null) myBooksBtnOwnShelves.setText("Мои полки (" + cachedOwnShelvesCount + ")");
        if (myBooksBtnFollowedShelves != null) myBooksBtnFollowedShelves.setText("Слежу за полками (" + cachedFollowedShelvesCount + ")");
        if (myBooksBtnFollowedAuthors != null) myBooksBtnFollowedAuthors.setText("Подписки на авторов (" + cachedFollowedAuthorsCount + ")");
        if (myBooksBtnUserFiles != null) myBooksBtnUserFiles.setText("Мои файлы — личные EPUB / FB2 (" + filesCnt + ")");
    }

    private void refreshMyBooksCloudCountsAsync() {
        if (apiClient == null || !isNetworkAvailable()) return;
        apiClient.getUserBookshelves(new YandexBooksApiClient.ApiCallback<List<YandexBooksApiClient.BookshelfInfo>>() {
            @Override
            public void onSuccess(List<YandexBooksApiClient.BookshelfInfo> shelves) {
                if (!isActivityAlive() || shelves == null) return;
                dbHelper.saveBookshelvesByKind("own", shelves);
                cachedOwnShelvesCount = shelves.size();
                updateMyBooksHubCounts();
            }
            @Override
            public void onError(String errorMessage) {}
        });
        apiClient.getFollowedBookshelves(new YandexBooksApiClient.ApiCallback<List<YandexBooksApiClient.BookshelfInfo>>() {
            @Override
            public void onSuccess(List<YandexBooksApiClient.BookshelfInfo> shelves) {
                if (!isActivityAlive() || shelves == null) return;
                dbHelper.saveBookshelvesByKind("followed", shelves);
                cachedFollowedShelvesCount = shelves.size();
                updateMyBooksHubCounts();
            }
            @Override
            public void onError(String errorMessage) {}
        });
        apiClient.getFollowedAuthors(new YandexBooksApiClient.ApiCallback<List<DatabaseHelper.AuthorInfo>>() {
            @Override
            public void onSuccess(List<DatabaseHelper.AuthorInfo> authors) {
                if (!isActivityAlive() || authors == null) return;
                dbHelper.replaceFollowedAuthors(authors);
                cachedFollowedAuthorsCount = authors.size();
                updateMyBooksHubCounts();
            }
            @Override
            public void onError(String errorMessage) {}
        });
        apiClient.getFollowedSeries(new YandexBooksApiClient.ApiCallback<List<YandexBooksApiClient.SeriesDetails>>() {
            @Override
            public void onSuccess(List<YandexBooksApiClient.SeriesDetails> seriesList) {
                if (!isActivityAlive() || seriesList == null) return;
                for (YandexBooksApiClient.SeriesDetails sd : seriesList) {
                    if (sd != null && sd.uuid != null) {
                        YandexBooksApiClient.SeriesDetails existing = dbHelper.getSeriesCache(sd.uuid);
                        if (existing != null && existing.parts != null && !existing.parts.isEmpty()) {
                            sd.parts = existing.parts;
                        }
                        sd.following = true;
                        dbHelper.saveSeriesCache(sd);
                    }
                }
                updateMyBooksHubCounts();
            }
            @Override
            public void onError(String errorMessage) {}
        });
    }

    private static String extractPrimaryAuthorUuid(String authorUuidsCsv) {
        if (authorUuidsCsv == null || authorUuidsCsv.trim().isEmpty()) return "";
        int comma = authorUuidsCsv.indexOf(',');
        String first = (comma >= 0 ? authorUuidsCsv.substring(0, comma) : authorUuidsCsv).trim();
        return "null".equalsIgnoreCase(first) ? "" : first;
    }

    private void showBookshelvesDialog(final String kind) {
        if (!isActivityAlive() || !canOpenDialogNow()) return;
        final boolean isOwn = "own".equals(kind);
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);
        final float density = getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = getResources().getDisplayMetrics();

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (12 * density);
        root.setPadding(pad, pad, pad, pad);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleView = new TextView(this);
        titleView.setText(isOwn ? "МОИ ПОЛКИ" : "СЛЕЖУ ЗА ПОЛКАМИ");
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        if (isOwn) {
            Button btnCreate = new Button(this);
            btnCreate.setText("+ Полка");
            btnCreate.setTextSize(11);
            btnCreate.setTypeface(null, Typeface.BOLD);
            btnCreate.setTextColor(Color.BLACK);
            btnCreate.setBackgroundResource(R.drawable.btn_eink_primary);
            btnCreate.setPadding((int) (8 * density), 0, (int) (8 * density), 0);
            btnCreate.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    promptCreateBookshelf(new Runnable() {
                        @Override
                        public void run() {
                            dialog.dismiss();
                            showBookshelvesDialog("own");
                        }
                    });
                }
            });
            LinearLayout.LayoutParams lpCr = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (int) (30 * density));
            lpCr.setMargins(0, 0, (int) (6 * density), 0);
            header.addView(btnCreate, lpCr);
        }

        Button btnClose = new Button(this);
        btnClose.setText("X");
        btnClose.setTextSize(12);
        btnClose.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnClose, false);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        header.addView(btnClose, new LinearLayout.LayoutParams((int) (32 * density), (int) (30 * density)));
        root.addView(header);

        View div = new View(this);
        div.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density));
        dlp.setMargins(0, (int) (6 * density), 0, (int) (6 * density));
        root.addView(div, dlp);

        final TextView statusTv = new TextView(this);
        statusTv.setTextSize(11.5f);
        statusTv.setTextColor(Color.BLACK);
        statusTv.setPadding(0, 0, 0, (int) (4 * density));
        root.addView(statusTv);

        final EinkScrollView scroll = new EinkScrollView(this);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        scroll.setLayoutParams(slp);
        final LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer);
        root.addView(scroll);

        final Runnable[] renderShelves = new Runnable[1];
        final List<YandexBooksApiClient.BookshelfInfo> shownList = new ArrayList<>();
        shownList.addAll(dbHelper.getBookshelvesByKind(kind));

        renderShelves[0] = new Runnable() {
            @Override
            public void run() {
                listContainer.removeAllViews();
                if (shownList.isEmpty()) {
                    TextView empty = new TextView(MainActivity.this);
                    empty.setText(isOwn
                            ? "У вас пока нет личных полок. Нажмите «+ Полка» для создания."
                            : "Вы пока не подписаны на полки других пользователей.");
                    empty.setTextSize(12.5f);
                    empty.setTextColor(Color.BLACK);
                    empty.setPadding(0, (int) (12 * density), 0, (int) (12 * density));
                    listContainer.addView(empty);
                    return;
                }
                for (final YandexBooksApiClient.BookshelfInfo shelf : shownList) {
                    LinearLayout row = new LinearLayout(MainActivity.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rlp.setMargins(0, 0, 0, (int) (6 * density));
                    row.setLayoutParams(rlp);

                    Button btnOpen = createMenuButton(
                            shelf.title + " (" + shelf.booksCount + ")"
                                    + (!isOwn && shelf.creatorName != null && !shelf.creatorName.isEmpty() ? " • " + shelf.creatorName : ""),
                            new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    dialog.dismiss();
                                    loadCustomBookshelfBooks(shelf.uuid, shelf.title, kind, isOwn);
                                }
                            }, density);
                    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, (int) (38 * density), 1.0f);
                    row.addView(btnOpen, blp);

                    if (isOwn) {
                        Button btnRename = new Button(MainActivity.this);
                        btnRename.setText("Переим.");
                        btnRename.setTextSize(10.0f);
                        btnRename.setTypeface(null, Typeface.BOLD);
                        btnRename.setTextColor(Color.BLACK);
                        btnRename.setBackgroundResource(R.drawable.btn_eink);
                        btnRename.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                promptRenameBookshelf(shelf, new Runnable() {
                                    @Override
                                    public void run() {
                                        dbHelper.saveBookshelvesByKind("own", shownList);
                                        renderShelves[0].run();
                                    }
                                });
                            }
                        });
                        LinearLayout.LayoutParams rnBtnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (int) (38 * density));
                        rnBtnLp.setMargins((int) (4 * density), 0, 0, 0);
                        row.addView(btnRename, rnBtnLp);

                        Button btnDel = new Button(MainActivity.this);
                        btnDel.setText("Удал.");
                        btnDel.setTextSize(10.0f);
                        btnDel.setTypeface(null, Typeface.BOLD);
                        btnDel.setTextColor(Color.BLACK);
                        btnDel.setBackgroundResource(R.drawable.btn_eink);
                        btnDel.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                EinkNotice.showConfirm(MainActivity.this, "Удалить полку",
                                        "Удалить полку «" + shelf.title + "»?", "Удалить", new Runnable() {
                                            @Override
                                            public void run() {
                                                apiClient.deleteBookshelf(shelf.uuid, new YandexBooksApiClient.ApiCallback<Boolean>() {
                                                    @Override
                                                    public void onSuccess(Boolean res) {
                                                        if (!isActivityAlive()) return;
                                                        shownList.remove(shelf);
                                                        dbHelper.saveBookshelvesByKind("own", shownList);
                                                        cachedOwnShelvesCount = shownList.size();
                                                        updateMyBooksHubCounts();
                                                        if (dialog.isShowing()) renderShelves[0].run();
                                                    }
                                                    @Override
                                                    public void onError(String err) {
                                                        if (!isActivityAlive()) return;
                                                        EinkNotice.show(MainActivity.this, "Ошибка", "Не удалось удалить полку: " + err);
                                                    }
                                                });
                                            }
                                        });
                            }
                        });
                        LinearLayout.LayoutParams dlBtnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (int) (38 * density));
                        dlBtnLp.setMargins((int) (4 * density), 0, 0, 0);
                        row.addView(btnDel, dlBtnLp);
                    }
                    listContainer.addView(row);
                }
            }
        };
        renderShelves[0].run();

        if (isNetworkAvailable()) {
            statusTv.setText("Обновление списка с сервера...");
            YandexBooksApiClient.ApiCallback<List<YandexBooksApiClient.BookshelfInfo>> cb =
                    new YandexBooksApiClient.ApiCallback<List<YandexBooksApiClient.BookshelfInfo>>() {
                        @Override
                        public void onSuccess(List<YandexBooksApiClient.BookshelfInfo> result) {
                            if (!isActivityAlive() || !dialog.isShowing()) return;
                            statusTv.setText("Найдено полок: " + (result != null ? result.size() : 0));
                            shownList.clear();
                            if (result != null) shownList.addAll(result);
                            dbHelper.saveBookshelvesByKind(kind, shownList);
                            if (isOwn) cachedOwnShelvesCount = shownList.size();
                            else cachedFollowedShelvesCount = shownList.size();
                            updateMyBooksHubCounts();
                            renderShelves[0].run();
                        }
                        @Override
                        public void onError(String errorMessage) {
                            if (!isActivityAlive() || !dialog.isShowing()) return;
                            statusTv.setText(shownList.isEmpty() ? ("Ошибка: " + errorMessage) : "Показан локальный кэш");
                        }
                    };
            if (isOwn) apiClient.getUserBookshelves(cb);
            else apiClient.getFollowedBookshelves(cb);
        } else {
            statusTv.setText("Офлайн-режим (кэш устройства)");
        }

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout((int) (dm.widthPixels * 0.92), (int) (dm.heightPixels * 0.80));
        }
    }

    private void promptCreateBookshelf(final Runnable onCreated) {
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(d);
        float density = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (14 * density);
        root.setPadding(pad, pad, pad, pad);

        TextView tv = new TextView(this);
        tv.setText("Новая полка");
        tv.setTextSize(14);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(Color.BLACK);
        root.addView(tv);

        final EditText input = new EditText(this);
        input.setHint("Название полки...");
        input.setTextSize(13);
        input.setTextColor(Color.BLACK);
        input.setSingleLine(true);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.setMargins(0, (int) (8 * density), 0, (int) (10 * density));
        root.addView(input, ilp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button btnOk = createMenuButton("Создать", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final String name = input.getText().toString().trim();
                if (name.isEmpty()) {
                    EinkNotice.show(MainActivity.this, "Полка", "Введите название полки.");
                    return;
                }
                d.dismiss();
                apiClient.createBookshelf(name, new YandexBooksApiClient.ApiCallback<YandexBooksApiClient.BookshelfInfo>() {
                    @Override
                    public void onSuccess(YandexBooksApiClient.BookshelfInfo info) {
                        if (!isActivityAlive()) return;
                        if (onCreated != null) onCreated.run();
                    }
                    @Override
                    public void onError(String err) {
                        if (!isActivityAlive()) return;
                        EinkNotice.show(MainActivity.this, "Ошибка", "Не удалось создать полку: " + err);
                    }
                });
            }
        }, density);
        btnOk.setBackgroundResource(R.drawable.btn_eink_primary);
        Button btnCancel = createMenuButton("Отмена", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        }, density);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, (int) (36 * density), 1.0f);
        blp.setMargins(0, 0, (int) (4 * density), 0);
        row.addView(btnOk, blp);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, (int) (36 * density), 1.0f);
        clp.setMargins((int) (4 * density), 0, 0, 0);
        row.addView(btnCancel, clp);
        root.addView(row);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        d.setContentView(root);
        registerActiveDialog(d);
        d.show();
        if (d.getWindow() != null) {
            d.getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.86), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void promptRenameBookshelf(final YandexBooksApiClient.BookshelfInfo shelf, final Runnable onRenamed) {
        if (shelf == null || shelf.uuid == null) return;
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(d);
        float density = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (14 * density);
        root.setPadding(pad, pad, pad, pad);

        TextView tv = new TextView(this);
        tv.setText("Переименовать полку");
        tv.setTextSize(14);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(Color.BLACK);
        root.addView(tv);

        final EditText input = new EditText(this);
        input.setText(shelf.title != null ? shelf.title : "");
        input.setTextSize(13);
        input.setTextColor(Color.BLACK);
        input.setSingleLine(true);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.setMargins(0, (int) (8 * density), 0, (int) (10 * density));
        root.addView(input, ilp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button btnOk = createMenuButton("Сохранить", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final String name = input.getText().toString().trim();
                if (name.isEmpty()) {
                    EinkNotice.show(MainActivity.this, "Полка", "Введите название полки.");
                    return;
                }
                d.dismiss();
                apiClient.renameBookshelf(shelf.uuid, name, new YandexBooksApiClient.ApiCallback<Boolean>() {
                    @Override
                    public void onSuccess(Boolean ok) {
                        if (!isActivityAlive()) return;
                        shelf.title = name;
                        if (onRenamed != null) onRenamed.run();
                    }
                    @Override
                    public void onError(String err) {
                        if (!isActivityAlive()) return;
                        EinkNotice.show(MainActivity.this, "Ошибка", "Не удалось переименовать полку: " + err);
                    }
                });
            }
        }, density);
        btnOk.setBackgroundResource(R.drawable.btn_eink_primary);
        Button btnCancel = createMenuButton("Отмена", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        }, density);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, (int) (36 * density), 1.0f);
        blp.setMargins(0, 0, (int) (4 * density), 0);
        row.addView(btnOk, blp);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, (int) (36 * density), 1.0f);
        clp.setMargins((int) (4 * density), 0, 0, 0);
        row.addView(btnCancel, clp);
        root.addView(row);

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        d.setContentView(root);
        registerActiveDialog(d);
        d.show();
        if (d.getWindow() != null) {
            d.getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.86), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void showFollowedAuthorsDialog() {
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);
        final float density = getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = getResources().getDisplayMetrics();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (12 * density);
        root.setPadding(pad, pad, pad, pad);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleView = new TextView(this);
        titleView.setText("ПОДПИСКИ НА АВТОРОВ");
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        Button btnClose = new Button(this);
        btnClose.setText("X");
        btnClose.setTextSize(12);
        btnClose.setTypeface(null, Typeface.BOLD);
        btnClose.setTextColor(Color.BLACK);
        btnClose.setBackgroundResource(R.drawable.btn_eink);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { dialog.dismiss(); }
        });
        header.addView(btnClose, new LinearLayout.LayoutParams((int) (32 * density), (int) (30 * density)));
        root.addView(header);

        View div = new View(this);
        div.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density));
        dlp.setMargins(0, (int) (6 * density), 0, (int) (6 * density));
        root.addView(div, dlp);

        final TextView statusTv = new TextView(this);
        statusTv.setTextSize(11.5f);
        statusTv.setTextColor(Color.BLACK);
        statusTv.setPadding(0, 0, 0, (int) (4 * density));
        root.addView(statusTv);

        final EinkScrollView scroll = new EinkScrollView(this);
        final LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        final LinearLayout navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (36 * density));
        navLp.setMargins(0, (int) (6 * density), 0, 0);
        navBar.setLayoutParams(navLp);
        final Button btnAuthorsPrev = new Button(this);
        btnAuthorsPrev.setText("< Стр");
        btnAuthorsPrev.setTextSize(11.5f);
        btnAuthorsPrev.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnAuthorsPrev, false);
        final TextView tvAuthorsPage = new TextView(this);
        tvAuthorsPage.setGravity(Gravity.CENTER);
        tvAuthorsPage.setTextSize(12f);
        tvAuthorsPage.setTypeface(null, Typeface.BOLD);
        tvAuthorsPage.setTextColor(Color.BLACK);
        final Button btnAuthorsNext = new Button(this);
        btnAuthorsNext.setText("Стр >");
        btnAuthorsNext.setTextSize(11.5f);
        btnAuthorsNext.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnAuthorsNext, false);
        navBar.addView(btnAuthorsPrev, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));
        navBar.addView(tvAuthorsPage, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.9f));
        navBar.addView(btnAuthorsNext, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));
        root.addView(navBar);

        final int authorsPerPage = Math.max(5, Math.min(12, (int) ((dm.heightPixels * 0.56f) / (48f * density))));
        final int[] authorsPage = new int[]{0};

        final List<DatabaseHelper.AuthorInfo> shown = new ArrayList<>(dbHelper.getFollowedAuthors());
        final Runnable renderAuthors = new Runnable() {
            @Override
            public void run() {
                listContainer.removeAllViews();
                if (shown.isEmpty()) {
                    navBar.setVisibility(View.GONE);
                    TextView empty = new TextView(MainActivity.this);
                    empty.setText("Вы пока не подписаны ни на одного автора.\nОткройте «О книге» у любой книги и нажмите на автора, чтобы подписаться.");
                    empty.setTextSize(12.5f);
                    empty.setTextColor(Color.BLACK);
                    empty.setPadding(0, (int) (10 * density), 0, (int) (10 * density));
                    listContainer.addView(empty);
                    return;
                }
                int totalPages = Math.max(1, (shown.size() + authorsPerPage - 1) / authorsPerPage);
                if (authorsPage[0] >= totalPages) authorsPage[0] = totalPages - 1;
                if (authorsPage[0] < 0) authorsPage[0] = 0;
                int from = authorsPage[0] * authorsPerPage;
                int to = Math.min(shown.size(), from + authorsPerPage);
                statusTv.setText("Авторов: " + shown.size());
                for (int i = from; i < to; i++) {
                    final DatabaseHelper.AuthorInfo ai = shown.get(i);
                    String label = ai.name + (ai.worksCount > 0 ? (" (" + ai.worksCount + " произв.)") : "");
                    Button rowBtn = createMenuButton(label, new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            dialog.dismiss();
                            showAuthorBooksDialog(ai.uuid, ai.name);
                        }
                    }, density);
                    listContainer.addView(rowBtn);
                }
                navBar.setVisibility(totalPages > 1 ? View.VISIBLE : View.GONE);
                tvAuthorsPage.setText((authorsPage[0] + 1) + " / " + totalPages);
                btnAuthorsPrev.setEnabled(authorsPage[0] > 0);
                btnAuthorsNext.setEnabled(authorsPage[0] < totalPages - 1);
                scroll.scrollTo(0, 0);
            }
        };
        btnAuthorsPrev.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (authorsPage[0] > 0) {
                    authorsPage[0]--;
                    renderAuthors.run();
                    EpdController.requestFullRefresh(MainActivity.this, root);
                }
            }
        });
        btnAuthorsNext.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int totalPages = Math.max(1, (shown.size() + authorsPerPage - 1) / authorsPerPage);
                if (authorsPage[0] < totalPages - 1) {
                    authorsPage[0]++;
                    renderAuthors.run();
                    EpdController.requestFullRefresh(MainActivity.this, root);
                }
            }
        });
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (HardwareKeyHandler.isPageKey(keyCode, event)) {
                    if (event != null && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        boolean rawDown = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == 93 || keyCode == 167 || keyCode == 261);
                        boolean inv = OrientationHelper.shouldInvertSideButtons(
                                appSettings != null ? appSettings.getSideButtonsMode() : AppSettings.SIDE_BUTTONS_STANDARD,
                                OrientationHelper.getDisplayRotation(MainActivity.this));
                        boolean down = inv ? !rawDown : rawDown;
                        if (down && btnAuthorsNext.isEnabled()) btnAuthorsNext.performClick();
                        else if (!down && btnAuthorsPrev.isEnabled()) btnAuthorsPrev.performClick();
                    }
                    return true;
                }
                return false;
            }
        });
        renderAuthors.run();

        if (isNetworkAvailable()) {
            statusTv.setText("Синхронизация подписок...");
            apiClient.getFollowedAuthors(new YandexBooksApiClient.ApiCallback<List<DatabaseHelper.AuthorInfo>>() {
                @Override
                public void onSuccess(List<DatabaseHelper.AuthorInfo> list) {
                    if (!isActivityAlive() || !dialog.isShowing() || list == null) return;
                    dbHelper.replaceFollowedAuthors(list);
                    cachedFollowedAuthorsCount = list.size();
                    updateMyBooksHubCounts();
                    shown.clear();
                    shown.addAll(list);
                    renderAuthors.run();
                }
                @Override
                public void onError(String err) {
                    if (!isActivityAlive() || !dialog.isShowing()) return;
                    if (shown.isEmpty()) statusTv.setText("Ошибка загрузки: " + err);
                    else statusTv.setText("Локальный кэш (" + shown.size() + ")");
                }
            });
        } else {
            statusTv.setText("Офлайн-режим (кэш устройства)");
        }

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout((int) (dm.widthPixels * 0.92), (int) (dm.heightPixels * 0.82));
        }
    }

    private void showAddToBookshelfDialog(final Book book) {
        if (book == null || book.getUuid() == null || !isNetworkAvailable()) {
            EinkNotice.show(this, "Полки", "Для добавления книги на личную полку требуется подключение к интернету.");
            return;
        }
        final Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(d);
        float density = getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = getResources().getDisplayMetrics();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (12 * density);
        root.setPadding(pad, pad, pad, pad);

        TextView tv = new TextView(this);
        tv.setText("Добавить на полку: «" + book.getTitle() + "»");
        tv.setTextSize(13.5f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(Color.BLACK);
        root.addView(tv);

        final TextView statusTv = new TextView(this);
        statusTv.setText("Загрузка списка полок...");
        statusTv.setTextSize(11.5f);
        statusTv.setTextColor(Color.BLACK);
        statusTv.setPadding(0, (int) (4 * density), 0, (int) (6 * density));
        root.addView(statusTv);

        final LinearLayout listLayout = new LinearLayout(this);
        listLayout.setOrientation(LinearLayout.VERTICAL);
        EinkScrollView scroll = new EinkScrollView(this);
        scroll.addView(listLayout);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        Button btnNew = createMenuButton("+ Создать новую полку и добавить", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
                promptCreateBookshelf(new Runnable() {
                    @Override
                    public void run() {
                        showAddToBookshelfDialog(book);
                    }
                });
            }
        }, density);
        btnNew.setBackgroundResource(R.drawable.btn_eink_primary);
        root.addView(btnNew);

        Button btnClose = createMenuButton("Закрыть", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        }, density);
        root.addView(btnClose);

        apiClient.getUserBookshelves(new YandexBooksApiClient.ApiCallback<List<YandexBooksApiClient.BookshelfInfo>>() {
            @Override
            public void onSuccess(List<YandexBooksApiClient.BookshelfInfo> shelves) {
                if (!isActivityAlive() || !d.isShowing()) return;
                dbHelper.saveBookshelvesByKind("own", shelves);
                listLayout.removeAllViews();
                if (shelves == null || shelves.isEmpty()) {
                    statusTv.setText("Личных полок пока нет. Создайте первую полку ниже.");
                    return;
                }
                statusTv.setText("Выберите полку:");
                for (final YandexBooksApiClient.BookshelfInfo s : shelves) {
                    Button b = createMenuButton(s.title + " (" + s.booksCount + ")", new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            d.dismiss();
                            apiClient.addBookToBookshelf(s.uuid, book.getUuid(), new YandexBooksApiClient.ApiCallback<Boolean>() {
                                @Override
                                public void onSuccess(Boolean ok) {
                                    if (!isActivityAlive()) return;
                                    EinkNotice.show(MainActivity.this, "Полки", "Книга добавлена на полку «" + s.title + "».");
                                }
                                @Override
                                public void onError(String err) {
                                    if (!isActivityAlive()) return;
                                    EinkNotice.show(MainActivity.this, "Полки", "Не удалось добавить: " + err);
                                }
                            });
                        }
                    }, density);
                    listLayout.addView(b);
                }
            }
            @Override
            public void onError(String err) {
                if (!isActivityAlive() || !d.isShowing()) return;
                statusTv.setText("Ошибка загрузки полок: " + err);
            }
        });

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        d.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        registerActiveDialog(d);
        d.show();
        if (d.getWindow() != null) {
            d.getWindow().setLayout((int) (dm.widthPixels * 0.90), (int) (dm.heightPixels * 0.72));
        }
    }

    private void loadCustomBookshelfBooks(final String shelfUuid, final String shelfTitle,
                                        final String kind, final boolean editable) {
        final long reqSeq = loadBooksSeqId.incrementAndGet();
        activeCustomShelfUuid = shelfUuid;
        activeCustomShelfTitle = shelfTitle != null ? shelfTitle : "Полка";
        activeCustomShelfKind = kind != null ? kind : "own";
        activeCustomShelfEditable = editable;
        currentShelf = "custom_shelf";
        updateTabStyles();
        updateTabAccessoryBars();
        clearCurrentBooks();
        adapter.notifyDataSetChanged();
        loadingTextView.setText("Загрузка полки «" + activeCustomShelfTitle + "»...");
        loadingTextView.setVisibility(View.VISIBLE);
        updateEmptyState();

        apiClient.getBookshelfBooks(shelfUuid, new YandexBooksApiClient.ApiCallback<List<Book>>() {
            @Override
            public void onSuccess(List<Book> books) {
                if (!isActivityAlive() || reqSeq != loadBooksSeqId.get() || !"custom_shelf".equals(currentShelf)) {
                    return;
                }
                loadingTextView.setVisibility(View.GONE);
                if (books != null) {
                    enrichBooksWithLocalState(books);
                    setCurrentBooks(books);
                } else {
                    setCurrentBooks(new ArrayList<Book>());
                }
                adapter.notifyDataSetChanged();
                updateEmptyState();
                updateShelfFooter();
                postShelfFooterRefresh();
                EpdController.requestFullRefresh(MainActivity.this, booksListView);
            }
            @Override
            public void onError(String errorMessage) {
                if (!isActivityAlive() || reqSeq != loadBooksSeqId.get() || !"custom_shelf".equals(currentShelf)) {
                    return;
                }
                loadingTextView.setVisibility(View.GONE);
                updateEmptyState();
                updateShelfFooter();
                EinkNotice.show(MainActivity.this, "Полка", "Не удалось загрузить книги полки: " + errorMessage);
            }
        });
    }

    private void showSeriesHubDialog() {
        if (!isActivityAlive() || !canOpenDialogNow()) return;
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);
        final float density = getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = getResources().getDisplayMetrics();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (12 * density);
        root.setPadding(pad, pad, pad, pad);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleView = new TextView(this);
        titleView.setText("СЕРИИ КНИГ");
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        Button btnClose = new Button(this);
        btnClose.setText("X");
        btnClose.setTextSize(12);
        btnClose.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnClose, false);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        header.addView(btnClose, new LinearLayout.LayoutParams((int) (32 * density), (int) (30 * density)));
        root.addView(header);

        View div = new View(this);
        div.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density));
        dlp.setMargins(0, (int) (6 * density), 0, (int) (6 * density));
        root.addView(div, dlp);

        final TextView statusTv = new TextView(this);
        statusTv.setTextSize(11.5f);
        statusTv.setTextColor(Color.BLACK);
        statusTv.setPadding(0, 0, 0, (int) (4 * density));
        root.addView(statusTv);

        final EinkScrollView scroll = new EinkScrollView(this);
        final LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        final LinearLayout navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (36 * density));
        navLp.setMargins(0, (int) (6 * density), 0, 0);
        navBar.setLayoutParams(navLp);
        final Button btnSeriesPrev = new Button(this);
        btnSeriesPrev.setText("< Стр");
        btnSeriesPrev.setTextSize(11.5f);
        btnSeriesPrev.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnSeriesPrev, false);
        final TextView tvSeriesPage = new TextView(this);
        tvSeriesPage.setGravity(Gravity.CENTER);
        tvSeriesPage.setTextSize(12f);
        tvSeriesPage.setTypeface(null, Typeface.BOLD);
        tvSeriesPage.setTextColor(Color.BLACK);
        final Button btnSeriesNext = new Button(this);
        btnSeriesNext.setText("Стр >");
        btnSeriesNext.setTextSize(11.5f);
        btnSeriesNext.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnSeriesNext, false);
        navBar.addView(btnSeriesPrev, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));
        navBar.addView(tvSeriesPage, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.9f));
        navBar.addView(btnSeriesNext, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));
        root.addView(navBar);

        final int seriesPerPage = Math.max(5, Math.min(12, (int) ((dm.heightPixels * 0.56f) / (48f * density))));
        final int[] seriesPage = new int[]{0};

        final java.util.LinkedHashMap<String, YandexBooksApiClient.SeriesDetails> seriesMap = new java.util.LinkedHashMap<>();
        for (YandexBooksApiClient.SeriesDetails sd : dbHelper.getLibrarySeriesSummaries()) {
            if (sd != null && sd.uuid != null) seriesMap.put(sd.uuid, sd);
        }

        final Runnable renderSeries = new Runnable() {
            @Override
            public void run() {
                listContainer.removeAllViews();
                if (seriesMap.isEmpty()) {
                    navBar.setVisibility(View.GONE);
                    TextView empty = new TextView(MainActivity.this);
                    empty.setText("Серий пока не найдено.\nОткройте «О книге» у любой книги серии или найдите серию через вкладку «Поиск» — она сразу появится здесь целиком по порядку.");
                    empty.setTextSize(12.5f);
                    empty.setTextColor(Color.BLACK);
                    empty.setPadding(0, (int) (10 * density), 0, (int) (10 * density));
                    listContainer.addView(empty);
                    return;
                }
                List<YandexBooksApiClient.SeriesDetails> items = new ArrayList<>(seriesMap.values());
                int totalPages = Math.max(1, (items.size() + seriesPerPage - 1) / seriesPerPage);
                if (seriesPage[0] >= totalPages) seriesPage[0] = totalPages - 1;
                if (seriesPage[0] < 0) seriesPage[0] = 0;
                int from = seriesPage[0] * seriesPerPage;
                int to = Math.min(items.size(), from + seriesPerPage);
                statusTv.setText("Доступно серий: " + items.size() + " (нажмите, чтобы открыть все тома по порядку)");
                for (int i = from; i < to; i++) {
                    final YandexBooksApiClient.SeriesDetails sd = items.get(i);
                    String label = sd.title + (sd.partsCount > 0 ? (" (" + sd.partsCount + " кн.)") : "")
                            + (sd.authors != null && !sd.authors.isEmpty() ? (" — " + sd.authors) : "");
                    Button btn = createMenuButton(label, new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            dialog.dismiss();
                            showSeriesDetailDialog(sd.uuid, sd.title, sd.authors);
                        }
                    }, density);
                    listContainer.addView(btn);
                }
                navBar.setVisibility(totalPages > 1 ? View.VISIBLE : View.GONE);
                tvSeriesPage.setText((seriesPage[0] + 1) + " / " + totalPages);
                btnSeriesPrev.setEnabled(seriesPage[0] > 0);
                btnSeriesNext.setEnabled(seriesPage[0] < totalPages - 1);
                scroll.scrollTo(0, 0);
            }
        };
        btnSeriesPrev.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (seriesPage[0] > 0) {
                    seriesPage[0]--;
                    renderSeries.run();
                    EpdController.requestFullRefresh(MainActivity.this, root);
                }
            }
        });
        btnSeriesNext.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int totalPages = Math.max(1, (seriesMap.size() + seriesPerPage - 1) / seriesPerPage);
                if (seriesPage[0] < totalPages - 1) {
                    seriesPage[0]++;
                    renderSeries.run();
                    EpdController.requestFullRefresh(MainActivity.this, root);
                }
            }
        });
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (HardwareKeyHandler.isPageKey(keyCode, event)) {
                    if (event != null && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        boolean rawDown = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == 93 || keyCode == 167 || keyCode == 261);
                        boolean inv = OrientationHelper.shouldInvertSideButtons(
                                appSettings != null ? appSettings.getSideButtonsMode() : AppSettings.SIDE_BUTTONS_STANDARD,
                                OrientationHelper.getDisplayRotation(MainActivity.this));
                        boolean down = inv ? !rawDown : rawDown;
                        if (down && btnSeriesNext.isEnabled()) btnSeriesNext.performClick();
                        else if (!down && btnSeriesPrev.isEnabled()) btnSeriesPrev.performClick();
                    }
                    return true;
                }
                return false;
            }
        });
        renderSeries.run();

        if (isNetworkAvailable()) {
            apiClient.getFollowedSeries(new YandexBooksApiClient.ApiCallback<List<YandexBooksApiClient.SeriesDetails>>() {
                @Override
                public void onSuccess(List<YandexBooksApiClient.SeriesDetails> followed) {
                    if (!isActivityAlive() || !dialog.isShowing() || followed == null) return;
                    for (YandexBooksApiClient.SeriesDetails sd : followed) {
                        if (sd != null && sd.uuid != null && !seriesMap.containsKey(sd.uuid)) {
                            seriesMap.put(sd.uuid, sd);
                        }
                    }
                    renderSeries.run();
                }
                @Override
                public void onError(String err) {}
            });
        }

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout((int) (dm.widthPixels * 0.92), (int) (dm.heightPixels * 0.82));
        }
    }

    private void showSeriesDetailDialog(final String seriesUuid, final String fallbackTitle, final String fallbackAuthor) {
        if (seriesUuid == null || seriesUuid.trim().isEmpty()) {
            EinkNotice.show(this, "Серия", "Идентификатор серии не найден.");
            return;
        }
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);
        final float density = getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = getResources().getDisplayMetrics();

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (12 * density);
        root.setPadding(pad, pad, pad, pad);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        final TextView titleView = new TextView(this);
        titleView.setText("Серия: " + (fallbackTitle != null && !fallbackTitle.isEmpty() ? fallbackTitle : "Загрузка..."));
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        Button btnClose = new Button(this);
        btnClose.setText("X");
        btnClose.setTextSize(12);
        btnClose.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnClose, false);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        header.addView(btnClose, new LinearLayout.LayoutParams((int) (32 * density), (int) (30 * density)));
        root.addView(header);

        final TextView subTv = new TextView(this);
        subTv.setText(fallbackAuthor != null && !fallbackAuthor.isEmpty() ? ("Автор: " + fallbackAuthor) : "Загрузка томов серии...");
        subTv.setTextSize(12);
        subTv.setTypeface(null, Typeface.BOLD);
        subTv.setTextColor(Color.BLACK);
        subTv.setMaxLines(2);
        subTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        subTv.setPadding(0, (int) (4 * density), 0, (int) (4 * density));
        root.addView(subTv);

        LinearLayout actionsBar = new LinearLayout(this);
        actionsBar.setOrientation(LinearLayout.HORIZONTAL);
        final Button btnFollowSeries = new Button(this);
        btnFollowSeries.setText("Подписаться");
        btnFollowSeries.setTextSize(11);
        btnFollowSeries.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnFollowSeries, false);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(0, (int) (32 * density), 1.0f);
        flp.setMargins(0, 0, (int) (4 * density), 0);
        actionsBar.addView(btnFollowSeries, flp);

        final Button btnBatchSeries = new Button(this);
        btnBatchSeries.setText("Скачать всю серию");
        btnBatchSeries.setTextSize(11);
        btnBatchSeries.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnBatchSeries, false);
        LinearLayout.LayoutParams bslp = new LinearLayout.LayoutParams(0, (int) (32 * density), 1.0f);
        bslp.setMargins((int) (4 * density), 0, 0, 0);
        actionsBar.addView(btnBatchSeries, bslp);
        root.addView(actionsBar);

        View div = new View(this);
        div.setBackgroundColor(Color.BLACK);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) Math.max(1, density));
        dlp.setMargins(0, (int) (6 * density), 0, (int) (6 * density));
        root.addView(div, dlp);

        final EinkScrollView scroll = new EinkScrollView(this);
        final LinearLayout partsLayout = new LinearLayout(this);
        partsLayout.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(partsLayout);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        final LinearLayout partsNavBar = new LinearLayout(this);
        partsNavBar.setOrientation(LinearLayout.HORIZONTAL);
        partsNavBar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams pnlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (36 * density));
        pnlp.setMargins(0, (int) (6 * density), 0, 0);
        partsNavBar.setLayoutParams(pnlp);
        final Button btnPartsPrev = new Button(this);
        btnPartsPrev.setText("< Стр");
        btnPartsPrev.setTextSize(11.5f);
        btnPartsPrev.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnPartsPrev, false);
        final TextView tvPartsPage = new TextView(this);
        tvPartsPage.setGravity(Gravity.CENTER);
        tvPartsPage.setTextSize(12f);
        tvPartsPage.setTypeface(null, Typeface.BOLD);
        tvPartsPage.setTextColor(Color.BLACK);
        final Button btnPartsNext = new Button(this);
        btnPartsNext.setText("Стр >");
        btnPartsNext.setTextSize(11.5f);
        btnPartsNext.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnPartsNext, false);
        partsNavBar.addView(btnPartsPrev, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));
        partsNavBar.addView(tvPartsPage, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.9f));
        partsNavBar.addView(btnPartsNext, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));
        root.addView(partsNavBar);

        final int partsPerPage = Math.max(4, Math.min(10, (int) ((dm.heightPixels * 0.56f) / (68f * density))));
        final int[] partsPage = new int[]{0};

        final YandexBooksApiClient.SeriesDetails[] currentSeriesRef = new YandexBooksApiClient.SeriesDetails[1];

        final Runnable renderParts = new Runnable() {
            @Override
            public void run() {
                YandexBooksApiClient.SeriesDetails sd = currentSeriesRef[0];
                if (sd == null) return;
                titleView.setText("Серия: " + sd.title + " (" + sd.parts.size() + " кн.)");
                btnFollowSeries.setText(sd.following ? "Подписан ✓" : "Подписаться");
                btnFollowSeries.setBackgroundResource(sd.following ? R.drawable.tab_eink_active : R.drawable.btn_eink);
                btnFollowSeries.setTextColor(sd.following ? Color.WHITE : Color.BLACK);

                enrichBooksWithLocalState(sd.parts);
                int doneInSeries = 0;
                for (Book part : sd.parts) {
                    if ("done".equals(part.getShelfType()) || part.getPercent() >= 99.5) doneInSeries++;
                }
                String aPart = (sd.authors != null && !sd.authors.isEmpty()) ? (" • Автор: " + sd.authors) : "";
                subTv.setText("Прочитано: " + doneInSeries + " из " + sd.parts.size() + aPart);

                partsLayout.removeAllViews();
                if (sd.parts.isEmpty()) {
                    partsNavBar.setVisibility(View.GONE);
                    TextView empty = new TextView(MainActivity.this);
                    empty.setText("Текстовые книги в этой серии не найдены.");
                    empty.setTextSize(12.5f);
                    empty.setTextColor(Color.BLACK);
                    partsLayout.addView(empty);
                    return;
                }
                int totalPages = Math.max(1, (sd.parts.size() + partsPerPage - 1) / partsPerPage);
                if (partsPage[0] >= totalPages) partsPage[0] = totalPages - 1;
                if (partsPage[0] < 0) partsPage[0] = 0;
                int from = partsPage[0] * partsPerPage;
                int to = Math.min(sd.parts.size(), from + partsPerPage);
                for (int i = from; i < to; i++) {
                    final Book part = sd.parts.get(i);
                    Book inDb = dbHelper.getBookByUuid(part.getUuid());
                    final boolean inLibrary = (inDb != null)
                            || "reading".equals(part.getShelfType())
                            || "to_read".equals(part.getShelfType())
                            || "done".equals(part.getShelfType());
                    final boolean isDown = cacheManager.isBookDownloaded(part.getUuid());
                    String statusText;
                    if (inDb != null) {
                        if ("done".equals(inDb.getShelfType()) || inDb.getPercent() >= 99.5) {
                            statusText = "Закончена 100%";
                        } else if ("reading".equals(inDb.getShelfType()) || inDb.getPercent() > 0.0) {
                            statusText = String.format("Читаю %.0f%%", Math.max(1.0, inDb.getPercent()));
                        } else {
                            statusText = "В библиотеке (не начата)";
                        }
                    } else if ("done".equals(part.getShelfType()) || part.getPercent() >= 99.5) {
                        statusText = "Закончена 100% (облако)";
                    } else if ("reading".equals(part.getShelfType()) || part.getPercent() > 0.0) {
                        statusText = String.format("Читаю %.0f%% (облако)", Math.max(1.0, part.getPercent()));
                    } else if ("to_read".equals(part.getShelfType())) {
                        statusText = "В библиотеке (облако)";
                    } else {
                        statusText = "Не читалась (не в библиотеке)";
                    }
                    if (isDown) statusText += " • В памяти";

                    LinearLayout cardRow = new LinearLayout(MainActivity.this);
                    cardRow.setOrientation(LinearLayout.HORIZONTAL);
                    cardRow.setGravity(Gravity.CENTER_VERTICAL);
                    cardRow.setBackgroundResource(R.drawable.btn_eink);
                    int rPad = (int) (8 * density);
                    cardRow.setPadding(rPad, rPad, rPad, rPad);
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    clp.setMargins(0, 0, 0, (int) (6 * density));
                    cardRow.setLayoutParams(clp);

                    LinearLayout textCol = new LinearLayout(MainActivity.this);
                    textCol.setOrientation(LinearLayout.VERTICAL);
                    TextView pTitle = new TextView(MainActivity.this);
                    String numPrefix = (part.getSeriesOrderLabel() != null && !part.getSeriesOrderLabel().isEmpty())
                            ? (part.getSeriesOrderLabel() + ". ") : ((i + 1) + ". ");
                    pTitle.setText(numPrefix + part.getTitle());
                    pTitle.setTextSize(12.5f);
                    pTitle.setTypeface(null, Typeface.BOLD);
                    pTitle.setTextColor(Color.BLACK);
                    textCol.addView(pTitle);

                    TextView pStatus = new TextView(MainActivity.this);
                    pStatus.setText(statusText);
                    pStatus.setTextSize(11);
                    pStatus.setTextColor(Color.BLACK);
                    textCol.addView(pStatus);

                    cardRow.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

                    Button btnReadPart = new Button(MainActivity.this);
                    btnReadPart.setText(inLibrary ? "Читать" : "+ Читать");
                    btnReadPart.setTextSize(11);
                    btnReadPart.setTypeface(null, Typeface.BOLD);
                    btnReadPart.setTextColor(Color.BLACK);
                    btnReadPart.setBackgroundResource(R.drawable.btn_eink_primary);
                    btnReadPart.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            dialog.dismiss();
                            openBook(part);
                        }
                    });
                    LinearLayout.LayoutParams rblp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (int) (32 * density));
                    rblp.setMargins((int) (6 * density), 0, 0, 0);
                    cardRow.addView(btnReadPart, rblp);

                    cardRow.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            showBookDetailsDialog(part);
                        }
                    });
                    partsLayout.addView(cardRow);
                }
                partsNavBar.setVisibility(totalPages > 1 ? View.VISIBLE : View.GONE);
                tvPartsPage.setText((partsPage[0] + 1) + " / " + totalPages);
                btnPartsPrev.setEnabled(partsPage[0] > 0);
                btnPartsNext.setEnabled(partsPage[0] < totalPages - 1);
                scroll.scrollTo(0, 0);
            }
        };

        btnPartsPrev.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (partsPage[0] > 0) {
                    partsPage[0]--;
                    renderParts.run();
                    EpdController.requestFullRefresh(MainActivity.this, root);
                }
            }
        });
        btnPartsNext.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                YandexBooksApiClient.SeriesDetails sd = currentSeriesRef[0];
                if (sd == null || sd.parts == null) return;
                int totalPages = Math.max(1, (sd.parts.size() + partsPerPage - 1) / partsPerPage);
                if (partsPage[0] < totalPages - 1) {
                    partsPage[0]++;
                    renderParts.run();
                    EpdController.requestFullRefresh(MainActivity.this, root);
                }
            }
        });
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if (HardwareKeyHandler.isPageKey(keyCode, event)) {
                    if (event != null && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                        boolean rawDown = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == 93 || keyCode == 167 || keyCode == 261);
                        boolean inv = OrientationHelper.shouldInvertSideButtons(
                                appSettings != null ? appSettings.getSideButtonsMode() : AppSettings.SIDE_BUTTONS_STANDARD,
                                OrientationHelper.getDisplayRotation(MainActivity.this));
                        boolean down = inv ? !rawDown : rawDown;
                        if (down && btnPartsNext.isEnabled()) btnPartsNext.performClick();
                        else if (!down && btnPartsPrev.isEnabled()) btnPartsPrev.performClick();
                    }
                    return true;
                }
                return false;
            }
        });

        btnFollowSeries.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final YandexBooksApiClient.SeriesDetails sd = currentSeriesRef[0];
                if (sd == null || !isNetworkAvailable()) return;
                final boolean nextFollow = !sd.following;
                apiClient.setSeriesFollowing(seriesUuid, nextFollow, new YandexBooksApiClient.ApiCallback<Boolean>() {
                    @Override
                    public void onSuccess(Boolean res) {
                        if (!isActivityAlive()) return;
                        sd.following = nextFollow;
                        dbHelper.saveSeriesCache(sd);
                        if (dialog.isShowing()) renderParts.run();
                    }
                    @Override
                    public void onError(String err) {
                        if (!isActivityAlive()) return;
                        EinkNotice.show(MainActivity.this, "Серия", "Не удалось обновить подписку: " + err);
                    }
                });
            }
        });

        btnBatchSeries.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final YandexBooksApiClient.SeriesDetails sd = currentSeriesRef[0];
                if (sd == null || sd.parts == null || sd.parts.isEmpty()) return;
                String sLabel = (sd.title != null && !sd.title.isEmpty()) ? ("серии «" + sd.title + "»") : "серии";
                dialog.dismiss();
                showBatchDownloadDialog(new ArrayList<>(sd.parts), sLabel);
            }
        });

        YandexBooksApiClient.SeriesDetails cached = dbHelper.getSeriesCache(seriesUuid);
        if (cached != null) {
            currentSeriesRef[0] = cached;
            renderParts.run();
        }
        if (isNetworkAvailable()) {
            apiClient.getSeriesFull(seriesUuid, new YandexBooksApiClient.ApiCallback<YandexBooksApiClient.SeriesDetails>() {
                @Override
                public void onSuccess(YandexBooksApiClient.SeriesDetails details) {
                    if (!isActivityAlive() || !dialog.isShowing() || details == null) return;
                    currentSeriesRef[0] = details;
                    dbHelper.saveSeriesCache(details);
                    for (Book part : details.parts) {
                        if (part != null && dbHelper.getBookByUuid(part.getUuid()) != null) {
                            dbHelper.updateBookSeriesAndAuthorMeta(part.getUuid(), details.uuid, details.title,
                                    part.getSeriesOrder(), part.getSeriesOrderLabel(), details.partsCount, part.getAuthorUuids());
                        }
                    }
                    renderParts.run();
                    com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
                }
                @Override
                public void onError(String err) {
                    if (!isActivityAlive() || !dialog.isShowing()) return;
                    if (currentSeriesRef[0] == null) {
                        subTv.setText("Не удалось загрузить серию: " + err);
                    }
                }
            });
        } else if (cached == null) {
            subTv.setText("Нет подключения к интернету");
        }

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout((int) (dm.widthPixels * 0.94), (int) (dm.heightPixels * 0.86));
        }
    }

    private void showAuthorBooksDialog(final String authorUuid, final String authorName) {
        if (authorUuid == null || authorUuid.trim().isEmpty()) {
            EinkNotice.show(this, "Автор", "Идентификатор автора не найден.");
            return;
        }
        if (!isNetworkAvailable()) {
            EinkNotice.show(this, "Автор", "Для загрузки карточки и книг автора требуется подключение к интернету.");
            return;
        }
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        applyEinkDialogWindowFlags(dialog);
        final float density = getResources().getDisplayMetrics().density;
        final DisplayMetrics dm = getResources().getDisplayMetrics();

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.dialog_notice_bg);
        int pad = (int) (12 * density);
        root.setPadding(pad, pad, pad, pad);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        final TextView titleView = new TextView(this);
        titleView.setText("Автор: " + (authorName != null ? authorName : "Книги автора"));
        titleView.setTextSize(14);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setTextColor(Color.BLACK);
        header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        final Button btnSubToggle = new Button(this);
        btnSubToggle.setText("...");
        btnSubToggle.setTextSize(11);
        btnSubToggle.setTypeface(null, Typeface.BOLD);
        btnSubToggle.setTextColor(Color.BLACK);
        btnSubToggle.setBackgroundResource(R.drawable.btn_eink);
        btnSubToggle.setEnabled(false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (int) (30 * density));
        slp.setMargins(0, 0, (int) (6 * density), 0);
        header.addView(btnSubToggle, slp);

        Button btnClose = new Button(this);
        btnClose.setText("X");
        btnClose.setTextSize(12);
        btnClose.setTypeface(null, Typeface.BOLD);
        com.onyx.yandexbooks.core.ui.UiScaleHelper.applyEinkButtonStyle(btnClose, false);
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        header.addView(btnClose, new LinearLayout.LayoutParams((int) (32 * density), (int) (30 * density)));
        root.addView(header);

        final TextView statusTv = new TextView(this);
        statusTv.setText("Загрузка карточки автора...");
        statusTv.setTextSize(11.5f);
        statusTv.setTextColor(Color.BLACK);
        statusTv.setPadding(0, (int) (4 * density), 0, (int) (6 * density));
        root.addView(statusTv);

        EinkScrollView scroll = new EinkScrollView(this);
        final LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        final boolean[] subState = new boolean[]{false};
        final YandexBooksApiClient.AuthorDetails[] detailsRef = new YandexBooksApiClient.AuthorDetails[1];
        final Runnable updateSubBtn = new Runnable() {
            @Override
            public void run() {
                btnSubToggle.setEnabled(true);
                btnSubToggle.setText(subState[0] ? "Отписаться ✓" : "Подписаться");
                btnSubToggle.setBackgroundResource(subState[0] ? R.drawable.tab_eink_active : R.drawable.btn_eink_primary);
                btnSubToggle.setTextColor(subState[0] ? Color.WHITE : Color.BLACK);
            }
        };

        btnSubToggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final boolean targetSub = !subState[0];
                btnSubToggle.setEnabled(false);
                apiClient.setSourceSubscription("SOURCE_PERSON", authorUuid.trim(), targetSub,
                        new YandexBooksApiClient.ApiCallback<Boolean>() {
                            @Override
                            public void onSuccess(Boolean ok) {
                                if (!isActivityAlive()) return;
                                subState[0] = targetSub;
                                if (targetSub) {
                                    DatabaseHelper.AuthorInfo ai = new DatabaseHelper.AuthorInfo();
                                    ai.uuid = authorUuid.trim();
                                    ai.name = (detailsRef[0] != null && detailsRef[0].name != null)
                                            ? detailsRef[0].name : (authorName != null ? authorName : "Автор");
                                    ai.worksCount = detailsRef[0] != null ? detailsRef[0].worksCount : 0;
                                    ai.avatarUrl = detailsRef[0] != null ? detailsRef[0].avatarUrl : "";
                                    dbHelper.upsertFollowedAuthor(ai);
                                } else {
                                    dbHelper.deleteFollowedAuthor(authorUuid.trim());
                                }
                                cachedFollowedAuthorsCount = dbHelper.getBooksCountByShelf("followed_authors");
                                updateMyBooksHubCounts();
                                if (dialog.isShowing()) updateSubBtn.run();
                            }

                            @Override
                            public void onError(String err) {
                                if (!isActivityAlive()) return;
                                if (dialog.isShowing()) {
                                    updateSubBtn.run();
                                    EinkNotice.show(MainActivity.this, "Подписка", "Не удалось изменить подписку: " + err);
                                }
                            }
                        });
            }
        });

        apiClient.getAuthorDetails(authorUuid, new YandexBooksApiClient.ApiCallback<YandexBooksApiClient.AuthorDetails>() {
            @Override
            public void onSuccess(YandexBooksApiClient.AuthorDetails details) {
                if (!isActivityAlive() || !dialog.isShowing() || details == null) return;
                detailsRef[0] = details;
                if (details.name != null && !details.name.isEmpty()) {
                    titleView.setText("Автор: " + details.name);
                }
                subState[0] = details.subscribed;
                updateSubBtn.run();
                listContainer.removeAllViews();

                if (details.seriesList != null && !details.seriesList.isEmpty()) {
                    TextView serHdr = new TextView(MainActivity.this);
                    serHdr.setText("СЕРИИ АВТОРА (" + details.seriesList.size() + ")");
                    serHdr.setTextSize(11.5f);
                    serHdr.setTypeface(null, Typeface.BOLD);
                    serHdr.setTextColor(Color.BLACK);
                    serHdr.setPadding(0, (int) (4 * density), 0, (int) (4 * density));
                    listContainer.addView(serHdr);
                    for (final YandexBooksApiClient.SeriesDetails sd : details.seriesList) {
                        String sLbl = "Серия: " + sd.title + (sd.partsCount > 0 ? (" (" + sd.partsCount + " кн.)") : "");
                        Button sb = createMenuButton(sLbl, new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                dialog.dismiss();
                                showSeriesDetailDialog(sd.uuid, sd.title, details.name);
                            }
                        }, density);
                        sb.setBackgroundResource(R.drawable.btn_eink_primary);
                        listContainer.addView(sb);
                    }
                }

                int seriesCnt = details.seriesList != null ? details.seriesList.size() : 0;
                List<Book> books = details.books;
                if (books == null || books.isEmpty()) {
                    statusTv.setText(seriesCnt == 0
                            ? "Текстовые книги этого автора не найдены."
                            : ("Серий: " + seriesCnt));
                    com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
                    return;
                }
                enrichBooksWithLocalState(books);
                statusTv.setText("Книг: " + books.size()
                        + (seriesCnt == 0 ? "" : (" • Серий: " + seriesCnt)));
                for (final Book b : books) {
                    String ser = (b.getSeriesTitle() != null && !b.getSeriesTitle().isEmpty())
                            ? (" • " + b.getSeriesTitle() + (b.getSeriesOrder() > 0 ? " #" + b.getSeriesOrder() : "")) : "";
                    Button rowBtn = createMenuButton(b.getTitle() + ser, new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            dialog.dismiss();
                            showBookDetailsDialog(b);
                        }
                    }, density);
                    listContainer.addView(rowBtn);
                }
                com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
            }

            @Override
            public void onError(String err) {
                if (!isActivityAlive() || !dialog.isShowing()) return;
                statusTv.setText("Ошибка загрузки: " + err);
            }
        });

        com.onyx.yandexbooks.core.ui.UiScaleHelper.enhanceEinkContrast(root);
        dialog.setContentView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        registerActiveDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout((int) (dm.widthPixels * 0.92), (int) (dm.heightPixels * 0.84));
        }
    }

    @Override
    public void onBackPressed() {
        if ("all".equals(currentShelf) || "done".equals(currentShelf) || "downloaded".equals(currentShelf)
                || "user_books".equals(currentShelf) || "custom_shelf".equals(currentShelf)
                || "to_read".equals(currentShelf)) {
            switchTab("my_books");
            return;
        }
        if (!"reading".equals(currentShelf)) {
            switchTab("reading");
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_AUTH) {
            isAuthLaunching = false;
            if (resultCode == RESULT_OK) {
                justReturnedFromAuth = true;
                YandexBooksApiClient.clearLastExpiredAuthEpoch();
                checkAuthAndLoad("session_open");
                checkAppUpdate(false);
            } else if (!tokenStorage.isAuthorized()) {
                finish();
            }
        }
    }
}
