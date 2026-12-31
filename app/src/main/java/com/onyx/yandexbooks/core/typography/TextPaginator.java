package com.onyx.yandexbooks.core.typography;

import android.graphics.Paint;
import android.graphics.Typeface;

import com.onyx.yandexbooks.core.epub.EpubFormatting;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Математический пагинатор страниц для E-Ink экрана.
 * Поддерживает гибридное форматирование EPUB (жирный/курсив/подчёркивание/зачёркивание/моноширинный,
 * заголовки h1-h6, выравнивание, цитаты с отбивкой, принудительные разрывы страниц,
 * кликабельные внутренние и внешние ссылки), переносы слов TeX, красную строку
 * и выравнивание по ширине с точной высотой каждой строки.
 */
public class TextPaginator {

    public static final int STYLE_NORMAL = 0;
    public static final int STYLE_BOLD = 1;
    public static final int STYLE_ITALIC = 2;
    public static final int STYLE_UNDERLINE = 4;
    public static final int STYLE_STRIKE = 8;
    public static final int STYLE_MONO = 16;

    public static final int ALIGN_LEFT = 0;
    public static final int ALIGN_CENTER = 1;
    public static final int ALIGN_RIGHT = 2;
    public static final int ALIGN_JUSTIFY = 3;

    public interface ImageDimensionProvider {
        int[] getImageDimensions(String imagePath);
    }

    private static final Pattern BARE_URL_PATTERN = Pattern.compile("(https?://[^\\s<>()\\[\\]{}\"']+)");

    public static class LineRun {
        public final String text;
        public final int style;
        public final String linkTarget;
        public final String linkLabel;

        public LineRun(String text, int style, String linkTarget, String linkLabel) {
            this.text = text != null ? text : "";
            this.style = style;
            this.linkTarget = linkTarget;
            this.linkLabel = linkLabel;
        }
    }

    public static class WordBox {
        public final float relStartX;
        public final float relEndX;
        public final int startCharOffset;
        public final int endCharOffset;
        public final String text;

        public WordBox(float relStartX, float relEndX, int startCharOffset, int endCharOffset, String text) {
            this.relStartX = relStartX;
            this.relEndX = relEndX;
            this.startCharOffset = startCharOffset;
            this.endCharOffset = endCharOffset;
            this.text = text != null ? text : "";
        }
    }

    public static class Line {
        public final String text;
        public final boolean isParagraphStart;
        public final boolean isLastLineOfParagraph;
        public final float wordSpacing;
        public final int alignment;
        public final float fontScale;
        public final float indentPx;
        public final float leftInsetPx;
        public final boolean drawQuoteBar;
        public final float extraTopPx;
        public final float extraBottomPx;
        public final List<LineRun> runs;
        public final List<WordBox> wordBoxes;
        public final String inlineImagePath;
        public final float inlineImageW;
        public final float inlineImageH;

        public Line(String text, boolean isParagraphStart, boolean isLastLineOfParagraph, float wordSpacing) {
            this(text, isParagraphStart, isLastLineOfParagraph, wordSpacing,
                    isLastLineOfParagraph ? ALIGN_LEFT : ALIGN_JUSTIFY,
                    1.0f, 0f, 0f, false, 0f, 0f, null, null, null, 0f, 0f);
        }

        public Line(String rawMarker, String inlineImagePath, float inlineImageW, float inlineImageH, float extraTopPx, float extraBottomPx) {
            this(rawMarker, false, true, 0f, ALIGN_CENTER, 1.0f, 0f, 0f, false,
                    extraTopPx, extraBottomPx, Collections.<LineRun>emptyList(), Collections.<WordBox>emptyList(),
                    inlineImagePath, inlineImageW, inlineImageH);
        }

        public Line(
                String text,
                boolean isParagraphStart,
                boolean isLastLineOfParagraph,
                float wordSpacing,
                int alignment,
                float fontScale,
                float indentPx,
                float leftInsetPx,
                boolean drawQuoteBar,
                float extraTopPx,
                float extraBottomPx,
                List<LineRun> runs
        ) {
            this(text, isParagraphStart, isLastLineOfParagraph, wordSpacing,
                    alignment, fontScale, indentPx, leftInsetPx, drawQuoteBar,
                    extraTopPx, extraBottomPx, runs, null, null, 0f, 0f);
        }

        public Line(
                String text,
                boolean isParagraphStart,
                boolean isLastLineOfParagraph,
                float wordSpacing,
                int alignment,
                float fontScale,
                float indentPx,
                float leftInsetPx,
                boolean drawQuoteBar,
                float extraTopPx,
                float extraBottomPx,
                List<LineRun> runs,
                List<WordBox> wordBoxes
        ) {
            this(text, isParagraphStart, isLastLineOfParagraph, wordSpacing,
                    alignment, fontScale, indentPx, leftInsetPx, drawQuoteBar,
                    extraTopPx, extraBottomPx, runs, wordBoxes, null, 0f, 0f);
        }

        public Line(
                String text,
                boolean isParagraphStart,
                boolean isLastLineOfParagraph,
                float wordSpacing,
                int alignment,
                float fontScale,
                float indentPx,
                float leftInsetPx,
                boolean drawQuoteBar,
                float extraTopPx,
                float extraBottomPx,
                List<LineRun> runs,
                List<WordBox> wordBoxes,
                String inlineImagePath,
                float inlineImageW,
                float inlineImageH
        ) {
            this.text = text != null ? text : "";
            this.isParagraphStart = isParagraphStart;
            this.isLastLineOfParagraph = isLastLineOfParagraph;
            this.wordSpacing = wordSpacing;
            this.alignment = alignment;
            this.fontScale = fontScale > 0f ? fontScale : 1.0f;
            this.indentPx = indentPx;
            this.leftInsetPx = leftInsetPx;
            this.drawQuoteBar = drawQuoteBar;
            this.extraTopPx = extraTopPx;
            this.extraBottomPx = extraBottomPx;
            this.runs = runs != null ? runs : Collections.singletonList(new LineRun(this.text, STYLE_NORMAL, null, null));
            this.wordBoxes = wordBoxes != null ? wordBoxes : Collections.<WordBox>emptyList();
            this.inlineImagePath = inlineImagePath;
            this.inlineImageW = inlineImageW;
            this.inlineImageH = inlineImageH;
        }
    }

    public static class Page {
        public final int pageIndex;
        public final List<Line> lines;
        public final int startCharOffset;
        public final int endCharOffset;

        public Page(int pageIndex, List<Line> lines, int startCharOffset, int endCharOffset) {
            this.pageIndex = pageIndex;
            this.lines = lines;
            this.startCharOffset = startCharOffset;
            this.endCharOffset = endCharOffset;
        }
    }

    private static final class WordPiece {
        String text;
        final int style;
        final String linkTarget;
        final String linkLabel;

        WordPiece(String text, int style, String linkTarget, String linkLabel) {
            this.text = text;
            this.style = style;
            this.linkTarget = linkTarget;
            this.linkLabel = linkLabel;
        }

        WordPiece copyWithText(String newText) {
            return new WordPiece(newText, style, linkTarget, linkLabel);
        }
    }

    private static final class WordToken {
        final List<WordPiece> pieces = new ArrayList<>();
        final StringBuilder plain = new StringBuilder();
        float cachedWidth = -1f;
        float cachedScale = -1f;
        int rawStart = -1;
        int rawEnd = -1;

        void addPiece(String txt, int style, String linkTarget, String linkLabel) {
            if (txt == null || txt.isEmpty()) return;
            cachedWidth = -1f;
            if (!pieces.isEmpty()) {
                WordPiece prev = pieces.get(pieces.size() - 1);
                boolean sameLink = (prev.linkTarget == null ? linkTarget == null : prev.linkTarget.equals(linkTarget));
                if (prev.style == style && sameLink) {
                    prev.text = prev.text + txt;
                    plain.append(txt);
                    return;
                }
            }
            pieces.add(new WordPiece(txt, style, linkTarget, linkLabel));
            plain.append(txt);
        }

        boolean isEmpty() {
            return plain.length() == 0;
        }

        String getPlainText() {
            return plain.toString();
        }
    }

    public static class StyleMeasurer implements TeXHyphenator.TextWidthMeasurer {
        private final Paint workPaint;
        private final Typeface baseTypeface;
        private final Typeface explicitBoldTf;
        private final Typeface explicitItalicTf;
        private final Typeface explicitBoldItalicTf;
        private final float baseTextSize;
        private final float baseFmTop;
        private final float baseFmBottom;
        private final boolean baseFakeBold;
        private final Typeface[] derivedCache = new Typeface[8];
        private final HashMap<String, Float> textWidthCache = new HashMap<>(512);
        private int currentStyle = -1;
        private float currentScale = -1f;
        private float cachedSpaceWidth = -1f;

