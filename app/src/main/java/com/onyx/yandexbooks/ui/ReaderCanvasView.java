package com.onyx.yandexbooks.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import com.onyx.yandexbooks.core.api.models.Quote;
import com.onyx.yandexbooks.core.reader.ReaderGestureFilter;
import com.onyx.yandexbooks.core.storage.AppSettings;
import com.onyx.yandexbooks.core.storage.dao.ReadingStatsCalculator;
import com.onyx.yandexbooks.core.typography.FontHelper;
import com.onyx.yandexbooks.core.typography.TextPaginator;
import com.onyx.yandexbooks.core.typography.TypographyConfig;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Высокопроизводительный нативный компонент отрисовки книги на E-Ink дисплее.
 * Отрисовывает страницы напрямую на Canvas в software-режиме для глубокого черного контраста.
 */
public final class ReaderCanvasView extends View {

    public interface OnReaderInteractionListener {
        void onPageForward();
        void onPageBackward();
        void onCenterTap();
    }

    public interface ImageLoader {
        Bitmap loadImage(String imagePath, int reqWidth, int reqHeight);
        Bitmap loadCover(int reqWidth, int reqHeight);
    }

    private Paint textPaint;
    private Paint footerPaint;
    private Paint headerPaint;
    private TypographyConfig config;
    private TextPaginator.Page currentPage;
    private int globalPageIndex = 1;
    private int totalBookPages = 1;
    private int totalPages = 1;
    private int chapterPageIndex = 1;
    private int chapterTotalPages = 1;
    private long chapterMedianMsPerPage = 0L;
    private String chapterTitle = "";
    private int currentChapterIndex = 0;
    private int totalChapters = 1;
    private double globalPercent = 0.0;
    private String cachedBatteryAndTime = "";
    private long lastStatusUpdateMs = 0L;
    private final java.text.SimpleDateFormat timeFormat = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault());
    private OnReaderInteractionListener interactionListener;
    public interface OnCanvasSizeChangeListener {
        void onCanvasSizeChanged(int width, int height);
    }

    public interface OnFootnoteTapListener {
        void onFootnoteTap(String marker, String noteText);
    }

    public interface OnLinkTapListener {
        void onLinkTap(String target, String label);
    }

    public interface OnImageTapListener {
        void onImageTap(String imagePath);
    }

    private static final class ImageHitbox {
        final RectF bounds;
        final String imagePath;

        ImageHitbox(RectF bounds, String imagePath) {
            this.bounds = bounds;
            this.imagePath = imagePath;
        }
    }

    private static boolean isStretchableSpace(char ch) {
        return ch == ' ' || ch == '\u00A0' || ch == '\u202F';
    }

    private static boolean containsStretchableSpace(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            if (isStretchableSpace(s.charAt(i))) return true;
        }
        return false;
    }

    private static int findNextStretchableSpace(String s, int from) {
        int len = s.length();
        for (int i = from; i < len; i++) {
            if (isStretchableSpace(s.charAt(i))) return i;
        }
        return -1;
    }

    public interface OnEdgeBrightnessGestureListener {
        void onEdgeBrightnessChanged(boolean isWarmEdge, int newPercent);
    }

    public interface OnExtraTapActionListener {
        void onOpenToc();
        void onToggleBookmark();
        void onForceRefresh();
    }

    public interface OnTextSelectionListener {
        void onTextSelected(String selectedText, int startOffset, int endOffset);
    }

    private static class RenderedWordBox {
        final RectF rect;
        final int startOffset;
        final int endOffset;
        final String text;

        RenderedWordBox(RectF rect, int startOffset, int endOffset, String text) {
            this.rect = rect;
            this.startOffset = startOffset;
            this.endOffset = endOffset;
            this.text = text;
        }
    }

    private static class FootnoteHitbox {
        final RectF bounds;
        final String marker;
        final String noteText;

        FootnoteHitbox(RectF bounds, String marker, String noteText) {
            this.bounds = bounds;
            this.marker = marker;
            this.noteText = noteText;
        }
    }

    private static class LinkHitbox {
        final RectF bounds;
        final String target;
        final String label;

        LinkHitbox(RectF bounds, String target, String label) {
            this.bounds = bounds;
            this.target = target;
            this.label = label;
        }
    }

    private ImageLoader imageLoader;
    private OnCanvasSizeChangeListener sizeChangeListener;
    private OnFootnoteTapListener footnoteTapListener;
    private OnLinkTapListener linkTapListener;
    private OnImageTapListener imageTapListener;
    private OnEdgeBrightnessGestureListener edgeBrightnessListener;
    private OnExtraTapActionListener extraTapActionListener;
    private OnTextSelectionListener textSelectionListener;

    private Map<String, String> footnotesMap;
    private final List<FootnoteHitbox> footnoteHitboxes = new ArrayList<>();
    private final List<LinkHitbox> linkHitboxes = new ArrayList<>();
    private final List<ImageHitbox> imageHitboxes = new ArrayList<>();
    private final List<RenderedWordBox> renderedWordBoxes = new ArrayList<>();
    private final List<Quote> chapterQuotes = new ArrayList<>();
    private boolean isSelectingText = false;
    private int selectionAnchorOffset = -1;
    private int selectionFocusOffset = -1;
    private int anchorWordStart = -1;
    private int anchorWordEnd = -1;
    private final Paint selectionFillPaint = new Paint();
    private final Paint savedQuoteFillPaint = new Paint();
    private final Paint inlineImagePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private boolean einkFlashActive = false;
    private Runnable pendingFlashPostAction = null;
    private static final long EINK_FLASH_DURATION_MS = 95L;
    private final Runnable einkFlashClearRunnable = new Runnable() {
        @Override
        public void run() {
            einkFlashActive = false;
            Runnable postAction = pendingFlashPostAction;
            pendingFlashPostAction = null;
            invalidate();
            if (postAction != null) {
                post(postAction);
            }
        }
    };
    private final Runnable longPressRunnable = new Runnable() {
        @Override
        public void run() {
            if (isEdgeBrightnessDragging || textSelectionListener == null || renderedWordBoxes.isEmpty()) {
                return;
            }
            RenderedWordBox hit = findWordBoxAtOrNear(touchDownX, touchDownY, dpToPx(20f));
            if (hit != null) {
                isSelectingText = true;
                anchorWordStart = hit.startOffset;
                anchorWordEnd = hit.endOffset;
                selectionAnchorOffset = hit.startOffset;
                selectionFocusOffset = hit.endOffset;
                try {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                } catch (Throwable ignored) {}
                invalidate();
            }
        }
    };
    private final Paint runPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint decorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Typeface baseBookTypeface;
    private Typeface epubRegularTf;
    private Typeface epubBoldTf;
    private Typeface epubItalicTf;
    private Typeface epubBoldItalicTf;
    private String epubFontsSignature = "";
    private Typeface customBoldTf;
    private Typeface customItalicTf;
    private Typeface customBoldItalicTf;
    private String customFontsSignature = "";
    private static final Pattern FOOTNOTE_MARKER_PATTERN = Pattern.compile("\\[(\\d{1,4}|\\*{1,3})\\]");

    // Координаты и время для распознавания жестов свайпа, сносок и боковых свайпов подсветки
    private float touchDownX = 0f;
    private float touchDownY = 0f;
    private long touchDownTime = 0L;
    private boolean touchIgnoredSystemEdge = false;
    private boolean touchMovedBeyondTapSlop = false;

    public void setChapterMedianMsPerPage(long msPerPage) {
        long safe = Math.max(0L, msPerPage);
        if (this.chapterMedianMsPerPage != safe) {
            this.chapterMedianMsPerPage = safe;
            invalidate();
        }
    }
    private boolean edgeBrightnessEnabled = true;
    private boolean touchStartedInLeftEdge = false;
    private boolean touchStartedInRightEdge = false;
    private boolean isEdgeBrightnessDragging = false;
    private int warmLightLevel = 50;
    private int coldLightLevel = 50;
    private int dragStartLightLevel = 50;
    private int lastDispatchedLightLevel = -1;
    private String brightnessHudText = null;
    private final Paint brightnessHudBgPaint = new Paint();
    private final Paint brightnessHudBorderPaint = new Paint();
    private final Paint brightnessHudTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint footnoteUnderlinePaint = new Paint();
    private final Rect drawSrcRect = new Rect();
    private final RectF drawDstRectF = new RectF();
    private final Runnable hideBrightnessHudRunnable = new Runnable() {
        @Override
        public void run() {
            brightnessHudText = null;
            invalidate();
        }
    };

    public ReaderCanvasView(Context context) {
        super(context);
        init();
    }

    public void setOnCanvasSizeChangeListener(OnCanvasSizeChangeListener listener) {
        this.sizeChangeListener = listener;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0 && (w != oldw || h != oldh)) {
            if (sizeChangeListener != null) {
                sizeChangeListener.onCanvasSizeChanged(w, h);
            }
        }
    }

    public ReaderCanvasView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        // Отключаем аппаратное ускорение для избежания размытия субпиксельного сглаживания на E-Ink
        setLayerType(View.LAYER_TYPE_SOFTWARE, null);

        config = new TypographyConfig();

        textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(Color.BLACK);
        textPaint.setTextSize(spToPx(config.getFontSizeSp()));
        textPaint.setTypeface(Typeface.create(Typeface.SERIF, Typeface.NORMAL));
        textPaint.setHinting(Paint.HINTING_ON);
        textPaint.setSubpixelText(false);
        textPaint.setDither(false);
        textPaint.setStyle(Paint.Style.FILL);
        textPaint.setStrokeWidth(0f);
        textPaint.setFakeBoldText(config.isBoldText());

        headerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        headerPaint.setColor(Color.BLACK);
        headerPaint.setTextSize(spToPx(11));
        headerPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        headerPaint.setHinting(Paint.HINTING_ON);
        headerPaint.setSubpixelText(false);

        footerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        footerPaint.setColor(Color.BLACK); // Насыщенный черный цвет для E-Ink
        footerPaint.setTextSize(spToPx(11));
        footerPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        footerPaint.setHinting(Paint.HINTING_ON);
        footerPaint.setSubpixelText(false);
    }

    public Paint getTextPaint() {
        return textPaint;
    }

    public Paint buildPaintForConfig(TypographyConfig cfg) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setHinting(Paint.HINTING_ON);
        p.setSubpixelText(false);
        p.setDither(false);
        if (cfg == null) {
            p.set(textPaint);
            return p;
        }
        p.setTextSize(spToPx(cfg.getFontSizeSp()));
        p.setFakeBoldText(cfg.isBoldText());
        if ("high".equalsIgnoreCase(cfg.getContrastMode())) {
            p.setStrokeWidth(0.2f);
            p.setStyle(Paint.Style.FILL_AND_STROKE);
        } else {
            p.setStrokeWidth(0f);
            p.setStyle(Paint.Style.FILL);
        }
        Typeface tf;
        if (cfg.isUseEpubFonts() && epubRegularTf != null) {
            tf = epubRegularTf;
        } else {
            tf = FontHelper.getTypeface(getContext(), cfg.getFontFamily());
        }
        if (!cfg.isUseEpubFonts() && cfg.getCustomFontPath() != null) {
            File f = new File(cfg.getCustomFontPath());
            if (f.exists()) {
                try { tf = Typeface.createFromFile(f); } catch (Exception ignored) {}
            }
        }
        p.setTypeface(tf);
        return p;
    }

    public int getRequiredFooterReservedHeightPx() {
        if (footerPaint == null) return Math.round(dpToPx(24f));
        Paint.FontMetrics ffm = footerPaint.getFontMetrics();
        float textH = Math.max(0f, ffm.bottom) - ffm.top;
        return Math.max(24, (int) Math.ceil(textH + dpToPx(8f)));
    }

    public TextPaginator.StyleMeasurer createStyleMeasurerForConfig(TypographyConfig cfg, Paint paint) {
        Paint basePaint = paint != null ? paint : buildPaintForConfig(cfg);
        if (cfg != null && cfg.isUseEpubFonts() && epubRegularTf != null) {
            return new TextPaginator.StyleMeasurer(basePaint, epubBoldTf, epubItalicTf, epubBoldItalicTf);
        }
        String ff = cfg != null ? cfg.getFontFamily() : null;
        if (ff != null && ff.startsWith(FontHelper.CUSTOM_PREFIX)) {
            if (!ff.equals(customFontsSignature)) {
                customFontsSignature = ff;
                Map<String, String> sibs = FontHelper.resolveCustomFontFamilyPaths(ff);
                customBoldTf = loadTypefaceFromPath(sibs.get("bold"));
                customItalicTf = loadTypefaceFromPath(sibs.get("italic"));
                customBoldItalicTf = loadTypefaceFromPath(sibs.get("bold_italic"));
            }
            return new TextPaginator.StyleMeasurer(basePaint, customBoldTf, customItalicTf, customBoldItalicTf);
        } else if (ff != null) {
            Typeface bTf = FontHelper.getBuiltinVariantTypeface(getContext(), ff, true, false);
            Typeface iTf = FontHelper.getBuiltinVariantTypeface(getContext(), ff, false, true);
            Typeface biTf = FontHelper.getBuiltinVariantTypeface(getContext(), ff, true, true);
            if (bTf != null || iTf != null || biTf != null) {
                return new TextPaginator.StyleMeasurer(basePaint, bTf, iTf, biTf);
            }
        }
        return new TextPaginator.StyleMeasurer(basePaint);
    }

    public void setInteractionListener(OnReaderInteractionListener listener) {
        this.interactionListener = listener;
    }

    public void setTypographyConfig(TypographyConfig config) {
        if (config == null) return;
        this.config = config;
        textPaint.setTextSize(spToPx(config.getFontSizeSp()));
        textPaint.setHinting(Paint.HINTING_ON);
        textPaint.setSubpixelText(false);
        textPaint.setDither(false);
        textPaint.setFakeBoldText(config.isBoldText());

        Typeface baseTf = null;
        if (config.isUseEpubFonts() && epubRegularTf != null) {
            baseTf = epubRegularTf;
        } else {
            String ff = config.getFontFamily();
            baseTf = FontHelper.getTypeface(getContext(), ff);
            if (ff != null && ff.startsWith(FontHelper.CUSTOM_PREFIX)) {
                if (!ff.equals(customFontsSignature)) {
                    customFontsSignature = ff;
                    Map<String, String> sibs = FontHelper.resolveCustomFontFamilyPaths(ff);
                    customBoldTf = loadTypefaceFromPath(sibs.get("bold"));
                    customItalicTf = loadTypefaceFromPath(sibs.get("italic"));
                    customBoldItalicTf = loadTypefaceFromPath(sibs.get("bold_italic"));
                }
            } else {
                customFontsSignature = "";
                customBoldTf = FontHelper.getBuiltinVariantTypeface(getContext(), ff, true, false);
                customItalicTf = FontHelper.getBuiltinVariantTypeface(getContext(), ff, false, true);
                customBoldItalicTf = FontHelper.getBuiltinVariantTypeface(getContext(), ff, true, true);
            }
        }
        textPaint.setTypeface(baseTf);

        if ("high".equalsIgnoreCase(config.getContrastMode())) {
            textPaint.setStrokeWidth(0.2f);
            textPaint.setStyle(Paint.Style.FILL_AND_STROKE);
        } else {
            textPaint.setStrokeWidth(0f);
            textPaint.setStyle(Paint.Style.FILL);
        }

        boolean isNight = config.isNightMode();
        int textColor = isNight ? Color.WHITE : Color.BLACK;
        textPaint.setColor(textColor);
        headerPaint.setColor(textColor);
        footerPaint.setColor(textColor);

        if (!config.isUseEpubFonts() && config.getCustomFontPath() != null) {
            File fontFile = new File(config.getCustomFontPath());
            if (fontFile.exists()) {
                try {
                    Typeface tf = Typeface.createFromFile(fontFile);
                    textPaint.setTypeface(tf);
                } catch (Exception ignored) {}
            }
        }
        baseBookTypeface = textPaint.getTypeface();
        invalidate();
    }

    public void setPage(TextPaginator.Page page, int totalPages, String chapterTitle) {
        setPage(page, (page != null ? page.pageIndex + 1 : 1), Math.max(1, totalPages), chapterTitle, 0, 1, 0.0);
    }

    public void setPage(TextPaginator.Page page, int totalPages, String chapterTitle, int currentChapterIndex, int totalChapters, double globalPercent) {
        setPage(page, (page != null ? page.pageIndex + 1 : 1), Math.max(1, totalPages), chapterTitle, currentChapterIndex, totalChapters, globalPercent);
    }

    public void setImageLoader(ImageLoader loader) {
        this.imageLoader = loader;
    }

    public void setFootnotes(Map<String, String> footnotes) {
        this.footnotesMap = footnotes;
        invalidate();
    }

    public void setChapterQuotes(List<Quote> quotes) {
        this.chapterQuotes.clear();
        if (quotes != null) {
            this.chapterQuotes.addAll(quotes);
        }
        invalidate();
    }

    public void setOnTextSelectionListener(OnTextSelectionListener listener) {
        this.textSelectionListener = listener;
    }

    public void clearSelection() {
        isSelectingText = false;
        selectionAnchorOffset = -1;
        selectionFocusOffset = -1;
        anchorWordStart = -1;
        anchorWordEnd = -1;
        invalidate();
    }

    public void setOnFootnoteTapListener(OnFootnoteTapListener listener) {
        this.footnoteTapListener = listener;
    }

    public void setOnLinkTapListener(OnLinkTapListener listener) {
        this.linkTapListener = listener;
    }

    public void setOnImageTapListener(OnImageTapListener listener) {
        this.imageTapListener = listener;
    }

    public void setOnExtraTapActionListener(OnExtraTapActionListener listener) {
        this.extraTapActionListener = listener;
    }

    public void setEpubFontPaths(Map<String, String> fontPaths) {
        String sig = fontPaths != null ? fontPaths.toString() : "";
        if (sig.equals(epubFontsSignature)) {
            return;
        }
        epubFontsSignature = sig;
        epubRegularTf = loadTypefaceFromPath(fontPaths != null ? fontPaths.get("regular") : null);
        epubBoldTf = loadTypefaceFromPath(fontPaths != null ? fontPaths.get("bold") : null);
        epubItalicTf = loadTypefaceFromPath(fontPaths != null ? fontPaths.get("italic") : null);
        epubBoldItalicTf = loadTypefaceFromPath(fontPaths != null ? fontPaths.get("bold_italic") : null);
        if (epubRegularTf == null && epubItalicTf != null) epubRegularTf = epubItalicTf;
        if (epubRegularTf == null && epubBoldTf != null) epubRegularTf = epubBoldTf;
        if (config != null) {
            setTypographyConfig(config);
        }
    }

    private Typeface loadTypefaceFromPath(String path) {
        if (path == null || path.isEmpty()) return null;
        try {
            File f = new File(path);
            if (f.exists() && f.length() > 0) {
                return Typeface.createFromFile(f);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public void setOnEdgeBrightnessGestureListener(OnEdgeBrightnessGestureListener listener) {
        this.edgeBrightnessListener = listener;
    }

    public void setEdgeBrightnessEnabled(boolean enabled) {
        this.edgeBrightnessEnabled = enabled;
    }

    public void setInitialFrontlightLevels(int coldLevel, int warmLevel) {
        this.coldLightLevel = Math.max(0, Math.min(100, coldLevel));
        this.warmLightLevel = Math.max(0, Math.min(100, warmLevel));
    }

    public void setPage(TextPaginator.Page page, int globalPageIndex, int totalBookPages, String chapterTitle, int currentChapterIndex, int totalChapters, double globalPercent) {
        setPage(page, globalPageIndex, totalBookPages, chapterTitle, currentChapterIndex, totalChapters, globalPercent,
                page != null ? (page.pageIndex + 1) : 1, Math.max(1, totalBookPages));
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(einkFlashClearRunnable);
        removeCallbacks(longPressRunnable);
        removeCallbacks(hideBrightnessHudRunnable);
        pendingFlashPostAction = null;
        einkFlashActive = false;
        super.onDetachedFromWindow();
    }

    public void triggerEinkFlashRefresh(Runnable onPostFlashCommit) {
        removeCallbacks(einkFlashClearRunnable);
        pendingFlashPostAction = onPostFlashCommit;
        einkFlashActive = true;
        invalidate();
        postDelayed(einkFlashClearRunnable, EINK_FLASH_DURATION_MS);
    }

    public void cancelEinkFlashRefresh() {
        removeCallbacks(einkFlashClearRunnable);
        pendingFlashPostAction = null;
        if (einkFlashActive) {
            einkFlashActive = false;
            invalidate();
        }
    }

    public void setPage(TextPaginator.Page page, int globalPageIndex, int totalBookPages, String chapterTitle, int currentChapterIndex, int totalChapters, double globalPercent, int chapterPageIndex, int chapterTotalPages) {
        if (einkFlashActive) {
            removeCallbacks(einkFlashClearRunnable);
            pendingFlashPostAction = null;
            einkFlashActive = false;
        }
        this.currentPage = page;
        this.globalPageIndex = Math.max(1, globalPageIndex);
        this.totalBookPages = Math.max(1, totalBookPages);
        this.totalPages = Math.max(1, totalBookPages);
        this.chapterPageIndex = Math.max(1, chapterPageIndex);
        this.chapterTotalPages = Math.max(1, chapterTotalPages);
        this.chapterTitle = chapterTitle != null ? chapterTitle : "";
        this.currentChapterIndex = currentChapterIndex;
        this.totalChapters = Math.max(1, totalChapters);
        this.globalPercent = Math.max(0.0, Math.min(100.0, globalPercent));
        invalidate();
    }

    private String getStatusTimeAndBattery() {
        long now = System.currentTimeMillis();
        if (now - lastStatusUpdateMs > 20000L || cachedBatteryAndTime.isEmpty()) {
            lastStatusUpdateMs = now;
            String timeStr = timeFormat.format(new java.util.Date(now));
            int batPct = -1;
            try {
                android.content.Intent intent = getContext().registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
                if (intent != null) {
                    int level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
                    int scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1);
                    if (level >= 0 && scale > 0) {
                        batPct = Math.round((level * 100f) / scale);
                    }
                }
            } catch (Throwable ignored) {}
            if (batPct >= 0) {
                cachedBatteryAndTime = timeStr + " • " + batPct + "%";
            } else {
                cachedBatteryAndTime = timeStr;
            }
        }
        return cachedBatteryAndTime;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        boolean isNight = config.isNightMode();
        if (einkFlashActive) {
            // Универсальный инверсный кадр сброса остаточного изображения E-Ink (работает и днём, и ночью)
            canvas.drawColor(isNight ? Color.WHITE : Color.BLACK);
            return;
        }
        int bgColor = isNight ? Color.BLACK : Color.WHITE;
        int textColor = isNight ? Color.WHITE : Color.BLACK;

        // Фон для E-Ink Carta (Чистый белый или глубокий черный для ночи)
        canvas.drawColor(bgColor);
        footnoteHitboxes.clear();
        linkHitboxes.clear();
        imageHitboxes.clear();
        renderedWordBoxes.clear();
        decorPaint.setColor(textColor);
        decorPaint.setStyle(Paint.Style.STROKE);
        textPaint.setColor(textColor);
        headerPaint.setColor(textColor);
        footerPaint.setColor(textColor);
        footnoteUnderlinePaint.setColor(textColor);
        footnoteUnderlinePaint.setStrokeWidth(Math.max(1f, dpToPx(1f)));

        if (currentPage == null) {
            return;
        }

        // Расчёт опционального остатка главы / книги (вне горячего цикла отрисовки строк)
        String remMode = (config != null) ? config.getChapterRemainingMode() : AppSettings.CHAPTER_REMAINING_OFF;
        String remPos = (config != null) ? config.getChapterRemainingPosition() : AppSettings.REMAINING_POS_BOTTOM_RIGHT;
        boolean remEnabled = !AppSettings.CHAPTER_REMAINING_OFF.equalsIgnoreCase(remMode);
        boolean showCh = AppSettings.CHAPTER_REMAINING_PAGES.equalsIgnoreCase(remMode)
                || AppSettings.CHAPTER_REMAINING_PAGES_TIME.equalsIgnoreCase(remMode)
                || AppSettings.CHAPTER_REMAINING_CHAPTER_AND_BOOK.equalsIgnoreCase(remMode);
        boolean showChTime = AppSettings.CHAPTER_REMAINING_PAGES_TIME.equalsIgnoreCase(remMode)
                || AppSettings.CHAPTER_REMAINING_CHAPTER_AND_BOOK.equalsIgnoreCase(remMode);
        boolean showBook = AppSettings.CHAPTER_REMAINING_BOOK_TIME.equalsIgnoreCase(remMode)
                || AppSettings.CHAPTER_REMAINING_CHAPTER_AND_BOOK.equalsIgnoreCase(remMode);
        int remPages = Math.max(0, chapterTotalPages - chapterPageIndex);
        int remBookPages = Math.max(0, totalBookPages - globalPageIndex);
        int remMinutes = showChTime ? ReadingStatsCalculator.estimateRemainingMinutes(remPages, chapterMedianMsPerPage) : -1;
        int remBookMinutes = showBook ? ReadingStatsCalculator.estimateRemainingMinutes(remBookPages, chapterMedianMsPerPage) : -1;

        String remFullText = "";
        String remCompactText = "";
        String remMinimalText = "";
        if (remEnabled) {
            String chFull = (showCh && chapterTotalPages > 0)
                    ? ReadingStatsCalculator.formatChapterRemainingFooter(remPages, remMinutes, showChTime, false) : "";
            String chComp = (showCh && chapterTotalPages > 0)
                    ? ReadingStatsCalculator.formatChapterRemainingFooter(remPages, remMinutes, showChTime, true) : "";
            String chMin = (showCh && chapterTotalPages > 0)
                    ? ReadingStatsCalculator.formatChapterRemainingFooter(remPages, -1, false, true) : "";
            String bkFull = showBook
                    ? ReadingStatsCalculator.formatBookRemainingFooter(remBookPages, remBookMinutes, false) : "";
            String bkComp = showBook
                    ? ReadingStatsCalculator.formatBookRemainingFooter(remBookPages, remBookMinutes, true) : "";

            remFullText = (!chFull.isEmpty() && !bkFull.isEmpty()) ? (chFull + " · " + bkFull) : (!chFull.isEmpty() ? chFull : bkFull);
            remCompactText = (!chComp.isEmpty() && !bkComp.isEmpty()) ? (chComp + " · " + bkComp) : (!chComp.isEmpty() ? chComp : bkComp);
            remMinimalText = !chMin.isEmpty() ? chMin : bkComp;
        }
        boolean drawRemTopRight = remEnabled && AppSettings.REMAINING_POS_TOP_RIGHT.equalsIgnoreCase(remPos) && !remCompactText.isEmpty();
        boolean drawRemBottomCenter = remEnabled && AppSettings.REMAINING_POS_BOTTOM_CENTER.equalsIgnoreCase(remPos) && !remCompactText.isEmpty();
        boolean drawRemBottomRight = remEnabled && !drawRemTopRight && !drawRemBottomCenter && !remCompactText.isEmpty();

        // 1. Верхний колонтитул: Название текущей главы (+ опциональный остаток справа вверху)
        float headerY = config.getPaddingTopPx() + 16;
        float headerAvailW = getWidth() - config.getPaddingLeftPx() - config.getPaddingRightPx();
        float topRemWidth = 0f;
        if (drawRemTopRight) {
            String topRemLabel = (headerPaint.measureText(remFullText) <= headerAvailW * 0.45f)
                    ? remFullText
                    : ((headerPaint.measureText(remCompactText) <= headerAvailW * 0.45f) ? remCompactText : remMinimalText);
            topRemWidth = headerPaint.measureText(topRemLabel);
            float drawTopRemX = getWidth() - config.getPaddingRightPx() - topRemWidth;
            canvas.drawText(topRemLabel, Math.round(drawTopRemX), Math.round(headerY), headerPaint);
            topRemWidth += dpToPx(12f);
        }
        if (chapterTitle != null && !chapterTitle.trim().isEmpty()) {
            String fullTitle = chapterTitle.trim();
            String titleText = fullTitle;
            float maxHeaderWidth = Math.max(40f, headerAvailW - topRemWidth);
            if (headerPaint.measureText(titleText) > maxHeaderWidth) {
                while (titleText.length() > 3 && headerPaint.measureText(titleText + "…") > maxHeaderWidth) {
                    titleText = titleText.substring(0, titleText.length() - 1);
                }
                titleText += "…";
            }
            canvas.drawText(titleText, config.getPaddingLeftPx(), Math.round(headerY), headerPaint);
        }

        boolean isImagePage = false;
        String imgPath = null;
        if (currentPage.lines != null && currentPage.lines.size() == 1) {
            TextPaginator.Line onlyLine = currentPage.lines.get(0);
            String firstLine = onlyLine.text.trim();
            if (onlyLine.inlineImagePath == null && firstLine.startsWith("[IMG:") && firstLine.endsWith("]")) {
                isImagePage = true;
                imgPath = firstLine.substring(5, firstLine.length() - 1).trim();
            }
        }

        if (isImagePage && imgPath != null) {
            float availW = getWidth() - config.getPaddingLeftPx() - config.getPaddingRightPx();
            float availH = getHeight() - config.getPaddingTopPx() - config.getHeaderReservedHeightPx() - config.getPaddingBottomPx() - config.getFooterReservedHeightPx();
            String lowerImg = imgPath.toLowerCase(java.util.Locale.US);
            int lastSlash = lowerImg.lastIndexOf('/');
            String baseName = (lastSlash >= 0 && lastSlash + 1 < lowerImg.length()) ? lowerImg.substring(lastSlash + 1) : lowerImg;
            boolean coverFileName = "cover".equals(baseName)
                    || baseName.startsWith("cover.")
                    || baseName.startsWith("cover_")
                    || baseName.startsWith("cover-");
            boolean isCoverImage = (currentChapterIndex == 0 && globalPageIndex <= 1) || coverFileName;
            Bitmap bmp = null;
            if (imageLoader != null) {
                if (isCoverImage) {
                    bmp = imageLoader.loadCover((int) availW, (int) availH);
                }
                if (bmp == null) {
                    bmp = imageLoader.loadImage(imgPath, (int) availW, (int) availH);
                }
            }
            if (bmp != null && !bmp.isRecycled()) {
                float bw = bmp.getWidth();
                float bh = bmp.getHeight();
                float scale = Math.min(availW / bw, availH / bh);
                if (!isCoverImage && scale > 1.0f) scale = 1.0f; // Не масштабируем мелкие иконки больше 100%, но обложку растягиваем под экран
                float destW = bw * scale;
                float destH = bh * scale;
                float destX = config.getPaddingLeftPx() + (availW - destW) / 2f;
                float destY = config.getPaddingTopPx() + config.getHeaderReservedHeightPx() + (availH - destH) / 2f;
                drawSrcRect.set(0, 0, (int) bw, (int) bh);
                drawDstRectF.set(destX, destY, destX + destW, destY + destH);
                canvas.drawBitmap(bmp, drawSrcRect, drawDstRectF, inlineImagePaint);
                addFullPageImageHitbox(drawDstRectF, isCoverImage ? "__COVER__" : imgPath);
            } else {
                // Fallback: аккуратная плашка иллюстрации
                String label = "Иллюстрация";
                float textW = textPaint.measureText(label);
                float textX = Math.max(config.getPaddingLeftPx(), (getWidth() - textW) / 2f);
                float textY = getHeight() / 2f;
                canvas.drawText(label, textX, textY, textPaint);
            }
        } else if (currentPage.lines == null || currentPage.lines.isEmpty()) {
            Bitmap coverBmp = (imageLoader != null && globalPageIndex <= 1) ? imageLoader.loadCover(getWidth() - config.getPaddingLeftPx() - config.getPaddingRightPx(), getHeight() - config.getPaddingTopPx() - config.getPaddingBottomPx()) : null;
            if (coverBmp != null && !coverBmp.isRecycled()) {
                float availW = getWidth() - config.getPaddingLeftPx() - config.getPaddingRightPx();
                float availH = getHeight() - config.getPaddingTopPx() - config.getHeaderReservedHeightPx() - config.getPaddingBottomPx() - config.getFooterReservedHeightPx();
                float bw = coverBmp.getWidth();
                float bh = coverBmp.getHeight();
                float scale = Math.min(availW / bw, availH / bh);
                if (scale > 1.0f) scale = 1.0f;
                float destW = bw * scale;
                float destH = bh * scale;
                float destX = config.getPaddingLeftPx() + (availW - destW) / 2f;
                float destY = config.getPaddingTopPx() + config.getHeaderReservedHeightPx() + (availH - destH) / 2f;
                drawSrcRect.set(0, 0, (int) bw, (int) bh);
                drawDstRectF.set(destX, destY, destX + destW, destY + destH);
                canvas.drawBitmap(coverBmp, drawSrcRect, drawDstRectF, inlineImagePaint);
                addFullPageImageHitbox(drawDstRectF, "__COVER__");
            } else if (chapterTitle != null && !chapterTitle.trim().isEmpty()) {
                float textW = textPaint.measureText(chapterTitle.trim());
                float textX = Math.max(config.getPaddingLeftPx(), (getWidth() - textW) / 2f);
                float textY = getHeight() / 2f;
                canvas.drawText(chapterTitle.trim(), textX, textY, textPaint);
            }
        } else {
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float fontHeight = fm.bottom - fm.top;
            float lineHeight = fontHeight * config.getLineSpacingMultiplier();

            float startX = config.getPaddingLeftPx();
            float currentY = config.getPaddingTopPx() + config.getHeaderReservedHeightPx() - fm.top;
            float maxAllowedX = getWidth() - config.getPaddingRightPx();
            Paint.FontMetrics ffm = footerPaint.getFontMetrics();
            int offsetDp = config.getFooterBottomOffsetDp();
            float bottomSafePx = Math.max(dpToPx(offsetDp), config.getPaddingBottomPx());
            float footerY = getHeight() - bottomSafePx - Math.max(0f, ffm.bottom);
            float footerTopLimitY = footerY + ffm.top - dpToPx(6f);
            float screenLimitY = Math.max(
                    config.getPaddingTopPx() + config.getHeaderReservedHeightPx() + 40f,
                    Math.min(
                            getHeight() - config.getPaddingBottomPx() - config.getFooterReservedHeightPx(),
                            footerTopLimitY
                    )
            );

            // Отрисовка строк и встроенных виньеток текущей страницы
            boolean isFirstRenderedLine = true;
            for (TextPaginator.Line line : currentPage.lines) {
                if (line.inlineImagePath != null) {
                    float topGapImg = isFirstRenderedLine ? 0f : line.extraTopPx;
                    float imgTopY = currentY + fm.top + topGapImg;
                    float imgBottomY = imgTopY + line.inlineImageH;
                    if (imgBottomY > screenLimitY + 6f) {
                        break;
                    }
                    float availImgW = maxAllowedX - startX;
                    Bitmap bmp = (imageLoader != null) ? imageLoader.loadImage(
                            line.inlineImagePath,
                            Math.max(40, Math.round(line.inlineImageW)),
                            Math.max(12, Math.round(line.inlineImageH))) : null;
                    if (bmp != null && !bmp.isRecycled()) {
                        float destX = startX + Math.max(0f, (availImgW - line.inlineImageW) / 2f);
                        drawSrcRect.set(0, 0, bmp.getWidth(), bmp.getHeight());
                        drawDstRectF.set(destX, imgTopY, destX + line.inlineImageW, imgBottomY);
                        canvas.drawBitmap(bmp, drawSrcRect, drawDstRectF, inlineImagePaint);
                        imageHitboxes.add(new ImageHitbox(new RectF(drawDstRectF), line.inlineImagePath));
                    }
                    currentY += topGapImg + line.inlineImageH + line.extraBottomPx;
                    isFirstRenderedLine = false;
                    continue;
                }

                float scaledLineHeight = lineHeight * line.fontScale;
                if (isFirstRenderedLine && line.fontScale > 1.0f) {
                    // Учитываем увеличенный ascent заголовков h1-h3 на первой строке, чтобы не залезать в верхний колонтитул на 300 DPI
                    currentY += (-fm.top) * (line.fontScale - 1.0f);
                }
                if (!isFirstRenderedLine && line.extraTopPx > 0f) {
                    currentY += line.extraTopPx;
                }
                if (currentY + (fm.bottom * line.fontScale) > screenLimitY + 4f) {
                    break; // Предотвращаем выход за пределы отведенной области
                }

                if (line.text.isEmpty()) {
                    currentY += scaledLineHeight;
                    isFirstRenderedLine = false;
                    continue;
                }

                float contentStartX = startX + line.leftInsetPx;
                float contentAvailWidth = Math.max(40f, maxAllowedX - contentStartX);
                float totalRunsWidth = measureRunsWidth(line.runs, line.fontScale);

                float lineX;
                if (line.alignment == TextPaginator.ALIGN_CENTER) {
                    lineX = contentStartX + Math.max(0f, (contentAvailWidth - totalRunsWidth) / 2f);
                } else if (line.alignment == TextPaginator.ALIGN_RIGHT) {
                    lineX = Math.max(contentStartX, maxAllowedX - totalRunsWidth);
                } else {
                    lineX = contentStartX + line.indentPx;
                }

                int drawY = Math.round(currentY);
                float lineSpanGap = Math.max(0f, scaledLineHeight - ((fm.descent - fm.ascent) * line.fontScale));
                float wordVPad = Math.max(0f, Math.min(dpToPx(2f), lineSpanGap * 0.45f));
                if (line.wordBoxes != null && !line.wordBoxes.isEmpty()) {
                    float boxTop = currentY + (fm.ascent * line.fontScale) - wordVPad;
                    float boxBot = currentY + (fm.descent * line.fontScale) + wordVPad;
                    int activeStart = (selectionAnchorOffset >= 0 && selectionFocusOffset >= 0) ? Math.min(selectionAnchorOffset, selectionFocusOffset) : -1;
                    int activeEnd = (selectionAnchorOffset >= 0 && selectionFocusOffset >= 0) ? Math.max(selectionAnchorOffset, selectionFocusOffset) : -1;
                    selectionFillPaint.setStyle(Paint.Style.FILL);
                    selectionFillPaint.setColor(isNight ? Color.rgb(90, 90, 90) : Color.rgb(190, 190, 190));
                    savedQuoteFillPaint.setStyle(Paint.Style.FILL);
                    savedQuoteFillPaint.setColor(isNight ? Color.rgb(52, 52, 52) : Color.rgb(226, 226, 226));

                    for (int wbIdx = 0; wbIdx < line.wordBoxes.size(); wbIdx++) {
                        TextPaginator.WordBox wb = line.wordBoxes.get(wbIdx);
                        RectF wRect = new RectF(lineX + wb.relStartX, boxTop, lineX + wb.relEndX, boxBot);
                        renderedWordBoxes.add(new RenderedWordBox(wRect, wb.startCharOffset, wb.endCharOffset, wb.text));

                        boolean inActiveSel = activeStart >= 0 && wb.startCharOffset < activeEnd && wb.endCharOffset > activeStart;
                        boolean inSavedQuote = !inActiveSel && isRangeInSavedQuotes(wb.startCharOffset, wb.endCharOffset);
                        if (inActiveSel || inSavedQuote) {
                            float drawRight = wRect.right;
                            if (wbIdx + 1 < line.wordBoxes.size()) {
                                TextPaginator.WordBox nextWb = line.wordBoxes.get(wbIdx + 1);
                                boolean nextMatches = inActiveSel
                                        ? (activeStart >= 0 && nextWb.startCharOffset < activeEnd && nextWb.endCharOffset > activeStart)
                                        : isRangeInSavedQuotes(nextWb.startCharOffset, nextWb.endCharOffset);
                                if (nextMatches) {
                                    drawRight = lineX + nextWb.relStartX;
                                }
                            }
                            canvas.drawRect(wRect.left, boxTop, drawRight, boxBot, inActiveSel ? selectionFillPaint : savedQuoteFillPaint);
                            if (inSavedQuote) {
                                decorPaint.setStrokeWidth(Math.max(1.5f, dpToPx(1.5f)));
                                canvas.drawLine(wRect.left, boxBot, drawRight, boxBot, decorPaint);
                            } else {
                                decorPaint.setStrokeWidth(Math.max(1.5f, dpToPx(1.5f)));
                                canvas.drawLine(wRect.left, boxTop, drawRight, boxTop, decorPaint);
                                canvas.drawLine(wRect.left, boxBot, drawRight, boxBot, decorPaint);
                            }
                        }
                    }
                }
                if (line.drawQuoteBar) {
                    decorPaint.setStrokeWidth(Math.max(2f, dpToPx(2f)));
                    float barX = startX + Math.max(4f, line.leftInsetPx * 0.42f);
                    float barTop = currentY + (fm.top * line.fontScale) * 0.85f;
                    float barBottom = currentY + (fm.bottom * line.fontScale) * 0.90f;
                    canvas.drawLine(barX, barTop, barX, barBottom, decorPaint);
                }

                boolean isJustified = (line.alignment == TextPaginator.ALIGN_JUSTIFY)
                        && line.wordSpacing > 0f
                        && !line.isLastLineOfParagraph;

                float curX = lineX;
                for (int rIdx = 0; rIdx < line.runs.size(); rIdx++) {
                    TextPaginator.LineRun run = line.runs.get(rIdx);
                    String runText = run.text;
                    if (runText.indexOf('\uFFFC') >= 0 || runText.indexOf('\uFFFD') >= 0) {
                        runText = runText.replace("\uFFFC", "").replace("\uFFFD", "");
                    }
                    if (runText.isEmpty()) continue;

                    configureRunPaint(run.style, line.fontScale, textColor);
                    Paint.FontMetrics rfm = runPaint.getFontMetrics();
                    float segStartX = curX;

                    if (isJustified && containsStretchableSpace(runText)) {
                        int segPos = 0;
                        int rLen = runText.length();
                        while (segPos < rLen) {
                            int spIdx = findNextStretchableSpace(runText, segPos);
                            if (spIdx < 0) {
                                String part = runText.substring(segPos);
                                canvas.drawText(part, Math.round(curX), drawY, runPaint);
                                collectWordFootnoteHitboxes(canvas, part, curX, drawY, runPaint, rfm);
                                curX += runPaint.measureText(part);
                                break;
                            } else {
                                if (spIdx > segPos) {
                                    String part = runText.substring(segPos, spIdx);
                                    canvas.drawText(part, Math.round(curX), drawY, runPaint);
                                    collectWordFootnoteHitboxes(canvas, part, curX, drawY, runPaint, rfm);
                                    curX += runPaint.measureText(part);
                                }
                                String spStr = String.valueOf(runText.charAt(spIdx));
                                curX += runPaint.measureText(spStr) + line.wordSpacing;
                                segPos = spIdx + 1;
                            }
                        }
                    } else {
                        canvas.drawText(runText, Math.round(curX), drawY, runPaint);
                        collectWordFootnoteHitboxes(canvas, runText, curX, drawY, runPaint, rfm);
                        curX += runPaint.measureText(runText);
                    }

                    float segEndX = curX;
                    if ((run.style & TextPaginator.STYLE_UNDERLINE) != 0 || run.linkTarget != null) {
                        float uY = drawY + Math.max(1.5f, rfm.descent * 0.45f);
                        decorPaint.setStrokeWidth(Math.max(1f, dpToPx(1f)));
                        canvas.drawLine(segStartX, uY, segEndX, uY, decorPaint);
                    }
                    if ((run.style & TextPaginator.STYLE_STRIKE) != 0) {
                        float sY = drawY + (rfm.ascent * 0.35f);
                        decorPaint.setStrokeWidth(Math.max(1f, dpToPx(1f)));
                        canvas.drawLine(segStartX, sY, segEndX, sY, decorPaint);
                    }
                    if (run.linkTarget != null && !run.linkTarget.trim().isEmpty()) {
                        float padX = dpToPx(4f);
                        float padY = Math.max(dpToPx(1f), Math.min(dpToPx(4f), scaledLineHeight * 0.16f));
                        linkHitboxes.add(new LinkHitbox(
                                new RectF(segStartX - padX * 0.5f, drawY + rfm.top - padY, segEndX + padX * 0.5f, drawY + rfm.bottom + padY),
                                run.linkTarget,
                                run.linkLabel != null ? run.linkLabel : runText
                        ));
                    }

                    if (curX > getWidth()) {
                        break;
                    }
                }

                currentY += scaledLineHeight + line.extraBottomPx;
                isFirstRenderedLine = false;
            }
        }

        // 2. Нижний колонтитул: Слева — время и заряд батареи; Справа — только сквозная страница всей книги и процент
        Paint.FontMetrics ffm = footerPaint.getFontMetrics();
        int offsetDp = (config != null) ? config.getFooterBottomOffsetDp() : 16;
        float bottomSafePx = Math.max(dpToPx(offsetDp), config != null ? config.getPaddingBottomPx() : 0f);
        float footerY = getHeight() - bottomSafePx - Math.max(0f, ffm.bottom);
        int drawFooterY = Math.round(footerY);

        String leftStatus = getStatusTimeAndBattery();
        if (!leftStatus.isEmpty()) {
            canvas.drawText(leftStatus, config.getPaddingLeftPx(), drawFooterY, footerPaint);
        }

        String pageInfo = "Стр. " + globalPageIndex + " из " + totalBookPages
                + String.format(java.util.Locale.getDefault(), " (%.0f%%)", globalPercent);
        float leftWidth = footerPaint.measureText(leftStatus);
        float availFooterW = getWidth() - config.getPaddingLeftPx() - config.getPaddingRightPx();
        String compactPageInfo = globalPageIndex + "/" + totalBookPages
                + String.format(java.util.Locale.getDefault(), " (%.0f%%)", globalPercent);

        if (drawRemBottomCenter) {
            float fullRightW = footerPaint.measureText(pageInfo);
            float compRightW = footerPaint.measureText(compactPageInfo);
            String useRight = (leftWidth + fullRightW + footerPaint.measureText(remCompactText) + 28f <= availFooterW)
                    ? pageInfo : compactPageInfo;
            float useRightW = useRight.equals(pageInfo) ? fullRightW : compRightW;
            float freeCenterW = availFooterW - leftWidth - useRightW - 24f;
            String centerText = "";
            if (freeCenterW >= footerPaint.measureText(remFullText)) {
                centerText = remFullText;
            } else if (freeCenterW >= footerPaint.measureText(remCompactText)) {
                centerText = remCompactText;
            } else if (freeCenterW >= footerPaint.measureText(remMinimalText)) {
                centerText = remMinimalText;
            }
            if (!centerText.isEmpty()) {
                float cStart = config.getPaddingLeftPx() + leftWidth + 12f;
                float cEnd = getWidth() - config.getPaddingRightPx() - useRightW - 12f;
                float cw = footerPaint.measureText(centerText);
                float cx = cStart + Math.max(0f, ((cEnd - cStart) - cw) / 2f);
                canvas.drawText(centerText, Math.round(cx), drawFooterY, footerPaint);
            }
            pageInfo = useRight;
        } else if (drawRemBottomRight) {
            String fullSuffix = " · " + remFullText;
            String compactSuffix = " · " + remCompactText;
            String minSuffix = " · " + remMinimalText;
            String cand1 = pageInfo + fullSuffix;
            String cand2 = compactPageInfo + fullSuffix;
            String cand3 = compactPageInfo + compactSuffix;
            String cand4 = compactPageInfo + minSuffix;
            if (leftWidth + footerPaint.measureText(cand1) + 16f <= availFooterW) {
                pageInfo = cand1;
            } else if (leftWidth + footerPaint.measureText(cand2) + 16f <= availFooterW) {
                pageInfo = cand2;
            } else if (leftWidth + footerPaint.measureText(cand3) + 16f <= availFooterW) {
                pageInfo = cand3;
            } else if (leftWidth + footerPaint.measureText(cand4) + 16f <= availFooterW) {
                pageInfo = cand4;
            } else {
                pageInfo = compactPageInfo;
            }
        } else if (leftWidth + footerPaint.measureText(pageInfo) + 16f > availFooterW) {
            // Компактный формат для крупных шрифтов или узких экранов
            pageInfo = compactPageInfo;
        }
        float pageInfoWidth = footerPaint.measureText(pageInfo);

        // Страница и процент справа с привязкой к физической сетке пикселей
        int drawFooterX = Math.round(getWidth() - config.getPaddingRightPx() - pageInfoWidth);
        canvas.drawText(pageInfo, drawFooterX, drawFooterY, footerPaint);

        // 3. Временный контрастный HUD подсветки при вертикальном свайпе по краю экрана (без анимации для E-Ink)
        if (brightnessHudText != null && !brightnessHudText.isEmpty()) {
            drawBrightnessHud(canvas, brightnessHudText, isNight);
        }
    }

    private void configureRunPaint(int style, float fontScale, int textColor) {
        runPaint.set(textPaint);
        runPaint.setColor(textColor);
        runPaint.setTextSize(textPaint.getTextSize() * fontScale);

        boolean bold = (style & TextPaginator.STYLE_BOLD) != 0;
        boolean italic = (style & TextPaginator.STYLE_ITALIC) != 0;
        boolean mono = (style & TextPaginator.STYLE_MONO) != 0;

        if (mono) {
            int tfStyle = (bold && italic) ? Typeface.BOLD_ITALIC
                    : (bold ? Typeface.BOLD : (italic ? Typeface.ITALIC : Typeface.NORMAL));
            runPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, tfStyle));
            return;
        }

        boolean useEpub = (config != null && config.isUseEpubFonts());
        if (useEpub) {
            if (bold && italic && epubBoldItalicTf != null) {
                runPaint.setTypeface(epubBoldItalicTf);
                return;
            }
            if (bold && epubBoldTf != null) {
                runPaint.setTypeface(epubBoldTf);
                if (italic && !epubBoldTf.isItalic()) {
                    runPaint.setTextSkewX(-0.22f);
                }
                return;
            }
            if (italic && epubItalicTf != null) {
                runPaint.setTypeface(epubItalicTf);
                if (bold && !epubItalicTf.isBold()) {
                    runPaint.setFakeBoldText(true);
                }
                return;
            }
            if (epubRegularTf != null) {
                int tfStyle = (bold && italic) ? Typeface.BOLD_ITALIC
                        : (bold ? Typeface.BOLD : (italic ? Typeface.ITALIC : Typeface.NORMAL));
                Typeface derived = Typeface.create(epubRegularTf, tfStyle);
                runPaint.setTypeface(derived);
                if (bold && derived.getStyle() != Typeface.BOLD && derived.getStyle() != Typeface.BOLD_ITALIC) {
                    runPaint.setFakeBoldText(true);
                }
                if (italic && !derived.isItalic()) {
                    runPaint.setTextSkewX(-0.22f);
                }
                return;
            }
        }

        if (!useEpub && (customBoldTf != null || customItalicTf != null || customBoldItalicTf != null)) {
            if (bold && italic && customBoldItalicTf != null) {
                runPaint.setTypeface(customBoldItalicTf);
                return;
            }
            if (bold && customBoldTf != null) {
                runPaint.setTypeface(customBoldTf);
                if (italic && !customBoldTf.isItalic()) {
                    runPaint.setTextSkewX(-0.22f);
                }
                return;
            }
            if (italic && customItalicTf != null) {
                runPaint.setTypeface(customItalicTf);
                if (bold && !customItalicTf.isBold()) {
                    runPaint.setFakeBoldText(true);
                }
                return;
            }
        }

        if (baseBookTypeface != null) {
            int wantStyle = baseBookTypeface.getStyle();
            if (bold) wantStyle |= Typeface.BOLD;
            if (italic) wantStyle |= Typeface.ITALIC;
            if (wantStyle != baseBookTypeface.getStyle()) {
                Typeface derived = Typeface.create(baseBookTypeface, wantStyle);
                runPaint.setTypeface(derived);
                if (bold && !derived.isBold()) {
                    runPaint.setFakeBoldText(true);
                }
                if (italic && !derived.isItalic()) {
                    runPaint.setTextSkewX(-0.22f);
                }
            } else {
                runPaint.setTypeface(baseBookTypeface);
            }
        } else {
            int tfStyle = (bold && italic) ? Typeface.BOLD_ITALIC
                    : (bold ? Typeface.BOLD : (italic ? Typeface.ITALIC : Typeface.NORMAL));
            runPaint.setTypeface(Typeface.defaultFromStyle(tfStyle));
        }
    }

    private float measureRunsWidth(List<TextPaginator.LineRun> runs, float fontScale) {
        if (runs == null || runs.isEmpty()) return 0f;
        int color = textPaint.getColor();
        float total = 0f;
        for (int i = 0; i < runs.size(); i++) {
            TextPaginator.LineRun r = runs.get(i);
            configureRunPaint(r.style, fontScale, color);
            total += runPaint.measureText(r.text);
        }
        return total;
    }

    private String resolveFootnoteText(String marker) {
        if (footnotesMap == null || footnotesMap.isEmpty() || marker == null) {
            return null;
        }
        String scopedKey = "ch:" + currentChapterIndex + "|" + marker;
        String text = footnotesMap.get(scopedKey);
        if (text != null && !text.isEmpty()) {
            return text;
        }
        String suffix = "|" + marker;
        for (String k : footnotesMap.keySet()) {
            if (k != null && k.startsWith("ch:") && k.endsWith(suffix)) {
                // Маркер с таким номером закреплён за другой главой: избегаем ложного совпадения
                return null;
            }
        }
        return footnotesMap.get(marker);
    }

    private void collectWordFootnoteHitboxes(Canvas canvas, String segment, float segmentX, int baselineY, Paint paint, Paint.FontMetrics fm) {
        if (footnotesMap == null || footnotesMap.isEmpty() || segment == null || segment.indexOf('[') < 0) {
            return;
        }
        Matcher m = FOOTNOTE_MARKER_PATTERN.matcher(segment);
        float hitPad = dpToPx(10f);
        float topY = baselineY + fm.ascent - hitPad;
        float bottomY = baselineY + fm.descent + hitPad;
        float underlineY = baselineY + Math.max(2f, dpToPx(2f));
        while (m.find()) {
            String marker = m.group(0);
            String noteText = resolveFootnoteText(marker);
            if (noteText == null || noteText.isEmpty()) continue;

            float preW = paint.measureText(segment, 0, m.start());
            float markerW = paint.measureText(segment, m.start(), m.end());
            float left = segmentX + preW;
            float right = left + markerW;
            canvas.drawLine(left, underlineY, right, underlineY, footnoteUnderlinePaint);
            footnoteHitboxes.add(new FootnoteHitbox(
                    new RectF(left - hitPad, topY, right + hitPad, bottomY),
                    marker,
                    noteText
            ));
        }
    }

    private void drawBrightnessHud(Canvas canvas, String label, boolean isNight) {
        brightnessHudTextPaint.setTextSize(spToPx(14));
        brightnessHudTextPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        brightnessHudTextPaint.setColor(isNight ? Color.WHITE : Color.BLACK);
        float textW = brightnessHudTextPaint.measureText(label);
        Paint.FontMetrics fm = brightnessHudTextPaint.getFontMetrics();
        float textH = fm.descent - fm.ascent;
        float padH = dpToPx(14f);
        float padV = dpToPx(8f);
        float boxW = textW + padH * 2f;
        float boxH = textH + padV * 2f;
        float left = (getWidth() - boxW) * 0.5f;
        float top = Math.max(dpToPx(28f), (config != null ? config.getPaddingTopPx() + dpToPx(22f) : dpToPx(28f)));
        RectF rect = new RectF(left, top, left + boxW, top + boxH);

        brightnessHudBgPaint.setStyle(Paint.Style.FILL);
        brightnessHudBgPaint.setColor(isNight ? Color.BLACK : Color.WHITE);
        brightnessHudBorderPaint.setStyle(Paint.Style.STROKE);
        brightnessHudBorderPaint.setStrokeWidth(Math.max(2f, dpToPx(1.5f)));
        brightnessHudBorderPaint.setColor(isNight ? Color.WHITE : Color.BLACK);

        canvas.drawRect(rect, brightnessHudBgPaint);
        canvas.drawRect(rect, brightnessHudBorderPaint);
        canvas.drawText(label, left + padH, top + padV - fm.ascent, brightnessHudTextPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        float width = getWidth();
        float height = getHeight();
        switch (event.getAction()) {
            case MotionEvent.ACTION_DOWN:
                touchDownX = event.getX();
                touchDownY = event.getY();
                touchDownTime = System.currentTimeMillis();
                touchIgnoredSystemEdge = false;
                touchMovedBeyondTapSlop = false;
                isEdgeBrightnessDragging = false;
                touchStartedInLeftEdge = edgeBrightnessEnabled && width > 0 && touchDownX <= width * 0.10f;
                touchStartedInRightEdge = edgeBrightnessEnabled && width > 0 && touchDownX >= width * 0.90f;
                dragStartLightLevel = touchStartedInLeftEdge ? warmLightLevel : coldLightLevel;
                lastDispatchedLightLevel = -1;
                removeCallbacks(longPressRunnable);
                if (textSelectionListener != null && !renderedWordBoxes.isEmpty() && touchDownY > dpToPx(24f)) {
                    postDelayed(longPressRunnable, 480L);
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (touchIgnoredSystemEdge) {
                    return true;
                }
                if (!isSelectingText && ReaderGestureFilter.isTopSystemShadeSwipe(
                        touchDownX, touchDownY, event.getX(), event.getY(), dpToPx(32f), dpToPx(12f))) {
                    touchIgnoredSystemEdge = true;
                    isEdgeBrightnessDragging = false;
                    removeCallbacks(longPressRunnable);
                    return true;
                }
                if (!ReaderGestureFilter.isTapWithinSlop(event.getX() - touchDownX, event.getY() - touchDownY, dpToPx(18f))) {
                    touchMovedBeyondTapSlop = true;
                }
                if (isSelectingText) {
                    RenderedWordBox hovered = findWordBoxAtOrNear(event.getX(), event.getY(), dpToPx(32f));
                    if (hovered != null) {
                        int baseStart = anchorWordStart >= 0 ? anchorWordStart : selectionAnchorOffset;
                        int baseEnd = anchorWordEnd >= 0 ? anchorWordEnd : selectionFocusOffset;
                        int newAnchor;
                        int newFocus;
                        if (hovered.startOffset >= baseStart) {
                            newAnchor = baseStart;
                            newFocus = Math.max(baseEnd, hovered.endOffset);
                        } else {
                            newAnchor = baseEnd;
                            newFocus = hovered.startOffset;
                        }
                        if (newAnchor != selectionAnchorOffset || newFocus != selectionFocusOffset) {
                            selectionAnchorOffset = newAnchor;
                            selectionFocusOffset = newFocus;
                            invalidate();
                        }
                    }
                    return true;
                }
                if (Math.abs(event.getX() - touchDownX) > dpToPx(14f) || Math.abs(event.getY() - touchDownY) > dpToPx(14f)) {
                    removeCallbacks(longPressRunnable);
                }
                if (edgeBrightnessEnabled && (touchStartedInLeftEdge || touchStartedInRightEdge) && height > 0) {
                    float moveX = event.getX();
                    float moveY = event.getY();
                    float dx = moveX - touchDownX;
                    float dy = moveY - touchDownY;
                    float edgeThresholdPx = Math.max(24f, dpToPx(20f));
                    if (!isEdgeBrightnessDragging) {
                        boolean stillInEdge = touchStartedInLeftEdge
                                ? (moveX <= width * 0.16f)
                                : (moveX >= width * 0.84f);
                        if (stillInEdge && Math.abs(dy) >= edgeThresholdPx && Math.abs(dy) > Math.abs(dx) * 1.8f) {
                            isEdgeBrightnessDragging = true;
                            removeCallbacks(hideBrightnessHudRunnable);
                        }
                    }
                    if (isEdgeBrightnessDragging) {
                        float sensitivityPx = Math.max(dpToPx(180f), height * 0.55f);
                        int deltaPct = Math.round((-dy / sensitivityPx) * 100f);
                        int nextLevel = Math.max(0, Math.min(100, dragStartLightLevel + deltaPct));
                        if (touchStartedInLeftEdge) {
                            warmLightLevel = nextLevel;
                            brightnessHudText = "Тёплый свет: " + nextLevel + "%";
                        } else {
                            coldLightLevel = nextLevel;
                            brightnessHudText = "Холодный свет: " + nextLevel + "%";
                        }
                        if (edgeBrightnessListener != null && (lastDispatchedLightLevel < 0 || Math.abs(nextLevel - lastDispatchedLightLevel) >= 2)) {
                            lastDispatchedLightLevel = nextLevel;
                            edgeBrightnessListener.onEdgeBrightnessChanged(touchStartedInLeftEdge, nextLevel);
                        }
                        invalidate();
                        return true;
                    }
                }
                return true;

            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPressRunnable);
                touchIgnoredSystemEdge = false;
                touchMovedBeyondTapSlop = false;
                if (isSelectingText) {
                    clearSelection();
                }
                if (isEdgeBrightnessDragging) {
                    isEdgeBrightnessDragging = false;
                    postDelayed(hideBrightnessHudRunnable, 1200L);
                }
                return true;

            case MotionEvent.ACTION_UP:
                removeCallbacks(longPressRunnable);
                if (touchIgnoredSystemEdge) {
                    touchIgnoredSystemEdge = false;
                    touchMovedBeyondTapSlop = false;
                    return true;
                }
                if (isSelectingText) {
                    isSelectingText = false;
                    dispatchSelectedText();
                    return true;
                }
                float upX = event.getX();
                float upY = event.getY();
                if (isEdgeBrightnessDragging) {
                    isEdgeBrightnessDragging = false;
                    if (edgeBrightnessListener != null) {
                        int finalLevel = touchStartedInLeftEdge ? warmLightLevel : coldLightLevel;
                        edgeBrightnessListener.onEdgeBrightnessChanged(touchStartedInLeftEdge, finalLevel);
                    }
                    postDelayed(hideBrightnessHudRunnable, 1200L);
                    return true;
                }
                float deltaX = upX - touchDownX;
                float deltaY = upY - touchDownY;
                long duration = System.currentTimeMillis() - touchDownTime;
                boolean wasTapWithinSlop = !touchMovedBeyondTapSlop
                        && ReaderGestureFilter.isTapWithinSlop(deltaX, deltaY, dpToPx(18f));
                touchMovedBeyondTapSlop = false;

                if (interactionListener != null) {
                    // 1. Определение горизонтального свайпа (смещение >= 35px, горизонталь преобладает над вертикалью)
                    if (ReaderGestureFilter.isHorizontalPageSwipe(deltaX, deltaY, 35f)) {
                        if (deltaX < 0) {
                            // Свайп справа налево -> Следующая страница (Вперед)
                            interactionListener.onPageForward();
                        } else {
                            // Свайп слева направо -> Предыдущая страница (Назад)
                            interactionListener.onPageBackward();
                        }
                    } else if (duration < 700 && wasTapWithinSlop) {
                        // 1.1 Проверка попадания в кликабельную сноску или гиперссылку ДО зон перелистывания (не теряя страницу)
                        float tapSlop = dpToPx(16f);
                        if (Math.abs(deltaX) < tapSlop && Math.abs(deltaY) < tapSlop) {
                            if (footnoteTapListener != null) {
                                for (int i = 0; i < footnoteHitboxes.size(); i++) {
                                    FootnoteHitbox hb = footnoteHitboxes.get(i);
                                    if (hb.bounds.contains(upX, upY)) {
                                        footnoteTapListener.onFootnoteTap(hb.marker, hb.noteText);
                                        return true;
                                    }
                                }
                            }
                            if (linkTapListener != null) {
                                for (int i = 0; i < linkHitboxes.size(); i++) {
                                    LinkHitbox lhb = linkHitboxes.get(i);
                                    if (lhb.bounds.contains(upX, upY)) {
                                        linkTapListener.onLinkTap(lhb.target, lhb.label);
                                        return true;
                                    }
                                }
                            }
                            if (imageTapListener != null) {
                                for (int i = imageHitboxes.size() - 1; i >= 0; i--) {
                                    ImageHitbox ihb = imageHitboxes.get(i);
                                    if (ihb.bounds.contains(upX, upY)) {
                                        imageTapListener.onImageTap(ihb.imagePath);
                                        return true;
                                    }
                                }
                            }
                        }

                        String tapMode = (config != null) ? config.getTapZoneMode() : "standard";
                        if ("left_handed".equalsIgnoreCase(tapMode)) {
                            // Режим «Для левшей»: левый край делится по вертикали:
                            // верхние 30% и нижние 30% слева -> Вперед; центр слева (40%) -> Назад!
                            if (upX < width * 0.35f) {
                                if (upY < height * 0.30f || upY > height * 0.70f) {
                                    interactionListener.onPageForward();
                                } else {
                                    interactionListener.onPageBackward();
                                }
                            } else if (upX > width * 0.70f) {
                                interactionListener.onPageForward();
                            } else {
                                interactionListener.onCenterTap();
                            }
                        } else if ("top_back_bottom_fwd".equalsIgnoreCase(tapMode)) {
                            // Верхние 30% -> Назад, Нижние 40% -> Вперед, Центр -> Меню
                            if (upY < height * 0.30f) {
                                interactionListener.onPageBackward();
                            } else if (upY > height * 0.60f) {
                                interactionListener.onPageForward();
                            } else {
                                interactionListener.onCenterTap();
                            }
                        } else if ("custom_3x3".equalsIgnoreCase(tapMode) && config != null) {
                            int col = (upX < width * 0.3333f) ? 0 : (upX < width * 0.6667f ? 1 : 2);
                            int row = (upY < height * 0.3333f) ? 0 : (upY < height * 0.6667f ? 1 : 2);
                            String action = config.getCustomTapActionAt(row, col);
                            dispatchCustomTapAction(action);
                        } else {
                            // 2. Стандартный тап по зонам (левые 30% Назад, правые 30% Вперед, центр 40% Меню)
                            if (upX < width * 0.30f) {
                                interactionListener.onPageBackward();
                            } else if (upX > width * 0.70f) {
                                interactionListener.onPageForward();
                            } else {
                                interactionListener.onCenterTap();
                            }
                        }
                    }
                }
                return true;
        }
        return true;
    }

    private void addFullPageImageHitbox(RectF drawnRect, String imagePath) {
        if (drawnRect == null || imagePath == null || imagePath.isEmpty()) return;
        float minLeft = getWidth() * 0.25f;
        float maxRight = getWidth() * 0.75f;
        RectF hitRect = new RectF(
                Math.max(drawnRect.left, minLeft),
                drawnRect.top,
                Math.min(drawnRect.right, maxRight),
                drawnRect.bottom
        );
        float minSide = dpToPx(24f);
        if (hitRect.width() > minSide && hitRect.height() > minSide) {
            imageHitboxes.add(new ImageHitbox(hitRect, imagePath));
        }
    }

    private void dispatchCustomTapAction(String action) {
        if ("prev".equalsIgnoreCase(action)) {
            if (interactionListener != null) interactionListener.onPageBackward();
        } else if ("next".equalsIgnoreCase(action)) {
            if (interactionListener != null) interactionListener.onPageForward();
        } else if ("menu".equalsIgnoreCase(action)) {
            if (interactionListener != null) interactionListener.onCenterTap();
        } else if ("toc".equalsIgnoreCase(action)) {
            if (extraTapActionListener != null) extraTapActionListener.onOpenToc();
        } else if ("bookmark".equalsIgnoreCase(action)) {
            if (extraTapActionListener != null) extraTapActionListener.onToggleBookmark();
        } else if ("refresh".equalsIgnoreCase(action)) {
            if (extraTapActionListener != null) extraTapActionListener.onForceRefresh();
        }
    }

    private boolean isRangeInSavedQuotes(int startOffset, int endOffset) {
        if (chapterQuotes.isEmpty()) return false;
        for (int i = 0; i < chapterQuotes.size(); i++) {
            Quote q = chapterQuotes.get(i);
            if (q == null) continue;
            if (q.endOffset > startOffset && q.startOffset < endOffset) {
                return true;
            }
        }
        return false;
    }

    private RenderedWordBox findWordBoxAtOrNear(float x, float y, float maxRadiusPx) {
        if (renderedWordBoxes.isEmpty()) return null;
        for (int i = 0; i < renderedWordBoxes.size(); i++) {
            RenderedWordBox b = renderedWordBoxes.get(i);
            if (x >= b.rect.left - dpToPx(3f) && x <= b.rect.right + dpToPx(3f)
                    && y >= b.rect.top - dpToPx(3f) && y <= b.rect.bottom + dpToPx(3f)) {
                return b;
            }
        }
        RenderedWordBox best = null;
        float bestDist = maxRadiusPx * maxRadiusPx;
        for (int i = 0; i < renderedWordBoxes.size(); i++) {
            RenderedWordBox b = renderedWordBoxes.get(i);
            float cy = (b.rect.top + b.rect.bottom) * 0.5f;
            float dy = y - cy;
            float dx = (x < b.rect.left) ? (b.rect.left - x) : ((x > b.rect.right) ? (x - b.rect.right) : 0f);
            float distSq = dx * dx + (dy * dy * 2.2f);
            if (distSq < bestDist) {
                bestDist = distSq;
                best = b;
            }
        }
        return best;
    }

    private void dispatchSelectedText() {
        if (textSelectionListener == null || selectionAnchorOffset < 0 || selectionFocusOffset < 0) {
            clearSelection();
            return;
        }
        int selStart = Math.min(selectionAnchorOffset, selectionFocusOffset);
        int selEnd = Math.max(selectionAnchorOffset, selectionFocusOffset);
        StringBuilder sb = new StringBuilder();
        RenderedWordBox prevBox = null;
        for (int i = 0; i < renderedWordBoxes.size(); i++) {
            RenderedWordBox b = renderedWordBoxes.get(i);
            if (b.startOffset < selEnd && b.endOffset > selStart && b.text != null) {
                if (prevBox != null && prevBox.endOffset == b.startOffset && prevBox.text != null && !prevBox.text.isEmpty()) {
                    String prevTxt = prevBox.text;
                    int prevSpan = Math.max(0, prevBox.endOffset - prevBox.startOffset);
                    if (prevTxt.endsWith("-") && prevSpan < prevTxt.length() && sb.length() > 0 && sb.charAt(sb.length() - 1) == '-') {
                        // Перенос слова при вёрстке: убираем синтетический висячий дефис и склеиваем части слова
                        sb.setLength(sb.length() - 1);
                    } else if (!(prevTxt.endsWith("-") && prevSpan == prevTxt.length())) {
                        sb.append(' ');
                    }
                } else if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(b.text);
                prevBox = b;
            }
        }
        String text = sb.toString().trim();
        if (text.isEmpty()) {
            clearSelection();
            return;
        }
        textSelectionListener.onTextSelected(text, selStart, selEnd);
    }

    private float spToPx(int sp) {
        return sp * getResources().getDisplayMetrics().scaledDensity;
    }

    private float dpToPx(float dp) {
        return dp * getResources().getDisplayMetrics().density;
    }
}
