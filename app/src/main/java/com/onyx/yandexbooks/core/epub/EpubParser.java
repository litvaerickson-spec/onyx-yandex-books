package com.onyx.yandexbooks.core.epub;

import android.util.Log;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Serializable;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Stack;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Высокопроизводительный парсер EPUB архивов для E-Ink ридеров Onyx Boox (Android KitKat 4.4+).
 *
 * Ключевые архитектурные принципы:
 * 1. Сохранение целостности глав из <spine>: файлы книги не кромсаются искусственно,
 *    что исключает появление обрывков HTML тегов (<h2, id="...") и пустых частей.
 * 2. Иерархическое дерево оглавления (TocNode): извлекает многоуровневую структуру
 *    из NCX и NAV, нормализует числовые главы ("1" -> "Глава 1"), связывает разделы
 *    со spine-главами и точными символьными смещениями charOffset.
 * 3. Тотальная очистка E-Ink текста: удаляет любые обрывки тегов, атрибутов,
 *    символы [OBJ] (\uFFFC), BOM (\uFEFF) и нормализует межстрочные интервалы.
 */
public class EpubParser {

    private static final String TAG = "EpubParser";

    private static final Pattern P_SPLIT_HEADING = Pattern.compile("<(h[1-2])[^>]*>(.*?)</\\1>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern P_CONTAINER_OPF = Pattern.compile("full-path\\s*=\\s*[\"']([^\"']+\\.opf)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern P_OPF_ITEM = Pattern.compile("<item\\b([^>]*)>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern P_OPF_ITEMREF = Pattern.compile("<itemref\\b([^>]*)>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern P_OPF_META = Pattern.compile("<meta\\b([^>]*)>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern P_H1_TAG = Pattern.compile("<h1[^>]*>(.*?)</h1>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern P_H2_TAG = Pattern.compile("<h2[^>]*>(.*?)</h2>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern P_TITLE_TAG = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern P_IMG_TAG = Pattern.compile("<img\\s+[^>]*?src\\s*=\\s*[\"']([^\"']+)[\"'][^>]*?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern P_SVG_IMAGE_TAG = Pattern.compile("<image\\s+[^>]*?(?:xlink:href|href)\\s*=\\s*[\"']([^\"']+)[\"'][^>]*?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern P_NUMERIC_ENTITY = Pattern.compile("&#(x[0-9a-fA-F]+|[0-9]+);");
    private static final Pattern P_BODY_OPEN = Pattern.compile("(?is)<body\\b[^>]*>");
    private static final Pattern P_BODY_CLOSE = Pattern.compile("(?is)</body>");
    private static final Pattern P_CFI_STEP = Pattern.compile("/(\\d+)(?:\\[([^\\]]+)\\])?");
    private static final Pattern P_XML_ENCODING = Pattern.compile("(?i)encoding\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern P_CLEAN_COMMENTS = Pattern.compile("(?s)<!--.*?-->");
    private static final Pattern P_CLEAN_HEAD_BLOCK = Pattern.compile("(?is)<(script|style|head).*?>.*?</\\1>");
    private static final Pattern P_CLEAN_HR = Pattern.compile("(?i)<hr\\s*/?>");
    private static final Pattern P_CLEAN_EMPTY_SEP_P = Pattern.compile("(?i)<p[^>]*>(\\s*|&nbsp;|<br\\s*/?>|\\*\\s*\\*\\s*\\*)</p>");
    private static final Pattern P_CLEAN_BR = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern P_CLEAN_TD_TH = Pattern.compile("(?i)</(?:td|th)>");
    private static final Pattern P_CLEAN_BLOCK_TAGS = Pattern.compile("(?i)</?(?:p|div|h[1-6]|li|blockquote|tr|caption|section|article|header|footer|aside|dd)[^>]*>");
    private static final Pattern P_CLEAN_ANY_TAG = Pattern.compile("<[^>]+>");
    private static final Pattern P_CLEAN_TRAIL_TAG = Pattern.compile("<[^>]*$");
    private static final Pattern P_CLEAN_LEAD_TAG = Pattern.compile("^[^<]*>");
    private static final Pattern P_WHITESPACE_RUN = Pattern.compile("\\s+");

    public static class ChapterData {
        public String id;
        public String title;
        public String textContent;
        public String fileHref;
        public int spineIndex;
        public int originalOpfSpineIndex = -1;
        public String opfItemId = "";
        public int rawHtmlStartOffset = 0;
        public int rawHtmlEndOffset = -1;
        public Map<String, Integer> anchorCharOffsets;
    }

    private static class SpineItem {
        final String href;
        final String idref;
        final int originalOpfSpineIndex;

        SpineItem(String href, String idref, int originalOpfSpineIndex) {
            this.href = href;
            this.idref = idref != null ? idref : "";
            this.originalOpfSpineIndex = originalOpfSpineIndex;
        }
    }

    public static class TocNode implements Serializable {
        private static final long serialVersionUID = 1L;
        public String id;
        public String title;
        public String rawHref;     // Полная ссылка (например: text/part1.xhtml#part4)
        public String fileHref;    // Путь к файлу без якоря (например: text/part1.xhtml)
        public String anchor;      // Якорь (например: part4) или null
        public int level;          // 0 = корневой раздел, 1 = подраздел, 2 = под-подраздел...
        public int spineIndex;     // Индекс spine-главы в списке глав (0, 1, 2...)
        public int charOffset;     // Точное символьное смещение в тексте главы (0 если начало)
        public int pageNumber = 1; // Номер страницы в книге
        public boolean hasChildren;
        public boolean isExpanded;
        public ArrayList<TocNode> children = new ArrayList<>();

        public TocNode() {}

        public TocNode(String id, String title, String rawHref, int level) {
            this.id = id;
            this.title = normalizeTitle(title);
            this.rawHref = (rawHref != null) ? rawHref.trim() : "";
            if (this.rawHref.contains("#")) {
                int hashIdx = this.rawHref.indexOf('#');
                this.fileHref = this.rawHref.substring(0, hashIdx).trim();
                this.anchor = this.rawHref.substring(hashIdx + 1).trim();
            } else {
                this.fileHref = this.rawHref;
                this.anchor = null;
            }
            this.level = level;
            this.isExpanded = (level == 0); // Раскрыт верхний уровень по умолчанию
        }

        public static String normalizeTitle(String raw) {
            if (raw == null) return "";
            String t = raw.trim();
            if (t.matches("^\\d+$")) {
                return "Глава " + t;
            }
            if (t.matches("(?i)^[ivxlcdm]+$") && t.length() <= 8) {
                return "Глава " + t.toUpperCase();
            }
            return t;
        }
    }

    public static class ParseResult {
        public List<ChapterData> chapters = new ArrayList<>();
        public List<TocNode> tocTree = new ArrayList<>();
        public String coverImagePath = null;
        public Map<String, String> footnotes = new HashMap<>();
        public Map<String, String> epubFonts = new HashMap<>();
        public Map<String, byte[]> fb2Binaries = new HashMap<>();
        public boolean drmProtected = false;
        public String errorDetail = null;
    }

    private static volatile java.util.concurrent.ThreadFactory workerThreadFactory;

    public static void setWorkerThreadFactory(java.util.concurrent.ThreadFactory factory) {
        workerThreadFactory = factory;
    }

    public static List<ChapterData> parseEpub(File epubFile) {
        ParseResult result = parseEpubFull(epubFile, null);
        return result.chapters;
    }

    public static ParseResult parseEpubFull(File epubFile) {
        return parseEpubFull(epubFile, null, null);
    }

    public static ParseResult parseEpubFull(File epubFile, File destFontsDir) {
        return parseEpubFull(epubFile, destFontsDir, null);
    }

    public static ParseResult parseEpubFull(File epubFile, File destFontsDir, java.util.concurrent.atomic.AtomicBoolean cancelFlag) {
        return parseEpubFull(epubFile, destFontsDir, cancelFlag, true);
    }

    public static ParseResult parseEpubFull(
            File epubFile,
            File destFontsDir,
            java.util.concurrent.atomic.AtomicBoolean cancelFlag,
            boolean includeHeavyExtras) {
        ParseResult result = new ParseResult();
        if (cancelFlag != null && cancelFlag.get()) {
            return null;
        }
        if (epubFile == null || !epubFile.exists() || epubFile.length() == 0) {
            Log.e(TAG, "EPUB file does not exist or is empty");
            com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "EPUB file missing or empty");
            return result;
        }

        // Если пользовательский файл из «Файлы» пришёл в формате сырого FB2 XML (не ZIP) — парсим напрямую
        if (!hasZipSignature(epubFile) && looksLikeFb2File(epubFile)) {
            FileInputStream fis = null;
            try {
                fis = new FileInputStream(epubFile);
                ParseResult fb2Res = parseFb2Stream(fis, cancelFlag);
                if (cancelFlag != null && cancelFlag.get()) {
                    return null;
                }
                if (fb2Res != null && !fb2Res.chapters.isEmpty()) {
                    return fb2Res;
                }
            } catch (Throwable t) {
                Log.e(TAG, "Error parsing raw FB2 file: " + epubFile.getAbsolutePath(), t);
                com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "FB2 parse failed", t);
            } finally {
                if (fis != null) {
                    closeQuietly(fis);
                }
            }
            return result;
        }

        ZipFile zip = null;
        try {
            long pt0 = System.currentTimeMillis();
            zip = openZipFileSafe(epubFile);
            ArchiveSafetyGuard.validateZipArchive(zip);

            if (detectEncryptedNonFontContent(zip)) {
                result.drmProtected = true;
                result.errorDetail = "Книга защищена DRM и не может быть открыта.";
                Log.w(TAG, "DRM-protected EPUB detected: " + epubFile.getName());
                return result;
            }
            final Map<String, ZipEntry> zipEntryIndex = buildZipEntryIndex(zip);
            long ptVal = System.currentTimeMillis();

            // 1. Поиск пути к OPF манифесту в META-INF/container.xml
            String opfPath = findOpfPath(zip);
            String opfBaseDir = "";
            if (opfPath != null && opfPath.contains("/")) {
                opfBaseDir = opfPath.substring(0, opfPath.lastIndexOf('/') + 1);
            }

            // 2. Парсинг spine и manifest из OPF
            List<String> chapterHrefs = new ArrayList<>();
            List<SpineItem> spineItems = new ArrayList<>();
            Map<String, String> manifestHrefMap = new HashMap<>();
            String ncxPathFromOpf = null;
            String navPathFromOpf = null;

            if (opfPath != null) {
                String opfXml = readSanitizedOpfXml(zip, opfPath);
                if (opfXml != null) {
                    spineItems = parseOpfSpineDetailedFromXml(opfXml, opfBaseDir, manifestHrefMap);
                    for (SpineItem si : spineItems) {
                        chapterHrefs.add(si.href);
                    }
                    ncxPathFromOpf = findNcxPathFromOpfXml(opfXml, opfBaseDir);
                    navPathFromOpf = findNavPathFromOpfXml(opfXml, opfBaseDir);
                    result.coverImagePath = findCoverImageFromOpfXml(opfXml, opfBaseDir);
                }
            }
            long ptOpf = System.currentTimeMillis();

            // Fallback: если spine не удалось прочесть, собираем все xhtml/html файлы
            if (chapterHrefs.isEmpty()) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                List<String> allHtml = new ArrayList<>();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    String lower = name.toLowerCase(java.util.Locale.US);
                    int lastSlash = lower.lastIndexOf('/');
                    String baseName = lastSlash >= 0 ? lower.substring(lastSlash + 1) : lower;
                    boolean isMetaDoc = baseName.startsWith("cover")
                            || baseName.startsWith("toc")
                            || "nav.xhtml".equals(baseName)
                            || "nav.html".equals(baseName)
                            || baseName.startsWith("nav-")
                            || baseName.startsWith("nav_");
                    if ((lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm"))
                            && !isMetaDoc) {
                        allHtml.add(name);
                    }
                }
                Collections.sort(allHtml);
                chapterHrefs.addAll(allHtml);
            }

            // Fallback для архивов .fb2.zip (личные загрузки из раздела «Файлы»)
            if (chapterHrefs.isEmpty()) {
                String fb2EntryPath = findAnyEntryByExtension(zip, ".fb2");
                if (fb2EntryPath != null) {
                    ZipEntry fb2Entry = findZipEntry(zip, fb2EntryPath);
                    if (fb2Entry != null) {
                        InputStream fb2Is = null;
                        try {
                            fb2Is = zip.getInputStream(fb2Entry);
                            ParseResult fb2Res = parseFb2Stream(fb2Is, cancelFlag);
                            if (cancelFlag != null && cancelFlag.get()) {
                                return null;
                            }
                            if (fb2Res != null && !fb2Res.chapters.isEmpty()) {
                                return fb2Res;
                            }
                        } finally {
                            if (fb2Is != null) {
                                closeQuietly(fb2Is);
                            }
                        }
                    }
                }
            }

            // 3. Извлечение реального иерархического оглавления (NCX или EPUB 3 NAV)
            List<TocNode> tocTree = new ArrayList<>();
            if (ncxPathFromOpf != null) {
                tocTree = parseNcxTree(zip, ncxPathFromOpf);
            }
            if (tocTree.isEmpty() && navPathFromOpf != null) {
                tocTree = parseNavTree(zip, navPathFromOpf);
            }
            if (tocTree.isEmpty()) {
                String anyNcx = findAnyEntryByExtension(zip, ".ncx");
                if (anyNcx != null) {
                    tocTree = parseNcxTree(zip, anyNcx);
                }
            }

            // Быстрый поиск названия по fileHref из TOC
            Map<String, String> tocFileTitleMap = new HashMap<>();
            populateTocTitles(tocTree, tocFileTitleMap);
            long ptToc = System.currentTimeMillis();

            // 4. Загрузка глав непосредственно из spine с сохранением HTML/CSS разметки и ссылок
            Map<Integer, String> rawHtmlCache = new HashMap<>();
            Map<String, String> cssFileCache = new HashMap<>();
            Map<String, EpubFormatting.CssSheet> parsedCssSheetCache = new HashMap<>();
            List<ChapterData> chapters = new ArrayList<>();

            if (chapterHrefs.size() == 1) {
                // Если файл книги всего 1 большой HTML: проверяем деление по h1/h2
                SpineItem singleMeta = spineItems.isEmpty() ? null : spineItems.get(0);
                List<ChapterData> byHeadings = splitSingleFileByHeadings(zip, chapterHrefs.get(0), singleMeta, rawHtmlCache, cancelFlag);
                if (cancelFlag != null && cancelFlag.get()) {
                    return null;
                }
                if (byHeadings != null && byHeadings.size() > 1) {
                    chapters = byHeadings;
                }
            }
            long ptSplit = System.currentTimeMillis();
            final java.util.concurrent.atomic.AtomicLong cssAccumMs = new java.util.concurrent.atomic.AtomicLong(0L);
            final java.util.concurrent.atomic.AtomicLong htmlAccumMs = new java.util.concurrent.atomic.AtomicLong(0L);
            final java.util.concurrent.atomic.AtomicLong rawAccumMs = new java.util.concurrent.atomic.AtomicLong(0L);
            int parallelWorkers = 1;

            if (chapters.isEmpty()) {
                final Map<String, Set<String>> expectedAnchorsByFile = (!includeHeavyExtras && !tocTree.isEmpty())
                        ? collectExpectedTocAnchors(tocTree)
                        : Collections.<String, Set<String>>emptyMap();
                final int spineCount = chapterHrefs.size();
                final List<String> finalChapterHrefs = chapterHrefs;
                final List<SpineItem> finalSpineItems = spineItems;
                final Map<String, String> finalTocFileTitleMap = tocFileTitleMap;
                final Map<Integer, String> finalRawHtmlCache = rawHtmlCache;
                final Map<String, String> finalCssFileCache = cssFileCache;
                final Map<String, EpubFormatting.CssSheet> finalParsedCssSheetCache = parsedCssSheetCache;
                final ZipFile finalZip = zip;
                final boolean finalIncludeHeavyExtras = includeHeavyExtras;
                final ChapterData[] parsedSlots = new ChapterData[spineCount];

                if (spineCount >= 4 && Runtime.getRuntime().availableProcessors() >= 2) {
                    parallelWorkers = 2;
                    final ParallelChapterWorker worker = new ParallelChapterWorker(
                            finalZip,
                            zipEntryIndex,
                            finalChapterHrefs,
                            finalSpineItems,
                            finalTocFileTitleMap,
                            finalRawHtmlCache,
                            finalCssFileCache,
                            finalParsedCssSheetCache,
                            expectedAnchorsByFile,
                            finalIncludeHeavyExtras,
                            cancelFlag,
                            parsedSlots,
                            rawAccumMs,
                            cssAccumMs,
                            htmlAccumMs);

                    java.util.concurrent.ThreadFactory tf = workerThreadFactory;
                    Thread helper;
                    if (tf != null) {
                        helper = tf.newThread(worker);
                    } else {
                        helper = java.util.concurrent.Executors.defaultThreadFactory().newThread(worker);
                        helper.setName("ybooks-epub-par");
                        helper.setDaemon(true);
                    }
                    helper.start();
                    try {
                        worker.run();
                    } finally {
                        boolean interrupted = false;
                        while (true) {
                            try {
                                helper.join();
                                break;
                            } catch (InterruptedException ie) {
                                interrupted = true;
                            }
                        }
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    Throwable err = worker.workerError.get();
                    if (err != null) {
                        if (err instanceof RuntimeException) throw (RuntimeException) err;
                        if (err instanceof Error) throw (Error) err;
                        throw new RuntimeException("Parallel EPUB parse failed", err);
                    }
                    if (cancelFlag != null && cancelFlag.get()) {
                        return null;
                    }
                    for (int s = 0; s < spineCount; s++) {
                        if (parsedSlots[s] != null) {
                            chapters.add(parsedSlots[s]);
                        }
                    }
                } else {
                    for (int s = 0; s < spineCount; s++) {
                        if (cancelFlag != null && cancelFlag.get()) {
                            return null;
                        }
                        String href = finalChapterHrefs.get(s);
                        long ct0 = System.currentTimeMillis();
                        String rawHtml = readEntryRawHtml(finalZip, href, zipEntryIndex);
                        if (rawHtml == null) rawHtml = "";
                        long ct1 = System.currentTimeMillis();
                        rawAccumMs.addAndGet(ct1 - ct0);

                        EpubFormatting.CssSheet cssSheet = EpubFormatting.buildCssSheet(finalZip, rawHtml, href, finalCssFileCache, finalParsedCssSheetCache, zipEntryIndex);
                        long ct2 = System.currentTimeMillis();
                        cssAccumMs.addAndGet(ct2 - ct1);
                        Map<String, Integer> chAnchors = new HashMap<>();
                        String richText = EpubFormatting.extractRichHtmlText(rawHtml, href, cssSheet, cancelFlag, chAnchors);
                        long ct3 = System.currentTimeMillis();
                        htmlAccumMs.addAndGet(ct3 - ct2);
                        if (cancelFlag != null && cancelFlag.get()) {
                            return null;
                        }

                        String normHref = resolveZipPath("", href);
                        if (shouldCacheRawHtml(finalIncludeHeavyExtras, normHref, chAnchors, expectedAnchorsByFile)) {
                            finalRawHtmlCache.put(s, rawHtml);
                        }

                        chapters.add(buildChapterData(s, href, normHref, rawHtml, richText, chAnchors, finalSpineItems, finalTocFileTitleMap));
                    }
                }
            }

            // 4.1 Гарантированное отображение обложки на первой странице книги (Глава 0)
            if (result.coverImagePath != null && !result.coverImagePath.isEmpty() && !chapters.isEmpty()) {
                ChapterData firstCh = chapters.get(0);
                boolean firstHasImage = (firstCh.textContent != null && firstCh.textContent.contains("[IMG:"))
                        || (firstCh.fileHref != null && firstCh.fileHref.toLowerCase().contains("cover"));
                if (!firstHasImage) {
                    ChapterData coverCh = new ChapterData();
                    coverCh.id = "ch_0_cover";
                    coverCh.title = "Обложка";
                    coverCh.textContent = "[IMG:" + result.coverImagePath + "]";
                    coverCh.fileHref = result.coverImagePath;
                    coverCh.spineIndex = 0;
                    coverCh.originalOpfSpineIndex = -1;
                    coverCh.opfItemId = "";
                    chapters.add(0, coverCh);
                    for (int i = 0; i < chapters.size(); i++) {
                        chapters.get(i).spineIndex = i;
                    }
                }
            }

            if (cancelFlag != null && cancelFlag.get()) {
                return null;
            }
            if (includeHeavyExtras) {
                // 5. Извлечение интерактивных сносок для всплывающего просмотра без потери страницы
                extractFootnotes(zip, chapters, chapterHrefs, rawHtmlCache, result.footnotes, cancelFlag);

                // 5.1 Извлечение встроенных в EPUB шрифтов (опционально включаются в настройках)
                if (destFontsDir != null && (cancelFlag == null || !cancelFlag.get())) {
                    result.epubFonts = EpubFormatting.extractEpubFonts(zip, destFontsDir, cancelFlag);
                }
            }

            long ptChapters = System.currentTimeMillis();
            // 6. Если оглавление TOC было пустым, генерируем базовое оглавление из глав
            if (tocTree.isEmpty()) {
                for (int i = 0; i < chapters.size(); i++) {
                    ChapterData cd = chapters.get(i);
                    TocNode node = new TocNode("toc_" + (i + 1), cd.title, cd.fileHref, 0);
                    node.spineIndex = i;
                    node.charOffset = 0;
                    tocTree.add(node);
                }
            } else {
                // Связываем дерево TOC со сформированными главами и символьными смещениями charOffset
                resolveNodeOffsets(tocTree, chapters, chapterHrefs, rawHtmlCache, cancelFlag);
                if (cancelFlag != null && cancelFlag.get()) {
                    return null;
                }
            }
            long ptOff = System.currentTimeMillis();
            com.onyx.yandexbooks.core.diag.DiagLogger.i(TAG,
                    "Parse breakdown: val=" + (ptVal - pt0)
                            + ", opf=" + (ptOpf - ptVal)
                            + ", toc=" + (ptToc - ptOpf)
                            + ", split=" + (ptSplit - ptToc)
                            + ", raw=" + rawAccumMs.get()
                            + ", css=" + cssAccumMs.get()
                            + ", html=" + htmlAccumMs.get()
                            + ", chLoop=" + (ptChapters - ptSplit)
                            + ", off=" + (ptOff - ptChapters)
                            + ", ch=" + chapters.size()
                            + ", spine=" + chapterHrefs.size()
                            + ", par=" + parallelWorkers);
            rawHtmlCache.clear();

            result.chapters = chapters;
            result.tocTree = tocTree;

        } catch (Throwable e) {
            Log.e(TAG, "Error parsing EPUB: " + epubFile.getAbsolutePath(), e);
            com.onyx.yandexbooks.core.diag.DiagLogger.e(TAG, "EPUB parse failed", e);
        } finally {
            if (zip != null) {
                closeQuietly(zip);
            }
        }

        return result;
    }

    private static void populateTocTitles(List<TocNode> nodes, Map<String, String> outMap) {
        populateTocTitlesWithParent(nodes, null, outMap);
    }

    private static void populateTocTitlesWithParent(List<TocNode> nodes, String parentTitle, Map<String, String> outMap) {
        if (nodes == null) return;
        for (TocNode n : nodes) {
            if (n.title != null && !n.title.isEmpty() && parentTitle != null && !parentTitle.isEmpty()) {
                // В многотомниках ("Всадники Перна" 4-в-1) дополняем "Глава X" названием тома/книги,
                // чтобы не путать Главу 5 Книги 1 и Главу 5 Книги 4
                String lower = n.title.toLowerCase();
                if ((lower.startsWith("глава ") || lower.startsWith("часть ")
                        || lower.startsWith("chapter ") || lower.startsWith("part ")
                        || lower.equals("пролог") || lower.equals("эпилог")
                        || lower.matches("^\\d+.*"))
                        && !n.title.contains("•") && !n.title.contains(parentTitle)) {
                    String shortParent = parentTitle.length() > 28 ? parentTitle.substring(0, 28).trim() + "…" : parentTitle.trim();
                    n.title = shortParent + " • " + n.title;
                }
            }
            if (n.fileHref != null && !n.fileHref.isEmpty() && n.title != null && !n.title.isEmpty()) {
                String normHref = resolveZipPath("", n.fileHref);
                if (!normHref.isEmpty() && !outMap.containsKey(normHref)) {
                    outMap.put(normHref, n.title);
                }
                if (!outMap.containsKey(n.fileHref)) {
                    outMap.put(n.fileHref, n.title);
                }
                String fname = n.fileHref.contains("/") ? n.fileHref.substring(n.fileHref.lastIndexOf('/') + 1) : n.fileHref;
                String shortKey = "__short__:" + fname.toLowerCase();
                if (!outMap.containsKey(shortKey)) {
                    outMap.put(shortKey, n.title);
                } else {
                    // Коллизия одноименных файлов в разных папках многотомника (Book1/ch05.xhtml vs Book4/ch05.xhtml) —
                    // отключаем неточный поиск по короткому имени для этого файла!
                    outMap.put(shortKey, "");
                }
            }
            if (n.children != null && !n.children.isEmpty()) {
                populateTocTitlesWithParent(n.children, n.title, outMap);
            }
        }
    }

    private static final class TocLookupIndex {
        final Map<String, List<Integer>> exactNormToChapters = new HashMap<>();
        final Map<String, List<Integer>> shortNameToChapters = new HashMap<>();
        final List<String> normalizedChapterPaths = new ArrayList<>();
        final List<String> normalizedSpinePaths = new ArrayList<>();
        final Map<String, Integer> exactNormToSpine = new HashMap<>();

        TocLookupIndex(List<ChapterData> chapters, List<String> spineHrefs) {
            for (int i = 0; i < chapters.size(); i++) {
                ChapterData cd = chapters.get(i);
                String norm = (cd != null && cd.fileHref != null && !"ch_0_cover".equals(cd.id))
                        ? resolveZipPath("", cd.fileHref).toLowerCase(java.util.Locale.US) : "";
                normalizedChapterPaths.add(norm);
                if (!norm.isEmpty()) {
                    List<Integer> list = exactNormToChapters.get(norm);
                    if (list == null) {
                        list = new ArrayList<>(1);
                        exactNormToChapters.put(norm, list);
                    }
                    list.add(i);

                    int slash = norm.lastIndexOf('/');
                    String fname = slash >= 0 ? norm.substring(slash + 1) : norm;
                    List<Integer> sList = shortNameToChapters.get(fname);
                    if (sList == null) {
                        sList = new ArrayList<>(1);
                        shortNameToChapters.put(fname, sList);
                    }
                    sList.add(i);
                }
            }
            if (spineHrefs != null) {
                for (int s = 0; s < spineHrefs.size(); s++) {
                    String sn = resolveZipPath("", spineHrefs.get(s)).toLowerCase(java.util.Locale.US);
                    normalizedSpinePaths.add(sn);
                    if (!sn.isEmpty() && !exactNormToSpine.containsKey(sn)) {
                        exactNormToSpine.put(sn, s);
                    }
                }
            }
        }

        List<Integer> findChapterCandidates(String rawPath) {
            if (rawPath == null || rawPath.isEmpty()) return null;
            String norm = resolveZipPath("", rawPath).toLowerCase(java.util.Locale.US);
            if (norm.isEmpty()) return null;

            List<Integer> exact = exactNormToChapters.get(norm);
            if (exact != null && !exact.isEmpty()) return exact;

            for (Map.Entry<String, List<Integer>> e : exactNormToChapters.entrySet()) {
                String k = e.getKey();
                if (k.endsWith("/" + norm) || norm.endsWith("/" + k)) {
                    return e.getValue();
                }
            }

            int slash = norm.lastIndexOf('/');
            String fname = slash >= 0 ? norm.substring(slash + 1) : norm;
            String dir = slash >= 0 ? norm.substring(0, slash) : "";
            List<Integer> byName = shortNameToChapters.get(fname);
            if (byName != null && !byName.isEmpty()) {
                if (dir.isEmpty()) return byName;
                List<Integer> filtered = new ArrayList<>();
                for (int idx : byName) {
                    String cp = normalizedChapterPaths.get(idx);
                    String cDir = cp.contains("/") ? cp.substring(0, cp.lastIndexOf('/')) : "";
                    if (cDir.isEmpty() || cDir.equals(dir) || cDir.endsWith("/" + dir) || dir.endsWith("/" + cDir)) {
                        filtered.add(idx);
                    }
                }
                if (!filtered.isEmpty()) return filtered;
            }
            return null;
        }

        int findSpineIdx(String rawPath) {
            if (rawPath == null || rawPath.isEmpty()) return -1;
            String norm = resolveZipPath("", rawPath).toLowerCase(java.util.Locale.US);
            if (norm.isEmpty()) return -1;
            Integer exact = exactNormToSpine.get(norm);
            if (exact != null) return exact;
            for (int s = 0; s < normalizedSpinePaths.size(); s++) {
                String sp = normalizedSpinePaths.get(s);
                if (sp.endsWith("/" + norm) || norm.endsWith("/" + sp)) return s;
            }
            int slash = norm.lastIndexOf('/');
            String fname = slash >= 0 ? norm.substring(slash + 1) : norm;
            for (int s = 0; s < normalizedSpinePaths.size(); s++) {
                String sp = normalizedSpinePaths.get(s);
                String sf = sp.contains("/") ? sp.substring(sp.lastIndexOf('/') + 1) : sp;
                if (sf.equals(fname)) return s;
            }
            return -1;
        }
    }

    private static final class AnchoredTocTarget {
        final TocNode node;
        final int anchorTagStart;
        final String chapterText;
        int visibleBefore;

        AnchoredTocTarget(TocNode node, int anchorTagStart, String chapterText) {
            this.node = node;
            this.anchorTagStart = anchorTagStart;
            this.chapterText = chapterText;
        }
    }

    private static final class SliceAnchorBucket {
        final String rawHtml;
        final int sliceStart;
        final int sliceEnd;
        final List<AnchoredTocTarget> targets = new ArrayList<>();

        SliceAnchorBucket(String rawHtml, int sliceStart, int sliceEnd) {
            this.rawHtml = rawHtml;
            this.sliceStart = sliceStart;
            this.sliceEnd = sliceEnd;
        }
    }

    private static void resolveNodeOffsets(List<TocNode> nodes, List<ChapterData> chapters, List<String> spineHrefs, Map<Integer, String> rawHtmlCache,
                                           java.util.concurrent.atomic.AtomicBoolean cancelFlag) {
        if (nodes == null || chapters == null || chapters.isEmpty()) return;
        if (cancelFlag != null && cancelFlag.get()) return;
        TocLookupIndex lookup = new TocLookupIndex(chapters, spineHrefs);
        Map<Integer, Map<String, Integer>> anchorMapsBySpineFile = new HashMap<>();
        Map<String, SliceAnchorBucket> buckets = new HashMap<>();
        resolveNodeOffsetsCollect(nodes, chapters, lookup, rawHtmlCache, anchorMapsBySpineFile, buckets, cancelFlag);
        if (cancelFlag != null && cancelFlag.get()) return;
        for (SliceAnchorBucket bucket : buckets.values()) {
            if (cancelFlag != null && cancelFlag.get()) return;
            resolveAnchoredSliceBucket(bucket);
        }
    }

    private static void resolveNodeOffsetsCollect(
            List<TocNode> nodes,
            List<ChapterData> chapters,
            TocLookupIndex lookup,
            Map<Integer, String> rawHtmlCache,
            Map<Integer, Map<String, Integer>> anchorMapsBySpineFile,
            Map<String, SliceAnchorBucket> buckets,
            java.util.concurrent.atomic.AtomicBoolean cancelFlag) {
        if (nodes == null || chapters == null || chapters.isEmpty()) return;

        for (TocNode node : nodes) {
            if (cancelFlag != null && cancelFlag.get()) return;
            List<Integer> candidates = lookup.findChapterCandidates(node.fileHref);
            if ((candidates == null || candidates.isEmpty()) && node.rawHref != null && !node.rawHref.isEmpty()) {
                candidates = lookup.findChapterCandidates(node.rawHref);
            }

            int matchedChapter = (candidates != null && !candidates.isEmpty()) ? candidates.get(0) : -1;
            if (matchedChapter < 0) {
                int sIdx = lookup.findSpineIdx(node.fileHref);
                if (sIdx >= 0 && sIdx < lookup.normalizedSpinePaths.size()) {
                    candidates = lookup.findChapterCandidates(lookup.normalizedSpinePaths.get(sIdx));
                    if (candidates != null && !candidates.isEmpty()) {
                        matchedChapter = candidates.get(0);
                    }
                }
            }
            if (matchedChapter < 0) {
                matchedChapter = 0;
            }

            node.spineIndex = matchedChapter;
            node.charOffset = 0;

            if (node.anchor != null && !node.anchor.isEmpty()) {
                String cleanAnchor = node.anchor.trim();
                if (cleanAnchor.startsWith("#")) cleanAnchor = cleanAnchor.substring(1).trim();
                String cleanAnchorLower = cleanAnchor.toLowerCase(java.util.Locale.US);
                boolean resolvedFromDirectAnchors = false;
                if (!cleanAnchorLower.isEmpty()) {
                    if (candidates != null && candidates.size() > 1) {
                        for (int cIdx : candidates) {
                            ChapterData cd = chapters.get(cIdx);
                            if (cd != null && cd.anchorCharOffsets != null) {
                                Integer exactOff = cd.anchorCharOffsets.get(cleanAnchorLower);
                                if (exactOff != null && exactOff >= 0) {
                                    matchedChapter = cIdx;
                                    node.spineIndex = cIdx;
                                    node.charOffset = exactOff;
                                    resolvedFromDirectAnchors = true;
                                    break;
                                }
                            }
                        }
                    } else if (matchedChapter >= 0 && matchedChapter < chapters.size()) {
                        ChapterData cdMatched = chapters.get(matchedChapter);
                        Integer exactOff = (cdMatched != null && cdMatched.anchorCharOffsets != null)
                                ? cdMatched.anchorCharOffsets.get(cleanAnchorLower)
                                : null;
                        if (exactOff != null && exactOff >= 0) {
                            node.charOffset = exactOff;
                            resolvedFromDirectAnchors = true;
                        }
                    }
                }
                if (!resolvedFromDirectAnchors) {
                    int spineFileIndex = lookup.findSpineIdx(node.fileHref);
                    String rawHtml = (spineFileIndex >= 0) ? rawHtmlCache.get(spineFileIndex) : null;
                    if (rawHtml != null) {
                        Map<String, Integer> anchorMap = anchorMapsBySpineFile.get(spineFileIndex);
                        if (anchorMap == null) {
                            anchorMap = EpubFormatting.buildAnchorOffsetMap(rawHtml);
                            anchorMapsBySpineFile.put(spineFileIndex, anchorMap);
                        }
                        Integer mappedStart = !cleanAnchorLower.isEmpty()
                                ? anchorMap.get(cleanAnchorLower)
                                : null;
                        int anchorTagStart = (mappedStart != null) ? mappedStart : findAnchorOffset(rawHtml, node.anchor);
                        if (anchorTagStart >= 0 && anchorTagStart < rawHtml.length()) {
                            // Если один HTML-файл разбит по заголовкам h1/h2 на несколько глав — находим точный фрагмент!
                            if (candidates != null && candidates.size() > 1) {
                                for (int cIdx : candidates) {
                                    ChapterData cd = chapters.get(cIdx);
                                    int end = (cd.rawHtmlEndOffset > cd.rawHtmlStartOffset) ? cd.rawHtmlEndOffset : rawHtml.length();
                                    if (anchorTagStart >= cd.rawHtmlStartOffset && anchorTagStart < end) {
                                        matchedChapter = cIdx;
                                        node.spineIndex = matchedChapter;
                                        break;
                                    }
                                }
                            }
                            ChapterData cdMatched = (matchedChapter >= 0 && matchedChapter < chapters.size())
                                    ? chapters.get(matchedChapter) : null;
                            Integer exactAnchorOff = (cdMatched != null && cdMatched.anchorCharOffsets != null && !cleanAnchorLower.isEmpty())
                                    ? cdMatched.anchorCharOffsets.get(cleanAnchorLower)
                                    : null;
                            if (exactAnchorOff != null && exactAnchorOff >= 0) {
                                node.charOffset = exactAnchorOff;
                            } else {
                                int sliceStart = (cdMatched != null) ? cdMatched.rawHtmlStartOffset : 0;
                                int sliceEnd = (cdMatched != null && cdMatched.rawHtmlEndOffset > sliceStart)
                                        ? Math.min(cdMatched.rawHtmlEndOffset, rawHtml.length()) : rawHtml.length();
                                int localAnchorStart = anchorTagStart - sliceStart;
                                if (localAnchorStart > 0 && sliceStart < sliceEnd) {
                                    String chText = cdMatched != null ? cdMatched.textContent : null;
                                    String bucketKey = spineFileIndex + ":" + sliceStart + ":" + sliceEnd;
                                    SliceAnchorBucket bucket = buckets.get(bucketKey);
                                    if (bucket == null) {
                                        bucket = new SliceAnchorBucket(rawHtml, sliceStart, sliceEnd);
                                        buckets.put(bucketKey, bucket);
                                    }
                                    bucket.targets.add(new AnchoredTocTarget(node, anchorTagStart, chText));
                                }
                            }
                        }
                    }
                }
            }

            node.hasChildren = (node.children != null && !node.children.isEmpty());
            if (node.children != null && !node.children.isEmpty()) {
                resolveNodeOffsetsCollect(node.children, chapters, lookup, rawHtmlCache, anchorMapsBySpineFile, buckets, cancelFlag);
            }
        }
    }

    private static void resolveAnchoredSliceBucket(SliceAnchorBucket bucket) {
        if (bucket == null || bucket.targets.isEmpty() || bucket.rawHtml == null) return;
        String rawHtml = bucket.rawHtml;
        int len = Math.min(bucket.sliceEnd, rawHtml.length());
        int start = Math.max(0, bucket.sliceStart);
        if (start == 0) {
            int bodyStart = rawHtml.indexOf("<body");
            if (bodyStart < 0) bodyStart = rawHtml.indexOf("<BODY");
            if (bodyStart >= 0 && bodyStart < len) {
                int gt = rawHtml.indexOf('>', bodyStart);
                if (gt > bodyStart && gt < len) start = gt + 1;
            }
        }

        List<AnchoredTocTarget> targets = bucket.targets;
        if (targets.size() > 1) {
            Collections.sort(targets, new java.util.Comparator<AnchoredTocTarget>() {
                @Override
                public int compare(AnchoredTocTarget a, AnchoredTocTarget b) {
                    return Integer.compare(a.anchorTagStart, b.anchorTagStart);
                }
            });
        }

        int cursorIdx = 0;
        int nTargets = targets.size();
        while (cursorIdx < nTargets && targets.get(cursorIdx).anchorTagStart <= start) {
            targets.get(cursorIdx).node.charOffset = 0;
            cursorIdx++;
        }
        if (cursorIdx >= nTargets) return;

        int visibleTotal = 0;
        boolean inTag = false;
        boolean prevSpace = true;
        int i = start;
        while (i < len) {
            while (cursorIdx < nTargets && i >= targets.get(cursorIdx).anchorTagStart) {
                targets.get(cursorIdx).visibleBefore = visibleTotal;
                cursorIdx++;
            }
            if (!inTag && rawHtml.startsWith("<!--", i)) {
                int endCom = rawHtml.indexOf("-->", i + 4);
                i = (endCom >= 0 && endCom + 3 <= len) ? endCom + 3 : len;
                continue;
            }
            char c = rawHtml.charAt(i);
            if (c == '<') {
                inTag = true;
                if (i + 6 < len && (rawHtml.regionMatches(true, i, "<style", 0, 6) || rawHtml.regionMatches(true, i, "<script", 0, 7))) {
                    String closeTag = rawHtml.regionMatches(true, i, "<style", 0, 6) ? "</style>" : "</script>";
                    int endBlk = -1;
                    for (int k = i + 6; k + closeTag.length() <= len; k++) {
                        if (rawHtml.regionMatches(true, k, closeTag, 0, closeTag.length())) {
                            endBlk = k + closeTag.length();
                            break;
                        }
                    }
                    if (endBlk > i) {
                        i = endBlk;
                        inTag = false;
                        continue;
                    }
                }
            } else if (c == '>') {
                inTag = false;
            } else if (!inTag) {
                if (c <= ' ') {
                    if (!prevSpace) {
                        visibleTotal++;
                        prevSpace = true;
                    }
                } else {
                    visibleTotal++;
                    prevSpace = false;
                }
            }
            i++;
        }
        while (cursorIdx < nTargets) {
            targets.get(cursorIdx).visibleBefore = visibleTotal;
            cursorIdx++;
        }

        for (int t = 0; t < nTargets; t++) {
            AnchoredTocTarget tgt = targets.get(t);
            if (tgt.anchorTagStart <= start) continue;
            tgt.node.charOffset = computeAnchorCharOffsetFromVisible(
                    rawHtml, len, tgt.anchorTagStart, tgt.visibleBefore, visibleTotal, tgt.chapterText);
        }
    }

    private static int computeAnchorCharOffsetFromVisible(
            String rawHtml, int len, int anchorTagStart, int visibleBefore, int visibleTotal, String chapterText) {
        if (visibleBefore < 40) return 0;
        if (chapterText == null || chapterText.isEmpty()) {
            return visibleBefore;
        }
        int chLen = chapterText.length();
        int approx = (visibleTotal > 0)
                ? (int) Math.round(((double) visibleBefore / (double) visibleTotal) * chLen)
                : Math.min(visibleBefore, chLen - 1);
        approx = Math.max(0, Math.min(approx, Math.max(0, chLen - 1)));

        StringBuilder rawSnippet = new StringBuilder(64);
        boolean snInTag = false;
        int snLimit = Math.min(len, anchorTagStart + 500);
        for (int k = anchorTagStart; k < snLimit && rawSnippet.length() < 48; k++) {
            char ch = rawHtml.charAt(k);
            if (ch == '<') {
                snInTag = true;
            } else if (ch == '>') {
                snInTag = false;
            } else if (!snInTag) {
                rawSnippet.append(ch);
            }
        }
        String probe = EpubFormatting.decodeAndCleanTextChunk(rawSnippet.toString()).trim();
        if (probe.length() > 16) {
            probe = probe.substring(0, 16).trim();
        }
        if (probe.length() >= 4) {
            int winStart = Math.max(0, approx - 4000);
            int winEnd = Math.min(chLen, approx + 4000);
            int hit = chapterText.indexOf(probe, winStart);
            if (hit < winStart || hit >= winEnd) {
                hit = findNearestSubstringOffset(chapterText, probe, approx);
            }
            if (hit >= 0 && hit < chLen) {
                int lineStart = chapterText.lastIndexOf('\n', hit);
                return (lineStart >= 0) ? (lineStart + 1) : 0;
            }
        }
        return approx;
    }

    private static int findNearestSubstringOffset(String text, String probe, int approx) {
        int best = -1;
        int bestDist = Integer.MAX_VALUE;
        int idx = text.indexOf(probe);
        while (idx >= 0) {
            int d = Math.abs(idx - approx);
            if (d < bestDist) {
                bestDist = d;
                best = idx;
            }
            idx = text.indexOf(probe, idx + Math.max(1, probe.length()));
        }
        return best;
    }

    private static boolean hrefsExactOrSuffixMatch(String a, String b) {
        if (a == null || b == null) return false;
        String ca = resolveZipPath("", a);
        String cb = resolveZipPath("", b);
        if (ca.isEmpty() || cb.isEmpty()) return false;
        return ca.equalsIgnoreCase(cb) || ca.toLowerCase().endsWith("/" + cb.toLowerCase()) || cb.toLowerCase().endsWith("/" + ca.toLowerCase());
    }

    private static boolean hrefsMatch(String a, String b) {
        if (a == null || b == null) return false;
        if (hrefsExactOrSuffixMatch(a, b)) return true;
        String ca = a.contains("#") ? a.substring(0, a.indexOf('#')).trim() : a.trim();
        String cb = b.contains("#") ? b.substring(0, b.indexOf('#')).trim() : b.trim();
        // Если оба пути содержат разные подпапки (например Book1/ch05.xhtml и Book4/ch05.xhtml),
        // запрещаем ложное склеивание только по имени файла!
        if (ca.contains("/") && cb.contains("/")) {
            String dirA = ca.substring(0, ca.lastIndexOf('/'));
            String dirB = cb.substring(0, cb.lastIndexOf('/'));
            if (!dirA.equalsIgnoreCase(dirB) && !dirA.toLowerCase().endsWith("/" + dirB.toLowerCase()) && !dirB.toLowerCase().endsWith("/" + dirA.toLowerCase())) {
                return false;
            }
        }
        String fa = ca.contains("/") ? ca.substring(ca.lastIndexOf('/') + 1) : ca;
        String fb = cb.contains("/") ? cb.substring(cb.lastIndexOf('/') + 1) : cb;
        return fa.equalsIgnoreCase(fb);
    }

    /**
     * Разделение единого большого XHTML-файла по тегам h1/h2 для книг без детального spine.
     */
    private static List<ChapterData> splitSingleFileByHeadings(ZipFile zip, String href, SpineItem singleMeta, Map<Integer, String> rawHtmlCache,
                                                               java.util.concurrent.atomic.AtomicBoolean cancelFlag) {
        List<ChapterData> list = new ArrayList<>();
        if (cancelFlag != null && cancelFlag.get()) return list;
        String rawHtml = readEntryRawHtml(zip, href);
        if (rawHtml == null || rawHtml.length() < 200) return list;
        if (rawHtmlCache != null) {
            rawHtmlCache.put(0, rawHtml);
        }
        int baseOpfIdx = singleMeta != null ? singleMeta.originalOpfSpineIndex : 0;
        String baseOpfId = (singleMeta != null && singleMeta.idref != null) ? singleMeta.idref : "";

        Matcher m = P_SPLIT_HEADING.matcher(rawHtml);

        class HeadingPos {
            int start;
            String title;
            HeadingPos(int start, String title) {
                this.start = start;
                this.title = title;
            }
        }

        List<HeadingPos> headings = new ArrayList<>();
        while (m.find()) {
            if (cancelFlag != null && cancelFlag.get()) return list;
            String titleText = P_WHITESPACE_RUN.matcher(cleanHtmlText(m.group(2))).replaceAll(" ").trim();
            if (!titleText.isEmpty() && titleText.length() < 120) {
                headings.add(new HeadingPos(m.start(), titleText));
            }
        }

        if (headings.size() >= 2) {
            EpubFormatting.CssSheet cssSheet = EpubFormatting.buildCssSheet(zip, rawHtml, href, null);
            if (headings.get(0).start > 100) {
                Map<String, Integer> frontAnchors = new HashMap<>();
                String front = EpubFormatting.extractRichHtmlText(rawHtml.substring(0, headings.get(0).start), href, cssSheet, cancelFlag, frontAnchors);
                if (cancelFlag != null && cancelFlag.get()) return list;
                if (front.length() > 30) {
                    ChapterData cd0 = new ChapterData();
                    cd0.id = "ch_0";
                    cd0.fileHref = href;
                    cd0.spineIndex = list.size();
                    cd0.originalOpfSpineIndex = baseOpfIdx;
                    cd0.opfItemId = baseOpfId;
                    cd0.title = "Начало книги";
                    cd0.textContent = front;
                    cd0.anchorCharOffsets = frontAnchors;
                    cd0.rawHtmlStartOffset = 0;
                    cd0.rawHtmlEndOffset = headings.get(0).start;
                    list.add(cd0);
                }
            }

            for (int i = 0; i < headings.size(); i++) {
                if (cancelFlag != null && cancelFlag.get()) return list;
                int from = headings.get(i).start;
                int to = (i + 1 < headings.size()) ? headings.get(i + 1).start : rawHtml.length();
                String chHtml = rawHtml.substring(from, to);
                Map<String, Integer> chAnchors = new HashMap<>();
                String formatted = EpubFormatting.extractRichHtmlText(chHtml, href, cssSheet, cancelFlag, chAnchors);
                if (cancelFlag != null && cancelFlag.get()) return list;
                if (formatted.length() > 10) {
                    ChapterData cd = new ChapterData();
                    cd.id = "ch_" + (list.size() + 1);
                    cd.fileHref = href;
                    cd.spineIndex = list.size();
                    cd.originalOpfSpineIndex = baseOpfIdx;
                    cd.opfItemId = baseOpfId;
                    cd.title = TocNode.normalizeTitle(headings.get(i).title);
                    cd.textContent = formatted;
                    cd.anchorCharOffsets = chAnchors;
                    cd.rawHtmlStartOffset = from;
                    cd.rawHtmlEndOffset = to;
                    list.add(cd);
                }
            }
        }
        return list;
    }

    /**
     * Поиск начала открывающего тега <...>, содержащего id="anchor" или name="anchor".
     * Гарантирует возврат индекса '<', исключая разрыв тега наполовину.
     */
    public static int findAnchorOffset(String html, String anchor) {
        if (html == null || anchor == null || anchor.trim().isEmpty()) return -1;
        String cleanAnchor = anchor.trim();
        if (cleanAnchor.startsWith("#")) {
            cleanAnchor = cleanAnchor.substring(1).trim();
        }
        if (cleanAnchor.isEmpty()) return -1;

        // 0. Сверхбыстрый путь без компиляции регулярных выражений (99% реальных EPUB)
        String[] fastNeedles = new String[]{
                "id=\"" + cleanAnchor + "\"",
                "id='" + cleanAnchor + "'",
                "name=\"" + cleanAnchor + "\"",
                "name='" + cleanAnchor + "'"
        };
        for (int k = 0; k < fastNeedles.length; k++) {
            int idx = html.indexOf(fastNeedles[k]);
            while (idx >= 0) {
                boolean boundaryOk = (idx == 0) || !Character.isLetterOrDigit(html.charAt(idx - 1));
                if (boundaryOk) {
                    int tagStart = html.lastIndexOf('<', idx);
                    int tagCloseBefore = html.lastIndexOf('>', idx);
                    if (tagStart >= 0 && tagStart > tagCloseBefore) {
                        return tagStart;
                    }
                }
                idx = html.indexOf(fastNeedles[k], idx + 1);
            }
        }

        // 0.5 Быстрая проверка: если подстрока cleanAnchor вообще отсутствует в HTML (case-insensitive),
        // не компилируем regex и не сканируем весь файл (защита от O(N^2) на битых ссылках в больших книгах)
        if (!containsIgnoreCaseFast(html, cleanAnchor)) {
            return -1;
        }

        // 1. Резервный поиск с пробелами вокруг '=' или другим регистром атрибута (ограничен по размеру HTML)
        if (html.length() <= 300000) {
            Pattern p = Pattern.compile("<[^>]+?\\b(?:id|name)\\s*=\\s*[\"']" + Pattern.quote(cleanAnchor) + "[\"'][^>]*>", Pattern.CASE_INSENSITIVE);
            Matcher m = p.matcher(html);
            if (m.find()) {
                return m.start(); // Начало тега '<'
            }

            // 2. Поиск без кавычек
            Pattern p2 = Pattern.compile("<[^>]+?\\b(?:id|name)\\s*=\\s*" + Pattern.quote(cleanAnchor) + "([\\s>][^>]*)?>", Pattern.CASE_INSENSITIVE);
            Matcher m2 = p2.matcher(html);
            if (m2.find()) {
                return m2.start();
            }
        }

        // 3. Fallback: поиск строки в кавычках и предшествующего символа '<'
        int idx = html.indexOf("\"" + cleanAnchor + "\"");
        if (idx < 0) idx = html.indexOf("'" + cleanAnchor + "'");
        if (idx >= 0) {
            int tagStart = html.lastIndexOf('<', idx);
            return (tagStart >= 0) ? tagStart : idx;
        }

        return -1;
    }

    private static boolean containsIgnoreCaseFast(String haystack, String needle) {
        int nLen = needle.length();
        int hLen = haystack.length();
        if (nLen == 0) return true;
        if (nLen > hLen) return false;
        char firstLo = Character.toLowerCase(needle.charAt(0));
        char firstHi = Character.toUpperCase(needle.charAt(0));
        int max = hLen - nLen;
        for (int i = 0; i <= max; i++) {
            char c = haystack.charAt(i);
            if (c == firstLo || c == firstHi) {
                if (haystack.regionMatches(true, i, needle, 0, nLen)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<String, ZipEntry> buildZipEntryIndex(ZipFile zip) {
        Map<String, ZipEntry> index = new HashMap<>(Math.max(16, zip.size() * 2));
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry e = entries.nextElement();
            if (e == null) continue;
            String name = e.getName();
            if (name == null) continue;
            index.put(name, e);
            String norm = name.replace('\\', '/');
            while (norm.startsWith("/")) norm = norm.substring(1);
            if (!index.containsKey(norm)) {
                index.put(norm, e);
            }
            String lower = norm.toLowerCase(java.util.Locale.US);
            if (!index.containsKey(lower)) {
                index.put(lower, e);
            }
        }
        return index;
    }

    private static Map<String, Set<String>> collectExpectedTocAnchors(List<TocNode> nodes) {
        Map<String, Set<String>> map = new HashMap<>();
        collectExpectedTocAnchorsRec(nodes, map);
        return map;
    }

    private static void collectExpectedTocAnchorsRec(List<TocNode> nodes, Map<String, Set<String>> map) {
        if (nodes == null) return;
        for (TocNode n : nodes) {
            if (n != null) {
                if (n.anchor != null && !n.anchor.trim().isEmpty() && n.fileHref != null && !n.fileHref.isEmpty()) {
                    String normFile = resolveZipPath("", n.fileHref).toLowerCase(java.util.Locale.US);
                    String cleanAnchor = n.anchor.trim();
                    if (cleanAnchor.startsWith("#")) cleanAnchor = cleanAnchor.substring(1).trim();
                    if (!normFile.isEmpty() && !cleanAnchor.isEmpty()) {
                        Set<String> set = map.get(normFile);
                        if (set == null) {
                            set = new java.util.HashSet<>(4);
                            map.put(normFile, set);
                        }
                        set.add(cleanAnchor.toLowerCase(java.util.Locale.US));
                    }
                }
                if (n.children != null && !n.children.isEmpty()) {
                    collectExpectedTocAnchorsRec(n.children, map);
                }
            }
        }
    }

    private static boolean shouldCacheRawHtml(
            boolean includeHeavyExtras,
            String normHref,
            Map<String, Integer> chAnchors,
            Map<String, Set<String>> expectedAnchorsByFile) {
        if (includeHeavyExtras) {
            return true;
        }
        if (expectedAnchorsByFile == null || expectedAnchorsByFile.isEmpty() || normHref == null || normHref.isEmpty()) {
            return false;
        }
        Set<String> expected = expectedAnchorsByFile.get(normHref.toLowerCase(java.util.Locale.US));
        if (expected == null || expected.isEmpty()) {
            return false;
        }
        if (chAnchors == null || chAnchors.isEmpty()) {
            return true;
        }
        for (String a : expected) {
            if (!chAnchors.containsKey(a)) {
                return true;
            }
        }
        return false;
    }

    private static final class ParallelChapterWorker implements Runnable {
        private final Object zipLock = new Object();
        private final java.util.concurrent.atomic.AtomicInteger nextIdx = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicReference<Throwable> workerError = new java.util.concurrent.atomic.AtomicReference<Throwable>(null);

        private final ZipFile zip;
        private final Map<String, ZipEntry> zipEntryIndex;
        private final List<String> chapterHrefs;
        private final List<SpineItem> spineItems;
        private final Map<String, String> tocFileTitleMap;
        private final Map<Integer, String> rawHtmlCache;
        private final Map<String, String> cssFileCache;
        private final Map<String, EpubFormatting.CssSheet> parsedCssSheetCache;
        private final Map<String, Set<String>> expectedAnchorsByFile;
        private final boolean includeHeavyExtras;
        private final java.util.concurrent.atomic.AtomicBoolean cancelFlag;
        private final ChapterData[] parsedSlots;
        private final java.util.concurrent.atomic.AtomicLong rawAccumMs;
        private final java.util.concurrent.atomic.AtomicLong cssAccumMs;
        private final java.util.concurrent.atomic.AtomicLong htmlAccumMs;

        ParallelChapterWorker(
                ZipFile zip,
                Map<String, ZipEntry> zipEntryIndex,
                List<String> chapterHrefs,
                List<SpineItem> spineItems,
                Map<String, String> tocFileTitleMap,
                Map<Integer, String> rawHtmlCache,
                Map<String, String> cssFileCache,
                Map<String, EpubFormatting.CssSheet> parsedCssSheetCache,
                Map<String, Set<String>> expectedAnchorsByFile,
                boolean includeHeavyExtras,
                java.util.concurrent.atomic.AtomicBoolean cancelFlag,
                ChapterData[] parsedSlots,
                java.util.concurrent.atomic.AtomicLong rawAccumMs,
                java.util.concurrent.atomic.AtomicLong cssAccumMs,
                java.util.concurrent.atomic.AtomicLong htmlAccumMs) {
            this.zip = zip;
            this.zipEntryIndex = zipEntryIndex;
            this.chapterHrefs = chapterHrefs;
            this.spineItems = spineItems;
            this.tocFileTitleMap = tocFileTitleMap;
            this.rawHtmlCache = rawHtmlCache;
            this.cssFileCache = cssFileCache;
            this.parsedCssSheetCache = parsedCssSheetCache;
            this.expectedAnchorsByFile = expectedAnchorsByFile;
            this.includeHeavyExtras = includeHeavyExtras;
            this.cancelFlag = cancelFlag;
            this.parsedSlots = parsedSlots;
            this.rawAccumMs = rawAccumMs;
            this.cssAccumMs = cssAccumMs;
            this.htmlAccumMs = htmlAccumMs;
        }

        @Override
        public void run() {
            final int spineCount = chapterHrefs.size();
            try {
                while (true) {
                    if ((cancelFlag != null && cancelFlag.get()) || workerError.get() != null) {
                        return;
                    }
                    int s = nextIdx.getAndIncrement();
                    if (s >= spineCount) {
                        return;
                    }
                    String href = chapterHrefs.get(s);
                    String rawHtml;
                    EpubFormatting.CssSheet cssSheet;
                    long ct0 = System.currentTimeMillis();
                    long ct1;
                    long ct2;
                    synchronized (zipLock) {
                        if ((cancelFlag != null && cancelFlag.get()) || workerError.get() != null) {
                            return;
                        }
                        rawHtml = readEntryRawHtml(zip, href, zipEntryIndex);
                        if (rawHtml == null) rawHtml = "";
                        ct1 = System.currentTimeMillis();
                        cssSheet = EpubFormatting.buildCssSheet(zip, rawHtml, href, cssFileCache, parsedCssSheetCache, zipEntryIndex);
                        ct2 = System.currentTimeMillis();
                    }
                    rawAccumMs.addAndGet(ct1 - ct0);
                    cssAccumMs.addAndGet(ct2 - ct1);

                    Map<String, Integer> chAnchors = new HashMap<>();
                    String richText = EpubFormatting.extractRichHtmlText(rawHtml, href, cssSheet, cancelFlag, chAnchors);
                    long ct3 = System.currentTimeMillis();
                    htmlAccumMs.addAndGet(ct3 - ct2);
                    if (cancelFlag != null && cancelFlag.get()) {
                        return;
                    }

                    String normHref = resolveZipPath("", href);
                    if (shouldCacheRawHtml(includeHeavyExtras, normHref, chAnchors, expectedAnchorsByFile)) {
                        synchronized (rawHtmlCache) {
                            rawHtmlCache.put(s, rawHtml);
                        }
                    }

                    parsedSlots[s] = buildChapterData(s, href, normHref, rawHtml, richText, chAnchors, spineItems, tocFileTitleMap);
                }
            } catch (Throwable t) {
                workerError.compareAndSet(null, t);
            }
        }
    }

    private static ChapterData buildChapterData(
            int s,
            String href,
            String normHref,
            String rawHtml,
            String richText,
            Map<String, Integer> chAnchors,
            List<SpineItem> spineItems,
            Map<String, String> tocFileTitleMap) {
        int chIndex = s + 1;
        ChapterData cd = new ChapterData();
        cd.id = "ch_" + chIndex;
        cd.fileHref = href;
        cd.spineIndex = s;
        if (s < spineItems.size()) {
            cd.originalOpfSpineIndex = spineItems.get(s).originalOpfSpineIndex;
            cd.opfItemId = spineItems.get(s).idref;
        } else {
            cd.originalOpfSpineIndex = s;
        }
        cd.textContent = richText;
        cd.anchorCharOffsets = chAnchors;

        // Название главы (приоритет полного пути href над коротким именем файла для многотомников)
        String title = tocFileTitleMap.get(normHref);
        if (title == null) {
            title = tocFileTitleMap.get(href);
        }
        if (title == null) {
            String fname = href.contains("/") ? href.substring(href.lastIndexOf('/') + 1) : href;
            title = tocFileTitleMap.get("__short__:" + fname.toLowerCase(java.util.Locale.US));
        }
        if (title == null || title.isEmpty()) {
            title = extractTitle(rawHtml, "Глава " + chIndex);
        }
        cd.title = TocNode.normalizeTitle(title);
        return cd;
    }

    private static String readEntryRawHtml(ZipFile zip, String href) {
        return readEntryRawHtml(zip, href, null);
    }

    private static String readEntryRawHtml(ZipFile zip, String href, Map<String, ZipEntry> zipEntryIndex) {
        ZipEntry entry = findZipEntry(zip, href, zipEntryIndex);
        if (entry == null) return null;
        InputStream is = null;
        try {
            if (!ArchiveSafetyGuard.isEntrySafeForSizeAndRatio(entry, ArchiveSafetyGuard.MAX_SINGLE_TEXT_ENTRY_BYTES)) {
                return null;
            }
            is = zip.getInputStream(entry);
            long sz = entry.getSize();
            int hint = (sz > 0 && sz <= ArchiveSafetyGuard.MAX_SINGLE_TEXT_ENTRY_BYTES) ? (int) sz : -1;
            return ArchiveSafetyGuard.readStreamToStringBounded(is, ArchiveSafetyGuard.MAX_SINGLE_TEXT_ENTRY_BYTES, hint);
        } catch (Exception e) {
            return null;
        } finally {
            if (is != null) {
                closeQuietly(is);
            }
        }
    }

    private static int findSpineIndex(List<String> spineHrefs, String targetHref) {
        if (targetHref == null || targetHref.isEmpty()) return -1;
        String cleanTarget = resolveZipPath("", targetHref);
        if (cleanTarget.isEmpty()) {
            cleanTarget = targetHref.contains("#") ? targetHref.substring(0, targetHref.indexOf('#')).trim() : targetHref.trim();
        }

        // 1. Точное или суффиксное совпадение нормализованных путей
        for (int i = 0; i < spineHrefs.size(); i++) {
            String s = resolveZipPath("", spineHrefs.get(i));
            if (s.equalsIgnoreCase(cleanTarget) || s.toLowerCase().endsWith("/" + cleanTarget.toLowerCase()) || cleanTarget.toLowerCase().endsWith("/" + s.toLowerCase())) {
                return i;
            }
        }

        // 2. Сопоставление по имени файла только при отсутствии конфликтующих подпапок (многотомники)
        String targetFilename = cleanTarget.contains("/") ? cleanTarget.substring(cleanTarget.lastIndexOf('/') + 1) : cleanTarget;
        String targetDir = cleanTarget.contains("/") ? cleanTarget.substring(0, cleanTarget.lastIndexOf('/')) : "";
        for (int i = 0; i < spineHrefs.size(); i++) {
            String s = resolveZipPath("", spineHrefs.get(i));
            String sFilename = s.contains("/") ? s.substring(s.lastIndexOf('/') + 1) : s;
            String sDir = s.contains("/") ? s.substring(0, s.lastIndexOf('/')) : "";
            if (!targetDir.isEmpty() && !sDir.isEmpty()
                    && !targetDir.equalsIgnoreCase(sDir)
                    && !targetDir.toLowerCase().endsWith("/" + sDir.toLowerCase())
                    && !sDir.toLowerCase().endsWith("/" + targetDir.toLowerCase())) {
                continue;
            }
            if (sFilename.equalsIgnoreCase(targetFilename)) {
                return i;
            }
        }

        return -1;
    }

    private static String findOpfPath(ZipFile zip) {
        ZipEntry containerEntry = zip.getEntry("META-INF/container.xml");
        if (containerEntry == null) {
            containerEntry = zip.getEntry("meta-inf/container.xml");
        }
        if (containerEntry != null) {
            InputStream is = null;
            try {
                if (!ArchiveSafetyGuard.isEntrySafeForSizeAndRatio(containerEntry, ArchiveSafetyGuard.MAX_SINGLE_TEXT_ENTRY_BYTES)) {
                    return findAnyEntryByExtension(zip, ".opf");
                }
                is = zip.getInputStream(containerEntry);
                String xml = ArchiveSafetyGuard.sanitizeXmlAgainstXxe(readStreamToString(is));
                Matcher matcher = P_CONTAINER_OPF.matcher(xml);
                if (matcher.find()) {
                    return matcher.group(1);
                }
            } catch (Exception ignored) {
            } finally {
                if (is != null) {
                    closeQuietly(is);
                }
            }
        }

        return findAnyEntryByExtension(zip, ".opf");
    }

    private static List<String> parseOpfSpine(ZipFile zip, String opfPath, String baseDir, Map<String, String> outManifestMap) {
        List<SpineItem> detailed = parseOpfSpineDetailed(zip, opfPath, baseDir, outManifestMap);
        List<String> result = new ArrayList<>(detailed.size());
        for (SpineItem item : detailed) {
            result.add(item.href);
        }
        return result;
    }

    private static String extractXmlTagAttr(String attrs, String attrName) {
        return EpubFormatting.extractAttr(attrs, attrName);
    }

    private static String readSanitizedOpfXml(ZipFile zip, String opfPath) {
        ZipEntry opfEntry = findZipEntry(zip, opfPath);
        if (opfEntry == null) return null;
        InputStream is = null;
        try {
            if (!ArchiveSafetyGuard.isEntrySafeForSizeAndRatio(opfEntry, ArchiveSafetyGuard.MAX_SINGLE_TEXT_ENTRY_BYTES)) {
                return null;
            }
            is = zip.getInputStream(opfEntry);
            long sz = opfEntry.getSize();
            int hint = (sz > 0 && sz <= ArchiveSafetyGuard.MAX_SINGLE_TEXT_ENTRY_BYTES) ? (int) sz : -1;
            return ArchiveSafetyGuard.sanitizeXmlAgainstXxe(
                    ArchiveSafetyGuard.readStreamToStringBounded(is, ArchiveSafetyGuard.MAX_SINGLE_TEXT_ENTRY_BYTES, hint));
        } catch (Exception e) {
            Log.w(TAG, "Error reading OPF", e);
            return null;
        } finally {
            if (is != null) {
                closeQuietly(is);
            }
        }
    }

    private static List<SpineItem> parseOpfSpineDetailed(ZipFile zip, String opfPath, String baseDir, Map<String, String> outManifestMap) {
        String opfXml = readSanitizedOpfXml(zip, opfPath);
        if (opfXml == null) return new ArrayList<>();
        return parseOpfSpineDetailedFromXml(opfXml, baseDir, outManifestMap);
    }

    private static List<SpineItem> parseOpfSpineDetailedFromXml(String opfXml, String baseDir, Map<String, String> outManifestMap) {
        List<SpineItem> result = new ArrayList<>();
        try {
            // Сопоставление id -> href из <manifest> независимо от порядка атрибутов
            Matcher m = P_OPF_ITEM.matcher(opfXml);
            while (m.find()) {
                String attrs = m.group(1);
                String id = extractXmlTagAttr(attrs, "id");
                String href = extractXmlTagAttr(attrs, "href");
                if (id != null && !id.isEmpty() && href != null && !href.isEmpty()) {
                    outManifestMap.put(id, href);
                }
            }

            // Порядок чтения из <spine> с сохранением точного 0-based индекса <itemref> и opfItemId
            Matcher mSpine = P_OPF_ITEMREF.matcher(opfXml);
            int opfIdx = 0;
            while (mSpine.find()) {
                String idref = extractXmlTagAttr(mSpine.group(1), "idref");
                String href = idref != null ? outManifestMap.get(idref) : null;
                if (href != null) {
                    String fullPath = resolveZipPath(baseDir, href);
                    if (!fullPath.isEmpty()) {
                        boolean alreadyExists = false;
                        for (int k = 0; k < result.size(); k++) {
                            if (fullPath.equals(result.get(k).href)) {
                                alreadyExists = true;
                                break;
                            }
                        }
                        if (!alreadyExists) {
                            result.add(new SpineItem(fullPath, idref, opfIdx));
                        }
                    }
                }
                opfIdx++;
            }
        } catch (Exception e) {
            Log.w(TAG, "Error reading OPF spine", e);
        }
        return result;
    }

    private static String findNcxPathFromOpfXml(String opfXml, String baseDir) {
        if (opfXml == null) return null;
        try {
            Matcher m = P_OPF_ITEM.matcher(opfXml);
            String fallbackNcxHref = null;
            while (m.find()) {
                String attrs = m.group(1);
                String href = extractXmlTagAttr(attrs, "href");
                if (href == null || href.isEmpty()) continue;
                String mediaType = extractXmlTagAttr(attrs, "media-type");
                if ("application/x-dtbncx+xml".equalsIgnoreCase(mediaType)) {
                    return resolveZipPath(baseDir, href);
                }
                if (fallbackNcxHref == null && href.toLowerCase(java.util.Locale.US).endsWith(".ncx")) {
                    fallbackNcxHref = href;
                }
            }
            if (fallbackNcxHref != null) {
                return resolveZipPath(baseDir, fallbackNcxHref);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean hasSpaceTokenIgnoreCase(String s, String token) {
        if (s == null || s.isEmpty()) return false;
        int len = s.length();
        int i = 0;
        while (i < len) {
            while (i < len && s.charAt(i) <= ' ') i++;
            int st = i;
            while (i < len && s.charAt(i) > ' ') i++;
            if (i - st == token.length() && s.regionMatches(true, st, token, 0, token.length())) {
                return true;
            }
        }
        return false;
    }

    private static String findNavPathFromOpfXml(String opfXml, String baseDir) {
        if (opfXml == null) return null;
        try {
            Matcher m = P_OPF_ITEM.matcher(opfXml);
            while (m.find()) {
                String attrs = m.group(1);
                String props = extractXmlTagAttr(attrs, "properties");
                if (hasSpaceTokenIgnoreCase(props, "nav")) {
                    String href = extractXmlTagAttr(attrs, "href");
                    if (href != null && !href.isEmpty()) {
                        return resolveZipPath(baseDir, href);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static String findCoverImageFromOpf(ZipFile zip, String opfPath, String baseDir) {
        String opfXml = readSanitizedOpfXml(zip, opfPath);
        return findCoverImageFromOpfXml(opfXml, baseDir);
    }

    private static String findCoverImageFromOpfXml(String opfXml, String baseDir) {
        if (opfXml == null) return null;
        try {
            Map<String, String> idToHref = new HashMap<>();
            String coverPropHref = null;
            String coverIdHref = null;
            Matcher im = P_OPF_ITEM.matcher(opfXml);
            while (im.find()) {
                String attrs = im.group(1);
                String id = extractXmlTagAttr(attrs, "id");
                String href = extractXmlTagAttr(attrs, "href");
                String props = extractXmlTagAttr(attrs, "properties");
                if (id != null && !id.isEmpty() && href != null && !href.isEmpty()) {
                    idToHref.put(id, href);
                    if (coverIdHref == null && ("cover".equalsIgnoreCase(id) || "cover-image".equalsIgnoreCase(id) || "book-cover".equalsIgnoreCase(id))) {
                        String lowHref = href.toLowerCase(java.util.Locale.US);
                        if (lowHref.endsWith(".jpg") || lowHref.endsWith(".jpeg") || lowHref.endsWith(".png") || lowHref.endsWith(".webp") || lowHref.endsWith(".gif")) {
                            coverIdHref = href;
                        }
                    }
                }
                if (coverPropHref == null && href != null && props != null && props.toLowerCase(java.util.Locale.US).contains("cover-image")) {
                    coverPropHref = href;
                }
            }

            // 1. EPUB 2: <meta name="cover" content="id"/> (независимо от порядка атрибутов)
            Matcher metaM = P_OPF_META.matcher(opfXml);
            while (metaM.find()) {
                String mAttrs = metaM.group(1);
                if ("cover".equalsIgnoreCase(extractXmlTagAttr(mAttrs, "name"))) {
                    String coverId = extractXmlTagAttr(mAttrs, "content");
                    if (coverId != null && idToHref.containsKey(coverId)) {
                        return resolveZipPath(baseDir, idToHref.get(coverId));
                    }
                }
            }

            // 2. EPUB 3: properties="...cover-image..."
            if (coverPropHref != null) {
                return resolveZipPath(baseDir, coverPropHref);
            }

            // 3. Fallback: <item id="cover" ...>
            if (coverIdHref != null) {
                return resolveZipPath(baseDir, coverIdHref);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * Построение подлинного иерархического дерева оглавления из NCX (DAISY).
     */
    private static List<TocNode> parseNcxTree(ZipFile zip, String ncxPath) {
        List<TocNode> roots = new ArrayList<>();
        ZipEntry entry = findZipEntry(zip, ncxPath);
        if (entry == null) return roots;

        String ncxBaseDir = "";
        if (ncxPath.contains("/")) {
            ncxBaseDir = ncxPath.substring(0, ncxPath.lastIndexOf('/') + 1);
        }

        InputStream is = null;
        try {
            if (!ArchiveSafetyGuard.isEntrySafeForSizeAndRatio(entry, ArchiveSafetyGuard.MAX_SINGLE_TEXT_ENTRY_BYTES)) {
                return roots;
            }
            is = zip.getInputStream(entry);
            String ncxXml = ArchiveSafetyGuard.sanitizeXmlAgainstXxe(readStreamToString(is));
            XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
            XmlPullParser parser = factory.newPullParser();
            ArchiveSafetyGuard.configureSafeXmlPullParser(factory, parser);
            parser.setInput(new java.io.StringReader(ncxXml));

            Stack<TocNode> stack = new Stack<>();
            int eventType = parser.getEventType();
            String currentTag = "";
            StringBuilder textBuffer = new StringBuilder();

            while (eventType != XmlPullParser.END_DOCUMENT) {
                String name = parser.getName();
                if (eventType == XmlPullParser.START_TAG) {
                    currentTag = name;
                    if ("navPoint".equalsIgnoreCase(name)) {
                        String id = parser.getAttributeValue(null, "id");
                        int level = stack.size();
                        TocNode node = new TocNode();
                        node.id = (id != null) ? id : ("np_" + (roots.size() + 1));
                        node.level = level;
                        node.isExpanded = (level == 0);
                        stack.push(node);
                    } else if ("content".equalsIgnoreCase(name)) {
                        if (!stack.isEmpty()) {
                            String src = parser.getAttributeValue(null, "src");
                            if (src != null) {
                                int hash = src.indexOf('#');
                                String rawFilePart = hash >= 0 ? src.substring(0, hash).trim() : src.trim();
                                String anchorPart = hash >= 0 ? src.substring(hash + 1).trim() : null;
                                if (anchorPart != null) {
                                    try { anchorPart = URLDecoder.decode(anchorPart.replace("+", "%2B"), "UTF-8"); } catch (Exception ignored) {}
                                }
                                String resolvedFile = resolveZipPath(ncxBaseDir, rawFilePart);
                                TocNode top = stack.peek();
                                top.fileHref = resolvedFile;
                                top.anchor = (anchorPart != null && !anchorPart.isEmpty()) ? anchorPart : null;
                                top.rawHref = top.anchor != null
                                        ? (resolvedFile + "#" + top.anchor)
                                        : resolvedFile;
                            }
                        }
                    } else if ("text".equalsIgnoreCase(name)) {
                        textBuffer.setLength(0);
                    }
                } else if (eventType == XmlPullParser.TEXT) {
                    if ("text".equalsIgnoreCase(currentTag)) {
                        textBuffer.append(parser.getText());
                    }
                } else if (eventType == XmlPullParser.END_TAG) {
                    if ("text".equalsIgnoreCase(name)) {
                        if (!stack.isEmpty()) {
                            String clean = cleanHtmlText(textBuffer.toString()).replaceAll("\\s+", " ").trim();
                            stack.peek().title = TocNode.normalizeTitle(clean);
                        }
                    } else if ("navPoint".equalsIgnoreCase(name)) {
                        if (!stack.isEmpty()) {
                            TocNode finished = stack.pop();
                            finished.hasChildren = (finished.children != null && !finished.children.isEmpty());
                            if (finished.title == null || finished.title.isEmpty()) {
                                finished.title = "Глава";
                            }
                            if (stack.isEmpty()) {
                                roots.add(finished);
                            } else {
                                stack.peek().children.add(finished);
                                stack.peek().hasChildren = true;
                            }
                        }
                    }
                    currentTag = "";
                }
                eventType = parser.next();
            }
        } catch (Throwable e) {
            Log.w(TAG, "Failed to parse NCX tree", e);
        } finally {
            if (is != null) {
                closeQuietly(is);
            }
        }
        return roots;
    }

    /**
     * Построение подлинного иерархического дерева оглавления из NAV (EPUB 3).
     */
    private static List<TocNode> parseNavTree(ZipFile zip, String navPath) {
        List<TocNode> tocNavRoots = new ArrayList<>();
        List<TocNode> fallbackNavRoots = new ArrayList<>();
        ZipEntry entry = findZipEntry(zip, navPath);
        if (entry == null) return tocNavRoots;

        String navBaseDir = "";
        if (navPath.contains("/")) {
            navBaseDir = navPath.substring(0, navPath.lastIndexOf('/') + 1);
        }

        InputStream is = null;
        try {
            if (!ArchiveSafetyGuard.isEntrySafeForSizeAndRatio(entry, ArchiveSafetyGuard.MAX_SINGLE_TEXT_ENTRY_BYTES)) {
                return tocNavRoots;
            }
            is = zip.getInputStream(entry);
            String navXml = ArchiveSafetyGuard.sanitizeXmlAgainstXxe(readStreamToString(is));
            XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
            XmlPullParser parser = factory.newPullParser();
            ArchiveSafetyGuard.configureSafeXmlPullParser(factory, parser);
            parser.setInput(new java.io.StringReader(navXml));

            Stack<TocNode> stack = new Stack<>();
            int eventType = parser.getEventType();
            StringBuilder textBuffer = new StringBuilder();
            StringBuilder liLabelBuffer = new StringBuilder();
            TocNode currentNode = null;
            boolean inNav = false;
            boolean currentNavIsToc = false;
            boolean inAnchor = false;
            int anchorNestedDepth = 0;
            int navDepth = 0;
            int olDepth = 0;
            int liDepth = 0;
            boolean capturedFallbackNav = false;

            while (eventType != XmlPullParser.END_DOCUMENT) {
                String name = parser.getName();
                if (eventType == XmlPullParser.START_TAG) {
                    if ("nav".equalsIgnoreCase(name)) {
                        if (!inNav) {
                            inNav = true;
                            navDepth = 1;
                            olDepth = 0;
                            liDepth = 0;
                            stack.clear();
                            currentNode = null;
                            inAnchor = false;
                            anchorNestedDepth = 0;
                            liLabelBuffer.setLength(0);
                            String epubType = parser.getAttributeValue(null, "epub:type");
                            String typeAttr = parser.getAttributeValue(null, "type");
                            String idAttr = parser.getAttributeValue(null, "id");
                            String combined = ((epubType != null ? epubType : "") + " "
                                    + (typeAttr != null ? typeAttr : "") + " "
                                    + (idAttr != null ? idAttr : "")).toLowerCase(java.util.Locale.US);
                            currentNavIsToc = combined.matches(".*\\btoc\\b.*");
                        } else {
                            navDepth++;
                        }
                    } else if (inNav) {
                        if ("ol".equalsIgnoreCase(name)) {
                            olDepth++;
                            if (currentNode == null && liDepth > 0 && liLabelBuffer.length() > 0) {
                                String headerTitle = cleanHtmlText(liLabelBuffer.toString()).replaceAll("\\s+", " ").trim();
                                liLabelBuffer.setLength(0);
                                if (!headerTitle.isEmpty()) {
                                    TocNode sectionNode = new TocNode();
                                    sectionNode.title = TocNode.normalizeTitle(headerTitle);
                                    sectionNode.level = stack.size();
                                    sectionNode.isExpanded = (sectionNode.level == 0);
                                    if (stack.isEmpty()) {
                                        if (currentNavIsToc) {
                                            tocNavRoots.add(sectionNode);
                                        } else if (!capturedFallbackNav) {
                                            fallbackNavRoots.add(sectionNode);
                                        }
                                    } else {
                                        stack.peek().children.add(sectionNode);
                                        stack.peek().hasChildren = true;
                                    }
                                    currentNode = sectionNode;
                                }
                            }
                            if (currentNode != null) {
                                stack.push(currentNode);
                                currentNode = null;
                            }
                        } else if ("li".equalsIgnoreCase(name)) {
                            liDepth++;
                            currentNode = null;
                            liLabelBuffer.setLength(0);
                        } else if ("a".equalsIgnoreCase(name)) {
                            inAnchor = true;
                            anchorNestedDepth = 1;
                            liLabelBuffer.setLength(0);
                            String href = parser.getAttributeValue(null, "href");
                            int level = stack.size();
                            currentNode = new TocNode();
                            currentNode.level = level;
                            currentNode.isExpanded = (level == 0);
                            if (href != null) {
                                int hash = href.indexOf('#');
                                String rawFilePart = hash >= 0 ? href.substring(0, hash).trim() : href.trim();
                                String anchorPart = hash >= 0 ? href.substring(hash + 1).trim() : null;
                                if (anchorPart != null) {
                                    try { anchorPart = URLDecoder.decode(anchorPart.replace("+", "%2B"), "UTF-8"); } catch (Exception ignored) {}
                                }
                                String resolvedFile = rawFilePart.isEmpty()
                                        ? resolveZipPath("", navPath)
                                        : resolveZipPath(navBaseDir, rawFilePart);
                                currentNode.fileHref = resolvedFile;
                                currentNode.anchor = (anchorPart != null && !anchorPart.isEmpty()) ? anchorPart : null;
                                currentNode.rawHref = currentNode.anchor != null
                                        ? (resolvedFile + "#" + currentNode.anchor)
                                        : resolvedFile;
                            }
                            textBuffer.setLength(0);
                        } else if (inAnchor) {
                            anchorNestedDepth++;
                        }
                    }
                } else if (eventType == XmlPullParser.TEXT) {
                    if (inNav && inAnchor) {
                        textBuffer.append(parser.getText());
                    } else if (inNav && liDepth > 0 && currentNode == null) {
                        liLabelBuffer.append(parser.getText());
                    }
                } else if (eventType == XmlPullParser.END_TAG) {
                    if (inNav) {
                        if (inAnchor) {
                            anchorNestedDepth--;
                            if ("a".equalsIgnoreCase(name) || anchorNestedDepth <= 0) {
                                inAnchor = false;
                                anchorNestedDepth = 0;
                                if (currentNode != null) {
                                    String clean = cleanHtmlText(textBuffer.toString()).replaceAll("\\s+", " ").trim();
                                    currentNode.title = TocNode.normalizeTitle(clean);
                                    if (currentNode.title.isEmpty()) currentNode.title = "Глава";
                                    if (stack.isEmpty()) {
                                        if (currentNavIsToc) {
                                            tocNavRoots.add(currentNode);
                                        } else if (!capturedFallbackNav) {
                                            fallbackNavRoots.add(currentNode);
                                        }
                                    } else {
                                        stack.peek().children.add(currentNode);
                                        stack.peek().hasChildren = true;
                                    }
                                }
                            }
                        } else if ("ol".equalsIgnoreCase(name)) {
                            olDepth = Math.max(0, olDepth - 1);
                            if (!stack.isEmpty()) {
                                stack.pop();
                            }
                            currentNode = null;
                        } else if ("li".equalsIgnoreCase(name)) {
                            liDepth = Math.max(0, liDepth - 1);
                            liLabelBuffer.setLength(0);
                            currentNode = null;
                        } else if ("nav".equalsIgnoreCase(name)) {
                            navDepth--;
                            if (navDepth <= 0) {
                                inNav = false;
                                olDepth = 0;
                                liDepth = 0;
                                if (!currentNavIsToc && !fallbackNavRoots.isEmpty()) {
                                    capturedFallbackNav = true;
                                }
                                currentNavIsToc = false;
                                stack.clear();
                                currentNode = null;
                            }
                        }
                    }
                }
                eventType = parser.next();
            }
        } catch (Throwable e) {
            Log.w(TAG, "Failed to parse NAV tree", e);
        } finally {
            if (is != null) {
                closeQuietly(is);
            }
        }
        return !tocNavRoots.isEmpty() ? tocNavRoots : fallbackNavRoots;
    }

    private static String findAnyEntryByExtension(ZipFile zip, String ext) {
        String lowerExt = ext.toLowerCase();
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry e = entries.nextElement();
            if (e.getName().toLowerCase().endsWith(lowerExt)) {
                return e.getName();
            }
        }
        return null;
    }

    private static ZipEntry findZipEntry(ZipFile zip, String name) {
        return findZipEntry(zip, name, null);
    }

    private static ZipEntry findZipEntry(ZipFile zip, String name, Map<String, ZipEntry> zipEntryIndex) {
        if (zip == null || name == null) return null;
        if (!ArchiveSafetyGuard.isSafeEntryName(name)) return null;
        String cleanName = resolveZipPath("", name);
        if (zipEntryIndex != null) {
            if (!cleanName.isEmpty()) {
                ZipEntry e = zipEntryIndex.get(cleanName);
                if (e != null) return e;
            }
            ZipEntry exact = zipEntryIndex.get(name);
            if (exact != null) return exact;
            String target = cleanName.isEmpty() ? name.replace('\\', '/') : cleanName;
            while (target.startsWith("/")) target = target.substring(1);
            String lower = target.toLowerCase(java.util.Locale.US);
            ZipEntry ci = zipEntryIndex.get(lower);
            if (ci != null) return ci;
            if (!lower.isEmpty()) {
                String suffix = "/" + lower;
                for (Map.Entry<String, ZipEntry> me : zipEntryIndex.entrySet()) {
                    String k = me.getKey();
                    if (k != null && k.toLowerCase(java.util.Locale.US).endsWith(suffix)) {
                        return me.getValue();
                    }
                }
            }
            return null;
        }
        if (!cleanName.isEmpty() && ArchiveSafetyGuard.isSafeEntryName(cleanName)) {
            ZipEntry cleanEntry = zip.getEntry(cleanName);
            if (cleanEntry != null) return cleanEntry;
        }
        ZipEntry entry = zip.getEntry(name);
        if (entry != null) return entry;

        String target = cleanName.isEmpty() ? name.replace('\\', '/') : cleanName;
        while (target.startsWith("/")) target = target.substring(1);
        String lower = target.toLowerCase(java.util.Locale.US);
        Enumeration<? extends ZipEntry> entries = zip.entries();
        ZipEntry suffixMatch = null;
        while (entries.hasMoreElements()) {
            ZipEntry e = entries.nextElement();
            String eName = e.getName().replace('\\', '/');
            if (eName.equalsIgnoreCase(target)) {
                return e;
            }
            if (suffixMatch == null && !lower.isEmpty() && eName.toLowerCase(java.util.Locale.US).endsWith("/" + lower)) {
                suffixMatch = e;
            }
        }
        return suffixMatch;
    }

    static String extractTitle(String html, String defaultTitle) {
        if (html == null || html.isEmpty()) return defaultTitle;
        try {
            Matcher m1 = P_H1_TAG.matcher(html);
            if (m1.find()) {
                String clean = cleanHtmlText(m1.group(1)).replaceAll("\\s+", " ").trim();
                if (!clean.isEmpty() && clean.length() < 120) return clean;
            }

            Matcher m2 = P_H2_TAG.matcher(html);
            if (m2.find()) {
                String clean = cleanHtmlText(m2.group(1)).replaceAll("\\s+", " ").trim();
                if (!clean.isEmpty() && clean.length() < 120) return clean;
            }

            Matcher mt = P_TITLE_TAG.matcher(html);
            if (mt.find()) {
                String clean = cleanHtmlText(mt.group(1)).replaceAll("\\s+", " ").trim();
                if (!clean.isEmpty() && clean.length() < 120) return clean;
            }
        } catch (Throwable ignored) {}
        return defaultTitle;
    }

    /**
     * Высокопроизводительный очиститель HTML для E-Ink ридеров:
     * - Исключает появление символов [OBJ] (\uFFFC) и битых глифов (\uFFFD, \uFEFF)
     * - Исключает просачивание любых обрывков тегов и атрибутов (id="...", <h1, <h2)
     * - Формирует нормальное книжное расстояние между абзацами
     * - Сохраняет пропуск одной строки только для явных смысловых разделителей автора
     */
    public static String resolveZipPath(String baseDir, String relativePath) {
        if (relativePath == null || relativePath.trim().isEmpty()) return "";
        String path = relativePath.trim().replace('\\', '/');
        if (path.contains("#")) {
            path = path.substring(0, path.indexOf('#')).trim();
        }
        if (path.contains("?")) {
            path = path.substring(0, path.indexOf('?')).trim();
        }
        try {
            path = URLDecoder.decode(path.replace("+", "%2B"), "UTF-8").replace('\\', '/');
        } catch (Exception ignored) {}

        String normBase = (baseDir != null) ? baseDir.replace('\\', '/') : "";
        if (path.startsWith("/")) {
            path = path.substring(1);
        } else if (!normBase.isEmpty()) {
            path = normBase + path;
        }

        String[] parts = path.split("/");
        List<String> normalized = new ArrayList<>();
        for (String p : parts) {
            if (p.isEmpty() || ".".equals(p)) continue;
            if ("..".equals(p)) {
                if (!normalized.isEmpty()) {
                    normalized.remove(normalized.size() - 1);
                }
            } else {
                normalized.add(p);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < normalized.size(); i++) {
            if (i > 0) sb.append("/");
            sb.append(normalized.get(i));
        }
        return sb.toString();
    }

    public static String cleanHtmlText(String html) {
        return cleanHtmlText(html, "");
    }

    /**
     * Высокопроизводительный очиститель HTML для E-Ink ридеров:
     * - Сохраняет графические иллюстрации в виде тегов [IMG:zipPath]
     * - Исключает появление символов [OBJ] (\uFFFC) и битых глифов (\uFFFD, \uFEFF)
     * - Исключает просачивание любых обрывков тегов и атрибутов (id="...", <h1, <h2)
     * - Формирует нормальное книжное расстояние между абзацами
     * - Сохраняет пропуск одной строки только для явных смысловых разделителей автора
     */
    public static String cleanHtmlText(String html, String chapterFileHref) {
        if (html == null || html.isEmpty()) return "";
        try {
            String baseDir = "";
            if (chapterFileHref != null && chapterFileHref.contains("/")) {
                baseDir = chapterFileHref.substring(0, chapterFileHref.lastIndexOf('/') + 1);
            }

            String text = html;
            boolean hasHtmlSyntax = html.indexOf('<') >= 0 || html.indexOf('>') >= 0;
            if (hasHtmlSyntax) {
                // 1. Удаление HTML-комментариев и <head>, <style>, <script>
                text = P_CLEAN_COMMENTS.matcher(text).replaceAll("");
                text = P_CLEAN_HEAD_BLOCK.matcher(text).replaceAll("");

                // 1.1 Преобразование тегов изображений <img> и <image> (SVG) в маркеры
                if (text.indexOf("<img") >= 0 || text.indexOf("<IMG") >= 0) {
                    Matcher mImg = P_IMG_TAG.matcher(text);
                    StringBuffer sbImg = new StringBuffer();
                    while (mImg.find()) {
                        String rawSrc = mImg.group(1);
                        String resolved = resolveZipPath(baseDir, rawSrc);
                        if (!resolved.isEmpty()) {
                            mImg.appendReplacement(sbImg, "\n___IMG_MARKER___:" + Matcher.quoteReplacement(resolved) + "\n");
                        } else {
                            mImg.appendReplacement(sbImg, "");
                        }
                    }
                    mImg.appendTail(sbImg);
                    text = sbImg.toString();
                }

                if (text.indexOf("<image") >= 0 || text.indexOf("<IMAGE") >= 0) {
                    Matcher mSvg = P_SVG_IMAGE_TAG.matcher(text);
                    StringBuffer sbSvg = new StringBuffer();
                    while (mSvg.find()) {
                        String rawSrc = mSvg.group(1);
                        String resolved = resolveZipPath(baseDir, rawSrc);
                        if (!resolved.isEmpty()) {
                            mSvg.appendReplacement(sbSvg, "\n___IMG_MARKER___:" + Matcher.quoteReplacement(resolved) + "\n");
                        } else {
                            mSvg.appendReplacement(sbSvg, "");
                        }
                    }
                    mSvg.appendTail(sbSvg);
                    text = sbSvg.toString();
                }

                // 2. Маркировка явных смысловых разделителей секций
                text = P_CLEAN_HR.matcher(text).replaceAll("\n___SECTION_BREAK___\n");
                text = P_CLEAN_EMPTY_SEP_P.matcher(text).replaceAll("\n___SECTION_BREAK___\n");

                // 2.1 Удаляем дублирующиеся ссылки-заглушки (1, 2, 3...) в служебных блоках <div class="toc">
                text = EpubFormatting.stripBrokenTocFootnoteStubs(text);

                // 2.2 Нормализация ссылок-сносок (<a href="...#id">1</a>, <sup><a...>1</a></sup>, [<a...>1</a>]) в токены [1] / [*]
                text = normalizeInlineFootnoteLinks(text);

                // 3. Замена тегов переноса строк, ячеек таблиц и структурных блоков
                text = P_CLEAN_BR.matcher(text).replaceAll("\n");
                text = P_CLEAN_TD_TH.matcher(text).replaceAll("  ");
                text = P_CLEAN_BLOCK_TAGS.matcher(text).replaceAll("\n");

                // 4. Безопасное удаление всех остальных HTML-тегов с сохранением внутреннего текста
                text = P_CLEAN_ANY_TAG.matcher(text).replaceAll("");

                // 5. Очистка случайных изолированных осколков неполных тегов на границах
                text = P_CLEAN_TRAIL_TAG.matcher(text).replaceAll("");
                text = P_CLEAN_LEAD_TAG.matcher(text).replaceAll("");
            }

            // 9. Тотальное удаление некорректных символов [OBJ], BOM, мягких переносов и непечатных кодов
            if (text.indexOf('\uFFFC') >= 0) text = text.replace("\uFFFC", "");
            if (text.indexOf('\uFFFD') >= 0) text = text.replace("\uFFFD", "");
            if (text.indexOf('\uFEFF') >= 0) text = text.replace("\uFEFF", "");
            if (text.indexOf('\u200B') >= 0) text = text.replace("\u200B", "");
            if (text.indexOf('\u200C') >= 0) text = text.replace("\u200C", "");
            if (text.indexOf('\u200D') >= 0) text = text.replace("\u200D", "");
            if (text.indexOf('\u00AD') >= 0) text = text.replace("\u00AD", "");

            // 10. Декодирование типографических сущностей HTML (общий декодер без двойного раскрытия &amp;)
            if (text.indexOf('&') >= 0) {
                text = EpubFormatting.decodeCommonNamedEntities(text);

                // Числовые сущности &#...;
                if (text.contains("&#")) {
                    text = decodeNumericEntities(text);
                }
                text = text.replace("&amp;", "&");
            }

            // 11. Построчная сборка текста с аккуратными книжными межстрочными отступами
            String[] lines = text.split("\n");
            StringBuilder result = new StringBuilder(text.length());
            boolean allowEmptyLine = false;

            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }

                if (trimmed.startsWith("___IMG_MARKER___:")) {
                    String imgPath = trimmed.substring("___IMG_MARKER___:".length()).trim();
                    if (!imgPath.isEmpty()) {
                        if (result.length() > 0) {
                            result.append("\n");
                        }
                        result.append("[IMG:").append(imgPath).append("]");
                        allowEmptyLine = true;
                    }
                    continue;
                }

                if ("___SECTION_BREAK___".equals(trimmed)) {
                    if (result.length() > 0 && allowEmptyLine) {
                        result.append("\n");
                        allowEmptyLine = false;
                    }
                    continue;
                }

                if (result.length() > 0) {
                    result.append("\n");
                }
                result.append(trimmed);
                allowEmptyLine = true;
            }

            return result.toString().trim();
        } catch (Throwable t) {
            return html.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        }
    }

    private static String decodeNumericEntities(String str) {
        Matcher matcher = P_NUMERIC_ENTITY.matcher(str);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String val = matcher.group(1);
            try {
                int code;
                if (val.startsWith("x") || val.startsWith("X")) {
                    code = Integer.parseInt(val.substring(1), 16);
                } else {
                    code = Integer.parseInt(val);
                }
                if (code == 0xFFFC || code == 0xFFFD || code == 0xFEFF || (code < 32 && code != 10 && code != 9)) {
                    matcher.appendReplacement(sb, "");
                } else {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(new String(Character.toChars(code))));
                }
            } catch (Exception ignored) {
                matcher.appendReplacement(sb, "");
            }
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static final Pattern INLINE_FN_ANCHOR_ATTR_PATTERN = Pattern.compile(
            "(?is)(?:^|\\s)(?:id|name)\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)'|([^\\s\"'=<>`]+))");
    private static final Pattern INLINE_FN_HREF_HASH_PATTERN = Pattern.compile(
            "(?is)(?:^|\\s)href\\s*=\\s*[\"'][^\"']*#[^\"']+[\"']");

    /**
     * Преобразует инлайновые HTML-ссылки сносок (<sup><a href="...#fn1">1</a></sup>, [<a href="#n1">1</a>], <a href="#fn">*</a>)
     * в единые кликабельные маркеры вида [1] / [*], сохраняя пробел перед маркером и якорь id/name для фильтрации определений сносок.
     * Работает линейно за O(N) без regex-бэктрекинга на Android 4.4 Dalvik.
     */
    static String normalizeInlineFootnoteLinks(String html) {
        if (html == null || html.isEmpty() || html.indexOf('#') < 0 || !containsIgnoreCaseFast(html, "<a")) {
            return html;
        }
        int len = html.length();
        StringBuilder out = null;
        int cursor = 0;
        int pos = 0;
        while (pos < len) {
            int lt = html.indexOf('<', pos);
            if (lt < 0 || lt + 4 >= len) break;
            char c1 = html.charAt(lt + 1);
            if ((c1 != 'a' && c1 != 'A') || !Character.isWhitespace(html.charAt(lt + 2))) {
                pos = lt + 1;
                continue;
            }
            int gt = -1;
            char q = '\0';
            for (int k = lt + 2; k < len; k++) {
                char ch = html.charAt(k);
                if (q != '\0') {
                    if (ch == q) q = '\0';
                } else if (ch == '"' || ch == '\'') {
                    q = ch;
                } else if (ch == '>') {
                    gt = k;
                    break;
                }
            }
            if (gt < 0) break;
            pos = gt + 1;

            int hashInTag = html.indexOf('#', lt + 2);
            if (hashInTag < 0 || hashInTag >= gt) {
                continue;
            }

            int closeSearchEnd = Math.min(len, gt + 1 + 180);
            int closeStart = -1;
            for (int k = gt + 1; k + 4 <= closeSearchEnd; k++) {
                if (html.charAt(k) == '<' && html.charAt(k + 1) == '/'
                        && (html.charAt(k + 2) == 'a' || html.charAt(k + 2) == 'A')
                        && (html.charAt(k + 3) == '>' || Character.isWhitespace(html.charAt(k + 3)))) {
                    closeStart = k;
                    break;
                }
            }
            if (closeStart < gt + 1) continue;
            int closeGt = html.indexOf('>', closeStart + 3);
            if (closeGt < 0) break;

            String attrsRaw = html.substring(lt + 2, gt);
            if (!INLINE_FN_HREF_HASH_PATTERN.matcher(attrsRaw).find()) {
                continue;
            }

            String innerRaw = html.substring(gt + 1, closeStart);
            String cleanInner = innerRaw.indexOf('<') >= 0
                    ? FOOTNOTE_TAG_STRIP_PATTERN.matcher(innerRaw).replaceAll("") : innerRaw;
            cleanInner = FOOTNOTE_WS_PATTERN.matcher(cleanInner).replaceAll(" ").trim();
            String bare = normalizeFootnoteBareToken(cleanInner);
            if (bare == null) {
                pos = closeGt + 1;
                continue;
            }

            // Поглощаем опциональную обёртку <sup>...</sup> или [...] вокруг ссылки сноски
            int matchStart = lt;
            int back = lt;
            while (back > cursor && Character.isWhitespace(html.charAt(back - 1))) {
                back--;
            }
            if (back > cursor && html.charAt(back - 1) == '[') {
                matchStart = back - 1;
            } else if (back - 5 >= cursor && html.regionMatches(true, back - 5, "<sup>", 0, 5)) {
                matchStart = back - 5;
            }

            int matchEnd = closeGt + 1;
            int fwd = matchEnd;
            while (fwd < len && Character.isWhitespace(html.charAt(fwd))) {
                fwd++;
            }
            if (fwd < len && html.charAt(fwd) == ']') {
                matchEnd = fwd + 1;
            } else if (fwd + 6 <= len && html.regionMatches(true, fwd, "</sup>", 0, 6)) {
                matchEnd = fwd + 6;
            }

            String anchorId = null;
            if (containsIgnoreCaseFast(attrsRaw, "id") || containsIgnoreCaseFast(attrsRaw, "name")) {
                Matcher am = INLINE_FN_ANCHOR_ATTR_PATTERN.matcher(attrsRaw);
                if (am.find()) {
                    anchorId = am.group(1) != null ? am.group(1) : (am.group(2) != null ? am.group(2) : am.group(3));
                }
            }

            if (out == null) {
                out = new StringBuilder(len);
            }
            out.append(html, cursor, matchStart);
            if (anchorId != null && !anchorId.trim().isEmpty()) {
                String safeId = anchorId.trim().replace("\"", "");
                out.append("<span id=\"").append(safeId).append("\"> [").append(bare).append("]</span>");
            } else {
                out.append(" [").append(bare).append("]");
            }
            cursor = matchEnd;
            pos = matchEnd;
        }
        if (out == null) {
            return html;
        }
        out.append(html, cursor, len);
        return out.toString();
    }

    static String normalizeFootnoteBareToken(String rawLabel) {
        if (rawLabel == null) return null;
        String s = rawLabel;
        if (s.indexOf('&') >= 0) {
            if (s.indexOf("&#") >= 0) {
                s = decodeNumericEntities(s);
            }
            s = s.replace("&nbsp;", " ").replace("&NBSP;", " ")
                    .replace("&thinsp;", " ").replace("&ensp;", " ").replace("&emsp;", " ")
                    .replace("&zwj;", "").replace("&zwnj;", "");
        }
        s = s.replace('\u00A0', ' ').replace("\u200B", "").replace("\uFEFF", "").trim();
        if (s.startsWith("[") && s.endsWith("]") && s.length() >= 3) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.startsWith("(") && s.endsWith(")") && s.length() >= 3) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.matches("\\d{1,4}|\\*{1,3}")) {
            return s;
        }
        return null;
    }

    private static final Pattern FOOTNOTE_REF_PATTERN =
            Pattern.compile("(?is)<a\\b[^>]*?href\\s*=\\s*[\"']([^\"']*#[^\"']+)[\"'][^>]*>(.{0,160}?)</a>");
    private static final Pattern FOOTNOTE_TAG_STRIP_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern FOOTNOTE_BACKLINK_PATTERN = Pattern.compile("(?is)<a\\b[^>]*>(?:\\s*[↑^←↩]\\s*)</a>");
    private static final Pattern FOOTNOTE_WS_PATTERN = Pattern.compile("\\s+");
    private static final Pattern FOOTNOTE_BLOCK_START_PATTERN = Pattern.compile("<(aside|div|p|li|dd|section)\\b", Pattern.CASE_INSENSITIVE);

    /**
     * Однопроходный индекс якорей (id="..." / name="...") по HTML-файлу для O(1) разрешения сносок.
     */
    private static Map<String, Integer> buildAnchorOffsetMap(String html) {
        Map<String, Integer> anchors = new HashMap<>();
        if (html == null || html.isEmpty()) return anchors;
        int len = html.length();
        int pos = 0;
        while (pos < len) {
            int lt = html.indexOf('<', pos);
            if (lt < 0 || lt + 2 >= len) break;
            char next = html.charAt(lt + 1);
            if (next == '!' || next == '?' || next == '/') {
                int end = html.indexOf('>', lt + 2);
                if (end < 0) break;
                pos = end + 1;
                continue;
            }
            int gt = html.indexOf('>', lt + 1);
            if (gt < 0) break;
            int cursor = lt + 1;
            while (cursor < gt && !Character.isWhitespace(html.charAt(cursor))) {
                cursor++;
            }
            while (cursor < gt) {
                while (cursor < gt && Character.isWhitespace(html.charAt(cursor))) cursor++;
                if (cursor >= gt || html.charAt(cursor) == '/') break;
                int nameStart = cursor;
                while (cursor < gt && html.charAt(cursor) != '=' && !Character.isWhitespace(html.charAt(cursor)) && html.charAt(cursor) != '/') {
                    cursor++;
                }
                int nameEnd = cursor;
                while (cursor < gt && Character.isWhitespace(html.charAt(cursor))) cursor++;
                String val = null;
                if (cursor < gt && html.charAt(cursor) == '=') {
                    cursor++;
                    while (cursor < gt && Character.isWhitespace(html.charAt(cursor))) cursor++;
                    if (cursor < gt) {
                        char q = html.charAt(cursor);
                        if (q == '"' || q == '\'') {
                            int qEnd = html.indexOf(q, cursor + 1);
                            if (qEnd >= 0 && qEnd < gt) {
                                val = html.substring(cursor + 1, qEnd);
                                cursor = qEnd + 1;
                            } else {
                                cursor = gt;
                            }
                        } else {
                            int vStart = cursor;
                            while (cursor < gt && !Character.isWhitespace(html.charAt(cursor)) && html.charAt(cursor) != '/') cursor++;
                            val = html.substring(vStart, cursor);
                        }
                    }
                }
                if (val != null && !val.isEmpty()) {
                    int attrLen = nameEnd - nameStart;
                    if ((attrLen == 2 && html.regionMatches(true, nameStart, "id", 0, 2))
                            || (attrLen == 4 && html.regionMatches(true, nameStart, "name", 0, 4))) {
                        String trimmed = val.trim();
                        if (!trimmed.isEmpty()) {
                            if (!anchors.containsKey(trimmed)) {
                                anchors.put(trimmed, lt);
                            }
                            String lcKey = "__lc:" + trimmed.toLowerCase(java.util.Locale.US);
                            if (!anchors.containsKey(lcKey)) {
                                anchors.put(lcKey, lt);
                            }
                        }
                    }
                }
            }
            pos = gt + 1;
        }
        return anchors;
    }

    /**
     * Быстрое извлечение только сносок из EPUB (чтение OPF spine без разбора CSS и HTML глав).
     */
    public static Map<String, String> extractFootnotesOnlyFromEpub(
            File epubFile,
            java.util.concurrent.atomic.AtomicBoolean cancelFlag) {
        Map<String, String> outFootnotes = new HashMap<>();
        if (epubFile == null || !epubFile.exists() || epubFile.length() == 0) return outFootnotes;
        if (!hasZipSignature(epubFile)) return outFootnotes;
        ZipFile zip = null;
        try {
            zip = openZipFileSafe(epubFile);
            ArchiveSafetyGuard.validateZipArchive(zip);
            if (detectEncryptedNonFontContent(zip)) {
                return outFootnotes;
            }
            String opfPath = findOpfPath(zip);
            String opfBaseDir = "";
            if (opfPath != null && opfPath.contains("/")) {
                opfBaseDir = opfPath.substring(0, opfPath.lastIndexOf('/') + 1);
            }
            List<String> chapterHrefs = new ArrayList<>();
            if (opfPath != null) {
                String opfXml = readSanitizedOpfXml(zip, opfPath);
                if (opfXml != null) {
                    Map<String, String> manifestHrefMap = new HashMap<>();
                    List<SpineItem> spineItems = parseOpfSpineDetailedFromXml(opfXml, opfBaseDir, manifestHrefMap);
                    for (SpineItem si : spineItems) {
                        chapterHrefs.add(si.href);
                    }
                }
            }
            if (chapterHrefs.isEmpty()) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                List<String> allHtml = new ArrayList<>();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    String lower = name.toLowerCase(java.util.Locale.US);
                    int lastSlash = lower.lastIndexOf('/');
                    String baseName = lastSlash >= 0 ? lower.substring(lastSlash + 1) : lower;
                    boolean isMetaDoc = baseName.startsWith("cover")
                            || baseName.startsWith("toc")
                            || "nav.xhtml".equals(baseName)
                            || "nav.html".equals(baseName)
                            || baseName.startsWith("nav-")
                            || baseName.startsWith("nav_");
                    if ((lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm"))
                            && !isMetaDoc) {
                        allHtml.add(name);
                    }
                }
                Collections.sort(allHtml);
                chapterHrefs.addAll(allHtml);
            }
            if (chapterHrefs.isEmpty()) {
                return outFootnotes;
            }
            List<ChapterData> stubs = new ArrayList<>(chapterHrefs.size());
            for (int i = 0; i < chapterHrefs.size(); i++) {
                ChapterData cd = new ChapterData();
                cd.id = "ch_" + (i + 1);
                cd.fileHref = chapterHrefs.get(i);
                stubs.add(cd);
            }
            extractFootnotes(zip, stubs, chapterHrefs, null, outFootnotes, cancelFlag);
        } catch (Throwable ignored) {
        } finally {
            if (zip != null) {
                closeQuietly(zip);
            }
        }
        return outFootnotes;
    }

    /**
     * Быстрое фоновое доизвлечение сносок и встроенных шрифтов из EPUB без повторного разбора глав/CSS.
     */
    public static void extractExtrasFromEpubFile(
            File epubFile,
            List<ChapterData> chapters,
            File destFontsDir,
            Map<String, String> outFootnotes,
            Map<String, String> outFonts,
            java.util.concurrent.atomic.AtomicBoolean cancelFlag) {
        if (epubFile == null || !epubFile.exists() || epubFile.length() == 0) return;
        if (!hasZipSignature(epubFile)) return;
        ZipFile zip = null;
        try {
            zip = openZipFileSafe(epubFile);
            ArchiveSafetyGuard.validateZipArchive(zip);
            if (outFootnotes != null && chapters != null && !chapters.isEmpty()) {
                extractFootnotes(zip, chapters, null, null, outFootnotes, cancelFlag);
            }
            if (outFonts != null && destFontsDir != null && (cancelFlag == null || !cancelFlag.get())) {
                Map<String, String> fonts = EpubFormatting.extractEpubFonts(zip, destFontsDir, cancelFlag);
                if (fonts != null) outFonts.putAll(fonts);
            }
        } catch (Throwable ignored) {
        } finally {
            if (zip != null) {
                closeQuietly(zip);
            }
        }
    }

    /**
     * Извлекает определения сносок для каждой главы из EPUB-архива (поддерживает <aside epub:type="footnote">,
     * <p|div|li|dd|section id="...">, в т.ч. перекрёстные ссылки на отдельный notes.xhtml).
     */
    public static void extractFootnotes(
            ZipFile zip,
            List<ChapterData> chapters,
            List<String> chapterHrefs,
            Map<Integer, String> rawHtmlCache,
            Map<String, String> outFootnotes) {
        extractFootnotes(zip, chapters, chapterHrefs, rawHtmlCache, outFootnotes, null);
    }

    public static void extractFootnotes(
            ZipFile zip,
            List<ChapterData> chapters,
            List<String> chapterHrefs,
            Map<Integer, String> rawHtmlCache,
            Map<String, String> outFootnotes,
            java.util.concurrent.atomic.AtomicBoolean cancelFlag) {
        if (zip == null || chapters == null || chapters.isEmpty() || outFootnotes == null) {
            return;
        }
        try {
            Map<String, String> fileHtmlCache = new HashMap<>();
            if (chapterHrefs != null && rawHtmlCache != null) {
                for (Map.Entry<Integer, String> entry : rawHtmlCache.entrySet()) {
                    int idx = entry.getKey();
                    if (idx >= 0 && idx < chapterHrefs.size()) {
                        String normPath = resolveZipPath("", chapterHrefs.get(idx));
                        if (!normPath.isEmpty() && entry.getValue() != null) {
                            fileHtmlCache.put(normPath, entry.getValue());
                        }
                    }
                }
            }

            Map<String, Map<String, Integer>> fileAnchorIndexCache = new HashMap<>();
            Map<String, String> resolvedNoteCache = new HashMap<>();
            java.util.Set<String> ambiguousMarkers = new java.util.HashSet<>();
            long deadlineMs = System.currentTimeMillis() + 8000L;
            int extractedUnique = 0;

            for (int chIdx = 0; chIdx < chapters.size(); chIdx++) {
                if ((cancelFlag != null && cancelFlag.get()) || extractedUnique >= 800 || System.currentTimeMillis() > deadlineMs) {
                    break;
                }
                ChapterData cd = chapters.get(chIdx);
                if (cd == null || "ch_0_cover".equals(cd.id) || cd.fileHref == null || cd.fileHref.isEmpty()) {
                    continue;
                }
                String srcNormHref = resolveZipPath("", cd.fileHref);
                String srcHtml = fileHtmlCache.get(srcNormHref);
                if (srcHtml == null) {
                    srcHtml = readEntryRawHtml(zip, cd.fileHref);
                    if (srcHtml != null) {
                        fileHtmlCache.put(srcNormHref, srcHtml);
                    }
                }
                if (srcHtml == null || srcHtml.isEmpty() || srcHtml.indexOf('#') < 0 || !containsIgnoreCaseFast(srcHtml, "<a")) {
                    continue;
                }

                String srcBaseDir = "";
                if (srcNormHref.contains("/")) {
                    srcBaseDir = srcNormHref.substring(0, srcNormHref.lastIndexOf('/') + 1);
                }

                String scanHtml = srcHtml;
                if (cd.rawHtmlEndOffset > cd.rawHtmlStartOffset && cd.rawHtmlEndOffset <= srcHtml.length()) {
                    scanHtml = srcHtml.substring(Math.max(0, cd.rawHtmlStartOffset), cd.rawHtmlEndOffset);
                }

                Matcher m = FOOTNOTE_REF_PATTERN.matcher(scanHtml);
                while (m.find()) {
                    if ((cancelFlag != null && cancelFlag.get()) || extractedUnique >= 800 || System.currentTimeMillis() > deadlineMs) {
                        break;
                    }
                    String href = m.group(1);
                    String innerRaw = m.group(2);
                    if (href == null) continue;
                    String cleanLabel = "";
                    if (innerRaw != null) {
                        String noTags = innerRaw.indexOf('<') >= 0
                                ? FOOTNOTE_TAG_STRIP_PATTERN.matcher(innerRaw).replaceAll("") : innerRaw;
                        cleanLabel = FOOTNOTE_WS_PATTERN.matcher(noTags).replaceAll(" ").trim();
                    }
                    String bare = normalizeFootnoteBareToken(cleanLabel);
                    if (bare == null) continue;

                    int hashIdx = href.indexOf('#');
                    if (hashIdx < 0 || hashIdx + 1 >= href.length()) continue;
                    String filePart = href.substring(0, hashIdx).trim();
                    String anchorId = href.substring(hashIdx + 1).trim();
                    if (anchorId.indexOf('%') >= 0) {
                        try {
                            anchorId = URLDecoder.decode(anchorId, "UTF-8");
                        } catch (Exception ignored) {}
                    }
                    if (anchorId.isEmpty()) continue;

                    String targetNormHref = filePart.isEmpty() ? srcNormHref : resolveZipPath(srcBaseDir, filePart);
                    String cacheKey = targetNormHref + "#" + anchorId;
                    String noteText;
                    if (resolvedNoteCache.containsKey(cacheKey)) {
                        noteText = resolvedNoteCache.get(cacheKey);
                    } else {
                        String targetHtml = fileHtmlCache.get(targetNormHref);
                        if (targetHtml == null && !targetNormHref.isEmpty()) {
                            targetHtml = readEntryRawHtml(zip, targetNormHref);
                            if (targetHtml != null) {
                                fileHtmlCache.put(targetNormHref, targetHtml);
                            }
                        }
                        if (targetHtml == null || targetHtml.isEmpty()) {
                            resolvedNoteCache.put(cacheKey, "");
                            continue;
                        }
                        Map<String, Integer> targetAnchors = fileAnchorIndexCache.get(targetNormHref);
                        if (targetAnchors == null) {
                            targetAnchors = buildAnchorOffsetMap(targetHtml);
                            fileAnchorIndexCache.put(targetNormHref, targetAnchors);
                        }
                        noteText = extractElementTextById(targetHtml, anchorId, targetNormHref, bare, targetAnchors);
                        resolvedNoteCache.put(cacheKey, noteText != null ? noteText : "");
                        if (noteText != null && !noteText.isEmpty()) {
                            extractedUnique++;
                        }
                    }
                    if (noteText == null || noteText.isEmpty()) continue;

                    String marker = "[" + bare + "]";
                    String scopedKey = "ch:" + chIdx + "|" + marker;
                    if (!outFootnotes.containsKey(scopedKey)) {
                        outFootnotes.put(scopedKey, noteText);
                    }
                    if (!ambiguousMarkers.contains(marker)) {
                        String existing = outFootnotes.get(marker);
                        if (existing == null) {
                            outFootnotes.put(marker, noteText);
                        } else if (!existing.equals(noteText)) {
                            outFootnotes.remove(marker);
                            ambiguousMarkers.add(marker);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error extracting footnotes", t);
        }
    }

    static String extractElementOrSectionById(String html, String targetId, String targetHref) {
        String exact = extractElementTextById(html, targetId, targetHref, "");
        if (exact != null && exact.length() >= 8) {
            return exact;
        }
        int anchorPos = findAnchorOffset(html, targetId);
        if (anchorPos >= 0 && anchorPos < html.length()) {
            int end = Math.min(html.length(), anchorPos + 3500);
            String slice = html.substring(anchorPos, end);
            String clean = EpubFormatting.stripFormattingTokens(EpubFormatting.extractRichHtmlText(slice, targetHref, null))
                    .replaceAll("\\[IMG:[^\\]]+\\]", "")
                    .trim();
            if (clean.length() > 1200) {
                clean = clean.substring(0, 1197).trim() + "…";
            }
            if (!clean.isEmpty()) return clean;
        }
        return exact;
    }

    private static String extractElementTextById(String html, String targetId, String targetHref, String bareMarker) {
        return extractElementTextById(html, targetId, targetHref, bareMarker, null);
    }

    private static String extractElementTextById(String html, String targetId, String targetHref, String bareMarker, Map<String, Integer> precomputedAnchors) {
        if (html == null || targetId == null || targetId.isEmpty()) return null;
        try {
            int tagStart = -1;
            if (precomputedAnchors != null) {
                Integer cachedOffset = precomputedAnchors.get(targetId);
                if (cachedOffset == null) {
                    cachedOffset = precomputedAnchors.get("__lc:" + targetId.toLowerCase(java.util.Locale.US));
                }
                if (cachedOffset != null) {
                    tagStart = cachedOffset;
                } else {
                    tagStart = findAnchorOffset(html, targetId);
                }
            } else {
                tagStart = findAnchorOffset(html, targetId);
            }
            if (tagStart < 0 || tagStart + 2 >= html.length()) {
                return null;
            }
            int openEnd = html.indexOf('>', tagStart);
            if (openEnd <= tagStart) {
                return null;
            }
            int nameEnd = tagStart + 1;
            while (nameEnd < openEnd && !Character.isWhitespace(html.charAt(nameEnd))) {
                nameEnd++;
            }
            String tagName = html.substring(tagStart + 1, nameEnd).toLowerCase(java.util.Locale.US);
            if ("a".equals(tagName) || "span".equals(tagName) || "sup".equals(tagName)) {
                // Ищем обрамляющий блочный контейнер (p/div/aside/li/dd/section) для встроенных якорей вида <p><a id="fn1"/>...</p>
                String inlineSelf = extractTagInnerText(html, tagStart, tagName);
                String strippedSelf = stripFootnoteNumberPrefix(inlineSelf, bareMarker);
                if (!strippedSelf.isEmpty() && strippedSelf.length() >= 12) {
                    return strippedSelf.length() > 1200 ? strippedSelf.substring(0, 1197).trim() + "…" : strippedSelf;
                }
                int searchFrom = Math.max(0, tagStart - 300);
                int bestBlockStart = -1;
                String prefixSlice = html.substring(searchFrom, tagStart);
                Matcher bm = FOOTNOTE_BLOCK_START_PATTERN.matcher(prefixSlice);
                while (bm.find()) {
                    bestBlockStart = searchFrom + bm.start();
                }
                if (bestBlockStart < 0) {
                    return null;
                }
                int bOpenEnd = html.indexOf('>', bestBlockStart);
                if (bOpenEnd < tagStart) {
                    tagStart = bestBlockStart;
                    openEnd = bOpenEnd;
                    nameEnd = tagStart + 1;
                    while (nameEnd < openEnd && !Character.isWhitespace(html.charAt(nameEnd))) {
                        nameEnd++;
                    }
                    tagName = html.substring(tagStart + 1, nameEnd).toLowerCase(java.util.Locale.US);
                } else {
                    return null;
                }
            } else if (!"aside".equals(tagName) && !"div".equals(tagName) && !"p".equals(tagName)
                    && !"li".equals(tagName) && !"dd".equals(tagName) && !"section".equals(tagName)) {
                return null;
            }
            int bodyStart = openEnd + 1;
            int limit = Math.min(html.length(), bodyStart + 6000);
            int depth = 1;
            int bodyEnd = -1;
            int cursor = bodyStart;
            int tagLen = tagName.length();
            while (cursor < limit) {
                int lt = html.indexOf('<', cursor);
                if (lt < 0 || lt >= limit) break;
                int gt = html.indexOf('>', lt + 1);
                if (gt < 0) break;
                if (lt + 1 + tagLen < gt && html.charAt(lt + 1) == '/' && html.regionMatches(true, lt + 2, tagName, 0, tagLen)) {
                    char after = html.charAt(lt + 2 + tagLen);
                    if (after == '>' || Character.isWhitespace(after)) {
                        depth--;
                        if (depth == 0) {
                            bodyEnd = lt;
                            break;
                        }
                    }
                } else if (lt + 1 + tagLen <= gt && html.regionMatches(true, lt + 1, tagName, 0, tagLen)) {
                    char after = html.charAt(lt + 1 + tagLen);
                    if ((after == '>' || Character.isWhitespace(after)) && html.charAt(gt - 1) != '/') {
                        depth++;
                    }
                }
                cursor = gt + 1;
            }
            if (bodyEnd <= bodyStart) {
                return null;
            }
            String rawInner = html.substring(bodyStart, bodyEnd);
            if (rawInner.indexOf('<') >= 0) {
                rawInner = FOOTNOTE_BACKLINK_PATTERN.matcher(rawInner).replaceAll("");
            }
            String clean = FOOTNOTE_WS_PATTERN.matcher(cleanHtmlText(rawInner, targetHref)).replaceAll(" ").trim();
            if (clean.isEmpty()) return null;

            if (bareMarker != null && !bareMarker.isEmpty()) {
                String bracketPrefix = "[" + bareMarker + "]";
                if (clean.startsWith(bracketPrefix)) {
                    clean = clean.substring(bracketPrefix.length()).trim();
                } else if (clean.startsWith(bareMarker + ".")) {
                    clean = clean.substring(bareMarker.length() + 1).trim();
                } else if (clean.startsWith(bareMarker + ")")) {
                    clean = clean.substring(bareMarker.length() + 1).trim();
                } else if (clean.startsWith(bareMarker + " ")) {
                    clean = clean.substring(bareMarker.length() + 1).trim();
                }
            }
            if (clean.startsWith("^") || clean.startsWith("↑") || clean.startsWith("←")) {
                clean = clean.substring(1).trim();
            }
            if (clean.isEmpty()) return null;
            if (clean.length() > 1200) {
                clean = clean.substring(0, 1197).trim() + "…";
            }
            return clean;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String extractTagInnerText(String html, int tagStart, String tagName) {
        int openEnd = html.indexOf('>', tagStart);
        if (openEnd <= tagStart || html.charAt(openEnd - 1) == '/') return "";
        int bodyStart = openEnd + 1;
        int limit = Math.min(html.length(), bodyStart + 4000);
        int end = findMatchingCloseTagEnd(html, bodyStart, tagName, limit);
        if (end <= bodyStart) return "";
        String rawInner = html.substring(bodyStart, end);
        if (rawInner.indexOf('<') >= 0) {
            rawInner = FOOTNOTE_BACKLINK_PATTERN.matcher(rawInner).replaceAll("");
        }
        return FOOTNOTE_WS_PATTERN.matcher(cleanHtmlText(rawInner, "")).replaceAll(" ").trim();
    }

    private static String stripFootnoteNumberPrefix(String rawClean, String bareMarker) {
        if (rawClean == null) return "";
        String clean = rawClean.trim();
        if (bareMarker != null && !bareMarker.isEmpty()) {
            String bracketPrefix = "[" + bareMarker + "]";
            if (clean.startsWith(bracketPrefix)) clean = clean.substring(bracketPrefix.length()).trim();
            else if (clean.startsWith(bareMarker + ".")) clean = clean.substring(bareMarker.length() + 1).trim();
            else if (clean.startsWith(bareMarker + ")")) clean = clean.substring(bareMarker.length() + 1).trim();
            else if (clean.startsWith(bareMarker + " ")) clean = clean.substring(bareMarker.length() + 1).trim();
        }
        if (clean.startsWith("^") || clean.startsWith("↑") || clean.startsWith("←")) {
            clean = clean.substring(1).trim();
        }
        return clean;
    }

    public static final class CfiDomLocation {
        public final int spineIndex;
        public final String opfItemId;
        public final String blockSnippet;
        public final String inlineSnippet;
        public final int charOffsetInInline;
        public final int charPrefixInBlock;

        public CfiDomLocation(int spineIndex, String opfItemId, String blockSnippet,
                              String inlineSnippet, int charOffsetInInline, int charPrefixInBlock) {
            this.spineIndex = spineIndex;
            this.opfItemId = opfItemId != null ? opfItemId : "";
            this.blockSnippet = blockSnippet != null ? blockSnippet : "";
            this.inlineSnippet = inlineSnippet != null ? inlineSnippet : "";
            this.charOffsetInInline = Math.max(0, charOffsetInInline);
            this.charPrefixInBlock = Math.max(0, charPrefixInBlock);
        }

        public boolean hasSnippet() {
            return !blockSnippet.isEmpty() || !inlineSnippet.isEmpty();
        }
    }

    public static final class DomBlockStep {
        public final String cfiElemPath;
        public final String normalizedPrefix;

        public DomBlockStep(String cfiElemPath, String normalizedPrefix) {
            this.cfiElemPath = cfiElemPath;
            this.normalizedPrefix = normalizedPrefix;
        }
    }

    private static boolean isHtmlVoidTag(String tagName) {
        return "br".equals(tagName) || "hr".equals(tagName) || "img".equals(tagName)
                || "meta".equals(tagName) || "link".equals(tagName) || "input".equals(tagName)
                || "source".equals(tagName) || "wbr".equals(tagName) || "col".equals(tagName)
                || "area".equals(tagName) || "base".equals(tagName) || "param".equals(tagName);
    }

    private static boolean isDomLeafBlockTag(String tagName) {
        return "p".equals(tagName) || "blockquote".equals(tagName) || "li".equals(tagName)
                || "dd".equals(tagName) || "dt".equals(tagName) || "pre".equals(tagName)
                || (tagName.length() == 2 && tagName.charAt(0) == 'h' && tagName.charAt(1) >= '1' && tagName.charAt(1) <= '6');
    }

    public static String normalizeForCfiMatch(String text) {
        if (text == null || text.isEmpty()) return "";
        String plain = EpubFormatting.stripFormattingTokens(text);
        return plain.replace('\u00A0', ' ')
                .replace("\u00AD", "")
                .replace("\u200B", "")
                .replace("\uFEFF", "")
                .replace('«', '"').replace('»', '"').replace('“', '"').replace('”', '"').replace('„', '"')
                .replace('’', '\'').replace('‘', '\'')
                .replace('—', '-').replace('–', '-')
                .replaceAll("\\[IMG:[^\\]]+\\]", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static String normalizeSnippetText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String cleaned = cleanHtmlText(raw, "");
        return normalizeForCfiMatch(cleaned);
    }

    private static int findBodyInnerStart(String html) {
        Matcher m = P_BODY_OPEN.matcher(html);
        if (m.find()) return m.end();
        return -1;
    }

    private static int findBodyInnerEnd(String html, int bodyStart) {
        Matcher m = P_BODY_CLOSE.matcher(html);
        if (m.find(Math.max(0, bodyStart))) return m.start();
        return html.length();
    }

    private static int findMatchingCloseTagEnd(String html, int afterOpenGt, String tagName, int limitEnd) {
        int depth = 1;
        int len = Math.min(html.length(), limitEnd);
        int cursor = afterOpenGt;
        while (cursor < len) {
            int lt = html.indexOf('<', cursor);
            if (lt < 0 || lt >= len) break;
            if (html.startsWith("<!--", lt)) {
                int endCom = html.indexOf("-->", lt + 4);
                cursor = (endCom >= 0) ? Math.min(len, endCom + 3) : len;
                continue;
            }
            if (html.startsWith("<![CDATA[", lt)) {
                int endC = html.indexOf("]]>", lt + 9);
                cursor = (endC >= 0) ? Math.min(len, endC + 3) : len;
                continue;
            }
            int gt = -1;
            char q = '\0';
            for (int k = lt + 1; k < len; k++) {
                char c = html.charAt(k);
                if (q != '\0') {
                    if (c == q) q = '\0';
                } else if (c == '"' || c == '\'') {
                    q = c;
                } else if (c == '>') {
                    gt = k;
                    break;
                }
            }
            if (gt < 0) break;
            String rawTag = html.substring(lt + 1, gt).trim();
            if (rawTag.startsWith("!")) {
                cursor = gt + 1;
                continue;
            }
            boolean isClose = rawTag.startsWith("/");
            boolean isSelfClose = rawTag.endsWith("/");
            String inner = isClose ? rawTag.substring(1).trim() : rawTag;
            if (isSelfClose && inner.endsWith("/")) inner = inner.substring(0, inner.length() - 1).trim();
            int ws = -1;
            for (int k = 0; k < inner.length(); k++) {
                if (Character.isWhitespace(inner.charAt(k))) { ws = k; break; }
            }
            String nm = (ws > 0 ? inner.substring(0, ws) : inner).toLowerCase(java.util.Locale.US);
            if (nm.equals(tagName)) {
                if (isClose) {
                    depth--;
                    if (depth == 0) return lt;
                } else if (!isSelfClose && !isHtmlVoidTag(nm)) {
                    depth++;
                }
            }
            cursor = gt + 1;
        }
        return len;
    }

    /**
     * Разбирает EPUB 3 CFI относительно реального XHTML DOM внутри локального .epub,
     * чтобы точно локализовать целевой абзац и символ даже при наличии обёрток (.section1, .titleblock)
     * или вложенных тегов (&lt;em&gt;, &lt;a&gt;, &lt;span&gt;).
     */
    public static CfiDomLocation resolveCfiInEpub(File epubFile, String rawCfi) {
        if (epubFile == null || !epubFile.exists() || rawCfi == null || rawCfi.trim().isEmpty()) {
            return null;
        }
        ZipFile zip = null;
        try {
            String clean = rawCfi.trim();
            String[] parts = clean.split("!", 2);
            String spinePart = parts[0];
            String elemPart = parts.length > 1 ? parts[1] : "";

            int spineIndex = -1;
            String opfItemId = "";
            Matcher mSpine = P_CFI_STEP.matcher(spinePart);
            int lastSpineNum = -1;
            while (mSpine.find()) {
                try {
                    lastSpineNum = Integer.parseInt(mSpine.group(1));
                    String idG = mSpine.group(2);
                    if (idG != null && !idG.isEmpty()) opfItemId = idG;
                } catch (Exception ignored) {}
            }
            if (lastSpineNum >= 2) {
                spineIndex = (lastSpineNum / 2) - 1;
            }
            if (spineIndex < 0 && opfItemId.isEmpty()) return null;

            zip = openZipFileSafe(epubFile);
            ArchiveSafetyGuard.validateZipArchive(zip);
            String opfPath = findOpfPath(zip);
            if (opfPath == null || opfPath.isEmpty()) return null;
            String baseDir = opfPath.contains("/") ? opfPath.substring(0, opfPath.lastIndexOf('/') + 1) : "";
            Map<String, String> manifestMap = new HashMap<>();
            List<SpineItem> spineItems = parseOpfSpineDetailed(zip, opfPath, baseDir, manifestMap);
            String targetHref = null;
            if (!opfItemId.isEmpty()) {
                for (SpineItem si : spineItems) {
                    if (opfItemId.equals(si.idref)) {
                        targetHref = si.href;
                        if (spineIndex < 0) spineIndex = si.originalOpfSpineIndex;
                        break;
                    }
                }
                if (targetHref == null && manifestMap.containsKey(opfItemId)) {
                    targetHref = resolveZipPath(baseDir, manifestMap.get(opfItemId));
                }
            }
            if (targetHref == null && spineIndex >= 0) {
                for (SpineItem si : spineItems) {
                    if (si.originalOpfSpineIndex == spineIndex) {
                        targetHref = si.href;
                        if (opfItemId.isEmpty()) opfItemId = si.idref;
                        break;
                    }
                }
                if (targetHref == null && spineIndex < spineItems.size()) {
                    targetHref = spineItems.get(spineIndex).href;
                }
            }
            if (targetHref == null || elemPart.isEmpty()) return null;

            String html = readEntryRawHtml(zip, targetHref);
            if (html == null || html.isEmpty()) return null;

            int charOff = 0;
            String normalizedElem = elemPart.trim();
            if (normalizedElem.endsWith(")")) {
                normalizedElem = normalizedElem.substring(0, normalizedElem.length() - 1).trim();
            }
            // Поддержка range-CFI формата Bookmate v5: "/6/14!,/4/6/1:0,/4/6/1:100" или "/6/14!/,/4/6/1:0,/4/6/1:100"
            if (normalizedElem.startsWith("/,")) {
                normalizedElem = normalizedElem.substring(2);
            } else if (normalizedElem.startsWith(",")) {
                normalizedElem = normalizedElem.substring(1);
            }
            int rangeComma = normalizedElem.indexOf(',');
            if (rangeComma > 0) {
                normalizedElem = normalizedElem.substring(0, rangeComma);
            }
            String elemPath = normalizedElem;
            int colonIdx = normalizedElem.indexOf(':');
            if (colonIdx >= 0) {
                elemPath = normalizedElem.substring(0, colonIdx);
                String offDigits = normalizedElem.substring(colonIdx + 1).replaceAll("[^0-9]", "");
                if (!offDigits.isEmpty()) {
                    try { charOff = Integer.parseInt(offDigits); } catch (Exception ignored) {}
                }
            }

            List<Integer> targetChildIndices = new ArrayList<>();
            String lastIdAssertion = "";
            int lastIdElementStepIdx = -1;
            List<Integer> parsedStepNums = new ArrayList<>();
            List<String> parsedStepIds = new ArrayList<>();
            Matcher mStep = P_CFI_STEP.matcher(elemPath);
            while (mStep.find()) {
                parsedStepNums.add(Integer.parseInt(mStep.group(1)));
                String sid = mStep.group(2);
                parsedStepIds.add(sid != null ? sid : "");
            }
            // Пропускаем корневые шаги до <body>:
            // - официальный ReaderV2 Яндекс Книг: /2/4/... (<html>=/2, <body>=/4)
            // - стандартный EPUB 3 CFI: /4/... (<body>=/4)
            int bodyStepStart = 0;
            if (parsedStepNums.size() >= 2 && parsedStepNums.get(0) == 2 && parsedStepNums.get(1) == 4) {
                bodyStepStart = 2;
                if (!parsedStepIds.get(1).isEmpty()) {
                    lastIdAssertion = parsedStepIds.get(1);
                    lastIdElementStepIdx = -1;
                }
            } else if (!parsedStepNums.isEmpty() && parsedStepNums.get(0) == 4) {
                bodyStepStart = 1;
                if (!parsedStepIds.get(0).isEmpty()) {
                    lastIdAssertion = parsedStepIds.get(0);
                    lastIdElementStepIdx = -1;
                }
            }
            for (int si = bodyStepStart; si < parsedStepNums.size(); si++) {
                int stepNum = parsedStepNums.get(si);
                String stepId = parsedStepIds.get(si);
                if (stepNum >= 2 && stepNum % 2 == 0) {
                    targetChildIndices.add(stepNum / 2);
                    if (!stepId.isEmpty()) {
                        lastIdAssertion = stepId;
                        lastIdElementStepIdx = targetChildIndices.size() - 1;
                    }
                } else if (!stepId.isEmpty()) {
                    lastIdAssertion = stepId;
                }
            }

            int bodyStart = findBodyInnerStart(html);
            if (bodyStart < 0) return null;
            int bodyEnd = findBodyInnerEnd(html, bodyStart);

            int traversalStart = bodyStart;
            int traversalEnd = bodyEnd;
            List<Integer> activeChildIndices = targetChildIndices;

            // Если присутствует ID-утверждение ([anchor_id]):
            // на финальном шаге возвращаем точный элемент; на промежуточном — используем его как корень DOM-обхода
            if (!lastIdAssertion.isEmpty()) {
                int anchorStart = findAnchorOffset(html, lastIdAssertion);
                if (anchorStart >= bodyStart && anchorStart < bodyEnd) {
                    int openGt = html.indexOf('>', anchorStart);
                    if (openGt > anchorStart) {
                        int sp = anchorStart + 1;
                        while (sp < openGt && !Character.isWhitespace(html.charAt(sp))) sp++;
                        String tName = html.substring(anchorStart + 1, sp).toLowerCase(java.util.Locale.US);
                        int closeLt = (openGt > 0 && html.charAt(openGt - 1) == '/')
                                ? openGt : findMatchingCloseTagEnd(html, openGt + 1, tName, bodyEnd);
                        boolean idIsFinalStep = targetChildIndices.isEmpty()
                                || (lastIdElementStepIdx >= targetChildIndices.size() - 1);
                        if (idIsFinalStep) {
                            String rawSlice = html.substring(anchorStart, Math.min(bodyEnd, Math.max(openGt + 1, closeLt)));
                            String snip = normalizeSnippetText(rawSlice);
                            if (!snip.isEmpty()) {
                                return new CfiDomLocation(spineIndex, opfItemId, snip, snip, charOff, 0);
                            }
                        } else if (lastIdElementStepIdx >= 0 && lastIdElementStepIdx + 1 < targetChildIndices.size()
                                && closeLt > openGt + 1) {
                            traversalStart = openGt + 1;
                            traversalEnd = Math.min(bodyEnd, closeLt);
                            activeChildIndices = new ArrayList<>(
                                    targetChildIndices.subList(lastIdElementStepIdx + 1, targetChildIndices.size()));
                        }
                    }
                }
            }

            if (activeChildIndices.isEmpty()) return null;

            int[] childCounters = new int[64];
            String[] tagStack = new String[64];
            int[] openStartStack = new int[64];
            int[] innerStartStack = new int[64];
            boolean[] matchedStack = new boolean[64];
            int depth = 0;
            int cursor = traversalStart;
            int targetMatchStart = -1;
            int targetMatchInnerStart = -1;
            int targetMatchEnd = -1;
            int blockStart = -1;
            int blockInnerStart = -1;
            int blockEnd = -1;
            int targetDepthNeeded = activeChildIndices.size() - 1;
            boolean pathPrefixMatches = true;

            while (cursor < traversalEnd) {
                int lt = html.indexOf('<', cursor);
                if (lt < 0 || lt >= traversalEnd) break;
                if (html.startsWith("<!--", lt)) {
                    int ec = html.indexOf("-->", lt + 4);
                    cursor = (ec >= 0) ? Math.min(traversalEnd, ec + 3) : traversalEnd;
                    continue;
                }
                if (html.startsWith("<![CDATA[", lt)) {
                    int ec = html.indexOf("]]>", lt + 9);
                    cursor = (ec >= 0) ? Math.min(traversalEnd, ec + 3) : traversalEnd;
                    continue;
                }
                int gt = -1;
                char q = '\0';
                for (int k = lt + 1; k < traversalEnd; k++) {
                    char c = html.charAt(k);
                    if (q != '\0') { if (c == q) q = '\0'; }
                    else if (c == '"' || c == '\'') q = c;
                    else if (c == '>') { gt = k; break; }
                }
                if (gt < 0) break;

                String rawTag = html.substring(lt + 1, gt).trim();
                cursor = gt + 1;
                if (rawTag.isEmpty() || rawTag.startsWith("!") || rawTag.startsWith("?")) continue;

                boolean isClose = rawTag.startsWith("/");
                boolean isSelfClose = rawTag.endsWith("/");
                String inner = isClose ? rawTag.substring(1).trim() : rawTag;
                if (isSelfClose && inner.endsWith("/")) inner = inner.substring(0, inner.length() - 1).trim();
                int ws = -1;
                for (int k = 0; k < inner.length(); k++) {
                    if (Character.isWhitespace(inner.charAt(k))) { ws = k; break; }
                }
                String tagName = (ws > 0 ? inner.substring(0, ws) : inner).toLowerCase(java.util.Locale.US);

                if (isClose) {
                    if (depth > 0) {
                        for (int s = depth - 1; s >= 0; s--) {
                            if (tagName.equals(tagStack[s])) {
                                depth = s;
                                pathPrefixMatches = (depth == 0) || (depth <= targetDepthNeeded && matchedStack[depth - 1]);
                                break;
                            }
                        }
                    }
                    continue;
                }

                if ("script".equals(tagName) || "style".equals(tagName)) {
                    if (!isSelfClose) {
                        cursor = Math.min(traversalEnd, findMatchingCloseTagEnd(html, cursor, tagName, traversalEnd) + tagName.length() + 3);
                    }
                    continue;
                }

                if (depth < 64) {
                    childCounters[depth]++;
                    boolean stepMatches = pathPrefixMatches && depth <= targetDepthNeeded
                            && childCounters[depth] == activeChildIndices.get(depth);

                    if (stepMatches && depth == targetDepthNeeded) {
                        targetMatchStart = lt;
                        targetMatchInnerStart = cursor;
                        targetMatchEnd = (isSelfClose || isHtmlVoidTag(tagName))
                                ? cursor : findMatchingCloseTagEnd(html, cursor, tagName, traversalEnd);
                        break;
                    }

                    if (!isSelfClose && !isHtmlVoidTag(tagName)) {
                        tagStack[depth] = tagName;
                        openStartStack[depth] = lt;
                        innerStartStack[depth] = cursor;
                        matchedStack[depth] = stepMatches;
                        if (stepMatches) {
                            boolean leaf = isDomLeafBlockTag(tagName);
                            if (!leaf && "div".equals(tagName)) {
                                int tmpEnd = findMatchingCloseTagEnd(html, cursor, tagName, traversalEnd);
                                leaf = !containsNestedBlockTags(html.substring(cursor, Math.min(traversalEnd, tmpEnd)));
                            }
                            if (leaf) {
                                blockStart = lt;
                                blockInnerStart = cursor;
                                blockEnd = findMatchingCloseTagEnd(html, cursor, tagName, traversalEnd);
                            }
                        }
                        depth++;
                        if (depth < 64) childCounters[depth] = 0;
                        pathPrefixMatches = stepMatches;
                    } else if (stepMatches) {
                        // Шаг уперся в одиночный тег (<img/> и т.п.)
                        targetMatchStart = lt;
                        targetMatchInnerStart = cursor;
                        targetMatchEnd = cursor;
                        break;
                    }
                }
            }

            if (targetMatchStart >= 0 && targetMatchEnd >= targetMatchStart) {
                String inlineSnip = normalizeSnippetText(html.substring(targetMatchStart, Math.min(traversalEnd, targetMatchEnd)));
                String blockSnip = inlineSnip;
                int prefixInBlock = 0;
                if (blockStart >= 0 && blockEnd >= blockStart && targetMatchStart >= blockInnerStart && targetMatchStart <= blockEnd) {
                    blockSnip = normalizeSnippetText(html.substring(blockStart, Math.min(traversalEnd, blockEnd)));
                    prefixInBlock = normalizeSnippetText(html.substring(blockInnerStart, targetMatchStart)).length();
                }
                if (blockSnip.length() > 140) blockSnip = blockSnip.substring(0, 140);
                if (inlineSnip.length() > 140) inlineSnip = inlineSnip.substring(0, 140);
                return new CfiDomLocation(spineIndex, opfItemId, blockSnip, inlineSnip, charOff, prefixInBlock);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error resolving CFI in EPUB DOM: " + rawCfi, t);
        } finally {
            if (zip != null) {
                closeQuietly(zip);
            }
        }
        return null;
    }

    /**
     * Строит таблицу соответствия DOM-блоков XHTML-файла главы и их точных EPUB 3 CFI-путей
     * (/4/..., включая вложенные обёртки .section1) для обратного сохранения позиции на сервер.
     */
    public static List<DomBlockStep> extractChapterDomBlocks(File epubFile, int opfSpineIndex, String opfItemId) {
        List<DomBlockStep> blocks = new ArrayList<>();
        if (epubFile == null || !epubFile.exists() || !hasZipSignature(epubFile)) return blocks;
        ZipFile zip = null;
        try {
            zip = openZipFileSafe(epubFile);
            ArchiveSafetyGuard.validateZipArchive(zip);
            String opfPath = findOpfPath(zip);
            if (opfPath == null || opfPath.isEmpty()) return blocks;
            String baseDir = opfPath.contains("/") ? opfPath.substring(0, opfPath.lastIndexOf('/') + 1) : "";
            Map<String, String> manifestMap = new HashMap<>();
            List<SpineItem> spineItems = parseOpfSpineDetailed(zip, opfPath, baseDir, manifestMap);

            String targetHref = null;
            if (opfItemId != null && !opfItemId.isEmpty()) {
                for (SpineItem si : spineItems) {
                    if (opfItemId.equals(si.idref)) {
                        targetHref = si.href;
                        break;
                    }
                }
                if (targetHref == null && manifestMap.containsKey(opfItemId)) {
                    targetHref = resolveZipPath(baseDir, manifestMap.get(opfItemId));
                }
            }
            if (targetHref == null && opfSpineIndex >= 0) {
                for (SpineItem si : spineItems) {
                    if (si.originalOpfSpineIndex == opfSpineIndex) {
                        targetHref = si.href;
                        break;
                    }
                }
                if (targetHref == null && opfSpineIndex < spineItems.size()) {
                    targetHref = spineItems.get(opfSpineIndex).href;
                }
            }
            if (targetHref == null) return blocks;

            String html = readEntryRawHtml(zip, targetHref);
            if (html == null || html.isEmpty()) return blocks;
            int bodyStart = findBodyInnerStart(html);
            if (bodyStart < 0) return blocks;
            int bodyEnd = findBodyInnerEnd(html, bodyStart);

            int[] childCounters = new int[64];
            String[] tagStack = new String[64];
            int depth = 0;
            int cursor = bodyStart;

            while (cursor < bodyEnd) {
                int lt = html.indexOf('<', cursor);
                if (lt < 0 || lt >= bodyEnd) break;
                if (html.startsWith("<!--", lt)) {
                    int ec = html.indexOf("-->", lt + 4);
                    cursor = (ec >= 0) ? Math.min(bodyEnd, ec + 3) : bodyEnd;
                    continue;
                }
                if (html.startsWith("<![CDATA[", lt)) {
                    int ec = html.indexOf("]]>", lt + 9);
                    cursor = (ec >= 0) ? Math.min(bodyEnd, ec + 3) : bodyEnd;
                    continue;
                }
                int gt = -1;
                char q = '\0';
                for (int k = lt + 1; k < bodyEnd; k++) {
                    char c = html.charAt(k);
                    if (q != '\0') { if (c == q) q = '\0'; }
                    else if (c == '"' || c == '\'') q = c;
                    else if (c == '>') { gt = k; break; }
                }
                if (gt < 0) break;

                String rawTag = html.substring(lt + 1, gt).trim();
                cursor = gt + 1;
                if (rawTag.isEmpty() || rawTag.startsWith("!") || rawTag.startsWith("?")) continue;

                boolean isClose = rawTag.startsWith("/");
                boolean isSelfClose = rawTag.endsWith("/");
                String inner = isClose ? rawTag.substring(1).trim() : rawTag;
                if (isSelfClose && inner.endsWith("/")) inner = inner.substring(0, inner.length() - 1).trim();
                int ws = -1;
                for (int k = 0; k < inner.length(); k++) {
                    if (Character.isWhitespace(inner.charAt(k))) { ws = k; break; }
                }
                String tagName = (ws > 0 ? inner.substring(0, ws) : inner).toLowerCase(java.util.Locale.US);

                if (isClose) {
                    if (depth > 0) {
                        for (int s = depth - 1; s >= 0; s--) {
                            if (tagName.equals(tagStack[s])) {
                                depth = s;
                                break;
                            }
                        }
                    }
                    continue;
                }

                if ("script".equals(tagName) || "style".equals(tagName)) {
                    if (!isSelfClose) {
                        cursor = Math.min(bodyEnd, findMatchingCloseTagEnd(html, cursor, tagName, bodyEnd) + tagName.length() + 3);
                    }
                    continue;
                }

                if (depth < 64) {
                    childCounters[depth]++;
                    if (!isSelfClose && !isHtmlVoidTag(tagName)) {
                        int blockEndForDiv = -1;
                        String innerForDiv = null;
                        boolean isLeaf = isDomLeafBlockTag(tagName);
                        if (!isLeaf && "div".equals(tagName)) {
                            blockEndForDiv = findMatchingCloseTagEnd(html, cursor, tagName, bodyEnd);
                            innerForDiv = html.substring(cursor, Math.min(bodyEnd, blockEndForDiv));
                            isLeaf = !containsNestedBlockTags(innerForDiv);
                        }
                        if (isLeaf) {
                            int blockEnd = (blockEndForDiv >= 0) ? blockEndForDiv : findMatchingCloseTagEnd(html, cursor, tagName, bodyEnd);
                            String innerHtml = (innerForDiv != null) ? innerForDiv : html.substring(cursor, Math.min(bodyEnd, blockEnd));
                            String snip = normalizeSnippetText(innerHtml);
                            if (!snip.isEmpty()) {
                                StringBuilder pathSb = new StringBuilder("/4");
                                for (int d = 0; d <= depth; d++) {
                                    pathSb.append('/').append(childCounters[d] * 2);
                                }
                                // Если абзац начинается сразу со встроенного тега (<p><em>Текст</em></p> или <p><span>...</span></p>)
                                // без ведущего текста, спускаемся на шаг /2 внутрь первого инлайн-контейнера,
                                // чтобы /1:0 указывал на реальный непустой TextNode в ReaderV2.
                                String trimmedInner = innerHtml.trim();
                                if (trimmedInner.startsWith("<") && !trimmedInner.startsWith("<!") && !trimmedInner.startsWith("</")) {
                                    int firstGt = trimmedInner.indexOf('>');
                                    if (firstGt > 1 && trimmedInner.charAt(firstGt - 1) != '/') {
                                        String subRaw = trimmedInner.substring(1, firstGt).trim();
                                        int subWs = -1;
                                        for (int k = 0; k < subRaw.length(); k++) {
                                            if (Character.isWhitespace(subRaw.charAt(k))) { subWs = k; break; }
                                        }
                                        String subTag = (subWs > 0 ? subRaw.substring(0, subWs) : subRaw).toLowerCase(java.util.Locale.US);
                                        if (!isHtmlVoidTag(subTag) && ("em".equals(subTag) || "i".equals(subTag)
                                                || "b".equals(subTag) || "strong".equals(subTag) || "span".equals(subTag) || "a".equals(subTag))) {
                                            int subClose = findMatchingCloseTagEnd(trimmedInner, firstGt + 1, subTag, trimmedInner.length());
                                            String subText = normalizeSnippetText(trimmedInner.substring(firstGt + 1, Math.min(trimmedInner.length(), subClose)));
                                            if (!subText.isEmpty()) {
                                                pathSb.append("/2");
                                            }
                                        }
                                    }
                                }
                                String pref = snip.length() > 64 ? snip.substring(0, 64) : snip;
                                blocks.add(new DomBlockStep(pathSb.toString(), pref));
                            }
                        }
                        tagStack[depth] = tagName;
                        depth++;
                        if (depth < 64) childCounters[depth] = 0;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error extracting DOM blocks for CFI", t);
        } finally {
            if (zip != null) {
                closeQuietly(zip);
            }
        }
        return blocks;
    }

    /**
     * Находит точное смещение в отформатированном rawText главы по сниппету текста из DOM-узла CFI.
     */
    public static int findSnippetOffsetInRawText(String rawText, CfiDomLocation domLoc) {
        if (rawText == null || rawText.isEmpty() || domLoc == null || !domLoc.hasSnippet()) {
            return -1;
        }
        String probe = !domLoc.blockSnippet.isEmpty() ? domLoc.blockSnippet : domLoc.inlineSnippet;
        String probeNorm = normalizeForCfiMatch(probe);
        if (probeNorm.length() < 4) return -1;
        String probeHead = probeNorm.length() > 42 ? probeNorm.substring(0, 42).trim() : probeNorm;
        String inlineNorm = domLoc.inlineSnippet != null ? normalizeForCfiMatch(domLoc.inlineSnippet) : "";
        String inlineHead = inlineNorm.length() > 32 ? inlineNorm.substring(0, 32).trim() : inlineNorm;

        int pos = 0;
        int len = rawText.length();
        String prevRawLine = null;
        int prevPos = 0;
        while (pos < len) {
            int nl = rawText.indexOf('\n', pos);
            int lineEnd = (nl >= 0) ? nl : len;
            String rawLine = rawText.substring(pos, lineEnd);
            String plainLine = normalizeForCfiMatch(rawLine);
            if (!plainLine.isEmpty()) {
                boolean matchedBlock = plainLine.startsWith(probeHead)
                        || (probeHead.startsWith(plainLine) && plainLine.length() >= 12)
                        || (probeHead.length() >= 16 && plainLine.contains(probeHead));
                boolean matchedInline = !matchedBlock && !inlineHead.isEmpty() && inlineHead.length() >= 12 && plainLine.contains(inlineHead);
                if (matchedBlock || matchedInline) {
                    int charInPara = 0;
                    if (matchedBlock && domLoc.charPrefixInBlock > 0) {
                        charInPara = domLoc.charPrefixInBlock + domLoc.charOffsetInInline;
                    } else if (matchedInline && !inlineHead.isEmpty()) {
                        int inIdx = plainLine.indexOf(inlineHead);
                        charInPara = Math.max(0, inIdx) + domLoc.charOffsetInInline;
                    } else {
                        charInPara = domLoc.charOffsetInInline;
                    }
                    int inLineIdx = EpubFormatting.mapCleanCharOffsetInLine(rawLine, Math.max(0, charInPara));
                    int target = pos + Math.min(Math.max(0, rawLine.length() - 1), Math.max(0, inLineIdx));
                    return Math.min(lineEnd, Math.max(pos, target));
                }
                if (prevRawLine != null) {
                    String joinedPlain = normalizeForCfiMatch(prevRawLine + " " + rawLine);
                    if (joinedPlain.startsWith(probeHead)
                            || (probeHead.length() >= 16 && joinedPlain.contains(probeHead))
                            || (!inlineHead.isEmpty() && inlineHead.length() >= 12 && joinedPlain.contains(inlineHead))) {
                        return prevPos;
                    }
                }
                prevRawLine = rawLine;
                prevPos = pos;
            }
            if (nl < 0) break;
            pos = nl + 1;
        }
        return -1;
    }

    /**
     * Находит точный диапазон [startOffset, endOffset] цитаты в отформатированном rawText главы.
     * Учитывает управляющие маркеры EpubFormatting, неразрывные пробелы, различия кавычек/тире
     * и регистр. Если полная цитата не совпала (например, разбита или усечена сервером),
     * выполняет поиск по префиксу (до 48 символов, минимум 16).
     */
    public static int[] findQuoteRangeInRawText(String rawText, String quoteText) {
        if (rawText == null || rawText.isEmpty() || quoteText == null) {
            return null;
        }
        String trimmedQuote = quoteText.trim();
        if (trimmedQuote.length() < 4) {
            return null;
        }
        int directIdx = rawText.indexOf(trimmedQuote);
        if (directIdx >= 0) {
            return new int[]{directIdx, Math.min(rawText.length(), directIdx + trimmedQuote.length())};
        }

        String normQuote = normalizeQuoteSearchText(trimmedQuote);
        if (normQuote.length() < 4) {
            return null;
        }

        int rawLen = rawText.length();
        StringBuilder normRaw = new StringBuilder(Math.min(rawLen, 4096));
        int[] rawIndices = new int[rawLen];
        int normLen = 0;
        boolean prevSpace = true;

        int i = 0;
        while (i < rawLen) {
            char ch = rawText.charAt(i);
            if (ch == EpubFormatting.BLK_START) {
                int endBlk = rawText.indexOf(EpubFormatting.BLK_END, i + 1);
                i = (endBlk >= 0) ? (endBlk + 1) : rawLen;
                continue;
            }
            if (ch == EpubFormatting.LINK_START) {
                int sep = rawText.indexOf(EpubFormatting.LINK_SEP, i + 1);
                if (sep >= 0) {
                    i = sep + 1;
                    continue;
                }
                i++;
                continue;
            }
            if (ch == EpubFormatting.PAGE_BREAK_CHAR) {
                if (!prevSpace && normLen > 0) {
                    normRaw.append(' ');
                    rawIndices[normLen++] = i;
                    prevSpace = true;
                }
                i++;
                continue;
            }
            if (ch >= '\uE000' && ch <= '\uE01F') {
                i++;
                continue;
            }
            if (ch == '\u00AD' || ch == '\u200B' || ch == '\uFEFF') {
                i++;
                continue;
            }
            char folded = foldQuoteChar(ch);
            if (folded == ' ') {
                if (!prevSpace && normLen > 0) {
                    normRaw.append(' ');
                    rawIndices[normLen++] = i;
                    prevSpace = true;
                }
            } else {
                normRaw.append(folded);
                rawIndices[normLen++] = i;
                prevSpace = false;
            }
            i++;
        }
        while (normLen > 0 && normRaw.charAt(normLen - 1) == ' ') {
            normLen--;
        }
        if (normLen == 0) {
            return null;
        }
        String haystack = normRaw.substring(0, normLen);
        int matchIdx = haystack.indexOf(normQuote);
        int matchLen = normQuote.length();
        if (matchIdx < 0 && normQuote.length() >= 16) {
            int[] prefixLimits = new int[]{48, 28};
            for (int lim : prefixLimits) {
                if (normQuote.length() < lim && lim != 48) continue;
                int prefLen = Math.min(lim, normQuote.length());
                int lastSpace = (prefLen < normQuote.length()) ? normQuote.lastIndexOf(' ', prefLen) : -1;
                String prefix = (lastSpace >= 16 ? normQuote.substring(0, lastSpace) : normQuote.substring(0, prefLen)).trim();
                if (prefix.length() >= 16) {
                    matchIdx = haystack.indexOf(prefix);
                    if (matchIdx >= 0) {
                        matchLen = prefix.length();
                        break;
                    }
                }
            }
        }
        if (matchIdx < 0) {
            return null;
        }
        int startOff = rawIndices[matchIdx];
        int lastCharNormIdx = Math.min(normLen - 1, matchIdx + Math.max(0, matchLen - 1));
        int endOff = Math.min(rawLen, rawIndices[lastCharNormIdx] + 1);
        if (endOff <= startOff) {
            endOff = Math.min(rawLen, startOff + 1);
        }
        return new int[]{startOff, endOff};
    }

    private static char foldQuoteChar(char ch) {
        if (ch == '\u00A0' || ch == '\u202F' || Character.isWhitespace(ch)) {
            return ' ';
        }
        if (ch == '«' || ch == '»' || ch == '“' || ch == '”' || ch == '„') {
            return '"';
        }
        if (ch == '’' || ch == '‘') {
            return '\'';
        }
        if (ch == '—' || ch == '–') {
            return '-';
        }
        return Character.toLowerCase(ch);
    }

    private static String normalizeQuoteSearchText(String text) {
        String plain = EpubFormatting.stripFormattingTokens(text);
        StringBuilder sb = new StringBuilder(plain.length());
        boolean prevSpace = true;
        for (int i = 0; i < plain.length(); i++) {
            char ch = plain.charAt(i);
            if (ch == '\u00AD' || ch == '\u200B' || ch == '\uFEFF') {
                continue;
            }
            char folded = foldQuoteChar(ch);
            if (folded == ' ') {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(folded);
                prevSpace = false;
            }
        }
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == ' ') {
            sb.setLength(len - 1);
        }
        return sb.toString();
    }

    private static String readStreamToString(InputStream is) throws Exception {
        return ArchiveSafetyGuard.readStreamToStringBounded(is, ArchiveSafetyGuard.MAX_SINGLE_TEXT_ENTRY_BYTES);
    }

    public static boolean hasZipSignature(File file) {
        if (file == null || !file.exists() || file.length() < 4) return false;
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(file);
            byte[] hdr = new byte[4];
            int r = fis.read(hdr);
            return r >= 4 && hdr[0] == 'P' && hdr[1] == 'K'
                    && ((hdr[2] == 3 && hdr[3] == 4) || (hdr[2] == 5 && hdr[3] == 6) || (hdr[2] == 7 && hdr[3] == 8));
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (fis != null) closeQuietly(fis);
        }
    }

    public static boolean looksLikeFb2File(File file) {
        if (file == null || !file.exists() || file.length() < 64) return false;
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(file);
            byte[] head = new byte[2048];
            int r = fis.read(head);
            if (r <= 0) return false;
            byte[] slice = (r == head.length) ? head : java.util.Arrays.copyOf(head, r);
            String s = ArchiveSafetyGuard.decodeTextBytes(slice);
            return s.contains("<FictionBook") || s.contains("<fictionbook")
                    || (s.contains("<?xml") && (s.contains("fictionbook") || s.contains("FictionBook")));
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (fis != null) closeQuietly(fis);
        }
    }

    public static boolean isSupportedBookFile(File file) {
        return hasZipSignature(file) || looksLikeFb2File(file);
    }

    /**
     * Потоковый разбор пользовательских файлов FB2 / FB2.ZIP (включая UTF-8 и windows-1251)
     * с извлечением глав, оглавления и всплывающих сносок из <body name="notes">.
     */
    public static ZipFile openZipFileSafe(File file) throws java.io.IOException {
        try {
            ZipFile zf = new ZipFile(file);
            // Пробная итерация имён выявляет не-UTF8 ZIP (MALFORMED) сразу при открытии
            Enumeration<? extends ZipEntry> en = zf.entries();
            if (en.hasMoreElements()) {
                en.nextElement().getName();
            }
            return zf;
        } catch (IllegalArgumentException encodingErr) {
            String[] fallbacks = new String[]{"CP866", "windows-1251", "IBM437", "ISO-8859-1"};
            for (String csName : fallbacks) {
                try {
                    java.nio.charset.Charset cs = java.nio.charset.Charset.forName(csName);
                    java.lang.reflect.Constructor<ZipFile> ctor =
                            ZipFile.class.getConstructor(File.class, java.nio.charset.Charset.class);
                    ZipFile alt = ctor.newInstance(file, cs);
                    Enumeration<? extends ZipEntry> en = alt.entries();
                    if (en.hasMoreElements()) {
                        en.nextElement().getName();
                    }
                    return alt;
                } catch (Throwable ignored) {
                    // Try next fallback charset
                }
            }
            throw new java.io.IOException("Unsupported ZIP filename encoding", encodingErr);
        }
    }

    private static boolean detectEncryptedNonFontContent(ZipFile zip) {
        if (zip == null) return false;
        ZipEntry rightsEntry = findZipEntry(zip, "META-INF/rights.xml");
        if (rightsEntry != null) {
            return true;
        }
        ZipEntry encEntry = findZipEntry(zip, "META-INF/encryption.xml");
        if (encEntry == null) {
            return false;
        }
        InputStream is = null;
        try {
            if (!ArchiveSafetyGuard.isEntrySafeForSizeAndRatio(encEntry, 1024 * 1024)) {
                return false;
            }
            is = zip.getInputStream(encEntry);
            String xml = ArchiveSafetyGuard.sanitizeXmlAgainstXxe(readStreamToString(is));
            XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
            XmlPullParser parser = factory.newPullParser();
            ArchiveSafetyGuard.configureSafeXmlPullParser(factory, parser);
            parser.setInput(new java.io.StringReader(xml));
            int event = parser.getEventType();
            String curAlgo = "";
            String curUri = "";
            boolean inEncryptedData = false;
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    String tag = parser.getName();
                    String low = tag != null ? tag.toLowerCase(java.util.Locale.US) : "";
                    if (low.endsWith("encrypteddata")) {
                        inEncryptedData = true;
                        curAlgo = "";
                        curUri = "";
                    } else if (inEncryptedData && low.endsWith("encryptionmethod")) {
                        String a = parser.getAttributeValue(null, "Algorithm");
                        if (a != null) curAlgo = a.trim().toLowerCase(java.util.Locale.US);
                    } else if (inEncryptedData && low.endsWith("cipherreference")) {
                        String u = parser.getAttributeValue(null, "URI");
                        if (u != null) curUri = u.trim().toLowerCase(java.util.Locale.US);
                    }
                } else if (event == XmlPullParser.END_TAG) {
                    String tag = parser.getName();
                    String low = tag != null ? tag.toLowerCase(java.util.Locale.US) : "";
                    if (low.endsWith("encrypteddata") && inEncryptedData) {
                        inEncryptedData = false;
                        boolean isFontAlgo = curAlgo.contains("idpf.org/2008/embedding")
                                || curAlgo.contains("ns.adobe.com/pdf/enc#rc");
                        boolean isFontUri = curUri.endsWith(".ttf") || curUri.endsWith(".otf")
                                || curUri.endsWith(".woff") || curUri.endsWith(".woff2");
                        if (!isFontAlgo && !isFontUri) {
                            return true;
                        }
                    }
                }
                event = parser.next();
            }
        } catch (Throwable ignored) {
            return false;
        } finally {
            closeQuietly(is);
        }
        return false;
    }

    private static boolean containsNestedBlockTags(String innerHtml) {
        if (innerHtml == null || innerHtml.isEmpty() || innerHtml.indexOf('<') < 0) return false;
        String lower = innerHtml.toLowerCase(java.util.Locale.US);
        return lower.contains("<p") || lower.contains("<div") || lower.contains("<blockquote")
                || lower.contains("<ul") || lower.contains("<ol") || lower.contains("<table")
                || lower.contains("<h1") || lower.contains("<h2") || lower.contains("<h3")
                || lower.contains("<h4") || lower.contains("<h5") || lower.contains("<h6")
                || lower.contains("<section") || lower.contains("<article");
    }

    static byte[] decodeBase64Safe(String raw) {
        if (raw == null || raw.isEmpty()) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream((raw.length() * 3) / 4);
        int buf = 0;
        int bits = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            int val;
            if (c >= 'A' && c <= 'Z') val = c - 'A';
            else if (c >= 'a' && c <= 'z') val = c - 'a' + 26;
            else if (c >= '0' && c <= '9') val = c - '0' + 52;
            else if (c == '+') val = 62;
            else if (c == '/') val = 63;
            else if (c == '=') break;
            else continue;
            buf = (buf << 6) | val;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buf >> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    static ParseResult parseFb2Stream(InputStream rawStream) throws Exception {
        return parseFb2Stream(rawStream, null);
    }

    static ParseResult parseFb2Stream(InputStream rawStream, java.util.concurrent.atomic.AtomicBoolean cancelFlag) throws Exception {
        ParseResult result = new ParseResult();
        if (rawStream == null || (cancelFlag != null && cancelFlag.get())) return result;
        byte[] bytes = ArchiveSafetyGuard.readStreamBounded(rawStream, ArchiveSafetyGuard.MAX_FB2_STREAM_BYTES);
        if (bytes.length < 32) return result;

        String decodedRaw = ArchiveSafetyGuard.sanitizeXmlAgainstXxe(ArchiveSafetyGuard.decodeTextBytes(bytes));
        if (decodedRaw.startsWith("\uFEFF")) decodedRaw = decodedRaw.substring(1);

        XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
        XmlPullParser parser = factory.newPullParser();
        ArchiveSafetyGuard.configureSafeXmlPullParser(factory, parser);
        parser.setInput(new java.io.StringReader(decodedRaw));

        List<ChapterData> chapters = new ArrayList<>();
        Map<String, String> noteDefsById = new HashMap<>();
        List<String[]> pendingChapterNoteRefs = new ArrayList<>(); // [chIdx, bareMarker, noteId]

        boolean inDescription = false;
        boolean inCoverpage = false;
        boolean inBody = false;
        boolean inNotesBody = false;
        boolean inBinary = false;
        int bodyIndex = 0;
        int sectionDepth = 0;
        boolean inTitle = false;
        boolean inEpigraphOrCite = false;
        boolean inParagraph = false;
        boolean inNoteLink = false;
        int boldDepth = 0;
        int italicDepth = 0;
        int strikeDepth = 0;
        String currentNoteHrefId = null;
        String currentNoteSectionId = null;
        String currentBinaryId = null;
        String coverBinaryId = null;
        long totalBinaryBytes = 0L;

        StringBuilder curChapterTitle = new StringBuilder();
        StringBuilder curChapterText = new StringBuilder();
        StringBuilder curParaText = new StringBuilder();
        StringBuilder curNoteLinkText = new StringBuilder();
        StringBuilder curNoteDefText = new StringBuilder();
        StringBuilder curBinaryB64 = new StringBuilder();

        int event = parser.getEventType();
        int fb2Events = 0;
        while (event != XmlPullParser.END_DOCUMENT) {
            if (cancelFlag != null && ((++fb2Events & 0xFF) == 0) && cancelFlag.get()) {
                return null;
            }
            if (event == XmlPullParser.START_TAG) {
                String tag = parser.getName();
                String low = tag != null ? tag.toLowerCase(java.util.Locale.US) : "";
                if ("description".equals(low)) {
                    inDescription = true;
                } else if (inDescription && "coverpage".equals(low)) {
                    inCoverpage = true;
                } else if ("binary".equals(low)) {
                    inBinary = true;
                    currentBinaryId = parser.getAttributeValue(null, "id");
                    curBinaryB64.setLength(0);
                } else if (!inBinary && "body".equals(low)) {
                    String bName = parser.getAttributeValue(null, "name");
                    inNotesBody = bName != null && (bName.toLowerCase(java.util.Locale.US).contains("note")
                            || bName.toLowerCase(java.util.Locale.US).contains("comment"));
                    inBody = !inNotesBody && (bodyIndex == 0);
                    if (inBody) bodyIndex++;
                } else if (inNotesBody && "section".equals(low)) {
                    currentNoteSectionId = parser.getAttributeValue(null, "id");
                    curNoteDefText.setLength(0);
                } else if (inBody && "section".equals(low)) {
                    if (sectionDepth >= 1 && curChapterText.length() > 0) {
                        appendFb2Chapter(chapters, curChapterTitle, curChapterText);
                    }
                    sectionDepth++;
                } else if (inBody && "title".equals(low)) {
                    inTitle = true;
                } else if (inBody && ("epigraph".equals(low) || "cite".equals(low))) {
                    inEpigraphOrCite = true;
                } else if ((inBody || inNotesBody) && ("p".equals(low) || "v".equals(low) || "subtitle".equals(low) || "text-author".equals(low))) {
                    inParagraph = true;
                    boldDepth = 0;
                    italicDepth = 0;
                    strikeDepth = 0;
                    curParaText.setLength(0);
                } else if (inBody && "empty-line".equals(low)) {
                    if (curChapterText.length() > 0) curChapterText.append("\n\n");
                } else if ("image".equals(low) && (inCoverpage || inBody)) {
                    String hrefAttr = null;
                    for (int a = 0; a < parser.getAttributeCount(); a++) {
                        String an = parser.getAttributeName(a);
                        if (an != null && an.toLowerCase(java.util.Locale.US).endsWith("href")) {
                            hrefAttr = parser.getAttributeValue(a);
                            break;
                        }
                    }
                    if (hrefAttr != null) {
                        String cleanRef = hrefAttr.trim();
                        if (cleanRef.startsWith("#")) cleanRef = cleanRef.substring(1).trim();
                        if (!cleanRef.isEmpty()) {
                            if (inCoverpage && coverBinaryId == null) {
                                coverBinaryId = cleanRef;
                            } else if (inBody) {
                                String imgTag = "[IMG:fb2_bin:" + cleanRef + "]";
                                if (inParagraph) {
                                    curParaText.append(imgTag);
                                } else {
                                    if (curChapterText.length() > 0) curChapterText.append('\n');
                                    curChapterText.append(imgTag);
                                }
                            }
                        }
                    }
                } else if (inBody && inParagraph && !inNoteLink && ("emphasis".equals(low) || "i".equals(low))) {
                    if (italicDepth == 0) curParaText.append(EpubFormatting.ITALIC_ON);
                    italicDepth++;
                } else if (inBody && inParagraph && !inNoteLink && ("strong".equals(low) || "b".equals(low))) {
                    if (boldDepth == 0) curParaText.append(EpubFormatting.BOLD_ON);
                    boldDepth++;
                } else if (inBody && inParagraph && !inNoteLink && "strikethrough".equals(low)) {
                    if (strikeDepth == 0) curParaText.append(EpubFormatting.STRIKE_ON);
                    strikeDepth++;
                } else if (inBody && inParagraph && "a".equals(low)) {
                    String typeAttr = parser.getAttributeValue(null, "type");
                    String hrefAttr = null;
                    for (int a = 0; a < parser.getAttributeCount(); a++) {
                        String an = parser.getAttributeName(a);
                        if (an != null && an.toLowerCase(java.util.Locale.US).endsWith("href")) {
                            hrefAttr = parser.getAttributeValue(a);
                            break;
                        }
                    }
                    if (hrefAttr != null && hrefAttr.contains("#")
                            && (typeAttr == null || "note".equalsIgnoreCase(typeAttr))) {
                        inNoteLink = true;
                        currentNoteHrefId = hrefAttr.substring(hrefAttr.indexOf('#') + 1).trim();
                        curNoteLinkText.setLength(0);
                    }
                }
            } else if (event == XmlPullParser.TEXT) {
                if (inBinary) {
                    String txt = parser.getText();
                    if (txt != null && curBinaryB64.length() < 8 * 1024 * 1024) {
                        curBinaryB64.append(txt);
                    }
                } else {
                    String txt = parser.getText();
                    if (txt != null && !txt.isEmpty()) {
                        if (txt.indexOf('\u00AD') >= 0) {
                            txt = txt.replace("\u00AD", "");
                        }
                        if (inNotesBody && currentNoteSectionId != null && inParagraph) {
                            curParaText.append(txt);
                        } else if (inBody && inParagraph) {
                            if (inNoteLink) {
                                curNoteLinkText.append(txt);
                            } else {
                                curParaText.append(txt);
                            }
                        }
                    }
                }
            } else if (event == XmlPullParser.END_TAG) {
                String tag = parser.getName();
                String low = tag != null ? tag.toLowerCase(java.util.Locale.US) : "";
                if ("description".equals(low)) {
                    inDescription = false;
                    inCoverpage = false;
                } else if ("coverpage".equals(low)) {
                    inCoverpage = false;
                } else if ("binary".equals(low)) {
                    inBinary = false;
                    if (currentBinaryId != null && !currentBinaryId.trim().isEmpty()
                            && curBinaryB64.length() > 0 && totalBinaryBytes < 16L * 1024L * 1024L) {
                        byte[] bin = decodeBase64Safe(curBinaryB64.toString());
                        if (bin.length > 0 && bin.length <= ArchiveSafetyGuard.MAX_IMAGE_ENTRY_BYTES
                                && (totalBinaryBytes + bin.length) <= 16L * 1024L * 1024L) {
                            result.fb2Binaries.put(currentBinaryId.trim(), bin);
                            totalBinaryBytes += bin.length;
                        }
                    }
                    currentBinaryId = null;
                    curBinaryB64.setLength(0);
                } else if (inBody && inParagraph && !inNoteLink && ("emphasis".equals(low) || "i".equals(low))) {
                    if (italicDepth > 0) {
                        italicDepth--;
                        if (italicDepth == 0) curParaText.append(EpubFormatting.ITALIC_OFF);
                    }
                } else if (inBody && inParagraph && !inNoteLink && ("strong".equals(low) || "b".equals(low))) {
                    if (boldDepth > 0) {
                        boldDepth--;
                        if (boldDepth == 0) curParaText.append(EpubFormatting.BOLD_OFF);
                    }
                } else if (inBody && inParagraph && !inNoteLink && "strikethrough".equals(low)) {
                    if (strikeDepth > 0) {
                        strikeDepth--;
                        if (strikeDepth == 0) curParaText.append(EpubFormatting.STRIKE_OFF);
                    }
                } else if (inBody && inNoteLink && "a".equals(low)) {
                    String rawLbl = curNoteLinkText.toString().trim();
                    String bare = normalizeFootnoteBareToken(rawLbl);
                    if (bare != null && currentNoteHrefId != null && !currentNoteHrefId.isEmpty()) {
                        curParaText.append(" [").append(bare).append("]");
                        pendingChapterNoteRefs.add(new String[]{String.valueOf(chapters.size()), bare, currentNoteHrefId});
                    } else if (!rawLbl.isEmpty()) {
                        curParaText.append(rawLbl);
                    }
                    inNoteLink = false;
                    currentNoteHrefId = null;
                } else if (inNotesBody && ("p".equals(low) || "v".equals(low) || "subtitle".equals(low))) {
                    String line = FOOTNOTE_WS_PATTERN.matcher(curParaText.toString()).replaceAll(" ").trim();
                    if (!line.isEmpty()) {
                        if (curNoteDefText.length() > 0) curNoteDefText.append(" ");
                        curNoteDefText.append(line);
                    }
                    inParagraph = false;
                } else if (inNotesBody && "section".equals(low)) {
                    if (currentNoteSectionId != null && !currentNoteSectionId.isEmpty() && curNoteDefText.length() > 0) {
                        String val = curNoteDefText.toString().trim();
                        if (val.length() > 1200) val = val.substring(0, 1197).trim() + "…";
                        noteDefsById.put(currentNoteSectionId, val);
                    }
                    currentNoteSectionId = null;
                    curNoteDefText.setLength(0);
                } else if (inBody && ("p".equals(low) || "v".equals(low) || "subtitle".equals(low) || "text-author".equals(low))) {
                    if (strikeDepth > 0) { curParaText.append(EpubFormatting.STRIKE_OFF); strikeDepth = 0; }
                    if (boldDepth > 0) { curParaText.append(EpubFormatting.BOLD_OFF); boldDepth = 0; }
                    if (italicDepth > 0) { curParaText.append(EpubFormatting.ITALIC_OFF); italicDepth = 0; }
                    String line = FOOTNOTE_WS_PATTERN.matcher(curParaText.toString()).replaceAll(" ").trim();
                    if (!line.isEmpty()) {
                        if (inTitle) {
                            String plainTitle = EpubFormatting.stripFormattingTokens(line);
                            if (curChapterTitle.length() > 0) curChapterTitle.append(" ");
                            curChapterTitle.append(plainTitle);
                            if (curChapterText.length() > 0) curChapterText.append('\n');
                            curChapterText.append(EpubFormatting.BLK_START).append("C:H:TBb").append(EpubFormatting.BLK_END).append(plainTitle);
                        } else if (inEpigraphOrCite || "text-author".equals(low)) {
                            if (curChapterText.length() > 0) curChapterText.append('\n');
                            String style = "text-author".equals(low) ? "R:E:I" : "D:Q:N";
                            curChapterText.append(EpubFormatting.BLK_START).append(style).append(EpubFormatting.BLK_END).append(line);
                        } else {
                            if (curChapterText.length() > 0) curChapterText.append('\n');
                            curChapterText.append(line);
                        }
                    }
                    inParagraph = false;
                } else if (inBody && ("epigraph".equals(low) || "cite".equals(low))) {
                    inEpigraphOrCite = false;
                } else if (inBody && "title".equals(low)) {
                    inTitle = false;
                } else if (inBody && "section".equals(low)) {
                    if (sectionDepth >= 1 && curChapterText.length() > 0) {
                        appendFb2Chapter(chapters, curChapterTitle, curChapterText);
                    }
                    sectionDepth = Math.max(0, sectionDepth - 1);
                } else if ("body".equals(low)) {
                    if (inBody && curChapterText.length() > 0) {
                        appendFb2Chapter(chapters, curChapterTitle, curChapterText);
                    }
                    inBody = false;
                    inNotesBody = false;
                }
            }
            event = parser.next();
        }
        if (curChapterText.length() > 0) {
            appendFb2Chapter(chapters, curChapterTitle, curChapterText);
        }

        int coverOffset = 0;
        if (coverBinaryId != null && result.fb2Binaries.containsKey(coverBinaryId)) {
            result.coverImagePath = "fb2_bin:" + coverBinaryId;
            boolean firstHasCover = !chapters.isEmpty() && chapters.get(0).textContent != null
                    && chapters.get(0).textContent.contains(coverBinaryId);
            if (!firstHasCover) {
                ChapterData coverCh = new ChapterData();
                coverCh.id = "ch_0_cover";
                coverCh.title = "Обложка";
                coverCh.textContent = "[IMG:" + result.coverImagePath + "]";
                coverCh.fileHref = result.coverImagePath;
                coverCh.spineIndex = 0;
                coverCh.originalOpfSpineIndex = -1;
                chapters.add(0, coverCh);
                for (int i = 1; i < chapters.size(); i++) {
                    chapters.get(i).spineIndex = i;
                }
                coverOffset = 1;
            }
        }

        java.util.Set<String> fb2AmbiguousMarkers = new java.util.HashSet<>();
        for (int i = 0; i < pendingChapterNoteRefs.size(); i++) {
            String[] ref = pendingChapterNoteRefs.get(i);
            String noteVal = noteDefsById.get(ref[2]);
            if (noteVal != null && !noteVal.isEmpty()) {
                String cleanVal = stripFootnoteNumberPrefix(noteVal, ref[1]);
                if (cleanVal.isEmpty()) cleanVal = noteVal;
                String marker = "[" + ref[1] + "]";
                int chNum = 0;
                try { chNum = Integer.parseInt(ref[0]) + coverOffset; } catch (NumberFormatException ignored) {}
                String scopedKey = "ch:" + chNum + "|" + marker;
                if (!result.footnotes.containsKey(scopedKey)) {
                    result.footnotes.put(scopedKey, cleanVal);
                }
                if (!fb2AmbiguousMarkers.contains(marker)) {
                    String existing = result.footnotes.get(marker);
                    if (existing == null) {
                        result.footnotes.put(marker, cleanVal);
                    } else if (!existing.equals(cleanVal)) {
                        result.footnotes.remove(marker);
                        fb2AmbiguousMarkers.add(marker);
                    }
                }
            }
        }

        for (int i = 0; i < chapters.size(); i++) {
            ChapterData cd = chapters.get(i);
            TocNode node = new TocNode("fb2_toc_" + (i + 1), cd.title, cd.fileHref, 0);
            node.spineIndex = i;
            node.charOffset = 0;
            result.tocTree.add(node);
        }
        result.chapters = chapters;
        return result;
    }

    private static void appendFb2Chapter(List<ChapterData> chapters, StringBuilder titleBuf, StringBuilder textBuf) {
        String text = textBuf.toString().trim();
        textBuf.setLength(0);
        String rawTitle = titleBuf.toString().trim();
        titleBuf.setLength(0);
        if (text.isEmpty()) return;
        int idx = chapters.size();
        ChapterData cd = new ChapterData();
        cd.id = "ch_" + (idx + 1);
        cd.fileHref = "fb2_ch_" + (idx + 1) + ".xhtml";
        cd.spineIndex = idx;
        cd.originalOpfSpineIndex = idx;
        cd.opfItemId = cd.id;
        cd.title = rawTitle.isEmpty() ? ("Глава " + (idx + 1)) : TocNode.normalizeTitle(rawTitle);
        cd.textContent = text;
        chapters.add(cd);
    }

    static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable t) {
                Log.d(TAG, "closeQuietly ignored: " + t.getMessage());
            }
        }
    }

    static void closeQuietly(java.util.zip.ZipFile z) {
        if (z != null) {
            try {
                z.close();
            } catch (Throwable t) {
                Log.d(TAG, "closeQuietly zip ignored: " + t.getMessage());
            }
        }
    }
}