        protected StyleMeasurer() {
            this.workPaint = null;
            this.baseTextSize = 18f;
            this.baseFmTop = -17.16f;
            this.baseFmBottom = 4.84f;
            this.baseFakeBold = false;
            this.baseTypeface = null;
            this.explicitBoldTf = null;
            this.explicitItalicTf = null;
            this.explicitBoldItalicTf = null;
        }

        public StyleMeasurer(Paint templatePaint) {
            this(templatePaint, null, null, null);
        }

        public StyleMeasurer(Paint templatePaint, Typeface boldTf, Typeface italicTf, Typeface boldItalicTf) {
            this.workPaint = new Paint(templatePaint);
            this.baseTextSize = templatePaint.getTextSize();
            Paint.FontMetrics fm = templatePaint.getFontMetrics();
            this.baseFmTop = fm.top;
            this.baseFmBottom = fm.bottom;
            this.baseFakeBold = templatePaint.isFakeBoldText();
            this.workPaint.setTextSize(this.baseTextSize);
            Typeface tf = null;
            try {
                tf = templatePaint.getTypeface();
            } catch (Throwable ignored) {}
            this.baseTypeface = tf;
            this.explicitBoldTf = boldTf;
            this.explicitItalicTf = italicTf;
            this.explicitBoldItalicTf = boldItalicTf;
        }

        private Typeface getCachedTypeface(boolean bold, boolean italic, boolean mono) {
            int slot = (mono ? 4 : 0) | (italic ? 2 : 0) | (bold ? 1 : 0);
            Typeface cached = derivedCache[slot];
            if (cached != null) {
                return cached;
            }
            Typeface resolved = null;
            if (mono) {
                int tfStyle = (bold && italic) ? Typeface.BOLD_ITALIC : (bold ? Typeface.BOLD : (italic ? Typeface.ITALIC : Typeface.NORMAL));
                resolved = Typeface.create(Typeface.MONOSPACE, tfStyle);
            } else {
                if (bold && italic && explicitBoldItalicTf != null) resolved = explicitBoldItalicTf;
                else if (bold && explicitBoldTf != null) resolved = explicitBoldTf;
                else if (italic && explicitItalicTf != null) resolved = explicitItalicTf;

                if (resolved == null && baseTypeface != null) {
                    int wantStyle = baseTypeface.getStyle();
                    if (bold) wantStyle |= Typeface.BOLD;
                    if (italic) wantStyle |= Typeface.ITALIC;
                    if (wantStyle != baseTypeface.getStyle()) {
                        resolved = Typeface.create(baseTypeface, wantStyle);
                    } else {
                        resolved = baseTypeface;
                    }
                } else if (resolved == null) {
                    int tfStyle = (bold && italic) ? Typeface.BOLD_ITALIC : (bold ? Typeface.BOLD : (italic ? Typeface.ITALIC : Typeface.NORMAL));
                    resolved = Typeface.defaultFromStyle(tfStyle);
                }
            }
            derivedCache[slot] = resolved;
            return resolved;
        }

        protected void prepare(int style, float fontScale) {
            if (workPaint == null) {
                currentStyle = style;
                currentScale = fontScale;
                return;
            }
            if (style == currentStyle && Math.abs(fontScale - currentScale) < 0.001f) {
                return;
            }
            if (Math.abs(fontScale - currentScale) >= 0.001f || style != currentStyle) {
                if (textWidthCache.size() > 2048) {
                    textWidthCache.clear();
                }
            }
            currentStyle = style;
            currentScale = fontScale;
            cachedSpaceWidth = -1f;
            workPaint.setTextSize(baseTextSize * fontScale);
            workPaint.setTextSkewX(0f);
            workPaint.setFakeBoldText(baseFakeBold);

            boolean bold = (style & STYLE_BOLD) != 0;
            boolean italic = (style & STYLE_ITALIC) != 0;
            boolean mono = (style & STYLE_MONO) != 0;
            try {
                Typeface derived = getCachedTypeface(bold, italic, mono);
                workPaint.setTypeface(derived);
                if (!mono && baseTypeface != null && derived != null) {
                    boolean hasExplicitBold = (explicitBoldTf != null && derived.equals(explicitBoldTf))
                            || (explicitBoldItalicTf != null && derived.equals(explicitBoldItalicTf));
                    boolean hasExplicitItalic = (explicitItalicTf != null && derived.equals(explicitItalicTf))
                            || (explicitBoldItalicTf != null && derived.equals(explicitBoldItalicTf));
                    if (bold && !hasExplicitBold && !derived.isBold()) {
                        workPaint.setFakeBoldText(true);
                    }
                    if (italic && !hasExplicitItalic && !derived.isItalic()) {
                        workPaint.setTextSkewX(-0.22f);
                    }
                }
            } catch (Throwable ignored) {}
        }

        protected float getBaseFontHeight() {
            if (workPaint == null) return 22f;
            return Math.max(10f, baseFmBottom - baseFmTop);
        }

        protected float getBaseFmTop() {
            return workPaint != null ? baseFmTop : (-getBaseFontHeight() * 0.78f);
        }

        protected float getBaseFmBottom() {
            return workPaint != null ? baseFmBottom : (getBaseFontHeight() * 0.22f);
        }

        protected float measurePiece(WordPiece piece, float fontScale) {
            prepare(piece.style, fontScale);
            if (workPaint == null) {
                return measureWidth(piece.text);
            }
            if (piece.text.length() <= 32) {
                String cacheKey = piece.style + "_" + Float.floatToRawIntBits(fontScale) + "_" + piece.text;
                Float cached = textWidthCache.get(cacheKey);
                if (cached != null) {
                    return cached.floatValue();
                }
                float w = workPaint.measureText(piece.text);
                if (textWidthCache.size() >= 2048) {
                    textWidthCache.clear();
                }
                textWidthCache.put(cacheKey, w);
                return w;
            }
            return workPaint.measureText(piece.text);
        }

        float measureWord(WordToken token, float fontScale) {
            if (token.cachedWidth >= 0f && Math.abs(token.cachedScale - fontScale) < 0.001f) {
                return token.cachedWidth;
            }
            float w = 0f;
            for (int i = 0; i < token.pieces.size(); i++) {
                w += measurePiece(token.pieces.get(i), fontScale);
            }
            token.cachedWidth = w;
            token.cachedScale = fontScale;
            return w;
        }

        protected float measureSpace(int baseStyle, float fontScale) {
            prepare(baseStyle, fontScale);
            if (cachedSpaceWidth < 0f) {
                cachedSpaceWidth = measureWidth(" ");
            }
            return cachedSpaceWidth;
        }

        protected float measureLineRuns(List<LineRun> runs, float fontScale) {
            float w = 0f;
            for (int i = 0; i < runs.size(); i++) {
                LineRun r = runs.get(i);
                prepare(r.style, fontScale);
                w += measureWidth(r.text);
            }
            return w;
        }

        @Override
        public float measureWidth(String text) {
            return workPaint != null ? workPaint.measureText(text) : (text != null ? text.length() * 10f : 0f);
        }
    }

    private final TeXHyphenator hyphenator;
    private volatile ImageDimensionProvider imageDimensionProvider;

    public TextPaginator() {
        this.hyphenator = TeXHyphenator.getInstance();
    }

    public void setImageDimensionProvider(ImageDimensionProvider provider) {
        this.imageDimensionProvider = provider;
    }

    /**
     * Разбивка текста на дискретные страницы под геометрию экрана с сохранением
     * форматирования книги (заголовки, выравнивание, стили, цитаты, ссылки, разрывы).
     */
    public List<Page> paginate(String fullText, int screenWidth, int screenHeight, Paint paint, TypographyConfig config) {
        return paginateInternal(fullText, screenWidth, screenHeight, paint, null, config, 0, -1, null, 0L, false);
    }

    /**
     * Отменяемая полная пагинация главы (для фонового пересчёта страниц всей книги без блокировок).
     */
    public List<Page> paginateCancellable(String fullText, int screenWidth, int screenHeight, Paint paint, TypographyConfig config,
                                          AtomicLong taskIdRef, long expectedTaskId) {
        return paginateInternal(fullText, screenWidth, screenHeight, paint, null, config, 0, -1, taskIdRef, expectedTaskId, false);
    }

    public List<Page> paginateCancellable(String fullText, int screenWidth, int screenHeight, Paint paint,
                                          StyleMeasurer sharedMeasurer, TypographyConfig config,
                                          AtomicLong taskIdRef, long expectedTaskId) {
        return paginateInternal(fullText, screenWidth, screenHeight, paint, sharedMeasurer, config, 0, -1, taskIdRef, expectedTaskId, false);
    }

    /**
     * Сверхлёгкий отменяемый подсчёт числа страниц главы без аллокации WordBox/LineRun
     * с переиспользованием общего StyleMeasurer. Возвращает -1 при отмене.
     */
    public int countPagesOnlyCancellable(String fullText, int screenWidth, int screenHeight, Paint paint,
                                         StyleMeasurer sharedMeasurer, TypographyConfig config,
                                         AtomicLong taskIdRef, long expectedTaskId) {
        List<Page> res = paginateInternal(fullText, screenWidth, screenHeight, paint, sharedMeasurer, config, 0, -1, taskIdRef, expectedTaskId, true);
        if (res == null) return -1;
        return Math.max(1, res.size());
    }

    /**
     * Мгновенная вёрстка ТОЛЬКО ОДНОЙ видимой страницы начиная с позиции anchorCharOffset (концепция Apple Books).
     * Позволяет перерисовать экран за 5–15 мс сразу после нажатия +/- или открытия большой главы,
     * не дожидаясь пагинации остальных страниц главы и книги.
     */
    public Page paginateSinglePageFromOffset(String fullText, int anchorCharOffset, int screenWidth, int screenHeight, Paint paint, TypographyConfig config) {
        return paginateSinglePageFromOffset(fullText, anchorCharOffset, screenWidth, screenHeight, paint, null, config);
    }

    public Page paginateSinglePageFromOffset(String fullText, int anchorCharOffset, int screenWidth, int screenHeight, Paint paint, StyleMeasurer sharedMeasurer, TypographyConfig config) {
        if (fullText == null || fullText.isEmpty()) {
            return new Page(0, new ArrayList<Line>(), 0, 0);
        }
        int len = fullText.length();
        int safeAnchor = Math.max(0, Math.min(anchorCharOffset, Math.max(0, len - 1)));

        // Ищем начало абзаца, содержащего anchorCharOffset
        int paraStart = fullText.lastIndexOf('\n', Math.max(0, safeAnchor - 1));
        paraStart = (paraStart >= 0) ? (paraStart + 1) : 0;

        // Берём локальное окно ~10 000 символов (заведомо больше 1 экрана даже при минимальном шрифте 12sp)
        int windowEnd = Math.min(len, paraStart + 10000);
        if (windowEnd < len) {
            int nextNl = fullText.indexOf('\n', windowEnd);
            if (nextNl > windowEnd && nextNl - windowEnd < 2000) {
                windowEnd = nextNl;
            }
        }
        String slice = fullText.substring(paraStart, windowEnd);
        int localSkipInFirstPara = Math.max(0, safeAnchor - paraStart);

        // Если якорь попадает внутрь длинного абзаца, аккуратно выравниваем начало показа по слову
        if (localSkipInFirstPara > 0) {
            int firstNl = slice.indexOf('\n');
            int firstParaEnd = (firstNl >= 0) ? firstNl : slice.length();
            if (localSkipInFirstPara < firstParaEnd) {
                String firstPara = slice.substring(0, firstParaEnd);
                EpubFormatting.ParsedBlockHeader hdr = EpubFormatting.parseBlockHeader(firstPara);
                int headerPrefixLen = (hdr.bodyText != null) ? (firstPara.length() - hdr.bodyText.length()) : 0;
                int bodySkip = Math.max(0, localSkipInFirstPara - headerPrefixLen);
                if (hdr.bodyText != null && bodySkip > 0 && bodySkip < hdr.bodyText.length() - 16) {
                    // Сдвигаемся к границе слова, чтобы не обрывать слово посередине
                    int sp = hdr.bodyText.lastIndexOf(' ', bodySkip);
                    if (sp > 0 && sp < hdr.bodyText.length() - 8) {
                        String trimmedBody = hdr.bodyText.substring(sp + 1).trim();
                        if (!trimmedBody.isEmpty()) {
                            // Помечаем продолжение абзаца без красной строки ('N'-подобный нулевой отступ не нужен, просто отключаем отступ через заголовок или оставляем роль)
                            String prefix = firstPara.substring(0, headerPrefixLen);
                            slice = prefix + trimmedBody + (firstNl >= 0 ? slice.substring(firstNl) : "");
                            paraStart = safeAnchor;
                        }
                    }
                }
            }
        }

        List<Page> one = paginateInternal(slice, screenWidth, screenHeight, paint, sharedMeasurer, config, paraStart, 1, null, 0L, false);
        if (one != null && !one.isEmpty()) {
            return one.get(0);
        }
        return new Page(0, new ArrayList<Line>(), safeAnchor, safeAnchor);
    }

    private List<Page> paginateInternal(String fullText, int screenWidth, int screenHeight, Paint paint, StyleMeasurer sharedMeasurer,
                                        TypographyConfig config, int baseCharOffset, int maxPages, AtomicLong taskIdRef, long expectedTaskId,
                                        boolean lightCountOnly) {
        List<Page> pages = new ArrayList<>();
        if (fullText == null || fullText.isEmpty()) {
            pages.add(new Page(0, new ArrayList<Line>(), baseCharOffset, baseCharOffset));
            return pages;
        }

        if (fullText.indexOf('\uFFFC') >= 0 || fullText.indexOf('\uFFFD') >= 0 || fullText.indexOf('\uFEFF') >= 0) {
            fullText = fullText.replace("\uFFFC", "").replace("\uFFFD", "").replace("\uFEFF", "");
        }

        if (config == null) {
            config = new TypographyConfig();
        }
        float availableWidth = Math.max(40f, screenWidth - config.getPaddingLeftPx() - config.getPaddingRightPx() - 2f);
        float rawAvailableHeight = Math.max(40f, screenHeight - config.getPaddingTopPx() - config.getHeaderReservedHeightPx() - config.getPaddingBottomPx() - config.getFooterReservedHeightPx());

        final float fmTop;
        final float fmBottom;
        final float rawFontHeight;
        if (paint != null) {
            Paint.FontMetrics fm = paint.getFontMetrics();
            fmTop = fm.top;
            fmBottom = fm.bottom;
            rawFontHeight = Math.max(10f, fm.bottom - fm.top);
        } else if (sharedMeasurer != null) {
            rawFontHeight = sharedMeasurer.getBaseFontHeight();
            fmTop = sharedMeasurer.getBaseFmTop();
            fmBottom = sharedMeasurer.getBaseFmBottom();
        } else {
            throw new IllegalArgumentException("Either paint or sharedMeasurer must be non-null");
        }
        float effLineMult = Math.max(0.75f, config.getLineSpacingMultiplier());
        float baseLineHeight = Math.max(rawFontHeight * 0.72f, rawFontHeight * effLineMult);
        // При сжатом межстрочном интервале (< 1.0) последняя строка выступает ниже своего шага сетки на (rawFontHeight - baseLineHeight)
        float overhangReserve = Math.max(0f, rawFontHeight - baseLineHeight);
        float availableHeight = Math.max(40f, rawAvailableHeight - overhangReserve);
        StyleMeasurer measurer = (sharedMeasurer != null) ? sharedMeasurer : new StyleMeasurer(paint);
        ImageDimensionProvider dimProvider = this.imageDimensionProvider;
        float densityScale = (config.getDensityScale() > 0f) ? config.getDensityScale() : 1.0f;

        String[] paragraphs = fullText.split("\n", -1);
        List<Line> currentLines = new ArrayList<>();
        float usedHeight = 0f;
        int pageIndex = 0;
        int globalCharOffset = baseCharOffset;
        int pageStartCharOffset = baseCharOffset;
        boolean lastWasEmptyLine = false;

        for (int pIdx = 0; pIdx < paragraphs.length; pIdx++) {
            if (maxPages > 0 && pages.size() >= maxPages) {
                return pages;
            }
            if (taskIdRef != null && (pIdx & 7) == 0 && taskIdRef.get() != expectedTaskId) {
                return null;
            }
            String rawParagraph = paragraphs[pIdx];
            String trimmedRaw = rawParagraph.trim();

            if (EpubFormatting.PAGE_BREAK_TOKEN.equals(trimmedRaw)) {
                if (!currentLines.isEmpty()) {
                    pages.add(new Page(pageIndex++, new ArrayList<>(currentLines), pageStartCharOffset, globalCharOffset));
                    if (maxPages > 0 && pages.size() >= maxPages) return pages;
                    currentLines.clear();
                    usedHeight = 0f;
                    pageStartCharOffset = globalCharOffset + rawParagraph.length() + 1;
                }
                globalCharOffset += rawParagraph.length() + 1;
                lastWasEmptyLine = false;
                continue;
            }

            if (trimmedRaw.isEmpty()) {
                if (currentLines.isEmpty() || lastWasEmptyLine) {
                    globalCharOffset += rawParagraph.length() + 1;
                    continue;
                }
                float emptyH = baseLineHeight * 0.65f;
                if (usedHeight + emptyH > availableHeight) {
                    pages.add(new Page(pageIndex++, new ArrayList<>(currentLines), pageStartCharOffset, globalCharOffset));
                    if (maxPages > 0 && pages.size() >= maxPages) return pages;
                    currentLines.clear();
                    usedHeight = 0f;
                    globalCharOffset += rawParagraph.length() + 1;
                    pageStartCharOffset = globalCharOffset;
                    lastWasEmptyLine = false;
                    continue;
                }
                currentLines.add(new Line("", true, true, 0f, ALIGN_LEFT, 0.65f, 0f, 0f, false, 0f, 0f, null));
                usedHeight += emptyH;
                globalCharOffset += rawParagraph.length() + 1;
                lastWasEmptyLine = true;
                continue;
            }

            EpubFormatting.ParsedBlockHeader header = EpubFormatting.parseBlockHeader(rawParagraph);
            String bodyTrimmed = header.bodyText != null ? header.bodyText.trim() : "";

            if (EpubFormatting.PAGE_BREAK_TOKEN.equals(bodyTrimmed) || bodyTrimmed.isEmpty()) {
                if (EpubFormatting.PAGE_BREAK_TOKEN.equals(bodyTrimmed) && !currentLines.isEmpty()) {
                    pages.add(new Page(pageIndex++, new ArrayList<>(currentLines), pageStartCharOffset, globalCharOffset));
                    if (maxPages > 0 && pages.size() >= maxPages) return pages;
                    currentLines.clear();
                    usedHeight = 0f;
                    pageStartCharOffset = globalCharOffset + rawParagraph.length() + 1;
                }
                globalCharOffset += rawParagraph.length() + 1;
                continue;
            }

            // Встроенная или полностраничная иллюстрация
            if (bodyTrimmed.startsWith("[IMG:") && bodyTrimmed.endsWith("]")) {
                String imgPath = bodyTrimmed.substring(5, bodyTrimmed.length() - 1).trim();
                int[] dims = (dimProvider != null && !imgPath.isEmpty()) ? dimProvider.getImageDimensions(imgPath) : null;
                if (dims != null && dims[0] > 0 && dims[1] > 0) {
                    float bw = dims[0];
                    float bh = dims[1];
                    float maxUpScale = Math.max(1.0f, Math.min(1.5f, densityScale));
                    float scale = Math.min(availableWidth / bw, maxUpScale);
                    float destW = bw * scale;
                    float destH = bh * scale;
                    if (destH <= availableHeight * 0.40f) {
                        float padTop = currentLines.isEmpty() ? 0f : Math.max(4f, baseLineHeight * 0.22f);
                        float padBot = Math.max(4f, baseLineHeight * 0.22f);
                        float needed = padTop + destH + padBot;
                        float antiOrphanReserve = needed;
                        if (destH <= baseLineHeight * 2.5f && pIdx + 1 < paragraphs.length) {
                            EpubFormatting.ParsedBlockHeader nextHdr = EpubFormatting.parseBlockHeader(paragraphs[pIdx + 1]);
                            boolean nextIsTitleFrame = (nextHdr.role >= '1' && nextHdr.role <= '6') || nextHdr.align == 'C';
                            if (nextIsTitleFrame && pIdx + 2 < paragraphs.length && paragraphs[pIdx + 2].trim().startsWith("[IMG:")) {
                                antiOrphanReserve = Math.min(availableHeight * 0.65f, needed * 2.0f + baseLineHeight * 3.0f);
                            } else {
                                antiOrphanReserve = needed + baseLineHeight * 2.2f;
                            }
                        }
                        if (!currentLines.isEmpty() && usedHeight + antiOrphanReserve > availableHeight) {
                            pages.add(new Page(pageIndex++, new ArrayList<>(currentLines), pageStartCharOffset, globalCharOffset));
                            if (maxPages > 0 && pages.size() >= maxPages) return pages;
                            currentLines.clear();
                            usedHeight = 0f;
                            pageStartCharOffset = globalCharOffset;
                            padTop = 0f;
                            needed = destH + padBot;
                        }
                        currentLines.add(new Line(bodyTrimmed, imgPath, destW, destH, padTop, padBot));
                        usedHeight += needed;
                        globalCharOffset += rawParagraph.length() + 1;
                        lastWasEmptyLine = false;
                        continue;
                    }
                }
                if (!currentLines.isEmpty()) {
                    pages.add(new Page(pageIndex++, new ArrayList<>(currentLines), pageStartCharOffset, globalCharOffset));
                    if (maxPages > 0 && pages.size() >= maxPages) return pages;
                    currentLines.clear();
                    usedHeight = 0f;
                    pageStartCharOffset = globalCharOffset;
                }
                List<Line> imgLines = new ArrayList<>();
                imgLines.add(new Line(bodyTrimmed, false, false, 0f));
                pages.add(new Page(pageIndex++, imgLines, globalCharOffset, globalCharOffset + rawParagraph.length()));
                globalCharOffset += rawParagraph.length() + 1;
                pageStartCharOffset = globalCharOffset;
                lastWasEmptyLine = false;
                continue;
            }

            lastWasEmptyLine = false;

            char role = header.role;
            boolean isHeading = (role >= '1' && role <= '6');
            boolean isQuote = (role == 'Q');
            boolean isEpigraph = (role == 'E');
            boolean isNoIndent = (role == 'N') || isHeading || isQuote || isEpigraph || header.align == 'C' || header.align == 'R';

            int alignment = resolveAlignment(header, config);
            float fontScale = resolveFontScale(role);
            int baseBlockStyle = STYLE_NORMAL;
            if (header.blockBold || isHeading) baseBlockStyle |= STYLE_BOLD;
            if (header.blockItalic) baseBlockStyle |= STYLE_ITALIC;

            float leftInsetPx = 0f;
            if (isQuote) {
                leftInsetPx = Math.min(availableWidth * 0.22f, Math.max(16f, baseLineHeight * 0.9f));
            } else if (isEpigraph) {
                leftInsetPx = Math.min(availableWidth * 0.28f, availableWidth * 0.25f);
            }

            float effectiveAvailableWidth = Math.max(40f, availableWidth - leftInsetPx);
            float firstLineIndent = isNoIndent ? 0f : Math.min(effectiveAvailableWidth * 0.35f, config.getEffectiveParagraphIndentPx());

            float extraTopPx = (isHeading || header.spaceTop || isQuote) ? baseLineHeight * (isHeading ? 0.42f : 0.28f) : 0f;
            float extraBottomPx = (isHeading || header.spaceBottom || isQuote) ? baseLineHeight * (isHeading ? 0.26f : 0.20f) : 0f;
            float thisLineHeight = baseLineHeight * fontScale;
            float fontScaleBottomExtra = (fontScale > 1.0f)
                    ? Math.max(0f, (-fmTop + fmBottom * fontScale) - (thisLineHeight + overhangReserve))
                    : 0f;
            float headingFirstLineExtra = (fontScale > 1.0f)
                    ? Math.max(0f, -fmTop * (fontScale - 1.0f))
                    : 0f;

            // Защита от "висячего заголовка" в самом низу страницы
            if (isHeading && !currentLines.isEmpty()) {
                float minRequiredForHeading = extraTopPx + thisLineHeight + extraBottomPx + baseLineHeight * 1.15f;
                if (usedHeight + minRequiredForHeading > availableHeight) {
                    pages.add(new Page(pageIndex++, new ArrayList<>(currentLines), pageStartCharOffset, globalCharOffset));
                    if (maxPages > 0 && pages.size() >= maxPages) return pages;
                    currentLines.clear();
                    usedHeight = 0f;
                    pageStartCharOffset = globalCharOffset;
                }
            }

            int bodyOffsetInParagraph = 0;
            if (header.bodyText != null && !header.bodyText.isEmpty()) {
                int idxBody = rawParagraph.indexOf(header.bodyText);
                if (idxBody >= 0) bodyOffsetInParagraph = idxBody;
            }
            List<WordToken> words = tokenizeStyledWords(header.bodyText, baseBlockStyle, globalCharOffset + bodyOffsetInParagraph, config.isBionicReading());
            if (words.isEmpty()) {
                globalCharOffset += rawParagraph.length() + 1;
                continue;
            }

            float spaceWidth = measurer.measureSpace(baseBlockStyle, fontScale);
            List<WordToken> lineWords = new ArrayList<>();
            boolean isFirstLineOfParagraph = true;
            float activeIndent = firstLineIndent;
            float currentLineWidth = activeIndent;
            int[] paraCharCursor = new int[]{globalCharOffset};
            int paraEndOffset = globalCharOffset + rawParagraph.length();

            for (int w = 0; w < words.size(); w++) {
                WordToken token = words.get(w);
                float wordWidth = measurer.measureWord(token, fontScale);

                if (lineWords.isEmpty()) {
                    if (currentLineWidth + wordWidth <= effectiveAvailableWidth) {
                        lineWords.add(token);
                        currentLineWidth += wordWidth;
                    } else {
                        WordToken splitFirst = null;
                        WordToken splitRest = null;
                        if (config.isHyphenationEnabled()) {
                            WordToken[] hyphenSplit = splitTokenWithHyphen(token, effectiveAvailableWidth - currentLineWidth, fontScale, measurer, config.isBionicReading());
                            if (hyphenSplit != null) {
                                splitFirst = hyphenSplit[0];
                                splitRest = hyphenSplit[1];
                            }
                        }
                        if (splitFirst != null) {
                            float topGap = (isFirstLineOfParagraph && !currentLines.isEmpty()) ? extraTopPx : 0f;
                            if (!currentLines.isEmpty() && usedHeight + topGap + thisLineHeight + fontScaleBottomExtra > availableHeight) {
                                int splitOffset = isFirstLineOfParagraph
                                        ? globalCharOffset
                                        : ((!lineWords.isEmpty() && lineWords.get(0).rawStart >= 0) ? lineWords.get(0).rawStart : Math.max(globalCharOffset, paraCharCursor[0]));
                                pages.add(new Page(pageIndex++, new ArrayList<>(currentLines), pageStartCharOffset, splitOffset));
                                if (maxPages > 0 && pages.size() >= maxPages) return pages;
                                currentLines.clear();
                                usedHeight = 0f;
                                pageStartCharOffset = splitOffset;
                                topGap = 0f;
                            }
                            float ascentShift = currentLines.isEmpty() ? headingFirstLineExtra : 0f;
                            lineWords.add(splitFirst);
                            Line built = buildLine(lineWords, measurer, effectiveAvailableWidth, alignment, fontScale,
                                    isFirstLineOfParagraph, false, isFirstLineOfParagraph ? firstLineIndent : 0f,
                                    leftInsetPx, isQuote, topGap, 0f, paraCharCursor, paraEndOffset, lightCountOnly);
                            currentLines.add(built);
                            usedHeight += ascentShift + topGap + thisLineHeight;
                            isFirstLineOfParagraph = false;
                            lineWords.clear();
                            float restW = measurer.measureWord(splitRest, fontScale);
                            if (restW > effectiveAvailableWidth && splitRest.getPlainText().length() < token.getPlainText().length()) {
                                words.set(w, splitRest);
                                w--;
                                currentLineWidth = 0f;
                            } else {
                                lineWords.add(splitRest);
                                currentLineWidth = restW;
                            }
                        } else if (canForceCharSplit(token) && token.getPlainText().length() > 1) {
                            // Принудительный посимвольный перенос сверхдлинного слова/URL без оставления одиноких букв
                            WordPiece firstPiece = token.pieces.get(0);
                            int uniformStyle = (token.pieces.size() == 1) ? firstPiece.style : (firstPiece.style & ~STYLE_BOLD);
                            int measureStyle = firstPiece.style;
                            int origBoldRemaining = (token.pieces.size() > 1 && (firstPiece.style & STYLE_BOLD) != 0)
                                    ? firstPiece.text.length() : 0;
                            String remText = token.getPlainText();
                            int remRawCursor = token.rawStart >= 0 ? token.rawStart : globalCharOffset;
                            int tokRawEnd = token.rawEnd > remRawCursor ? token.rawEnd : (remRawCursor + remText.length());
                            while (!remText.isEmpty()) {
                                measurer.prepare(origBoldRemaining > 0 ? measureStyle : uniformStyle, fontScale);
                                float maxPartW = Math.max(12f, effectiveAvailableWidth - currentLineWidth);
                                int cut = computeSafeCharCut(remText, maxPartW, measurer);
                                if (cut >= remText.length()) {
                                    WordToken tailTok = buildPreservedStyleChunk(remText, remRawCursor, tokRawEnd,
                                            uniformStyle, origBoldRemaining, firstPiece.linkTarget, firstPiece.linkLabel);
                                    lineWords.add(tailTok);
                                    currentLineWidth += measurer.measureWord(tailTok, fontScale);
                                    break;
                                }
                                WordToken chunkTok = buildPreservedStyleChunk(
                                        remText.substring(0, cut), remRawCursor, Math.min(tokRawEnd, remRawCursor + cut),
                                        uniformStyle, origBoldRemaining, firstPiece.linkTarget, firstPiece.linkLabel);
                                origBoldRemaining = Math.max(0, origBoldRemaining - cut);
                                float topGap = (isFirstLineOfParagraph && !currentLines.isEmpty()) ? extraTopPx : 0f;
                                if (!currentLines.isEmpty() && usedHeight + topGap + thisLineHeight + fontScaleBottomExtra > availableHeight) {
                                    int splitOffset = isFirstLineOfParagraph ? globalCharOffset : Math.max(globalCharOffset, remRawCursor);
                                    pages.add(new Page(pageIndex++, new ArrayList<>(currentLines), pageStartCharOffset, splitOffset));
                                    if (maxPages > 0 && pages.size() >= maxPages) return pages;
                                    currentLines.clear();
                                    usedHeight = 0f;
                                    pageStartCharOffset = splitOffset;
                                    topGap = 0f;
                                }
                                float ascentShift = currentLines.isEmpty() ? headingFirstLineExtra : 0f;
                                lineWords.add(chunkTok);
                                Line built = buildLine(lineWords, measurer, effectiveAvailableWidth, alignment, fontScale,
                                        isFirstLineOfParagraph, false, isFirstLineOfParagraph ? firstLineIndent : 0f,
                                        leftInsetPx, isQuote, topGap, 0f, paraCharCursor, paraEndOffset, lightCountOnly);
                                currentLines.add(built);
                                usedHeight += ascentShift + topGap + thisLineHeight;
                                isFirstLineOfParagraph = false;
                                lineWords.clear();
                                currentLineWidth = 0f;
                                remRawCursor = chunkTok.rawEnd;
                                remText = remText.substring(cut);
                            }
                        } else {
                            lineWords.add(token);
                            currentLineWidth += wordWidth;
                        }
                    }
                } else {
                    float candidateWidth = currentLineWidth + spaceWidth + wordWidth;
                    if (candidateWidth <= effectiveAvailableWidth) {
                        lineWords.add(token);
                        currentLineWidth = candidateWidth;
                    } else {
                        WordToken remainderWord = token;
                        if (config.isHyphenationEnabled()) {
                            float spaceLeft = effectiveAvailableWidth - currentLineWidth - spaceWidth;
                            if (spaceLeft > 0f) {
                                WordToken[] hyphenSplit = splitTokenWithHyphen(token, spaceLeft, fontScale, measurer, config.isBionicReading());
                                if (hyphenSplit != null) {
                                    lineWords.add(hyphenSplit[0]);
                                    remainderWord = hyphenSplit[1];
                                }
                            }
                        }

                        float topGap = (isFirstLineOfParagraph && !currentLines.isEmpty()) ? extraTopPx : 0f;
                        if (!currentLines.isEmpty() && usedHeight + topGap + thisLineHeight + fontScaleBottomExtra > availableHeight) {
                            int splitOffset = isFirstLineOfParagraph
                                    ? globalCharOffset
                                    : ((!lineWords.isEmpty() && lineWords.get(0).rawStart >= 0) ? lineWords.get(0).rawStart : Math.max(globalCharOffset, paraCharCursor[0]));
                            pages.add(new Page(pageIndex++, new ArrayList<>(currentLines), pageStartCharOffset, splitOffset));
                            if (maxPages > 0 && pages.size() >= maxPages) {
                                return pages;
                            }
                            currentLines.clear();
                            usedHeight = 0f;
                            pageStartCharOffset = splitOffset;
                            topGap = 0f;
                        }

                        float ascentShift = currentLines.isEmpty() ? headingFirstLineExtra : 0f;
                        Line built = buildLine(lineWords, measurer, effectiveAvailableWidth, alignment, fontScale,
                                isFirstLineOfParagraph, false, isFirstLineOfParagraph ? firstLineIndent : 0f,
                                leftInsetPx, isQuote, topGap, 0f, paraCharCursor, paraEndOffset, lightCountOnly);
                        currentLines.add(built);
                        usedHeight += ascentShift + topGap + thisLineHeight;

                        isFirstLineOfParagraph = false;
                        lineWords.clear();
                        float remW = measurer.measureWord(remainderWord, fontScale);
                        if (remW <= effectiveAvailableWidth || !canForceCharSplit(remainderWord) || remainderWord.getPlainText().length() <= 1) {
                            lineWords.add(remainderWord);
                            currentLineWidth = remW;
                        } else {
                            // Переносимое слово шире всей строки (например, при 36sp без переносов) — дробим его на следующем шаге в ветке lineWords.isEmpty()
                            currentLineWidth = 0f;
                            words.set(w, remainderWord);
                            w--;
                        }
                    }
                }
            }

            if (!lineWords.isEmpty()) {
                float topGap = (isFirstLineOfParagraph && !currentLines.isEmpty()) ? extraTopPx : 0f;
                if (!currentLines.isEmpty() && usedHeight + topGap + thisLineHeight + fontScaleBottomExtra > availableHeight) {
                    int splitOffset = isFirstLineOfParagraph
                            ? globalCharOffset
                            : ((lineWords.get(0).rawStart >= 0) ? lineWords.get(0).rawStart : Math.max(globalCharOffset, paraCharCursor[0]));
                    pages.add(new Page(pageIndex++, new ArrayList<>(currentLines), pageStartCharOffset, splitOffset));
                    if (maxPages > 0 && pages.size() >= maxPages) return pages;
                    currentLines.clear();
                    usedHeight = 0f;
                    pageStartCharOffset = splitOffset;
                    topGap = 0f;
                }
                float ascentShift = currentLines.isEmpty() ? headingFirstLineExtra : 0f;
                Line built = buildLine(lineWords, measurer, effectiveAvailableWidth, alignment, fontScale,
                        isFirstLineOfParagraph, true, isFirstLineOfParagraph ? firstLineIndent : 0f,
                        leftInsetPx, isQuote, topGap, extraBottomPx, paraCharCursor, paraEndOffset, lightCountOnly);
                currentLines.add(built);
                usedHeight += ascentShift + topGap + thisLineHeight + extraBottomPx;
            }

            globalCharOffset += rawParagraph.length() + 1;
        }

        if (!currentLines.isEmpty()) {
            pages.add(new Page(pageIndex, new ArrayList<>(currentLines), pageStartCharOffset, globalCharOffset));
        }

        if (pages.isEmpty()) {
            pages.add(new Page(0, new ArrayList<Line>(), 0, 0));
        }

        return pages;
    }

    private int resolveAlignment(EpubFormatting.ParsedBlockHeader header, TypographyConfig config) {
        if (header.align == 'C') return ALIGN_CENTER;
        if (header.align == 'R') return ALIGN_RIGHT;
        if (header.role >= '1' && header.role <= '6') return ALIGN_CENTER;
        if (header.role == 'E') return ALIGN_RIGHT;

        String mode = config != null ? config.getTextAlignMode() : "justify";
        if ("left".equalsIgnoreCase(mode)) {
            return ALIGN_LEFT;
        }
        if ("book".equalsIgnoreCase(mode)) {
            if (header.align == 'L') return ALIGN_LEFT;
            if (header.role == 'N') return ALIGN_LEFT;
            return config.isJustifyEnabled() ? ALIGN_JUSTIFY : ALIGN_LEFT;
        }
        // Режим "justify" (по умолчанию): выравниваем основной текст по ширине, игнорируя принудительный text-align:left издателя
        return config.isJustifyEnabled() ? ALIGN_JUSTIFY : ALIGN_LEFT;
    }

    private float resolveFontScale(char role) {
        switch (role) {
            case '1': return 1.36f;
            case '2': return 1.24f;
            case '3': return 1.15f;
            case '4': return 1.08f;
            case '5': return 1.04f;
            case '6': return 1.00f;
            case 'Q': return 0.96f;
            case 'E': return 0.95f;
            case 'N': return 0.92f;
            default: return 1.00f;
        }
    }

    private Line buildLine(
            List<WordToken> lineWords,
            StyleMeasurer measurer,
            float effectiveAvailableWidth,
            int alignment,
            float fontScale,
            boolean isParagraphStart,
            boolean isLastLineOfParagraph,
            float indentPx,
            float leftInsetPx,
            boolean drawQuoteBar,
            float extraTopPx,
            float extraBottomPx,
            int[] paraCharCursor,
            int paraEndOffset,
            boolean lightCountOnly
    ) {
        if (lightCountOnly) {
            return new Line("", isParagraphStart, isLastLineOfParagraph, 0f, alignment, fontScale,
                    indentPx, leftInsetPx, false, extraTopPx, extraBottomPx,
                    Collections.<LineRun>emptyList(), Collections.<WordBox>emptyList(), null, 0f, 0f);
        }
        StringBuilder plainSb = new StringBuilder();
        List<LineRun> runs = new ArrayList<>();

        for (int i = 0; i < lineWords.size(); i++) {
            WordToken wt = lineWords.get(i);
            if (i > 0) {
                plainSb.append(' ');
                // Если соседние слова относятся к одной и той же ссылке, продлеваем ссылку и на пробел между ними
                String prevLink = !runs.isEmpty() ? runs.get(runs.size() - 1).linkTarget : null;
                String nextLink = !wt.pieces.isEmpty() ? wt.pieces.get(0).linkTarget : null;
                if (prevLink != null && prevLink.equals(nextLink)) {
                    LineRun lastRun = runs.get(runs.size() - 1);
                    runs.set(runs.size() - 1, new LineRun(lastRun.text + " ", lastRun.style, lastRun.linkTarget, lastRun.linkLabel));
                } else {
                    appendRunMerged(runs, " ", runs.isEmpty() ? STYLE_NORMAL : (runs.get(runs.size() - 1).style & ~(STYLE_UNDERLINE | STYLE_STRIKE)), null, null);
                }
            }
            for (int p = 0; p < wt.pieces.size(); p++) {
                WordPiece wp = wt.pieces.get(p);
                plainSb.append(wp.text);
                appendRunMerged(runs, wp.text, wp.style, wp.linkTarget, wp.linkLabel);
            }
        }

        String linePlain = plainSb.toString();
        int nWords = lineWords.size();
        float[] wordWidths = new float[nWords];
        float[] spaceWidths = new float[nWords];
        float totalActualWidth = 0f;
        int lastStyle = STYLE_NORMAL;
        for (int i = 0; i < nWords; i++) {
            WordToken wt = lineWords.get(i);
            if (i > 0) {
                float spW = measurer.measureSpace(lastStyle, fontScale);
                spaceWidths[i] = spW;
                totalActualWidth += spW;
            }
            float wordW = measurer.measureWord(wt, fontScale);
            wordWidths[i] = wordW;
            totalActualWidth += wordW;
            if (!wt.pieces.isEmpty()) {
                lastStyle = wt.pieces.get(wt.pieces.size() - 1).style;
            }
        }

        float wordSpacing = 0f;
        if (alignment == ALIGN_JUSTIFY && !isLastLineOfParagraph && nWords > 0) {
            float targetWidth = effectiveAvailableWidth - indentPx;
            float delta = targetWidth - totalActualWidth;
            int internalNbspCount = 0;
            for (int i = 0; i < nWords; i++) {
                String wtPlain = lineWords.get(i).getPlainText();
                for (int ci = 0; ci < wtPlain.length(); ci++) {
                    char ch = wtPlain.charAt(ci);
                    if (ch == '\u00A0' || ch == '\u202F') {
                        internalNbspCount++;
                    }
                }
            }
            int spaceCount = Math.max(0, nWords - 1) + internalNbspCount;
            if (delta > 0f && delta < targetWidth * 0.45f && spaceCount > 0) {
                float normalSpaceW = Math.max(4f, measurer.measureSpace(STYLE_NORMAL, fontScale));
                float candidate = delta / spaceCount;
                float maxAllowedStretch = Math.max(normalSpaceW * 2.2f, 14f);
                if (candidate <= maxAllowedStretch) {
                    wordSpacing = candidate;
                }
            }
        }

        List<WordBox> wordBoxes = new ArrayList<>(nWords);
        float xCursor = 0f;
        for (int i = 0; i < nWords; i++) {
            WordToken wt = lineWords.get(i);
            if (i > 0) {
                xCursor += spaceWidths[i] + wordSpacing;
            }
            float wStart = xCursor;
            String wordText = wt.getPlainText();
            int nbspInTok = 0;
            if (wordSpacing > 0f) {
                for (int ci = 0; ci < wordText.length(); ci++) {
                    char ch = wordText.charAt(ci);
                    if (ch == '\u00A0' || ch == '\u202F') {
                        nbspInTok++;
                    }
                }
            }
            float wEnd = wStart + wordWidths[i] + (nbspInTok * wordSpacing);
            int cStart = (wt.rawStart >= 0) ? wt.rawStart : Math.min(paraEndOffset, paraCharCursor[0]);
            int cEnd = (wt.rawEnd > cStart) ? wt.rawEnd : Math.min(paraEndOffset, cStart + wordText.length());
            paraCharCursor[0] = Math.min(paraEndOffset, cEnd + 1);
            wordBoxes.add(new WordBox(wStart, wEnd, cStart, cEnd, wordText));
            xCursor = wEnd;
        }

        return new Line(linePlain, isParagraphStart, isLastLineOfParagraph, wordSpacing,
                alignment, fontScale, indentPx, leftInsetPx, drawQuoteBar, extraTopPx, extraBottomPx, runs, wordBoxes);
    }

    private void appendRunMerged(List<LineRun> runs, String text, int style, String linkTarget, String linkLabel) {
        if (text == null || text.isEmpty()) return;
        if (!runs.isEmpty()) {
            LineRun prev = runs.get(runs.size() - 1);
            boolean sameLink = (prev.linkTarget == null ? linkTarget == null : prev.linkTarget.equals(linkTarget));
            if (prev.style == style && sameLink) {
                runs.set(runs.size() - 1, new LineRun(prev.text + text, style, linkTarget, linkLabel != null ? linkLabel : prev.linkLabel));
                return;
            }
        }
        runs.add(new LineRun(text, style, linkTarget, linkLabel));
    }

    private List<WordToken> tokenizeStyledWords(String bodyText, int baseBlockStyle, int bodyBaseRawOffset) {
        return tokenizeStyledWords(bodyText, baseBlockStyle, bodyBaseRawOffset, false);
    }

    private List<WordToken> tokenizeStyledWords(String bodyText, int baseBlockStyle, int bodyBaseRawOffset, boolean bionicReading) {
        List<WordToken> tokens = new ArrayList<>();
        if (bodyText == null || bodyText.isEmpty()) return tokens;

        int curStyle = baseBlockStyle;
        String activeLinkTarget = null;
        String activeLinkLabel = null;
        WordToken currentToken = new WordToken();
        StringBuilder segBuf = new StringBuilder();

        int len = bodyText.length();
        for (int i = 0; i < len; i++) {
            char c = bodyText.charAt(i);
            if (c == EpubFormatting.BLK_START || c == EpubFormatting.BLK_END || c == EpubFormatting.PAGE_BREAK_CHAR) {
                continue;
            }
            if (c == EpubFormatting.LINK_START) {
                flushSegmentToToken(currentToken, segBuf, curStyle, activeLinkTarget, activeLinkLabel);
                int sepIdx = bodyText.indexOf(EpubFormatting.LINK_SEP, i + 1);
                if (sepIdx > i) {
                    activeLinkTarget = bodyText.substring(i + 1, sepIdx).trim();
                    int endIdx = bodyText.indexOf(EpubFormatting.LINK_END, sepIdx + 1);
                    if (endIdx > sepIdx) {
                        activeLinkLabel = EpubFormatting.stripFormattingTokens(bodyText.substring(sepIdx + 1, endIdx)).trim();
                    } else {
                        activeLinkLabel = null;
                    }
                    i = sepIdx;
                }
                continue;
            }
            if (c == EpubFormatting.LINK_END) {
                flushSegmentToToken(currentToken, segBuf, curStyle | STYLE_UNDERLINE, activeLinkTarget, activeLinkLabel);
                activeLinkTarget = null;
                activeLinkLabel = null;
                continue;
            }
            if (c >= EpubFormatting.BOLD_ON && c <= EpubFormatting.MONO_OFF) {
                int effectiveStyle = activeLinkTarget != null ? (curStyle | STYLE_UNDERLINE) : curStyle;
                flushSegmentToToken(currentToken, segBuf, effectiveStyle, activeLinkTarget, activeLinkLabel);
                switch (c) {
                    case EpubFormatting.BOLD_ON: curStyle |= STYLE_BOLD; break;
                    case EpubFormatting.BOLD_OFF: curStyle &= ~STYLE_BOLD; if ((baseBlockStyle & STYLE_BOLD) != 0) curStyle |= STYLE_BOLD; break;
                    case EpubFormatting.ITALIC_ON: curStyle |= STYLE_ITALIC; break;
                    case EpubFormatting.ITALIC_OFF: curStyle &= ~STYLE_ITALIC; if ((baseBlockStyle & STYLE_ITALIC) != 0) curStyle |= STYLE_ITALIC; break;
                    case EpubFormatting.UNDERLINE_ON: curStyle |= STYLE_UNDERLINE; break;
                    case EpubFormatting.UNDERLINE_OFF: curStyle &= ~STYLE_UNDERLINE; break;
                    case EpubFormatting.STRIKE_ON: curStyle |= STYLE_STRIKE; break;
                    case EpubFormatting.STRIKE_OFF: curStyle &= ~STYLE_STRIKE; break;
                    case EpubFormatting.MONO_ON: curStyle |= STYLE_MONO; break;
                    case EpubFormatting.MONO_OFF: curStyle &= ~STYLE_MONO; break;
                }
                continue;
            }

            if (Character.isWhitespace(c)) {
                int effectiveStyle = activeLinkTarget != null ? (curStyle | STYLE_UNDERLINE) : curStyle;
                flushSegmentToToken(currentToken, segBuf, effectiveStyle, activeLinkTarget, activeLinkLabel);
                if (!currentToken.isEmpty()) {
                    finalizeAndAddToken(tokens, currentToken, bionicReading);
                    currentToken = new WordToken();
                }
            } else {
                if (currentToken.rawStart < 0) {
                    currentToken.rawStart = bodyBaseRawOffset + i;
                }
                currentToken.rawEnd = bodyBaseRawOffset + i + 1;
                segBuf.append(c);
            }
        }

        int effectiveStyle = activeLinkTarget != null ? (curStyle | STYLE_UNDERLINE) : curStyle;
        flushSegmentToToken(currentToken, segBuf, effectiveStyle, activeLinkTarget, activeLinkLabel);
        if (!currentToken.isEmpty()) {
            finalizeAndAddToken(tokens, currentToken, bionicReading);
        }

        return tokens;
    }

    private void flushSegmentToToken(WordToken token, StringBuilder buf, int style, String linkTarget, String linkLabel) {
        if (buf.length() == 0) return;
        token.addPiece(buf.toString(), style, linkTarget, linkLabel);
        buf.setLength(0);
    }

    private void finalizeAndAddToken(List<WordToken> out, WordToken rawToken, boolean bionicReading) {
        // Автоматически распознаём голые URL (https://...) вне явных <a href> и делаем их кликабельными
        boolean hasLinkAlready = false;
        for (int i = 0; i < rawToken.pieces.size(); i++) {
            if (rawToken.pieces.get(i).linkTarget != null) {
                hasLinkAlready = true;
                break;
            }
        }
        String plain = rawToken.getPlainText();
        WordToken ready = rawToken;
        if (!hasLinkAlready && (plain.contains("http://") || plain.contains("https://"))) {
            Matcher m = BARE_URL_PATTERN.matcher(plain);
            if (m.find()) {
                WordToken enriched = new WordToken();
                enriched.rawStart = rawToken.rawStart;
                enriched.rawEnd = rawToken.rawEnd;
                int pos = 0;
                int style = !rawToken.pieces.isEmpty() ? rawToken.pieces.get(0).style : STYLE_NORMAL;
                m.reset();
                while (m.find()) {
                    if (m.start() > pos) {
                        enriched.addPiece(plain.substring(pos, m.start()), style, null, null);
                    }
                    String url = m.group(1);
                    String trailing = "";
                    while (url.length() > 8) {
                        char last = url.charAt(url.length() - 1);
                        if (last == '.' || last == ',' || last == ';' || last == ':' || last == '!' || last == '?' || last == ')' || last == ']' || last == '"' || last == '\'' || last == '\u00BB') {
                            trailing = last + trailing;
                            url = url.substring(0, url.length() - 1);
                        } else {
                            break;
                        }
                    }
                    enriched.addPiece(url, style | STYLE_UNDERLINE, url, url);
                    if (!trailing.isEmpty()) {
                        enriched.addPiece(trailing, style, null, null);
                    }
                    pos = m.end();
                }
                if (pos < plain.length()) {
                    enriched.addPiece(plain.substring(pos), style, null, null);
                }
                ready = enriched;
            }
        }
        if (bionicReading) {
            ready = applyBionicToToken(ready);
        }
        out.add(ready);
    }

    /**
     * Количество начальных букв слова для точки фиксации при бионическом чтении.
     */
    public static int computeBionicFixationLength(int letterCount) {
        if (letterCount <= 0) return 0;
        if (letterCount <= 3) return 1;
        if (letterCount <= 5) return 2;
        return Math.min(letterCount - 1, (int) Math.ceil(letterCount * 0.42));
    }

    private static WordToken applyBionicToToken(WordToken src) {
        if (src == null || src.pieces.isEmpty()) return src;
        for (int i = 0; i < src.pieces.size(); i++) {
            WordPiece p = src.pieces.get(i);
            if (p.linkTarget != null) {
                // Ссылки не дробим ради сохранения цельного подчёркивания и области нажатия
                return src;
            }
        }
        WordToken out = new WordToken();
        out.rawStart = src.rawStart;
        out.rawEnd = src.rawEnd;
        for (int i = 0; i < src.pieces.size(); i++) {
            WordPiece p = src.pieces.get(i);
            if ((p.style & (STYLE_BOLD | STYLE_MONO)) != 0 || p.text.isEmpty()) {
                out.addPiece(p.text, p.style, p.linkTarget, p.linkLabel);
            } else {
                appendBionicPiece(out, p.text, p.style, p.linkTarget, p.linkLabel);
            }
        }
        return out;
    }

    private static void appendBionicPiece(WordToken dst, String text, int style, String linkTarget, String linkLabel) {
        int len = text.length();
        int idx = 0;
        while (idx < len) {
            if (!Character.isLetter(text.charAt(idx))) {
                int nonEnd = idx + 1;
                while (nonEnd < len && !Character.isLetter(text.charAt(nonEnd))) {
                    nonEnd++;
                }
                dst.addPiece(text.substring(idx, nonEnd), style, linkTarget, linkLabel);
                idx = nonEnd;
            } else {
                int wordEnd = idx + 1;
                while (wordEnd < len && Character.isLetter(text.charAt(wordEnd))) {
                    wordEnd++;
                }
                int segLen = wordEnd - idx;
                int fixLen = computeBionicFixationLength(segLen);
                if (fixLen > 0) {
                    dst.addPiece(text.substring(idx, idx + fixLen), style | STYLE_BOLD, linkTarget, linkLabel);
                }
                if (fixLen < segLen) {
                    dst.addPiece(text.substring(idx + fixLen, wordEnd), style, linkTarget, linkLabel);
                }
                idx = wordEnd;
            }
        }
    }

    private WordToken[] splitTokenWithHyphen(WordToken token, float spaceLeft, float fontScale, StyleMeasurer measurer, boolean bionicReading) {
        if (token == null || token.pieces.isEmpty() || spaceLeft <= 0f) return null;
        if (!bionicReading && token.pieces.size() != 1) return null;

        int baseStyle = token.pieces.get(0).style;
        String linkTarget = token.pieces.get(0).linkTarget;
        String linkLabel = token.pieces.get(0).linkLabel;
        if (linkTarget != null || (baseStyle & STYLE_MONO) != 0) return null;

        if (bionicReading && token.pieces.size() > 1) {
            baseStyle = baseStyle & ~STYLE_BOLD;
            for (int i = 0; i < token.pieces.size(); i++) {
                WordPiece p = token.pieces.get(i);
                if (p.linkTarget != null || (p.style & STYLE_MONO) != 0) return null;
                if ((p.style & ~STYLE_BOLD) != baseStyle) return null;
            }
        }

        String plain = token.getPlainText();
        measurer.prepare(bionicReading ? (baseStyle | STYLE_BOLD) : baseStyle, fontScale);
        String[] split = hyphenator.splitWordForWidth(plain, spaceLeft, measurer);
        if (split == null) return null;

        int baseStart = token.rawStart >= 0 ? token.rawStart : 0;
        int origSpan = Math.max(1, (token.rawEnd > baseStart) ? (token.rawEnd - baseStart) : plain.length());
        int splitLen = plain.startsWith(split[0])
                ? split[0].length()
                : (split[0].endsWith("-") ? split[0].length() - 1 : split[0].length());
        int consumedChars = Math.min(origSpan, Math.max(1, splitLen));

        int boldPrefixLen = 0;
        if (bionicReading && token.pieces.size() > 1 && (token.pieces.get(0).style & STYLE_BOLD) != 0) {
            boldPrefixLen = token.pieces.get(0).text.length();
        } else if (bionicReading) {
            WordToken bionicWhole = applyBionicToToken(token);
            if (!bionicWhole.pieces.isEmpty() && (bionicWhole.pieces.get(0).style & STYLE_BOLD) != 0) {
                boldPrefixLen = bionicWhole.pieces.get(0).text.length();
            }
        }

        WordToken headTok = buildPreservedStyleChunk(
                split[0], baseStart, baseStart + consumedChars,
                baseStyle, Math.min(boldPrefixLen, split[0].length()), linkTarget, linkLabel);

        int remainingBold = Math.max(0, boldPrefixLen - consumedChars);
        WordToken restTok = buildPreservedStyleChunk(
                split[1], headTok.rawEnd, Math.max(headTok.rawEnd, baseStart + origSpan),
                baseStyle, remainingBold, linkTarget, linkLabel);

        return new WordToken[]{headTok, restTok};
    }

    private static WordToken buildPreservedStyleChunk(
            String text,
            int rawStart,
            int rawEnd,
            int baseStyle,
            int boldPrefixLen,
            String linkTarget,
            String linkLabel) {
        WordToken tok = new WordToken();
        tok.rawStart = rawStart;
        tok.rawEnd = rawEnd;
        if (text == null || text.isEmpty()) return tok;
        int safeBold = Math.max(0, Math.min(boldPrefixLen, text.length()));
        if (safeBold > 0 && (baseStyle & (STYLE_BOLD | STYLE_MONO)) == 0) {
            tok.addPiece(text.substring(0, safeBold), baseStyle | STYLE_BOLD, linkTarget, linkLabel);
            if (safeBold < text.length()) {
                tok.addPiece(text.substring(safeBold), baseStyle, linkTarget, linkLabel);
            }
        } else {
            tok.addPiece(text, baseStyle, linkTarget, linkLabel);
        }
        return tok;
    }

    private static boolean canForceCharSplit(WordToken token) {
        if (token == null || token.pieces.isEmpty()) return false;
        if (token.pieces.size() == 1) return true;
        int baseStyle = token.pieces.get(0).style & ~STYLE_BOLD;
        String target = token.pieces.get(0).linkTarget;
        for (int i = 1; i < token.pieces.size(); i++) {
            WordPiece p = token.pieces.get(i);
            if ((p.style & ~STYLE_BOLD) != baseStyle) return false;
            if (target == null ? p.linkTarget != null : !target.equals(p.linkTarget)) return false;
        }
        return true;
    }

    private static int computeSafeCharCut(String remText, float maxPartW, StyleMeasurer measurer) {
        int len = remText.length();
        if (len <= 1 || measurer.measureWidth(remText) <= maxPartW) {
            return len;
        }
        int totalLetters = countLettersInRange(remText, 0, len);
        boolean wordLike = (totalLetters >= 4);
        int minCut = 1;
        int maxCut = len - 1;
        if (wordLike) {
            int firstTwo = findPrefixWithMinLetters(remText, 2);
            int lastTwo = findSuffixStartWithMinLetters(remText, 2);
            if (firstTwo > 0 && lastTwo >= firstTwo
                    && measurer.measureWidth(remText.substring(0, firstTwo)) <= maxPartW) {
                minCut = firstTwo;
                maxCut = lastTwo;
            }
        }
        int cut = maxCut;
        while (cut > minCut && measurer.measureWidth(remText.substring(0, cut)) > maxPartW) {
            cut--;
        }
        if (cut <= 0) {
            cut = 1;
        }
        return cut;
    }

    private static int countLettersInRange(String s, int start, int end) {
        int count = 0;
        for (int i = start; i < end; i++) {
            if (Character.isLetter(s.charAt(i))) {
                count++;
            }
        }
        return count;
    }

    private static int findPrefixWithMinLetters(String s, int minLetters) {
        int letters = 0;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetter(s.charAt(i))) {
                letters++;
                if (letters >= minLetters) {
                    return i + 1;
                }
            }
        }
        return -1;
    }

    private static int findSuffixStartWithMinLetters(String s, int minLetters) {
        int letters = 0;
        for (int i = s.length() - 1; i >= 0; i--) {
            if (Character.isLetter(s.charAt(i))) {
                letters++;
                if (letters >= minLetters) {
                    return i;
                }
            }
        }
        return -1;
    }
}
