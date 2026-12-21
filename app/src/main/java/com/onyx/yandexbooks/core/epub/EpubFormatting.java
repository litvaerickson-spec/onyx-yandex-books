package com.onyx.yandexbooks.core.epub;

import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Stack;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Структурный HTML/CSS разметчик EPUB-контента для нативного Canvas-движка.
 * Сохраняет в тексте компактные управляющие маркеры (Private Use Area U+E000..U+E01F)
 * для заголовков (h1-h6), выравнивания, отступов, цитат, разрывов страниц,
 * курсива/жирности/подчеркивания/моноширины и кликабельных ссылок, не создавая
 * коллизий с символами реальных книг.
 */
public class EpubFormatting {

    private static final String TAG = "EpubFormatting";

    public static final char BLK_START = '\uE001';
    public static final char BLK_END = '\uE000';
    public static final char PAGE_BREAK_CHAR = '\uE002';
    public static final String PAGE_BREAK_TOKEN = "\uE002";

    public static final char BOLD_ON = '\uE010';
    public static final char BOLD_OFF = '\uE011';
    public static final char ITALIC_ON = '\uE012';
    public static final char ITALIC_OFF = '\uE013';
    public static final char UNDERLINE_ON = '\uE014';
    public static final char UNDERLINE_OFF = '\uE015';
    public static final char STRIKE_ON = '\uE016';
    public static final char STRIKE_OFF = '\uE017';
    public static final char MONO_ON = '\uE018';
    public static final char MONO_OFF = '\uE019';
    public static final char LINK_START = '\uE01A';
    public static final char LINK_SEP = '\uE01B';
    public static final char LINK_END = '\uE01C';

    public static final class BlockStyle {
        public char align = 'D'; // D=default/justify, L=left, C=center, R=right
        public char role = 'P';  // P=paragraph, 1..6=heading, Q=quote, E=epigraph, N=no-indent
        public boolean spaceTop = false;
        public boolean spaceBottom = false;
        public boolean bold = false;
        public boolean italic = false;
        public boolean underline = false;
        public boolean strike = false;
        public boolean mono = false;
        public boolean pageBreakBefore = false;
        public boolean pageBreakAfter = false;

        public BlockStyle copy() {
            BlockStyle c = new BlockStyle();
            c.align = this.align;
            c.role = this.role;
            c.spaceTop = this.spaceTop;
            c.spaceBottom = this.spaceBottom;
            c.bold = this.bold;
            c.italic = this.italic;
            c.underline = this.underline;
            c.strike = this.strike;
            c.mono = this.mono;
            c.pageBreakBefore = this.pageBreakBefore;
            c.pageBreakAfter = this.pageBreakAfter;
            return c;
        }

        public String encodeHeader() {
            StringBuilder sb = new StringBuilder(12);
            sb.append(BLK_START).append(align).append(':').append(role).append(':');
            if (spaceTop) sb.append('T');
            if (spaceBottom) sb.append('B');
            if (bold) sb.append('b');
            if (italic) sb.append('i');
            sb.append(BLK_END);
            return sb.toString();
        }
    }

    public static final class ParsedBlockHeader {
        public char align = 'D';
        public char role = 'P';
        public boolean spaceTop = false;
        public boolean spaceBottom = false;
        public boolean blockBold = false;
        public boolean blockItalic = false;
        public String bodyText = "";
    }

    public static ParsedBlockHeader parseBlockHeader(String rawParagraph) {
        ParsedBlockHeader h = new ParsedBlockHeader();
        if (rawParagraph == null || rawParagraph.isEmpty()) {
            h.bodyText = "";
            return h;
        }
        if (rawParagraph.charAt(0) == BLK_START) {
            int endIdx = rawParagraph.indexOf(BLK_END);
            if (endIdx > 1 && endIdx <= 20) {
                String meta = rawParagraph.substring(1, endIdx);
                String[] parts = meta.split(":", -1);
                if (parts.length >= 1 && !parts[0].isEmpty()) h.align = parts[0].charAt(0);
                if (parts.length >= 2 && !parts[1].isEmpty()) h.role = parts[1].charAt(0);
                if (parts.length >= 3) {
                    String flags = parts[2];
                    h.spaceTop = flags.indexOf('T') >= 0;
                    h.spaceBottom = flags.indexOf('B') >= 0;
                    h.blockBold = flags.indexOf('b') >= 0;
                    h.blockItalic = flags.indexOf('i') >= 0;
                }
                h.bodyText = rawParagraph.substring(endIdx + 1);
                return h;
            }
        }
        h.bodyText = rawParagraph;
        return h;
    }

    private static final class CssRuleProps {
        char align = '\0'; // L, C, R, D
        Boolean bold = null;
        Boolean italic = null;
        Boolean underline = null;
        Boolean strike = null;
        Boolean mono = null;
        Boolean noIndent = null;
        Boolean quote = null;
        Boolean spaceTop = null;
        Boolean spaceBottom = null;
        Boolean pageBreakBefore = null;
        Boolean pageBreakAfter = null;
        Boolean displayNone = null;

        void mergeFrom(CssRuleProps other) {
            if (other == null) return;
            if (other.align != '\0') align = other.align;
            if (other.bold != null) bold = other.bold;
            if (other.italic != null) italic = other.italic;
            if (other.underline != null) underline = other.underline;
            if (other.strike != null) strike = other.strike;
            if (other.mono != null) mono = other.mono;
            if (other.noIndent != null) noIndent = other.noIndent;
            if (other.quote != null) quote = other.quote;
            if (other.spaceTop != null) spaceTop = other.spaceTop;
            if (other.spaceBottom != null) spaceBottom = other.spaceBottom;
            if (other.pageBreakBefore != null) pageBreakBefore = other.pageBreakBefore;
            if (other.pageBreakAfter != null) pageBreakAfter = other.pageBreakAfter;
            if (other.displayNone != null) displayNone = other.displayNone;
        }
    }

    private static final Pattern CSS_COMMENT_PATTERN = Pattern.compile("(?s)/\\*.*?\\*/");
    private static final Pattern CSS_RULE_PATTERN = Pattern.compile("([^{}@]+)\\{([^}]*)\\}");
    private static final Pattern ZERO_CSS_LEN_PATTERN = Pattern.compile("^0(?:\\.?0+)?(?:px|em|rem|pt|%|mm|cm|ex)?$");
    private static final Pattern POS_CSS_LEN_PATTERN = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)\\s*(em|rem|pt|px|%)?$");
    private static final Pattern HTML_ENTITY_NUM_PATTERN = Pattern.compile("&#(x[0-9a-fA-F]+|[0-9]+);");
    private static final Pattern IMG_TAG_PATTERN = Pattern.compile("<img\\b[^>]*?src\\s*=\\s*[\"']([^\"']+)[\"'][^>]*?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern SVG_IMG_PATTERN = Pattern.compile("<image\\b[^>]*?(?:xlink:href|href)\\s*=\\s*[\"']([^\"']+)[\"'][^>]*?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern STRIP_HEAD_PATTERN = Pattern.compile("(?is)<(script|style|head)\\b[^>]*>.*?</\\1>");
    private static final Pattern HR_TAG_PATTERN = Pattern.compile("(?i)<hr\\b[^>]*/?>");
    private static final Pattern TOC_ANCHOR_STUB_PATTERN = Pattern.compile("(?is)<a\\b([^>]*)>(.*?)</a>");
    private static final Pattern HTML_TAG_STRIP_PATTERN = Pattern.compile("<[^>]+>");

    private static final CssRuleProps EMPTY_CSS_PROPS = new CssRuleProps();
    private static final String[] EMPTY_STR_ARRAY = new String[0];
    private static final Set<String> POPUP_FOOTNOTE_CLASSES = new HashSet<String>(java.util.Arrays.asList(
            "footnotes", "footnote-content", "footnote-text", "footnote",
            "endnotes", "endnote-text", "endnote", "rearnote",
            "note-content", "note-body", "footnote-body", "footnote-item",
            "footnotes-block", "footnotes-list", "footnotelist",
            "endnotes-list", "notes-list", "notes-block", "fb2-notes"
    ));
    private static final Set<String> SAME_CHAPTER_EXTRA_FOOTNOTE_CLASSES = new HashSet<String>(java.util.Arrays.asList(
            "notes", "note", "comments", "comment"
    ));

    private static final class TagAttrs {
        String id;
        String cls;
        String align;
        String style;
        String href;
        String name;

        void reset() {
            id = null;
            cls = null;
            align = null;
            style = null;
            href = null;
            name = null;
        }
    }

    public static final class CssSheet {
        private static final class DescendantRule {
            final String[] ancestors;
            final CssRuleProps props;
            DescendantRule(String[] ancestors, CssRuleProps props) {
                this.ancestors = ancestors;
                this.props = props;
            }
        }

        private final Map<String, CssRuleProps> rules = new HashMap<>();
        private final Map<String, List<DescendantRule>> descendantRules = new HashMap<>();

        public void mergeSheet(CssSheet other) {
            if (other == null) return;
            for (Map.Entry<String, CssRuleProps> e : other.rules.entrySet()) {
                CssRuleProps existing = rules.get(e.getKey());
                if (existing == null) {
                    CssRuleProps copy = new CssRuleProps();
                    copy.mergeFrom(e.getValue());
                    rules.put(e.getKey(), copy);
                } else {
                    existing.mergeFrom(e.getValue());
                }
            }
            for (Map.Entry<String, List<DescendantRule>> e : other.descendantRules.entrySet()) {
                List<DescendantRule> dst = descendantRules.get(e.getKey());
                if (dst == null) {
                    dst = new ArrayList<>(e.getValue().size());
                    descendantRules.put(e.getKey(), dst);
                }
                dst.addAll(e.getValue());
            }
        }

        public void parseCss(String cssText) {
            if (cssText == null || cssText.isEmpty()) return;
            String cleaned = CSS_COMMENT_PATTERN.matcher(cssText).replaceAll(" ");
            // Игнорируем @font-face / @page / @media оболочки (включая вложенные фигурные скобки)
            cleaned = stripAtRulesWithBraces(cleaned);
            Matcher m = CSS_RULE_PATTERN.matcher(cleaned);
            while (m.find()) {
                String selectorGroup = m.group(1);
                String decls = m.group(2);
                if (selectorGroup == null || decls == null) continue;
                CssRuleProps props = parseDeclarations(decls);
                if (isEmptyProps(props)) continue;

                String[] selectors = selectorGroup.split(",");
                for (String selRaw : selectors) {
                    String selClean = normalizeRawSelector(selRaw);
                    if (selClean.isEmpty()) continue;
                    // Не переносим соседние селекторы (+, ~) типа br+p {text-indent:0} или p+p на все <p>
                    if (selClean.indexOf('+') >= 0 || selClean.indexOf('~') >= 0) {
                        continue;
                    }
                    // Не переносим псевдо-селекторы (:first-child, :first-line, ::before и т.п.) на все теги
                    if (selClean.indexOf(':') >= 0) {
                        continue;
                    }

                    if (selClean.indexOf(' ') >= 0 || selClean.indexOf('>') >= 0) {
                        String[] chain = selClean.split("\\s*[>\\s]+\\s*");
                        if (chain.length >= 2) {
                            String target = chain[chain.length - 1].trim();
                            if (!target.isEmpty()) {
                                String[] ancestors = new String[chain.length - 1];
                                boolean valid = true;
                                for (int k = 0; k < chain.length - 1; k++) {
                                    ancestors[k] = chain[k].trim();
                                    if (ancestors[k].isEmpty()) {
                                        valid = false;
                                        break;
                                    }
                                }
                                if (valid) {
                                    CssRuleProps copy = new CssRuleProps();
                                    copy.mergeFrom(props);
                                    List<DescendantRule> list = descendantRules.get(target);
                                    if (list == null) {
                                        list = new ArrayList<>();
                                        descendantRules.put(target, list);
                                    }
                                    list.add(new DescendantRule(ancestors, copy));
                                }
                            }
                        }
                    } else {
                        CssRuleProps existing = rules.get(selClean);
                        if (existing == null) {
                            CssRuleProps copy = new CssRuleProps();
                            copy.mergeFrom(props);
                            rules.put(selClean, copy);
                        } else {
                            existing.mergeFrom(props);
                        }
                    }
                }
            }
        }

        private static String normalizeRawSelector(String selRaw) {
            if (selRaw == null) return "";
            String s = selRaw.trim().toLowerCase(Locale.US);
            if (s.isEmpty() || s.indexOf('[') >= 0 || s.indexOf('*') >= 0) return "";
            return s;
        }

        private static boolean isEmptyProps(CssRuleProps p) {
            return p.align == '\0' && p.bold == null && p.italic == null && p.underline == null
                    && p.strike == null && p.mono == null && p.noIndent == null && p.quote == null
                    && p.spaceTop == null && p.spaceBottom == null && p.pageBreakBefore == null
                    && p.pageBreakAfter == null && p.displayNone == null;
        }

        private static CssRuleProps parseDeclarations(String decls) {
            CssRuleProps p = new CssRuleProps();
            if (decls == null || decls.isEmpty()) return p;
            String[] items = decls.split(";");
            for (String item : items) {
                int colon = item.indexOf(':');
                if (colon <= 0) continue;
                String prop = item.substring(0, colon).trim().toLowerCase(Locale.US);
                String val = item.substring(colon + 1).trim().toLowerCase(Locale.US);
                val = val.replace("!important", "").trim();

                if ("text-align".equals(prop)) {
                    if (val.contains("center")) p.align = 'C';
                    else if (val.contains("right")) p.align = 'R';
                    else if (val.contains("left")) p.align = 'L';
                    else if (val.contains("justify")) p.align = 'D';
                } else if ("font-weight".equals(prop)) {
                    if (val.contains("bold") || "600".equals(val) || "700".equals(val)
                            || "800".equals(val) || "900".equals(val)) {
                        p.bold = Boolean.TRUE;
                    } else if ("normal".equals(val) || "400".equals(val) || "300".equals(val)) {
                        p.bold = Boolean.FALSE;
                    }
                } else if ("font-style".equals(prop)) {
                    if (val.contains("italic") || val.contains("oblique")) {
                        p.italic = Boolean.TRUE;
                    } else if ("normal".equals(val)) {
                        p.italic = Boolean.FALSE;
                    }
                } else if ("text-decoration".equals(prop) || "text-decoration-line".equals(prop)) {
                    if (val.contains("underline")) p.underline = Boolean.TRUE;
                    if (val.contains("line-through")) p.strike = Boolean.TRUE;
                } else if ("font-family".equals(prop)) {
                    if (val.contains("monospace") || val.contains("courier") || val.contains("consolas")) {
                        p.mono = Boolean.TRUE;
                    }
                } else if ("text-indent".equals(prop)) {
                    if (isZeroCssLength(val)) {
                        p.noIndent = Boolean.TRUE;
                    } else if (isPositiveCssLength(val)) {
                        p.noIndent = Boolean.FALSE;
                    }
                } else if ("margin-left".equals(prop) || "padding-left".equals(prop)) {
                    if (isSignificantIndent(val)) {
                        p.quote = Boolean.TRUE;
                    }
                } else if ("border-left".equals(prop) || "border-left-width".equals(prop)) {
                    if ("none".equals(val) || "hidden".equals(val) || isZeroCssLength(val)) {
                        p.quote = Boolean.FALSE;
                    } else if (!val.isEmpty()) {
                        p.quote = Boolean.TRUE;
                    }
                } else if ("margin-top".equals(prop) || "padding-top".equals(prop)) {
                    if (isPositiveCssLength(val)) {
                        p.spaceTop = Boolean.TRUE;
                    }
                } else if ("margin-bottom".equals(prop) || "padding-bottom".equals(prop)) {
                    if (isPositiveCssLength(val)) {
                        p.spaceBottom = Boolean.TRUE;
                    }
                } else if ("margin".equals(prop) || "padding".equals(prop)) {
                    String[] parts = val.split("\\s+");
                    if (parts.length >= 1 && isPositiveCssLength(parts[0])) p.spaceTop = Boolean.TRUE;
                    if (parts.length >= 3 && isPositiveCssLength(parts[2])) p.spaceBottom = Boolean.TRUE;
                    else if (parts.length == 1 && isPositiveCssLength(parts[0])) p.spaceBottom = Boolean.TRUE;
                    // Симметричные горизонтальные поля (margin: 0 2em / 0 2em 0 2em) не являются цитатой без border-left
                    if (parts.length == 4 && isSignificantIndent(parts[3])
                            && !parts[3].equalsIgnoreCase(parts[1])
                            && !isSignificantIndent(parts[1])) {
                        p.quote = Boolean.TRUE;
                    }
                } else if ("page-break-before".equals(prop) || "break-before".equals(prop)) {
                    if (val.contains("always") || val.contains("page") || val.contains("left") || val.contains("right")) {
                        p.pageBreakBefore = Boolean.TRUE;
                    }
                } else if ("page-break-after".equals(prop) || "break-after".equals(prop)) {
                    if (val.contains("always") || val.contains("page")) {
                        p.pageBreakAfter = Boolean.TRUE;
                    }
                } else if ("display".equals(prop)) {
                    if ("none".equals(val) || val.startsWith("none ")) {
                        p.displayNone = Boolean.TRUE;
                    } else if (!val.isEmpty()) {
                        p.displayNone = Boolean.FALSE;
                    }
                }
            }
            return p;
        }

        private static boolean isZeroCssLength(String val) {
            if (val == null || val.isEmpty()) return false;
            return ZERO_CSS_LEN_PATTERN.matcher(val).matches();
        }

        private static boolean isPositiveCssLength(String val) {
            if (val == null || val.isEmpty()) return false;
            Matcher m = POS_CSS_LEN_PATTERN.matcher(val);
            if (!m.find()) return false;
            try {
                float num = Float.parseFloat(m.group(1));
                String unit = m.group(2) != null ? m.group(2) : "";
                if ("px".equals(unit) || "pt".equals(unit)) return num >= 4f;
                return num >= 0.25f;
            } catch (Exception e) {
                return false;
            }
        }

        private static boolean isSignificantIndent(String val) {
            if (val == null || val.isEmpty()) return false;
            Matcher m = POS_CSS_LEN_PATTERN.matcher(val);
            if (!m.find()) return false;
            try {
                float num = Float.parseFloat(m.group(1));
                String unit = m.group(2) != null ? m.group(2) : "";
                if ("px".equals(unit) || "pt".equals(unit)) return num >= 14f;
                if ("%".equals(unit)) return num >= 4f;
                return num >= 1.0f;
            } catch (Exception e) {
                return false;
            }
        }

        CssRuleProps resolveTagOnly(String tagName, List<Frame> ancestorStack) {
            if (rules.isEmpty() && descendantRules.isEmpty()) {
                return EMPTY_CSS_PROPS;
            }
            String tag = (tagName != null && !tagName.isEmpty()) ? toLowerAsciiFast(tagName) : "";
            CssRuleProps merged = null;
            if (!rules.isEmpty()) {
                CssRuleProps tagRule = rules.get(tag);
                if (tagRule != null) {
                    merged = new CssRuleProps();
                    merged.mergeFrom(tagRule);
                }
            }
            if (!descendantRules.isEmpty() && ancestorStack != null && !ancestorStack.isEmpty()) {
                merged = applyDescendantRulesLazy(merged, tag, ancestorStack);
            }
            return merged != null ? merged : EMPTY_CSS_PROPS;
        }

        CssRuleProps resolveElement(String tagName, String idAttr, String classAttr, String alignAttr, String inlineStyle) {
            return resolveElement(tagName, idAttr, splitLowerTokens(classAttr), alignAttr, inlineStyle, null);
        }

        CssRuleProps resolveElement(String tagName, String idAttr, String classAttr, String alignAttr, String inlineStyle, List<Frame> ancestorStack) {
            return resolveElement(tagName, idAttr, splitLowerTokens(classAttr), alignAttr, inlineStyle, ancestorStack);
        }

        CssRuleProps resolveElement(String tagName, String idAttr, String[] parsedClasses, String alignAttr, String inlineStyle, List<Frame> ancestorStack) {
            boolean noRules = rules.isEmpty() && descendantRules.isEmpty();
            if (noRules && (alignAttr == null || alignAttr.isEmpty()) && (inlineStyle == null || inlineStyle.isEmpty())) {
                return EMPTY_CSS_PROPS;
            }
            CssRuleProps merged = null;
            String tag = (tagName != null && !tagName.isEmpty()) ? toLowerAsciiFast(tagName) : "";
            if (!rules.isEmpty()) {
                CssRuleProps tagRule = rules.get(tag);
                if (tagRule != null) {
                    merged = new CssRuleProps();
                    merged.mergeFrom(tagRule);
                }

                if (parsedClasses != null && parsedClasses.length > 0) {
                    for (int k = 0; k < parsedClasses.length; k++) {
                        String c = parsedClasses[k];
                        if (c == null || c.isEmpty()) continue;
                        CssRuleProps r1 = rules.get("." + c);
                        if (r1 != null) {
                            if (merged == null) merged = new CssRuleProps();
                            merged.mergeFrom(r1);
                        }
                        CssRuleProps r2 = rules.get(tag + "." + c);
                        if (r2 != null) {
                            if (merged == null) merged = new CssRuleProps();
                            merged.mergeFrom(r2);
                        }
                    }
                }

                String normId = (idAttr != null && !idAttr.trim().isEmpty()) ? toLowerAsciiFast(idAttr.trim()) : "";
                if (!normId.isEmpty()) {
                    CssRuleProps rId = rules.get("#" + normId);
                    if (rId != null) {
                        if (merged == null) merged = new CssRuleProps();
                        merged.mergeFrom(rId);
                    }
                    CssRuleProps rTagId = rules.get(tag + "#" + normId);
                    if (rTagId != null) {
                        if (merged == null) merged = new CssRuleProps();
                        merged.mergeFrom(rTagId);
                    }
                }
            }

            if (!descendantRules.isEmpty() && ancestorStack != null && !ancestorStack.isEmpty()) {
                merged = applyDescendantRulesLazy(merged, tag, ancestorStack);
                if (parsedClasses != null && parsedClasses.length > 0) {
                    for (int k = 0; k < parsedClasses.length; k++) {
                        String c = parsedClasses[k];
                        if (c == null || c.isEmpty()) continue;
                        merged = applyDescendantRulesLazy(merged, "." + c, ancestorStack);
                        merged = applyDescendantRulesLazy(merged, tag + "." + c, ancestorStack);
                    }
                }
                String normId = (idAttr != null && !idAttr.trim().isEmpty()) ? toLowerAsciiFast(idAttr.trim()) : "";
                if (!normId.isEmpty()) {
                    merged = applyDescendantRulesLazy(merged, "#" + normId, ancestorStack);
                    merged = applyDescendantRulesLazy(merged, tag + "#" + normId, ancestorStack);
                }
            }

            if (alignAttr != null && !alignAttr.trim().isEmpty()) {
                String a = toLowerAsciiFast(alignAttr.trim());
                char alignChar = '\0';
                if ("center".equals(a)) alignChar = 'C';
                else if ("right".equals(a)) alignChar = 'R';
                else if ("left".equals(a)) alignChar = 'L';
                else if ("justify".equals(a)) alignChar = 'D';
                if (alignChar != '\0') {
                    if (merged == null) merged = new CssRuleProps();
                    merged.align = alignChar;
                }
            }

            if (inlineStyle != null && !inlineStyle.trim().isEmpty()) {
                CssRuleProps inlineProps = parseDeclarations(inlineStyle);
                if (!isEmptyProps(inlineProps)) {
                    if (merged == null) merged = new CssRuleProps();
                    merged.mergeFrom(inlineProps);
                }
            }
            return merged != null ? merged : EMPTY_CSS_PROPS;
        }

        private CssRuleProps applyDescendantRulesLazy(CssRuleProps dst, String targetKey, List<Frame> ancestorStack) {
            List<DescendantRule> list = descendantRules.get(targetKey);
            if (list == null) return dst;
            for (int i = 0; i < list.size(); i++) {
                DescendantRule dr = list.get(i);
                if (matchesAncestorChain(dr.ancestors, ancestorStack)) {
                    if (dst == null) dst = new CssRuleProps();
                    dst.mergeFrom(dr.props);
                }
            }
            return dst;
        }

        private static boolean matchesAncestorChain(String[] ancestors, List<Frame> stack) {
            int reqIdx = ancestors.length - 1;
            for (int s = stack.size() - 1; s >= 0 && reqIdx >= 0; s--) {
                if (matchesFrameSimpleSelector(stack.get(s), ancestors[reqIdx])) {
                    reqIdx--;
                }
            }
            return reqIdx < 0;
        }

        private static boolean matchesFrameSimpleSelector(Frame frame, String sel) {
            if (frame == null || sel == null || sel.isEmpty()) return false;
            if (sel.charAt(0) == '.') {
                String cls = sel.substring(1);
                return frame.hasClass(cls);
            }
            if (sel.charAt(0) == '#') {
                String id = sel.substring(1);
                return id.equals(frame.idAttr);
            }
            int dot = sel.indexOf('.');
            if (dot > 0) {
                String tag = sel.substring(0, dot);
                String cls = sel.substring(dot + 1);
                return tag.equals(frame.tag) && frame.hasClass(cls);
            }
            int hash = sel.indexOf('#');
            if (hash > 0) {
                String tag = sel.substring(0, hash);
                String id = sel.substring(hash + 1);
                return tag.equals(frame.tag) && id.equals(frame.idAttr);
            }
            return sel.equals(frame.tag);
        }
    }

    private static final Pattern LINK_STYLE_HREF_PATTERN = Pattern.compile("(?is)<link\\b[^>]*?rel\\s*=\\s*[\"'][^\"']*stylesheet[^\"']*[\"'][^>]*?>");
    private static final Pattern HREF_ATTR_PATTERN = Pattern.compile("(?is)\\bhref\\s*=\\s*[\"']([^\"']+)[\"']");
    private static final Pattern INLINE_STYLE_BLOCK_PATTERN = Pattern.compile("(?is)<style\\b[^>]*>(.*?)</style>");

    /**
     * Загружает стили из подключенных .css файлов в EPUB и встроенных блоков &lt;style&gt;.
     */
    public static CssSheet buildCssSheet(ZipFile zip, String html, String chapterFileHref, Map<String, String> cssFileCache) {
        return buildCssSheet(zip, html, chapterFileHref, cssFileCache, null, null);
    }

    public static CssSheet buildCssSheet(ZipFile zip, String html, String chapterFileHref,
                                         Map<String, String> cssFileCache,
                                         Map<String, CssSheet> parsedCssSheetCache) {
        return buildCssSheet(zip, html, chapterFileHref, cssFileCache, parsedCssSheetCache, null);
    }

    public static CssSheet buildCssSheet(ZipFile zip, String html, String chapterFileHref,
                                         Map<String, String> cssFileCache,
                                         Map<String, CssSheet> parsedCssSheetCache,
                                         Map<String, ZipEntry> zipEntryIndex) {
        if (html == null || html.isEmpty()) return new CssSheet();
        String baseDir = "";
        if (chapterFileHref != null && chapterFileHref.contains("/")) {
            baseDir = chapterFileHref.substring(0, chapterFileHref.lastIndexOf('/') + 1);
        }

        CssSheet singleCachedSheet = null;
        CssSheet mutableSheet = null;

        if (zip != null && containsIgnoreCaseAscii(html, "<link")) {
            int headEnd = indexOfIgnoreCaseAscii(html, "</head>", 0);
            String linkScope = (headEnd > 0) ? html.substring(0, headEnd) : html;
            Matcher lm = LINK_STYLE_HREF_PATTERN.matcher(linkScope);
            while (lm.find()) {
                Matcher hm = HREF_ATTR_PATTERN.matcher(lm.group(0));
                if (hm.find()) {
                    String rawHref = hm.group(1);
                    String resolved = resolveZipPath(baseDir, rawHref);
                    if (!resolved.isEmpty()) {
                        CssSheet cachedSheet = (parsedCssSheetCache != null) ? parsedCssSheetCache.get(resolved) : null;
                        if (cachedSheet != null) {
                            if (mutableSheet != null) {
                                mutableSheet.mergeSheet(cachedSheet);
                            } else if (singleCachedSheet == null) {
                                singleCachedSheet = cachedSheet;
                            } else {
                                mutableSheet = new CssSheet();
                                mutableSheet.mergeSheet(singleCachedSheet);
                                singleCachedSheet = null;
                                mutableSheet.mergeSheet(cachedSheet);
                            }
                        } else {
                            String cssText = (cssFileCache != null) ? cssFileCache.get(resolved) : null;
                            if (cssText == null) {
                                cssText = readZipEntryText(zip, resolved, zipEntryIndex);
                                if (cssFileCache != null) {
                                    cssFileCache.put(resolved, cssText != null ? cssText : "");
                                }
                            }
                            if (cssText != null && !cssText.isEmpty()) {
                                if (parsedCssSheetCache != null) {
                                    CssSheet fileSheet = new CssSheet();
                                    fileSheet.parseCss(cssText);
                                    parsedCssSheetCache.put(resolved, fileSheet);
                                    if (mutableSheet != null) {
                                        mutableSheet.mergeSheet(fileSheet);
                                    } else if (singleCachedSheet == null) {
                                        singleCachedSheet = fileSheet;
                                    } else {
                                        mutableSheet = new CssSheet();
                                        mutableSheet.mergeSheet(singleCachedSheet);
                                        singleCachedSheet = null;
                                        mutableSheet.mergeSheet(fileSheet);
                                    }
                                } else {
                                    if (mutableSheet == null) mutableSheet = new CssSheet();
                                    mutableSheet.parseCss(cssText);
                                }
                            }
                        }
                    }
                }
            }
        }

        if (containsIgnoreCaseAscii(html, "<style")) {
            Matcher sm = INLINE_STYLE_BLOCK_PATTERN.matcher(html);
            while (sm.find()) {
                String inlineCss = sm.group(1);
                if (inlineCss == null || inlineCss.isEmpty()) continue;
                if (mutableSheet == null) {
                    mutableSheet = new CssSheet();
                    if (singleCachedSheet != null) {
                        mutableSheet.mergeSheet(singleCachedSheet);
                        singleCachedSheet = null;
                    }
                }
                if (parsedCssSheetCache != null) {
                    String key = "__inline__:" + inlineCss.length() + ":" + inlineCss.hashCode();
                    CssSheet cachedInline = parsedCssSheetCache.get(key);
                    if (cachedInline != null) {
                        mutableSheet.mergeSheet(cachedInline);
                    } else {
                        CssSheet inlineSheet = new CssSheet();
                        inlineSheet.parseCss(inlineCss);
                        parsedCssSheetCache.put(key, inlineSheet);
                        mutableSheet.mergeSheet(inlineSheet);
                    }
                } else {
                    mutableSheet.parseCss(inlineCss);
                }
            }
        }
        if (mutableSheet != null) return mutableSheet;
        if (singleCachedSheet != null) return singleCachedSheet;
        return new CssSheet();
    }

    /**
     * Конвертирует HTML-главу в размеченный текст с сохранением абзацев, отступов,
     * заголовков (h1-h6), выравнивания, цитат, разрывов страниц, начертаний и ссылок.
     */
    private static final class AnchorMarker {
        final String anchorId;
        final int curBodyOffset;

        AnchorMarker(String anchorId, int curBodyOffset) {
            this.anchorId = anchorId;
            this.curBodyOffset = curBodyOffset;
        }
    }

    private static void registerAnchorAttr(
            Map<Integer, List<AnchorMarker>> anchorMarkersByLine,
            int lineIdx,
            String rawAttr,
            int curBodyOffset) {
        if (anchorMarkersByLine == null || rawAttr == null) return;
        String clean = rawAttr.trim();
        if (clean.isEmpty()) return;
        String key = clean.toLowerCase(Locale.US);
        List<AnchorMarker> bucket = anchorMarkersByLine.get(lineIdx);
        if (bucket == null) {
            bucket = new ArrayList<>(2);
            anchorMarkersByLine.put(lineIdx, bucket);
        }
        bucket.add(new AnchorMarker(key, curBodyOffset));
    }

    private static int computeBlockHeaderLength(String blk) {
        if (blk == null || blk.isEmpty() || blk.charAt(0) != BLK_START) return 0;
        int end = blk.indexOf(BLK_END, 1);
        return (end > 0 && end <= 24) ? (end + 1) : 0;
    }

    public static String extractRichHtmlText(String html, String chapterFileHref, CssSheet cssSheet) {
        return extractRichHtmlText(html, chapterFileHref, cssSheet, null, null);
    }

    public static String extractRichHtmlText(String html, String chapterFileHref, CssSheet cssSheet,
                                             java.util.concurrent.atomic.AtomicBoolean cancelFlag) {
        return extractRichHtmlText(html, chapterFileHref, cssSheet, cancelFlag, null);
    }

    public static String extractRichHtmlText(String html, String chapterFileHref, CssSheet cssSheet,
                                             java.util.concurrent.atomic.AtomicBoolean cancelFlag,
                                             Map<String, Integer> outAnchorCharOffsets) {
        if (html == null || html.isEmpty()) return "";
        if (cancelFlag != null && cancelFlag.get()) return "";
        try {
            String baseDir = "";
            String normChapterHref = resolveZipPath("", chapterFileHref != null ? chapterFileHref : "");
            if (chapterFileHref != null && chapterFileHref.contains("/")) {
                baseDir = chapterFileHref.substring(0, chapterFileHref.lastIndexOf('/') + 1);
            }

            if (cssSheet == null) {
                cssSheet = buildCssSheet(null, html, chapterFileHref, null);
            }

            String cleanHtml = stripHtmlCommentsFast(html);
            String work = extractBodyInnerFast(cleanHtml);
            if (work == null) {
                work = cleanHtml;
                if (containsIgnoreCaseAscii(work, "<head") || containsIgnoreCaseAscii(work, "<style")
                        || containsIgnoreCaseAscii(work, "<script")) {
                    work = STRIP_HEAD_PATTERN.matcher(work).replaceAll("");
                }
            }

            // 1. Картинки <img> и <image> переводим в маркеры до удаления прочих тегов
            work = replaceImagesWithTokens(work, baseDir);

            // 2. Разделители <hr> и пустые ***-абзацы (без regex-сканирования, если тегов нет)
            if (containsIgnoreCaseAscii(work, "<hr")) {
                work = HR_TAG_PATTERN.matcher(work).replaceAll("\n___SECTION_BREAK___\n");
            }
            if (containsIgnoreCaseAscii(work, "</p>")) {
                work = replaceEmptySeparatorParagraphsFast(work);
            }

            // 3. Очищаем синтетические Bookmate-блоки <div class="toc"> от голых ссылок-заглушек (1, 2, 3...)
            work = stripBrokenTocFootnoteStubs(work);

            // 3.05 До нормализации ссылок собираем локальные #id определений сносок в конце этой же главы
            Set<String> sameChapterFootnoteIds = collectSameChapterFootnoteTargetIds(work, baseDir, normChapterHref);

            // 3.1 Короткие ссылки-сноски ([1], [*]) нормализуем к виду [1] для существующих всплывающих сносок
            work = EpubParser.normalizeInlineFootnoteLinks(work);

            if (cancelFlag != null && cancelFlag.get()) return "";

            // 4. Однопроходный разбор тегов с отслеживанием стека блоков, скрытых блоков, инлайн-стилей и якорей
            int[] hiddenFootnoteCounter = new int[]{0};
            Map<Integer, List<AnchorMarker>> anchorMarkersByLine = (outAnchorCharOffsets != null) ? new HashMap<Integer, List<AnchorMarker>>() : null;
            List<String> outputBlocks = sameChapterFootnoteIds.isEmpty()
                    ? tokenizeHtmlToRichLines(work, baseDir, normChapterHref, cssSheet, true, null, hiddenFootnoteCounter, cancelFlag, anchorMarkersByLine)
                    : tokenizeHtmlToRichLines(work, baseDir, normChapterHref, cssSheet, true, sameChapterFootnoteIds, hiddenFootnoteCounter, cancelFlag, anchorMarkersByLine);
            if (cancelFlag != null && cancelFlag.get()) return "";
            if (hiddenFootnoteCounter[0] > 0 && !outputBlocks.isEmpty()) {
                trimTrailingFootnoteSectionArtifacts(outputBlocks);
            }
            if (outputBlocks.isEmpty()) {
                if (anchorMarkersByLine != null) anchorMarkersByLine.clear();
                // Защита для отдельных глав-приложений (notes.xhtml), состоящих целиком из блока footnotes
                outputBlocks = tokenizeHtmlToRichLines(work, baseDir, normChapterHref, cssSheet, false, null, null, cancelFlag, anchorMarkersByLine);
            }

            StringBuilder out = new StringBuilder(work.length());
            boolean lastWasEmpty = false;
            boolean hasAnyContent = false;
            List<AnchorMarker> pendingAnchors = (anchorMarkersByLine != null && outAnchorCharOffsets != null)
                    ? new ArrayList<AnchorMarker>() : null;
            for (int i = 0; i < outputBlocks.size(); i++) {
                if (pendingAnchors != null) {
                    List<AnchorMarker> atIdx = anchorMarkersByLine.get(i);
                    if (atIdx != null && !atIdx.isEmpty()) {
                        pendingAnchors.addAll(atIdx);
                    }
                }
                String blk = outputBlocks.get(i);
                if (blk == null) continue;
                if (PAGE_BREAK_TOKEN.equals(blk)) {
                    if (hasAnyContent) {
                        if (out.length() > 0) out.append('\n');
                        out.append(PAGE_BREAK_TOKEN);
                        lastWasEmpty = false;
                    }
                    continue;
                }
                if (blk.isEmpty()) {
                    if (hasAnyContent && !lastWasEmpty) {
                        if (out.length() > 0) out.append('\n');
                        lastWasEmpty = true;
                    }
                    continue;
                }
                if (out.length() > 0) out.append('\n');
                int lineStart = out.length();
                out.append(blk);
                if (pendingAnchors != null && !pendingAnchors.isEmpty() && outAnchorCharOffsets != null) {
                    int hdrLen = computeBlockHeaderLength(blk);
                    for (int a = 0; a < pendingAnchors.size(); a++) {
                        AnchorMarker am = pendingAnchors.get(a);
                        int off = (am.curBodyOffset <= 0)
                                ? lineStart
                                : Math.min(lineStart + hdrLen + am.curBodyOffset, out.length());
                        if (!outAnchorCharOffsets.containsKey(am.anchorId)) {
                            outAnchorCharOffsets.put(am.anchorId, off);
                        }
                    }
                    pendingAnchors.clear();
                }
                lastWasEmpty = false;
                hasAnyContent = true;
            }
            if (pendingAnchors != null && !pendingAnchors.isEmpty() && outAnchorCharOffsets != null) {
                int tailOff = Math.max(0, out.length());
                for (int a = 0; a < pendingAnchors.size(); a++) {
                    AnchorMarker am = pendingAnchors.get(a);
                    if (!outAnchorCharOffsets.containsKey(am.anchorId)) {
                        outAnchorCharOffsets.put(am.anchorId, tailOff);
                    }
                }
            }
            return trimTrailingNewlines(out.toString());
        } catch (Throwable t) {
            Log.w(TAG, "Rich HTML formatting failed, falling back to plain cleaner", t);
            return EpubParser.cleanHtmlText(html, chapterFileHref);
        }
    }

    /**
     * Быстрый подсчёт числа видимых текстовых символов без аллокации StringBuilder.
     */
    public static int countPlainChars(String richText) {
        if (richText == null || richText.isEmpty()) return 0;
        int count = 0;
        int len = richText.length();
        int i = 0;
        while (i < len) {
            char c = richText.charAt(i);
            if (c == BLK_START) {
                int end = richText.indexOf(BLK_END, i + 1);
                if (end >= 0 && end - i <= 24) {
                    i = end + 1;
                    continue;
                }
            } else if (c == BLK_END || c == PAGE_BREAK_CHAR || (c >= '\uE010' && c <= '\uE019')) {
                i++;
                continue;
            } else if (c == LINK_START) {
                int sep = richText.indexOf(LINK_SEP, i + 1);
                int end = richText.indexOf(LINK_END, i + 1);
                if (sep > i && end > sep) {
                    for (int k = sep + 1; k < end; k++) {
                        char lc = richText.charAt(k);
                        if (lc >= '\uE010' && lc <= '\uE019') continue;
                        count++;
                    }
                    i = end + 1;
                    continue;
                }
            } else if (c == LINK_SEP || c == LINK_END) {
                i++;
                continue;
            }
            count++;
            i++;
        }
        return count;
    }

    /**
     * Полностью очищает форматирующие служебные токены, оставляя только читаемый текст книги.
     */
    public static String stripFormattingTokens(String richText) {
        if (richText == null || richText.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(richText.length());
        int len = richText.length();
        int i = 0;
        while (i < len) {
            char c = richText.charAt(i);
            if (c == BLK_START) {
                int end = richText.indexOf(BLK_END, i + 1);
                if (end >= 0 && end - i <= 24) {
                    i = end + 1;
                    continue;
                }
            } else if (c == BLK_END || c == PAGE_BREAK_CHAR || (c >= '\uE010' && c <= '\uE019')) {
                i++;
                continue;
            } else if (c == LINK_START) {
                int sep = richText.indexOf(LINK_SEP, i + 1);
                int end = richText.indexOf(LINK_END, i + 1);
                if (sep > i && end > sep) {
                    for (int k = sep + 1; k < end; k++) {
                        char lc = richText.charAt(k);
                        if (lc >= '\uE010' && lc <= '\uE019') continue;
                        sb.append(lc);
                    }
                    i = end + 1;
                    continue;
                }
            } else if (c == LINK_SEP || c == LINK_END) {
                i++;
                continue;
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    /**
     * Переводит индекс в очищенном тексте абзаца обратно в индекс внутри исходной строки с форматированием.
     */
    public static int mapCleanCharOffsetInLine(String rawLine, int targetCleanOffset) {
        if (rawLine == null || rawLine.isEmpty()) return 0;
        int len = rawLine.length();
        int targetClean = Math.max(0, targetCleanOffset);
        int i = 0;
        if (rawLine.charAt(0) == BLK_START) {
            int blkEnd = rawLine.indexOf(BLK_END, 1);
            if (blkEnd >= 0 && blkEnd <= 24) {
                i = blkEnd + 1;
            }
        }
        if (targetClean == 0) {
            while (i < len && (rawLine.charAt(i) == BLK_END || rawLine.charAt(i) == PAGE_BREAK_CHAR
                    || (rawLine.charAt(i) >= '\uE010' && rawLine.charAt(i) <= '\uE019'))) {
                i++;
            }
            return i;
        }
        int cleanSeen = 0;
        while (i < len) {
            char c = rawLine.charAt(i);
            if (c == BLK_START) {
                int end = rawLine.indexOf(BLK_END, i + 1);
                if (end >= 0 && end - i <= 24) {
                    i = end + 1;
                    continue;
                }
            } else if (c == BLK_END || c == PAGE_BREAK_CHAR || (c >= '\uE010' && c <= '\uE019')) {
                i++;
                continue;
            } else if (c == LINK_START) {
                int sep = rawLine.indexOf(LINK_SEP, i + 1);
                int end = rawLine.indexOf(LINK_END, i + 1);
                if (sep > i && end > sep) {
                    for (int k = sep + 1; k < end; k++) {
                        char lc = rawLine.charAt(k);
                        if (lc >= '\uE010' && lc <= '\uE019') continue;
                        if (cleanSeen >= targetClean) return k;
                        cleanSeen++;
                    }
                    i = end + 1;
                    continue;
                }
            }
            if (cleanSeen >= targetClean) {
                return i;
            }
            cleanSeen++;
            i++;
        }
        return len;
    }

    public static int mapCleanFractionToRawOffset(String richText, double fraction) {
        if (richText == null || richText.isEmpty()) return 0;
        double clamped = Math.max(0.0, Math.min(1.0, fraction));
        int len = richText.length();
        if (clamped <= 0.0) return 0;
        if (clamped >= 1.0) return len;
        int totalClean = stripFormattingTokens(richText).length();
        if (totalClean <= 0) return (int) Math.round(clamped * len);
        int targetClean = (int) Math.round(clamped * totalClean);
        if (targetClean <= 0) return 0;

        int cleanSeen = 0;
        int i = 0;
        while (i < len) {
            char c = richText.charAt(i);
            if (c == BLK_START) {
                int end = richText.indexOf(BLK_END, i + 1);
                if (end >= 0 && end - i <= 24) {
                    i = end + 1;
                    continue;
                }
            } else if (c == BLK_END || c == PAGE_BREAK_CHAR || (c >= '\uE010' && c <= '\uE019')) {
                i++;
                continue;
            } else if (c == LINK_START) {
                int sep = richText.indexOf(LINK_SEP, i + 1);
                int end = richText.indexOf(LINK_END, i + 1);
                if (sep > i && end > sep) {
                    int labelLen = end - (sep + 1);
                    if (cleanSeen + labelLen >= targetClean) {
                        return Math.min(len, sep + 1 + Math.max(0, targetClean - cleanSeen));
                    }
                    cleanSeen += labelLen;
                    i = end + 1;
                    continue;
                }
            } else if (c == LINK_SEP || c == LINK_END) {
                i++;
                continue;
            }
            if (cleanSeen >= targetClean) {
                return i;
            }
            cleanSeen++;
            i++;
        }
        return len;
    }

    private static String replaceImagesWithTokens(String html, String baseDir) {
        if (html == null || html.isEmpty()) {
            return html;
        }
        boolean hasImg = html.contains("<img") || html.contains("<IMG");
        boolean hasSvg = html.contains("<image") || html.contains("<IMAGE");
        if (!hasImg && !hasSvg) {
            return html;
        }
        String text = html;
        if (hasImg) {
            Matcher mImg = IMG_TAG_PATTERN.matcher(text);
            StringBuffer sbImg = new StringBuffer();
            while (mImg.find()) {
                String resolved = resolveZipPath(baseDir, mImg.group(1));
                if (!resolved.isEmpty()) {
                    mImg.appendReplacement(sbImg, "\n___IMG_MARKER___:" + Matcher.quoteReplacement(resolved) + "\n");
                } else {
                    mImg.appendReplacement(sbImg, "");
                }
            }
            mImg.appendTail(sbImg);
            text = sbImg.toString();
        }
        if (hasSvg && (text.contains("<image") || text.contains("<IMAGE"))) {
            Matcher mSvg = SVG_IMG_PATTERN.matcher(text);
            StringBuffer sbSvg = new StringBuffer();
            while (mSvg.find()) {
                String resolved = resolveZipPath(baseDir, mSvg.group(1));
                if (!resolved.isEmpty()) {
                    mSvg.appendReplacement(sbSvg, "\n___IMG_MARKER___:" + Matcher.quoteReplacement(resolved) + "\n");
                } else {
                    mSvg.appendReplacement(sbSvg, "");
                }
            }
            mSvg.appendTail(sbSvg);
            text = sbSvg.toString();
        }
        return text;
    }

    private static final class FrameStack extends ArrayList<Frame> {
        private static final long serialVersionUID = 1L;

        FrameStack(int initialCapacity) {
            super(initialCapacity);
        }

        void push(Frame frame) {
            add(frame);
        }

        Frame peek() {
            return get(size() - 1);
        }

        Frame pop() {
            return remove(size() - 1);
        }
    }

    private static String toLowerAsciiFast(String s) {
        if (s == null || s.isEmpty()) return "";
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                return s.toLowerCase(Locale.US);
            }
        }
        return s;
    }

    private static final class Frame {
        String tag;
        String idAttr = "";
        String[] classList;
        boolean isBlock;
        BlockStyle blockStyle;
        boolean boldDelta;
        boolean italicDelta;
        boolean underlineDelta;
        boolean strikeDelta;
        boolean monoDelta;
        boolean hiddenDelta;
        String linkTarget;

        void setAttrs(String id, String cls) {
            setAttrs(id, splitLowerTokens(cls));
        }

        void setAttrs(String id, String[] parsedClasses) {
            this.idAttr = (id != null && !id.trim().isEmpty()) ? toLowerAsciiFast(id.trim()) : "";
            this.classList = (parsedClasses != null && parsedClasses.length > 0) ? parsedClasses : null;
        }

        boolean hasClass(String cls) {
            if (classList == null || cls == null || cls.isEmpty()) return false;
            for (int k = 0; k < classList.length; k++) {
                if (cls.equals(classList[k])) return true;
            }
            return false;
        }
    }

    private static boolean hasHtmlHiddenAttr(String attrsStr) {
        if (attrsStr == null || attrsStr.isEmpty() || !containsIgnoreCaseAscii(attrsStr, "hidden")) return false;
        String low = attrsStr.toLowerCase(Locale.US);
        return low.equals("hidden") || low.startsWith("hidden ") || low.startsWith("hidden=")
                || low.contains(" hidden ") || low.endsWith(" hidden") || low.contains(" hidden=");
    }

    private static String[] splitLowerTokens(String raw) {
        if (raw == null || raw.isEmpty()) return EMPTY_STR_ARRAY;
        int len = raw.length();
        int i = 0;
        while (i < len && raw.charAt(i) <= ' ') i++;
        if (i >= len) return EMPTY_STR_ARRAY;
        int end = len;
        while (end > i && raw.charAt(end - 1) <= ' ') end--;
        // Быстрый путь: один токен без пробелов (95% всех class="...")
        int firstSp = -1;
        for (int k = i; k < end; k++) {
            if (raw.charAt(k) <= ' ') {
                firstSp = k;
                break;
            }
        }
        if (firstSp < 0) {
            return new String[]{toLowerAsciiFast(raw.substring(i, end))};
        }
        List<String> list = new ArrayList<String>(4);
        int tokStart = i;
        for (int k = i; k <= end; k++) {
            if (k == end || raw.charAt(k) <= ' ') {
                if (k > tokStart) {
                    list.add(toLowerAsciiFast(raw.substring(tokStart, k)));
                }
                tokStart = k + 1;
            }
        }
        return list.isEmpty() ? EMPTY_STR_ARRAY : list.toArray(new String[list.size()]);
    }

    private static boolean hasClassToken(String classAttr, String token) {
        if (classAttr == null || token == null || token.isEmpty()) return false;
        String[] parts = splitLowerTokens(classAttr);
        for (int k = 0; k < parts.length; k++) {
            if (token.equals(parts[k])) {
                return true;
            }
        }
        return false;
    }

    /**
     * Удаляет дублирующиеся номерные ссылки-заглушки (например <a class="footnote" href="#...">1</a>),
     * которые некоторые конвертеры Bookmate помещают в служебный <div class="toc"> в конце книги.
     */
    public static String stripBrokenTocFootnoteStubs(String html) {
        if (html == null || html.isEmpty()) return html;
        if (!html.contains("<a") && !html.contains("<A")) return html;
        if (!html.contains("toc") && !html.contains("TOC")) return html;

        boolean hasFootnotesBlock = html.contains("footnotes")
                || html.contains("footnote-content")
                || html.contains("endnotes");
        StringBuilder out = null;
        int len = html.length();
        int cursor = 0;
        int searchFrom = 0;

        while (searchFrom < len) {
            int lt = html.indexOf('<', searchFrom);
            if (lt < 0) break;
            if (!(html.regionMatches(true, lt, "<div", 0, 4)
                    && lt + 4 < len
                    && (Character.isWhitespace(html.charAt(lt + 4)) || html.charAt(lt + 4) == '>'))) {
                searchFrom = lt + 1;
                continue;
            }
            int gt = findTagEnd(html, lt + 1);
            if (gt < 0) break;
            String attrsStr = html.substring(lt + 4, gt);
            String cls = extractAttr(attrsStr, "class");
            if (!hasClassToken(cls, "toc")) {
                searchFrom = gt + 1;
                continue;
            }

            // Ищем закрывающий </div> соответствующей глубины вложенности
            int scan = gt + 1;
            int depth = 1;
            int blockEnd = len;
            while (scan < len && depth > 0) {
                int nextLt = html.indexOf('<', scan);
                if (nextLt < 0) {
                    scan = len;
                    break;
                }
                if (html.regionMatches(true, nextLt, "</div", 0, 5)
                        && (nextLt + 5 < len && (Character.isWhitespace(html.charAt(nextLt + 5)) || html.charAt(nextLt + 5) == '>'))) {
                    int closeGt = findTagEnd(html, nextLt + 1);
                    depth--;
                    scan = (closeGt >= 0) ? (closeGt + 1) : len;
                    if (depth == 0) {
                        blockEnd = scan;
                        break;
                    }
                } else if (html.regionMatches(true, nextLt, "<div", 0, 4)
                        && (nextLt + 4 < len && (Character.isWhitespace(html.charAt(nextLt + 4)) || html.charAt(nextLt + 4) == '>'))) {
                    int openGt = findTagEnd(html, nextLt + 1);
                    if (openGt >= 0 && html.charAt(openGt - 1) != '/') {
                        depth++;
                    }
                    scan = (openGt >= 0) ? (openGt + 1) : len;
                } else {
                    scan = nextLt + 1;
                }
            }

            String tocSlice = html.substring(gt + 1, blockEnd);
            Matcher m = TOC_ANCHOR_STUB_PATTERN.matcher(tocSlice);
            StringBuffer cleanedToc = null;
            while (m.find()) {
                String aAttrs = m.group(1);
                String aInner = m.group(2);
                String aClass = extractAttr(aAttrs, "class");
                boolean isFootnoteStub = hasClassToken(aClass, "footnote") || hasClassToken(aClass, "noteref");
                if (!isFootnoteStub && hasFootnotesBlock) {
                    String aHref = extractAttr(aAttrs, "href");
                    String bareLabel = HTML_TAG_STRIP_PATTERN.matcher(aInner != null ? aInner : "").replaceAll("").trim();
                    if (aHref != null && aHref.trim().startsWith("#") && bareLabel.matches("\\d{1,4}|\\*{1,3}")) {
                        isFootnoteStub = true;
                    }
                }
                if (isFootnoteStub) {
                    if (cleanedToc == null) cleanedToc = new StringBuffer(tocSlice.length());
                    m.appendReplacement(cleanedToc, "");
                }
            }
            if (cleanedToc != null) {
                m.appendTail(cleanedToc);
                if (out == null) out = new StringBuilder(len);
                out.append(html, cursor, gt + 1).append(cleanedToc);
                cursor = blockEnd;
            }
            searchFrom = blockEnd;
        }

        if (out == null) return html;
        out.append(html, cursor, len);
        return out.toString();
    }

    /**
     * Однопроходный индекс позиций всех id/name якорей в главе без регулярных выражений (O(N)).
     */
    public static Map<String, Integer> buildAnchorOffsetMap(String html) {
        Map<String, Integer> map = new HashMap<>();
        int len = html.length();
        int i = 0;
        while (i < len) {
            int lt = html.indexOf('<', i);
            if (lt < 0 || lt + 3 >= len) break;
            char next = html.charAt(lt + 1);
            if (next == '/' || next == '!' || next == '?') {
                int gt = html.indexOf('>', lt + 2);
                if (gt < 0) break;
                i = gt + 1;
                continue;
            }
            int gt = findTagEnd(html, lt + 1);
            if (gt < 0) break;
            int eq = html.indexOf('=', lt + 2);
            if (eq > lt + 2 && eq < gt && hasIdOrNameAttrInWindow(html, lt + 2, gt)) {
                String tagContent = html.substring(lt + 1, gt);
                int sp = firstWhitespace(tagContent);
                if (sp > 0) {
                    String attrs = tagContent.substring(sp + 1);
                    String idVal = extractAttr(attrs, "id");
                    if (idVal != null && !idVal.trim().isEmpty()) {
                        String key = idVal.trim().toLowerCase(Locale.US);
                        if (!map.containsKey(key)) map.put(key, lt);
                    }
                    String nameVal = extractAttr(attrs, "name");
                    if (nameVal != null && !nameVal.trim().isEmpty()) {
                        String key = nameVal.trim().toLowerCase(Locale.US);
                        if (!map.containsKey(key)) map.put(key, lt);
                    }
                }
            }
            i = gt + 1;
        }
        return map;
    }

    private static boolean hasIdOrNameAttrInWindow(String html, int start, int end) {
        int lim = Math.min(html.length(), end);
        for (int p = start; p < lim - 2; p++) {
            char c = html.charAt(p);
            if (c == 'i' || c == 'I') {
                char c1 = html.charAt(p + 1);
                if (c1 == 'd' || c1 == 'D') {
                    if (p == start || !Character.isLetterOrDigit(html.charAt(p - 1))) {
                        int q = p + 2;
                        while (q < lim && Character.isWhitespace(html.charAt(q))) q++;
                        if (q < lim && html.charAt(q) == '=') return true;
                    }
                }
            } else if ((c == 'n' || c == 'N') && p + 4 < lim) {
                if (html.regionMatches(true, p, "name", 0, 4)) {
                    if (p == start || !Character.isLetterOrDigit(html.charAt(p - 1))) {
                        int q = p + 4;
                        while (q < lim && Character.isWhitespace(html.charAt(q))) q++;
                        if (q < lim && html.charAt(q) == '=') return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Собирает локальные #id определений сносок в конце текущей главы, на которые ссылаются
     * короткие маркеры ([1], [*]) выше в тексте этой же главы.
     * Работает линейно за O(N) без regex-бэктрекинга (быстро на Android 4.4 Dalvik).
     * Ссылки назад (к уже пройденному тексту книги, defPos <= refPos) игнорируются, чтобы не скрыть основной текст.
     */
    static Set<String> collectSameChapterFootnoteTargetIds(String html, String baseDir, String normChapterHref) {
        if (html == null || html.isEmpty() || html.indexOf('#') < 0) {
            return Collections.emptySet();
        }
        int len = html.length();
        Set<String> targets = null;
        Map<String, Integer> anchorOffsets = null;
        int pos = 0;
        while (pos < len) {
            int lt = html.indexOf('<', pos);
            if (lt < 0 || lt + 4 >= len) break;
            char c1 = html.charAt(lt + 1);
            if ((c1 != 'a' && c1 != 'A') || !Character.isWhitespace(html.charAt(lt + 2))) {
                pos = lt + 1;
                continue;
            }
            int gt = findTagEnd(html, lt + 2);
            if (gt < 0) break;
            pos = gt + 1;

            int hashInTag = html.indexOf('#', lt + 2);
            if (hashInTag < 0 || hashInTag >= gt) {
                continue;
            }

            // Ищем закрывающий </a> не дальше 220 символов (маркеры сносок всегда короткие)
            int closeSearchEnd = Math.min(len, gt + 1 + 220);
            int closePos = -1;
            for (int k = gt + 1; k + 4 <= closeSearchEnd; k++) {
                if (html.charAt(k) == '<' && html.charAt(k + 1) == '/'
                        && (html.charAt(k + 2) == 'a' || html.charAt(k + 2) == 'A')
                        && (html.charAt(k + 3) == '>' || Character.isWhitespace(html.charAt(k + 3)))) {
                    closePos = k;
                    break;
                }
            }
            if (closePos < gt + 1) continue;

            String inner = html.substring(gt + 1, closePos);
            String cleanInner = inner.indexOf('<') >= 0
                    ? HTML_TAG_STRIP_PATTERN.matcher(inner).replaceAll("") : inner;
            cleanInner = decodeAndCleanTextChunk(cleanInner).replace('\u00A0', ' ').replace("\u200B", "").trim();
            String bare = EpubParser.normalizeFootnoteBareToken(cleanInner);
            if (bare == null) continue;

            String attrs = html.substring(lt + 2, gt);
            String href = extractAttr(attrs, "href");
            if (href == null || href.indexOf('#') < 0) continue;
            int hashIdx = href.indexOf('#');
            String filePart = href.substring(0, hashIdx).trim();
            String anchorId = href.substring(hashIdx + 1).trim();
            if (anchorId.indexOf('%') >= 0) {
                try { anchorId = URLDecoder.decode(anchorId, "UTF-8"); } catch (Exception ignored) {}
            }
            if (anchorId.isEmpty()) continue;

            if (!filePart.isEmpty()) {
                String resolvedFile = resolveZipPath(baseDir, filePart);
                if (normChapterHref == null || normChapterHref.isEmpty()
                        || !resolvedFile.equalsIgnoreCase(normChapterHref)) {
                    continue;
                }
            }

            if (anchorOffsets == null) {
                anchorOffsets = buildAnchorOffsetMap(html);
            }
            String anchorKey = anchorId.toLowerCase(Locale.US);
            Integer defPos = anchorOffsets.get(anchorKey);
            if (defPos != null && defPos > lt) {
                if (targets == null) targets = new HashSet<>();
                targets.add(anchorKey);
            }
        }
        return targets != null ? targets : Collections.<String>emptySet();
    }

    private static boolean startsWithFootnoteAnchorId(String html, int afterOpenGt, Set<String> targetIds) {
        if (html == null || targetIds == null || targetIds.isEmpty() || afterOpenGt < 0 || afterOpenGt >= html.length()) {
            return false;
        }
        int limit = Math.min(html.length(), afterOpenGt + 280);
        if (!hasIdOrNameAttrInWindow(html, afterOpenGt, limit)) {
            return false;
        }
        int pos = afterOpenGt;
        int visiblePrefixChars = 0;
        while (pos < limit) {
            char c = html.charAt(pos);
            if (Character.isWhitespace(c)) {
                pos++;
                continue;
            }
            if (c != '<') {
                // Допускаем короткий префикс вида "1. ", "[1] ", "Прим. 1: " до якоря сноски внутри <p>1. <a id="fn1"/>...</p>
                visiblePrefixChars++;
                if (visiblePrefixChars > 24) {
                    return false;
                }
                pos++;
                continue;
            }
            int gt = findTagEnd(html, pos + 1);
            if (gt < 0 || gt >= limit) return false;
            String inner = html.substring(pos + 1, gt).trim();
            if (inner.startsWith("/")) {
                String closeTag = inner.substring(1).trim().toLowerCase(Locale.US);
                if ("a".equals(closeTag) || "span".equals(closeTag) || "sup".equals(closeTag)
                        || "b".equals(closeTag) || "strong".equals(closeTag) || "em".equals(closeTag)
                        || "i".equals(closeTag) || "small".equals(closeTag)) {
                    pos = gt + 1;
                    continue;
                }
                return false;
            }
            int sp = firstWhitespace(inner);
            String tName = (sp > 0 ? inner.substring(0, sp) : inner).toLowerCase(Locale.US);
            if ("a".equals(tName) || "span".equals(tName) || "sup".equals(tName) || "b".equals(tName)
                    || "strong".equals(tName) || "em".equals(tName) || "i".equals(tName) || "small".equals(tName)) {
                String tAttrs = sp > 0 ? inner.substring(sp + 1) : "";
                String idVal = extractAttr(tAttrs, "id");
                if (idVal != null && targetIds.contains(idVal.trim().toLowerCase(Locale.US))) {
                    return true;
                }
                String nameVal = extractAttr(tAttrs, "name");
                if (nameVal != null && targetIds.contains(nameVal.trim().toLowerCase(Locale.US))) {
                    return true;
                }
                pos = gt + 1;
                continue;
            }
            return false;
        }
        return false;
    }

    private static boolean isSameChapterFootnoteBlock(
            String html,
            int tagStart,
            int tagEndGt,
            String tagName,
            String idAttr,
            Set<String> targetIds) {
        if (targetIds == null || targetIds.isEmpty()) return false;
        boolean isCandidateBlock = "p".equals(tagName) || "li".equals(tagName) || "dd".equals(tagName)
                || "div".equals(tagName) || "section".equals(tagName) || "aside".equals(tagName)
                || "article".equals(tagName) || "blockquote".equals(tagName) || isHeadingTag(tagName);
        if (!isCandidateBlock) return false;

        boolean idMatched = (idAttr != null && !idAttr.trim().isEmpty()
                && targetIds.contains(idAttr.trim().toLowerCase(Locale.US)));
        if (!idMatched && ("p".equals(tagName) || "li".equals(tagName) || "dd".equals(tagName)
                || "div".equals(tagName) || isHeadingTag(tagName))) {
            idMatched = startsWithFootnoteAnchorId(html, tagEndGt + 1, targetIds);
        }
        if (!idMatched) return false;

        // Защита: если контейнер div/section/article случайно оборачивает большую часть главы с h1/h2 — не скрываем
        if ("div".equals(tagName) || "section".equals(tagName) || "article".equals(tagName)) {
            int remaining = html.length() - tagStart;
            if (html.length() > 800 && tagStart < html.length() / 5 && remaining > (html.length() * 3) / 4) {
                return false;
            }
        }
        return true;
    }

    /**
     * Проверяет, содержит ли скрытый блок сноски только её номер/заголовок (например <h3 id="fn1">1</h3> или <p id="fn1">1</p>),
     * после которого тело сноски идёт отдельным соседним абзацем <p>Текст сноски</p>.
     */
    private static boolean isBareFootnoteHeaderBlock(String html, int afterOpenGt, String tagName) {
        if (html == null || tagName == null || afterOpenGt < 0 || afterOpenGt >= html.length()) return false;
        if (!"p".equals(tagName) && !"div".equals(tagName) && !isHeadingTag(tagName)) return false;
        String closeNeedle = "</" + tagName;
        int limit = Math.min(html.length(), afterOpenGt + 260);
        int closePos = -1;
        int cLen = closeNeedle.length();
        for (int k = afterOpenGt; k + cLen <= limit; k++) {
            if (html.regionMatches(true, k, closeNeedle, 0, cLen)) {
                closePos = k;
                break;
            }
        }
        if (closePos < afterOpenGt) return false;
        String inner = HTML_TAG_STRIP_PATTERN.matcher(html.substring(afterOpenGt, closePos)).replaceAll("").trim();
        if (inner.isEmpty()) return true;
        if (inner.endsWith(".") || inner.endsWith(")") || inner.endsWith(":")) {
            inner = inner.substring(0, inner.length() - 1).trim();
        }
        return EpubParser.normalizeFootnoteBareToken(inner) != null
                || "↑".equals(inner) || "^".equals(inner) || "←".equals(inner) || "↩".equals(inner);
    }

    private static void trimTrailingFootnoteSectionArtifacts(List<String> outputBlocks) {
        while (!outputBlocks.isEmpty()) {
            String last = outputBlocks.get(outputBlocks.size() - 1);
            if (last == null || last.isEmpty() || PAGE_BREAK_TOKEN.equals(last)) {
                outputBlocks.remove(outputBlocks.size() - 1);
                continue;
            }
            String clean = stripFormattingTokens(last).trim().toLowerCase(Locale.US);
            while (clean.endsWith(":") || clean.endsWith(".") || clean.endsWith("—") || clean.endsWith("-")) {
                clean = clean.substring(0, clean.length() - 1).trim();
            }
            if ("примечания".equals(clean) || "примечание".equals(clean)
                    || "сноски".equals(clean) || "сноска".equals(clean)
                    || "комментарии".equals(clean) || "notes".equals(clean)
                    || "footnotes".equals(clean) || "endnotes".equals(clean)) {
                outputBlocks.remove(outputBlocks.size() - 1);
                continue;
            }
            break;
        }
    }

    private static boolean isPopupFootnoteContainer(String tagName, String[] classTokens, String attrsStr, boolean hasSameChapterFootnotes) {
        if (tagName == null) return false;
        boolean isContainerTag = "div".equals(tagName) || "section".equals(tagName) || "aside".equals(tagName)
                || "ol".equals(tagName) || "ul".equals(tagName) || "p".equals(tagName)
                || "li".equals(tagName) || "dd".equals(tagName) || "dl".equals(tagName);
        if (isContainerTag) {
            if (classTokens != null && classTokens.length > 0) {
                for (int k = 0; k < classTokens.length; k++) {
                    String tok = classTokens[k];
                    if (POPUP_FOOTNOTE_CLASSES.contains(tok)) {
                        return true;
                    }
                    if (hasSameChapterFootnotes && SAME_CHAPTER_EXTRA_FOOTNOTE_CLASSES.contains(tok)) {
                        return true;
                    }
                }
            }
            if (attrsStr != null && !attrsStr.isEmpty()
                    && (containsIgnoreCaseAscii(attrsStr, "note") || containsIgnoreCaseAscii(attrsStr, "epub:type")
                    || containsIgnoreCaseAscii(attrsStr, "role="))) {
                String low = attrsStr.toLowerCase(Locale.US);
                if ("aside".equals(tagName) && (low.contains("footnote") || low.contains("endnote") || low.contains("rearnote"))) {
                    return true;
                }
                if (low.contains("epub:type") || low.contains("role=")) {
                    if (low.contains("doc-footnote") || low.contains("doc-endnote") || low.contains("doc-rearnote")
                            || low.contains("\"footnote\"") || low.contains("'footnote'")
                            || low.contains("\"endnote\"") || low.contains("'endnote'")
                            || low.contains("\"rearnote\"") || low.contains("'rearnote'")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static List<String> tokenizeHtmlToRichLines(
            String html,
            String baseDir,
            String normChapterHref,
            CssSheet cssSheet,
            boolean skipPopupFootnoteBlocks,
            Set<String> sameChapterFootnoteTargetIds,
            int[] hiddenFootnoteCounter,
            java.util.concurrent.atomic.AtomicBoolean cancelFlag,
            Map<Integer, List<AnchorMarker>> anchorMarkersByLine) {
        List<String> lines = new ArrayList<>();
        FrameStack stack = new FrameStack(16);

        BlockStyle rootStyle = new BlockStyle();
        Frame root = new Frame();
        root.tag = "body";
        root.isBlock = true;
        root.blockStyle = rootStyle;
        stack.push(root);

        StringBuilder curBody = new StringBuilder();
        BlockStyle activeLineStyle = rootStyle.copy();
        boolean activeLineStyleLocked = false;
        TagAttrs parsedAttrs = new TagAttrs();

        boolean bold = false;
        boolean italic = false;
        boolean underline = false;
        boolean strike = false;
        boolean mono = false;
        int hiddenDepth = 0;
        boolean pendingFootnoteBodyParagraph = false;
        String activeLinkTarget = null;
        StringBuilder linkTextBuffer = null;

        int len = html.length();
        int i = 0;
        int tagCounter = 0;
        while (i < len) {
            if (cancelFlag != null && ((++tagCounter & 0xFF) == 0) && cancelFlag.get()) {
                return lines;
            }
            int lt = html.indexOf('<', i);
            if (lt < 0) lt = len;

            if (lt > i && hiddenDepth <= 0) {
                String chunk = decodeAndCleanTextChunk(html.substring(i, lt));
                if (!chunk.isEmpty()) {
                    if (!chunk.trim().isEmpty()) {
                        pendingFootnoteBodyParagraph = false;
                    }
                    processTextChunk(chunk, lines, curBody, activeLineStyle, stack,
                            bold, italic, underline, strike, mono, activeLinkTarget, linkTextBuffer);
                    if (curBody.length() > 0 && !activeLineStyleLocked) {
                        activeLineStyleLocked = true;
                    }
                }
            }
            if (lt >= len) break;

            // Обработка комментариев <!-- ... --> и CDATA
            if (html.startsWith("<!--", lt)) {
                int endCom = html.indexOf("-->", lt + 4);
                i = (endCom >= 0) ? endCom + 3 : len;
                continue;
            }
            if (html.startsWith("<![CDATA[", lt)) {
                int endCdata = html.indexOf("]]>", lt + 9);
                if (endCdata >= 0) {
                    if (hiddenDepth <= 0) {
                        String chunk = html.substring(lt + 9, endCdata);
                        processTextChunk(chunk, lines, curBody, activeLineStyle, stack,
                                bold, italic, underline, strike, mono, activeLinkTarget, linkTextBuffer);
                    }
                    i = endCdata + 3;
                } else {
                    i = len;
                }
                continue;
            }

            int gt = findTagEnd(html, lt + 1);
            if (gt < 0) {
                break; // Незакрытый осколок тега на границе игнорируем
            }
            String tagRaw = html.substring(lt + 1, gt).trim();
            i = gt + 1;
            if (tagRaw.isEmpty() || tagRaw.startsWith("!") || tagRaw.startsWith("?")) continue;

            boolean isClosing = tagRaw.startsWith("/");
            boolean isSelfClosing = tagRaw.endsWith("/");
            String tagInner = isClosing ? tagRaw.substring(1).trim() : tagRaw;
            if (isSelfClosing && tagInner.endsWith("/")) {
                tagInner = tagInner.substring(0, tagInner.length() - 1).trim();
            }

            int spaceIdx = firstWhitespace(tagInner);
            String tagName = toLowerAsciiFast(spaceIdx > 0 ? tagInner.substring(0, spaceIdx) : tagInner);
            String attrsStr = (spaceIdx > 0 && !isClosing) ? tagInner.substring(spaceIdx + 1) : "";

            if ("br".equals(tagName)) {
                if (hiddenDepth <= 0) {
                    flushRichLine(lines, curBody, activeLineStyle, stack.peek().blockStyle,
                            activeLineStyleLocked, activeLinkTarget, linkTextBuffer);
                    activeLineStyle = stack.peek().blockStyle.copy();
                    activeLineStyleLocked = false;
                }
                continue;
            }

            boolean blockTag = isBlockTagName(tagName);

            if (isClosing) {
                if ("a".equals(tagName) && activeLinkTarget != null && hiddenDepth <= 0) {
                    closePendingLink(curBody, activeLinkTarget, linkTextBuffer);
                    activeLinkTarget = null;
                    linkTextBuffer = null;
                }
                if (("td".equals(tagName) || "th".equals(tagName)) && hiddenDepth <= 0) {
                    appendCellSeparatorIfNeeded(curBody, activeLinkTarget, linkTextBuffer);
                }
                // Откатываем стек до ближайшего совпадения тега
                int matchIdx = -1;
                for (int s = stack.size() - 1; s >= 1; s--) {
                    if (stack.get(s).tag.equals(tagName)) {
                        matchIdx = s;
                        break;
                    }
                }
                if (matchIdx >= 1) {
                    boolean poppedBlock = false;
                    boolean emitBreakAfter = false;
                    while (stack.size() - 1 >= matchIdx) {
                        Frame f = stack.pop();
                        if (f.linkTarget != null && activeLinkTarget != null) {
                            if (hiddenDepth <= 0) {
                                closePendingLink(curBody, activeLinkTarget, linkTextBuffer);
                            }
                            activeLinkTarget = null;
                            linkTextBuffer = null;
                        }
                        if (f.boldDelta) bold = !bold;
                        if (f.italicDelta) italic = !italic;
                        if (f.underlineDelta) underline = !underline;
                        if (f.strikeDelta) strike = !strike;
                        if (f.monoDelta) mono = !mono;
                        if (f.hiddenDelta && hiddenDepth > 0) hiddenDepth--;
                        if (f.isBlock) {
                            poppedBlock = true;
                            if (hiddenDepth <= 0 && f.blockStyle != null && f.blockStyle.pageBreakAfter) {
                                emitBreakAfter = true;
                            }
                        }
                    }
                    if (poppedBlock && hiddenDepth <= 0) {
                        flushRichLine(lines, curBody, activeLineStyle, stack.peek().blockStyle,
                                activeLineStyleLocked, activeLinkTarget, linkTextBuffer);
                        activeLineStyle = stack.peek().blockStyle.copy();
                        activeLineStyleLocked = false;
                        if (emitBreakAfter) {
                            lines.add(PAGE_BREAK_TOKEN);
                        }
                    }
                }
                continue;
            }

            // Игнорируем встроенные <style> и <script> внутри <body>, чтобы их содержимое не попадало в текст книги
            if ("style".equals(tagName) || "script".equals(tagName)) {
                if (!isSelfClosing) {
                    String closeTag = "</" + tagName;
                    int lowerEnd = -1;
                    int cLen = closeTag.length();
                    for (int k = i; k + cLen <= len; k++) {
                        if (html.regionMatches(true, k, closeTag, 0, cLen)) {
                            lowerEnd = k;
                            break;
                        }
                    }
                    if (lowerEnd >= 0) {
                        int endGt = html.indexOf('>', lowerEnd);
                        i = (endGt >= 0) ? (endGt + 1) : len;
                    } else {
                        i = len;
                    }
                }
                continue;
            }

            // Открывающий тег — однопроходный разбор атрибутов без regex
            String idAttr = null;
            String classAttr = null;
            String alignAttr = null;
            String styleAttr = null;
            String[] classTokens = EMPTY_STR_ARRAY;
            CssRuleProps css;
            boolean hasAttrs = !attrsStr.isEmpty();
            if (hasAttrs) {
                parsedAttrs.reset();
                parseTagAttributes(attrsStr, parsedAttrs);
                idAttr = parsedAttrs.id;
                classAttr = parsedAttrs.cls;
                alignAttr = parsedAttrs.align;
                styleAttr = parsedAttrs.style;
                classTokens = (classAttr != null && !classAttr.isEmpty()) ? splitLowerTokens(classAttr) : EMPTY_STR_ARRAY;
                css = cssSheet.resolveElement(tagName, idAttr, classTokens, alignAttr, styleAttr, stack);
            } else {
                parsedAttrs.reset();
                css = cssSheet.resolveTagOnly(tagName, stack);
            }
            boolean hasSameChapterFn = (sameChapterFootnoteTargetIds != null && !sameChapterFootnoteTargetIds.isEmpty());
            boolean matchedPopupContainer = hasAttrs && skipPopupFootnoteBlocks
                    && isPopupFootnoteContainer(tagName, classTokens, attrsStr, hasSameChapterFn);
            boolean matchedSameChapterBlock = skipPopupFootnoteBlocks && hasSameChapterFn
                    && isSameChapterFootnoteBlock(html, lt, gt, tagName, idAttr, sameChapterFootnoteTargetIds);
            boolean matchedStandaloneFootnoteAnchor = false;
            if (skipPopupFootnoteBlocks && hasSameChapterFn && hiddenDepth <= 0 && !matchedPopupContainer && !matchedSameChapterBlock
                    && ("a".equals(tagName) || "span".equals(tagName) || "sup".equals(tagName))
                    && curBody.length() == 0) {
                String nameAttr = parsedAttrs.name;
                boolean idInFn = idAttr != null && !idAttr.trim().isEmpty()
                        && sameChapterFootnoteTargetIds.contains(idAttr.trim().toLowerCase(Locale.US));
                boolean nameInFn = nameAttr != null && !nameAttr.trim().isEmpty()
                        && sameChapterFootnoteTargetIds.contains(nameAttr.trim().toLowerCase(Locale.US));
                if (idInFn || nameInFn) {
                    matchedStandaloneFootnoteAnchor = true;
                    pendingFootnoteBodyParagraph = true;
                }
            }
            boolean matchedPendingBody = false;
            if (skipPopupFootnoteBlocks && hiddenDepth <= 0 && pendingFootnoteBodyParagraph
                    && !matchedPopupContainer && !matchedSameChapterBlock && !matchedStandaloneFootnoteAnchor) {
                if ("p".equals(tagName) || "div".equals(tagName) || "li".equals(tagName)
                        || "dd".equals(tagName) || "blockquote".equals(tagName)) {
                    matchedPendingBody = true;
                    pendingFootnoteBodyParagraph = false;
                } else if (blockTag) {
                    pendingFootnoteBodyParagraph = false;
                }
            }
            if (matchedSameChapterBlock && hiddenDepth <= 0 && !isSelfClosing
                    && isBareFootnoteHeaderBlock(html, gt + 1, tagName)) {
                pendingFootnoteBodyParagraph = true;
            }
            boolean isHiddenFootnoteBlock = matchedPopupContainer || matchedSameChapterBlock
                    || matchedStandaloneFootnoteAnchor || matchedPendingBody;
            if (isHiddenFootnoteBlock && hiddenFootnoteCounter != null && hiddenFootnoteCounter.length > 0) {
                hiddenFootnoteCounter[0]++;
            }
            boolean shouldHideTag = Boolean.TRUE.equals(css.displayNone)
                    || hasHtmlHiddenAttr(attrsStr)
                    || isHiddenFootnoteBlock;

            if (hiddenDepth > 0 || shouldHideTag) {
                if (!isSelfClosing && !"img".equals(tagName) && !"hr".equals(tagName) && !"meta".equals(tagName) && !"link".equals(tagName)) {
                    if (hiddenDepth <= 0 && blockTag) {
                        flushRichLine(lines, curBody, activeLineStyle, stack.peek().blockStyle,
                                activeLineStyleLocked, activeLinkTarget, linkTextBuffer);
                        activeLinkTarget = null;
                        linkTextBuffer = null;
                        activeLineStyle = stack.peek().blockStyle.copy();
                        activeLineStyleLocked = false;
                    }
                    Frame hf = new Frame();
                    hf.tag = tagName;
                    hf.isBlock = blockTag;
                    hf.blockStyle = stack.peek().blockStyle;
                    hf.setAttrs(idAttr, classTokens);
                    if (shouldHideTag) {
                        hf.hiddenDelta = true;
                        hiddenDepth++;
                    }
                    stack.push(hf);
                }
                continue;
            }

            if (blockTag) {
                boolean absorbFirstListChildBlock = isInsideListBulletPrefix(tagName, stack, curBody);
                if (!absorbFirstListChildBlock) {
                    flushRichLine(lines, curBody, activeLineStyle, stack.peek().blockStyle,
                            activeLineStyleLocked, activeLinkTarget, linkTextBuffer);
                    activeLinkTarget = null;
                    linkTextBuffer = null;
                }

                BlockStyle inherited = stack.peek().blockStyle.copy();
                inherited.pageBreakBefore = false;
                inherited.pageBreakAfter = false;
                applyTagAndCssToBlockStyle(tagName, classAttr, css, inherited);

                if (inherited.pageBreakBefore) {
                    lines.add(PAGE_BREAK_TOKEN);
                }

                if (anchorMarkersByLine != null) {
                    registerAnchorAttr(anchorMarkersByLine, lines.size(), idAttr, 0);
                    registerAnchorAttr(anchorMarkersByLine, lines.size(), parsedAttrs.name, 0);
                }

                Frame f = new Frame();
                f.tag = tagName;
                f.isBlock = true;
                f.blockStyle = inherited;
                f.setAttrs(idAttr, classTokens);

                // Вычисляем инлайн-дельты от блока/CSS (с поддержкой сброса normal внутри унаследованного italic/bold)
                boolean targetBold = Boolean.TRUE.equals(css.bold) || isHeadingTag(tagName);
                boolean targetItalic = Boolean.TRUE.equals(css.italic) || "blockquote".equals(tagName);
                boolean targetUnderline = Boolean.TRUE.equals(css.underline);
                boolean targetStrike = Boolean.TRUE.equals(css.strike);
                boolean targetMono = Boolean.TRUE.equals(css.mono) || "pre".equals(tagName);

                if (Boolean.FALSE.equals(css.bold) && bold && !isHeadingTag(tagName)) { f.boldDelta = true; bold = false; }
                else if (targetBold && !bold) { f.boldDelta = true; bold = true; }
                if (Boolean.FALSE.equals(css.italic) && italic && !"blockquote".equals(tagName)) { f.italicDelta = true; italic = false; }
                else if (targetItalic && !italic) { f.italicDelta = true; italic = true; }
                if (targetUnderline && !underline) { f.underlineDelta = true; underline = true; }
                if (targetStrike && !strike) { f.strikeDelta = true; strike = true; }
                if (targetMono && !mono) { f.monoDelta = true; mono = true; }

                activeLineStyle = inherited.copy();
                activeLineStyleLocked = false;

                if (!isSelfClosing) {
                    stack.push(f);
                    if ("li".equals(tagName)) {
                        curBody.append("• ");
                        activeLineStyleLocked = true;
                    }
                }
                continue;
            }

            // Инлайн-тег
            if (anchorMarkersByLine != null) {
                registerAnchorAttr(anchorMarkersByLine, lines.size(), idAttr, curBody.length());
                registerAnchorAttr(anchorMarkersByLine, lines.size(), parsedAttrs.name, curBody.length());
            }
            if ("a".equals(tagName) && !isSelfClosing) {
                String href = parsedAttrs.href;
                String resolvedHref = resolveLinkHref(href, baseDir, normChapterHref);
                Frame f = new Frame();
                f.tag = tagName;
                f.isBlock = false;
                f.blockStyle = stack.peek().blockStyle;
                f.setAttrs(idAttr, classTokens);
                if (resolvedHref != null && !resolvedHref.isEmpty()) {
                    if (activeLinkTarget != null) {
                        closePendingLink(curBody, activeLinkTarget, linkTextBuffer);
                    }
                    activeLinkTarget = resolvedHref;
                    linkTextBuffer = new StringBuilder();
                    f.linkTarget = resolvedHref;
                }
                stack.push(f);
                continue;
            }

            if (isSelfClosing) {
                continue;
            }

            Frame f = new Frame();
            f.tag = tagName;
            f.isBlock = false;
            f.blockStyle = stack.peek().blockStyle;
            f.setAttrs(idAttr, classTokens);

            boolean addBold = ("b".equals(tagName) || "strong".equals(tagName)
                    || "th".equals(tagName) || Boolean.TRUE.equals(css.bold));
            boolean addItalic = ("i".equals(tagName) || "em".equals(tagName) || "cite".equals(tagName)
                    || "dfn".equals(tagName) || "var".equals(tagName) || Boolean.TRUE.equals(css.italic));
            boolean addUnderline = ("u".equals(tagName) || "ins".equals(tagName) || Boolean.TRUE.equals(css.underline));
            boolean addStrike = ("s".equals(tagName) || "del".equals(tagName) || "strike".equals(tagName) || Boolean.TRUE.equals(css.strike));
            boolean addMono = ("code".equals(tagName) || "tt".equals(tagName) || "kbd".equals(tagName)
                    || "samp".equals(tagName) || Boolean.TRUE.equals(css.mono));

            if (Boolean.FALSE.equals(css.bold) && bold && !"b".equals(tagName) && !"strong".equals(tagName)) { f.boldDelta = true; bold = false; }
            else if (addBold && !bold) { f.boldDelta = true; bold = true; }
            if (Boolean.FALSE.equals(css.italic) && italic && !"i".equals(tagName) && !"em".equals(tagName) && !"cite".equals(tagName)) { f.italicDelta = true; italic = false; }
            else if (addItalic && !italic) { f.italicDelta = true; italic = true; }
            if (addUnderline && !underline) { f.underlineDelta = true; underline = true; }
            if (addStrike && !strike) { f.strikeDelta = true; strike = true; }
            if (addMono && !mono) { f.monoDelta = true; mono = true; }

            stack.push(f);
        }

        if (activeLinkTarget != null) {
            closePendingLink(curBody, activeLinkTarget, linkTextBuffer);
        }
        flushRichLine(lines, curBody, activeLineStyle, stack.peek().blockStyle,
                activeLineStyleLocked, null, null);
        if (skipPopupFootnoteBlocks && hiddenFootnoteCounter != null && hiddenFootnoteCounter[0] > 0 && !lines.isEmpty()) {
            trimTrailingFootnoteSectionArtifacts(lines);
        }
        return lines;
    }

    private static void processTextChunk(
            String chunk,
            List<String> lines,
            StringBuilder curBody,
            BlockStyle activeLineStyle,
            FrameStack stack,
            boolean bold,
            boolean italic,
            boolean underline,
            boolean strike,
            boolean mono,
            String activeLinkTarget,
            StringBuilder linkTextBuffer) {
        if (chunk.contains("___IMG_MARKER___:") || chunk.contains("___SECTION_BREAK___")) {
            String[] rawParts = chunk.split("\n");
            for (int k = 0; k < rawParts.length; k++) {
                String p = rawParts[k].trim();
                if (p.isEmpty()) continue;
                if (p.startsWith("___IMG_MARKER___:")) {
                    flushRichLine(lines, curBody, activeLineStyle, stack.peek().blockStyle, true, activeLinkTarget, linkTextBuffer);
                    String imgPath = p.substring("___IMG_MARKER___:".length()).trim();
                    if (!imgPath.isEmpty()) {
                        lines.add("[IMG:" + imgPath + "]");
                    }
                } else if ("___SECTION_BREAK___".equals(p)) {
                    flushRichLine(lines, curBody, activeLineStyle, stack.peek().blockStyle, true, activeLinkTarget, linkTextBuffer);
                    lines.add("");
                } else {
                    appendStyledText(curBody, p, bold, italic, underline, strike, mono, activeLinkTarget, linkTextBuffer);
                }
            }
        } else {
            // Схлопываем внутритекстовые переводы строк в обычный пробел для нормального переноса абзаца
            String normalized = collapseSpacesPreserveSingle(chunk);
            if (!normalized.isEmpty()) {
                appendStyledText(curBody, normalized, bold, italic, underline, strike, mono, activeLinkTarget, linkTextBuffer);
            }
        }
    }

    private static String collapseSpacesPreserveSingle(String s) {
        int len = s.length();
        boolean needsNormalize = false;
        boolean prevSp = false;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c == '\t' || c == '\r' || c == '\n') {
                needsNormalize = true;
                break;
            } else if (c == ' ') {
                if (prevSp) {
                    needsNormalize = true;
                    break;
                }
                prevSp = true;
            } else {
                prevSp = false;
            }
        }
        if (!needsNormalize) return s;

        StringBuilder sb = new StringBuilder(len);
        boolean prevSpace = false;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
        }
        return sb.toString();
    }

    private static void appendStyledText(
            StringBuilder curBody,
            String text,
            boolean bold,
            boolean italic,
            boolean underline,
            boolean strike,
            boolean mono,
            String activeLinkTarget,
            StringBuilder linkTextBuffer) {
        if (text == null || text.isEmpty()) return;
        if (activeLinkTarget != null && linkTextBuffer != null) {
            if (bold) linkTextBuffer.append(BOLD_ON);
            if (italic) linkTextBuffer.append(ITALIC_ON);
            if (mono) linkTextBuffer.append(MONO_ON);
            linkTextBuffer.append(text);
            if (mono) linkTextBuffer.append(MONO_OFF);
            if (italic) linkTextBuffer.append(ITALIC_OFF);
            if (bold) linkTextBuffer.append(BOLD_OFF);
            return;
        }
        if (curBody.length() == 0) {
            // Убираем ведущие пробелы в начале абзаца
            int firstNonSpace = 0;
            while (firstNonSpace < text.length() && text.charAt(firstNonSpace) == ' ') {
                firstNonSpace++;
            }
            if (firstNonSpace >= text.length()) return;
            text = text.substring(firstNonSpace);
        }
        if (bold) curBody.append(BOLD_ON);
        if (italic) curBody.append(ITALIC_ON);
        if (underline) curBody.append(UNDERLINE_ON);
        if (strike) curBody.append(STRIKE_ON);
        if (mono) curBody.append(MONO_ON);
        curBody.append(text);
        if (mono) curBody.append(MONO_OFF);
        if (strike) curBody.append(STRIKE_OFF);
        if (underline) curBody.append(UNDERLINE_OFF);
        if (italic) curBody.append(ITALIC_OFF);
        if (bold) curBody.append(BOLD_OFF);
    }

    private static void closePendingLink(StringBuilder curBody, String target, StringBuilder linkTextBuffer) {
        if (linkTextBuffer == null || target == null) return;
        String inner = linkTextBuffer.toString().trim();
        linkTextBuffer.setLength(0);
        if (inner.isEmpty()) return;
        String safeTarget = target.replace(LINK_START, ' ').replace(LINK_SEP, ' ').replace(LINK_END, ' ').trim();
        if (safeTarget.isEmpty()) {
            curBody.append(inner);
            return;
        }
        curBody.append(LINK_START).append(safeTarget).append(LINK_SEP).append(inner).append(LINK_END);
    }

    private static boolean hasVisibleContent(String raw) {
        if (raw == null || raw.isEmpty()) return false;
        int len = raw.length();
        int i = 0;
        while (i < len) {
            char c = raw.charAt(i);
            if (c == BLK_START) {
                int end = raw.indexOf(BLK_END, i + 1);
                if (end >= 0 && end - i <= 24) {
                    i = end + 1;
                    continue;
                }
            } else if (c == BLK_END || c == PAGE_BREAK_CHAR || (c >= '\uE010' && c <= '\uE019')) {
                i++;
                continue;
            } else if (c == LINK_START) {
                int sep = raw.indexOf(LINK_SEP, i + 1);
                int end = raw.indexOf(LINK_END, i + 1);
                if (sep > i && end > sep) {
                    for (int k = sep + 1; k < end; k++) {
                        char lc = raw.charAt(k);
                        if (lc >= '\uE010' && lc <= '\uE019') continue;
                        if (lc > ' ') return true;
                    }
                    i = end + 1;
                    continue;
                }
            } else if (c == LINK_SEP || c == LINK_END) {
                i++;
                continue;
            }
            if (c > ' ') return true;
            i++;
        }
        return false;
    }

    private static void flushRichLine(
            List<String> lines,
            StringBuilder curBody,
            BlockStyle activeStyle,
            BlockStyle fallbackStyle,
            boolean styleLocked,
            String activeLinkTarget,
            StringBuilder linkTextBuffer) {
        if (activeLinkTarget != null && linkTextBuffer != null && linkTextBuffer.length() > 0) {
            closePendingLink(curBody, activeLinkTarget, linkTextBuffer);
        }
        String raw = curBody.toString().trim();
        curBody.setLength(0);
        if (raw.isEmpty()) return;

        // Проверяем, остался ли вообще видимый текст после удаления пустых токенов (без аллокации StringBuilder)
        if (!hasVisibleContent(raw)) return;

        if (raw.contains("[IMG:")) {
            String visible = stripFormattingTokens(raw).trim();
            if (visible.startsWith("[IMG:") && visible.endsWith("]")) {
                lines.add(visible);
                return;
            }
        }

        BlockStyle bs = styleLocked ? activeStyle : (fallbackStyle != null ? fallbackStyle : activeStyle);
        if (bs.align == 'D' && bs.role == 'P' && !bs.spaceTop && !bs.spaceBottom && !bs.bold && !bs.italic) {
            // Оптимизация: стандартный абзац без спецфлагов оставляем без префикса
            lines.add(raw);
        } else {
            lines.add(bs.encodeHeader() + raw);
        }
    }

    private static boolean isContainerBlockTag(String tagName) {
        return "div".equals(tagName) || "section".equals(tagName) || "article".equals(tagName)
                || "header".equals(tagName) || "footer".equals(tagName) || "aside".equals(tagName);
    }

    private static void applyTagAndCssToBlockStyle(String tagName, String classAttr, CssRuleProps css, BlockStyle style) {
        String lowerCls = classAttr != null ? classAttr.toLowerCase(Locale.US) : "";
        boolean isContainer = isContainerBlockTag(tagName);

        if (isHeadingTag(tagName)) {
            style.role = tagName.charAt(1); // '1'..'6'
            if (style.align == 'D') style.align = 'C';
            style.spaceTop = true;
            style.spaceBottom = true;
            style.bold = true;
        } else if ("center".equals(tagName)) {
            style.align = 'C';
            style.role = 'N';
        } else if ("blockquote".equals(tagName)) {
            style.role = 'Q';
            style.spaceTop = true;
            style.spaceBottom = true;
        } else if ("li".equals(tagName) || "dd".equals(tagName) || "pre".equals(tagName) || "caption".equals(tagName)) {
            style.role = 'N';
            if ("caption".equals(tagName)) {
                style.spaceTop = true;
            }
        } else if (lowerCls.contains("epigraph") || lowerCls.contains("dedication")) {
            style.role = 'E';
            style.italic = true;
            style.spaceTop = true;
            style.spaceBottom = true;
        } else if (!isContainer && (lowerCls.contains("footnote") || lowerCls.contains("endnote"))) {
            style.role = 'N';
        } else if (!isContainer && (lowerCls.contains("subtitle") || lowerCls.contains("chapter-title") || lowerCls.contains("chapter_title")
                || "title".equals(lowerCls.trim()) || lowerCls.contains(" title"))) {
            if (style.role == 'P') {
                if (style.align == 'D') style.align = 'C';
                style.spaceTop = true;
                style.spaceBottom = true;
            }
        } else if (lowerCls.equals("h1") || lowerCls.equals("h2") || lowerCls.equals("h3")
                || lowerCls.equals("h4") || lowerCls.equals("h5") || lowerCls.equals("h6")) {
            style.role = lowerCls.charAt(1);
            if (style.align == 'D') style.align = 'C';
            style.spaceTop = true;
            style.spaceBottom = true;
            style.bold = true;
        }

        if (css != null) {
            if (css.align != '\0') style.align = css.align;
            if (css.italic != null && (!isContainer || Boolean.FALSE.equals(css.italic))) {
                style.italic = css.italic;
            }
            // Не переводим обычный абзац <p> с text-indent:0 в роль 'N' (сноска), чтобы сохранялись пользовательские отступ и выравнивание по ширине
            if (Boolean.TRUE.equals(css.quote) && !isContainer && style.align != 'C') style.role = 'Q';
            if (Boolean.TRUE.equals(css.spaceTop) && !isContainer) style.spaceTop = true;
            if (Boolean.TRUE.equals(css.spaceBottom) && !isContainer) style.spaceBottom = true;
            if (Boolean.TRUE.equals(css.pageBreakBefore)) style.pageBreakBefore = true;
            if (Boolean.TRUE.equals(css.pageBreakAfter)) style.pageBreakAfter = true;
        }
    }

    private static boolean isHeadingTag(String tagName) {
        return tagName != null && tagName.length() == 2 && tagName.charAt(0) == 'h'
                && tagName.charAt(1) >= '1' && tagName.charAt(1) <= '6';
    }

    private static boolean isBlockTagName(String tagName) {
        return "p".equals(tagName) || "div".equals(tagName) || isHeadingTag(tagName)
                || "blockquote".equals(tagName) || "li".equals(tagName) || "dd".equals(tagName)
                || "dt".equals(tagName) || "pre".equals(tagName) || "section".equals(tagName)
                || "article".equals(tagName) || "header".equals(tagName) || "footer".equals(tagName)
                || "aside".equals(tagName) || "center".equals(tagName) || "tr".equals(tagName)
                || "caption".equals(tagName);
    }

    private static boolean isInsideListBulletPrefix(String openingTag, FrameStack stack, StringBuilder curBody) {
        if (!("p".equals(openingTag) || isContainerBlockTag(openingTag))) return false;
        if (stack == null || stack.isEmpty() || !"• ".equals(curBody.toString())) return false;
        for (int idx = stack.size() - 1; idx >= 1; idx--) {
            String t = stack.get(idx).tag;
            if ("li".equals(t)) return true;
            if (!("p".equals(t) || isContainerBlockTag(t))) return false;
        }
        return false;
    }

    private static void appendCellSeparatorIfNeeded(StringBuilder curBody, String activeLinkTarget, StringBuilder linkTextBuffer) {
        if (activeLinkTarget != null && linkTextBuffer != null && linkTextBuffer.length() > 0) {
            char last = linkTextBuffer.charAt(linkTextBuffer.length() - 1);
            if (last != ' ' && last != '\t' && last != '\u00A0') {
                linkTextBuffer.append("  ");
            }
            return;
        }
        if (curBody.length() > 0) {
            char last = curBody.charAt(curBody.length() - 1);
            if (last != ' ' && last != '\t' && last != '\u00A0' && last != '\n') {
                curBody.append("  ");
            }
        }
    }

    private static String stripHtmlCommentsFast(String html) {
        if (html == null || html.isEmpty()) return "";
        int first = html.indexOf("<!--");
        if (first < 0) return html;
        StringBuilder sb = new StringBuilder(html.length());
        int cursor = 0;
        int pos = first;
        while (pos >= 0) {
            sb.append(html, cursor, pos);
            int end = html.indexOf("-->", pos + 4);
            if (end < 0) {
                return sb.toString();
            }
            cursor = end + 3;
            pos = html.indexOf("<!--", cursor);
        }
        if (cursor < html.length()) {
            sb.append(html, cursor, html.length());
        }
        return sb.toString();
    }

    private static String resolveLinkHref(String rawHref, String baseDir, String normChapterHref) {
        if (rawHref == null) return null;
        String href = rawHref.trim()
                .replace("&amp;", "&")
                .replace("&#38;", "&")
                .replace("&#x26;", "&")
                .replace("&#X26;", "&");
        if (href.isEmpty() || href.startsWith("javascript:")) return null;
        String lower = href.toLowerCase(Locale.US);
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:")) {
            return href;
        }
        int hashIdx = href.indexOf('#');
        String filePart = (hashIdx >= 0) ? href.substring(0, hashIdx).trim() : href;
        String anchorPart = (hashIdx >= 0) ? href.substring(hashIdx + 1).trim() : "";
        String resolvedFile = filePart.isEmpty() ? normChapterHref : resolveZipPath(baseDir, filePart);
        if (resolvedFile.isEmpty() && anchorPart.isEmpty()) return null;
        return anchorPart.isEmpty() ? resolvedFile : (resolvedFile + "#" + anchorPart);
    }

    private static String stripAtRulesWithBraces(String css) {
        if (css == null || css.indexOf('@') < 0) return css;
        StringBuilder out = new StringBuilder(css.length());
        int len = css.length();
        int i = 0;
        char quote = '\0';
        while (i < len) {
            char c = css.charAt(i);
            if (quote != '\0') {
                out.append(c);
                if (c == '\\' && i + 1 < len) {
                    out.append(css.charAt(++i));
                } else if (c == quote) {
                    quote = '\0';
                }
                i++;
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
                out.append(c);
                i++;
                continue;
            }
            if (c == '@') {
                out.append(' ');
                int j = i + 1;
                char q2 = '\0';
                while (j < len) {
                    char ch = css.charAt(j);
                    if (q2 != '\0') {
                        if (ch == '\\' && j + 1 < len) j++;
                        else if (ch == q2) q2 = '\0';
                        j++;
                        continue;
                    }
                    if (ch == '"' || ch == '\'') {
                        q2 = ch;
                        j++;
                        continue;
                    }
                    if (ch == ';') {
                        j++;
                        break;
                    }
                    if (ch == '{') {
                        int depth = 1;
                        j++;
                        char q3 = '\0';
                        while (j < len && depth > 0) {
                            char bch = css.charAt(j);
                            if (q3 != '\0') {
                                if (bch == '\\' && j + 1 < len) j++;
                                else if (bch == q3) q3 = '\0';
                            } else if (bch == '"' || bch == '\'') {
                                q3 = bch;
                            } else if (bch == '{') {
                                depth++;
                            } else if (bch == '}') {
                                depth--;
                            }
                            j++;
                        }
                        break;
                    }
                    j++;
                }
                i = j;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static boolean containsIgnoreCaseAscii(String haystack, String needleLower) {
        return indexOfIgnoreCaseAscii(haystack, needleLower, 0) >= 0;
    }

    private static int indexOfIgnoreCaseAscii(String haystack, String needleLower, int fromIndex) {
        if (haystack == null || needleLower == null) return -1;
        int nLen = needleLower.length();
        int hLen = haystack.length();
        if (nLen == 0) return Math.max(0, Math.min(fromIndex, hLen));
        if (fromIndex < 0) fromIndex = 0;
        if (nLen > hLen - fromIndex) return -1;
        char firstLo = needleLower.charAt(0);
        char firstHi = (firstLo >= 'a' && firstLo <= 'z') ? (char) (firstLo - 32) : firstLo;
        int max = hLen - nLen;
        if (firstLo == firstHi) {
            int i = fromIndex;
            while (i <= max) {
                int idx = haystack.indexOf(firstLo, i);
                if (idx < 0 || idx > max) return -1;
                if (nLen == 1 || haystack.regionMatches(true, idx, needleLower, 0, nLen)) {
                    return idx;
                }
                i = idx + 1;
            }
            return -1;
        }
        for (int i = fromIndex; i <= max; i++) {
            char c = haystack.charAt(i);
            if (c == firstLo || c == firstHi) {
                if (haystack.regionMatches(true, i, needleLower, 0, nLen)) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int lastIndexOfIgnoreCaseAscii(String haystack, String needleLower, int minIndex) {
        if (haystack == null || needleLower == null) return -1;
        int nLen = needleLower.length();
        int hLen = haystack.length();
        if (nLen == 0) return hLen;
        int start = Math.max(0, minIndex);
        if (nLen > hLen - start) return -1;
        char firstLo = needleLower.charAt(0);
        char firstHi = (firstLo >= 'a' && firstLo <= 'z') ? (char) (firstLo - 32) : firstLo;
        int max = hLen - nLen;
        if (firstLo == firstHi) {
            int i = max;
            while (i >= start) {
                int idx = haystack.lastIndexOf(firstLo, i);
                if (idx < start) return -1;
                if (nLen == 1 || haystack.regionMatches(true, idx, needleLower, 0, nLen)) {
                    return idx;
                }
                i = idx - 1;
            }
            return -1;
        }
        for (int i = max; i >= start; i--) {
            char c = haystack.charAt(i);
            if (c == firstLo || c == firstHi) {
                if (haystack.regionMatches(true, i, needleLower, 0, nLen)) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String extractBodyInnerFast(String html) {
        int len = html.length();
        int bodyStart = indexOfIgnoreCaseAscii(html, "<body", 0);
        while (bodyStart >= 0) {
            int after = bodyStart + 5;
            if (after < len) {
                char next = html.charAt(after);
                if (next == '>' || Character.isWhitespace(next)) {
                    int openGt = findTagEnd(html, after);
                    if (openGt >= 0) {
                        int closeIdx = lastIndexOfIgnoreCaseAscii(html, "</body>", openGt + 1);
                        if (closeIdx > openGt) {
                            return html.substring(openGt + 1, closeIdx);
                        }
                    }
                    break;
                }
            }
            bodyStart = indexOfIgnoreCaseAscii(html, "<body", bodyStart + 5);
        }
        return null;
    }

    private static String replaceEmptySeparatorParagraphsFast(String html) {
        if (html == null || html.length() < 7) return html;
        int len = html.length();
        StringBuilder out = null;
        int cursor = 0;
        int search = 0;
        while (search < len) {
            int lt = html.indexOf('<', search);
            if (lt < 0 || lt + 3 >= len) break;
            char c1 = html.charAt(lt + 1);
            if (c1 != 'p' && c1 != 'P') {
                search = lt + 1;
                continue;
            }
            char c2 = html.charAt(lt + 2);
            if (c2 != '>' && !Character.isWhitespace(c2)) {
                search = lt + 1;
                continue;
            }
            int gt = findTagEnd(html, lt + 2);
            if (gt < 0 || gt + 4 > len) break;
            int close = indexOfIgnoreCaseAscii(html, "</p>", gt + 1);
            if (close < 0) break;
            int innerLen = close - (gt + 1);
            if (innerLen <= 32) {
                String inner = html.substring(gt + 1, close).trim();
                boolean isSep = inner.isEmpty()
                        || "&nbsp;".equalsIgnoreCase(inner)
                        || isBrOnlyTag(inner)
                        || isThreeAsterisks(inner);
                if (isSep) {
                    if (out == null) out = new StringBuilder(len);
                    out.append(html, cursor, lt).append("\n___SECTION_BREAK___\n");
                    cursor = close + 4;
                    search = cursor;
                    continue;
                }
            }
            search = gt + 1;
        }
        if (out == null) return html;
        out.append(html, cursor, len);
        return out.toString();
    }

    private static boolean isBrOnlyTag(String s) {
        if (s.length() < 4 || s.charAt(0) != '<' || s.charAt(s.length() - 1) != '>') return false;
        if (!s.regionMatches(true, 1, "br", 0, 2)) return false;
        for (int k = 3; k < s.length() - 1; k++) {
            char c = s.charAt(k);
            if (c != '/' && !Character.isWhitespace(c)) return false;
        }
        return true;
    }

    private static boolean isThreeAsterisks(String s) {
        int stars = 0;
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            if (c == '*') stars++;
            else if (!Character.isWhitespace(c)) return false;
        }
        return stars == 3;
    }

    static String decodeAndCleanTextChunk(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int len = raw.length();
        boolean hasAmp = false;
        boolean hasControl = false;
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c == '&') {
                hasAmp = true;
            } else if (c == '\uFFFC' || c == '\uFFFD' || c == '\uFEFF'
                    || c == '\u200B' || c == '\u200C' || c == '\u200D' || c == '\u00AD') {
                hasControl = true;
            }
        }
        if (!hasAmp && !hasControl) {
            return raw;
        }

        String text = raw;
        if (hasControl) {
            StringBuilder clean = new StringBuilder(len);
            for (int i = 0; i < len; i++) {
                char c = raw.charAt(i);
                if (c != '\uFFFC' && c != '\uFFFD' && c != '\uFEFF'
                        && c != '\u200B' && c != '\u200C' && c != '\u200D' && c != '\u00AD') {
                    clean.append(c);
                }
            }
            text = clean.toString();
        }
        if (!hasAmp) {
            return text;
        }

        text = decodeCommonNamedEntities(text);

        if (text.contains("&#")) {
            Matcher matcher = HTML_ENTITY_NUM_PATTERN.matcher(text);
            StringBuffer sb = new StringBuffer();
            while (matcher.find()) {
                String val = matcher.group(1);
                try {
                    int code = (val.startsWith("x") || val.startsWith("X"))
                            ? Integer.parseInt(val.substring(1), 16)
                            : Integer.parseInt(val);
                    if (code == 0xFFFC || code == 0xFFFD || code == 0xFEFF
                            || code == 0x200B || code == 0x200C || code == 0x200D || code == 0x00AD
                            || (code < 32 && code != 10 && code != 9)
                            || !Character.isValidCodePoint(code)) {
                        matcher.appendReplacement(sb, "");
                    } else {
                        matcher.appendReplacement(sb, Matcher.quoteReplacement(new String(Character.toChars(code))));
                    }
                } catch (Exception e) {
                    matcher.appendReplacement(sb, "");
                }
            }
            matcher.appendTail(sb);
            text = sb.toString();
        }
        if (text.indexOf("&amp;") >= 0) {
            text = text.replace("&amp;", "&");
        }
        return text;
    }

    private static final Map<String, String> NAMED_ENTITY_MAP = createNamedEntityMap();

    private static Map<String, String> createNamedEntityMap() {
        Map<String, String> m = new HashMap<>(64);
        m.put("nbsp", "\u00A0");
        m.put("shy", "");
        m.put("zwnj", "");
        m.put("zwj", "");
        m.put("lrm", "");
        m.put("rlm", "");
        m.put("thinsp", "\u2009");
        m.put("ensp", "\u2002");
        m.put("emsp", "\u2003");
        m.put("laquo", "«");
        m.put("raquo", "»");
        m.put("lsaquo", "‹");
        m.put("rsaquo", "›");
        m.put("lsquo", "‘");
        m.put("rsquo", "’");
        m.put("sbquo", "‚");
        m.put("ldquo", "“");
        m.put("rdquo", "”");
        m.put("bdquo", "„");
        m.put("mdash", "—");
        m.put("ndash", "–");
        m.put("hellip", "…");
        m.put("prime", "′");
        m.put("Prime", "″");
        m.put("copy", "©");
        m.put("reg", "®");
        m.put("trade", "™");
        m.put("sect", "§");
        m.put("deg", "°");
        m.put("bull", "•");
        m.put("middot", "·");
        m.put("minus", "−");
        m.put("times", "×");
        m.put("divide", "÷");
        m.put("plusmn", "±");
        m.put("numero", "№");
        m.put("lt", "<");
        m.put("gt", ">");
        m.put("quot", "\"");
        m.put("apos", "'");
        return m;
    }

    static String decodeCommonNamedEntities(String text) {
        if (text == null) return null;
        int len = text.length();
        int amp = text.indexOf('&');
        if (amp < 0) return text;
        StringBuilder sb = null;
        int cursor = 0;
        while (amp >= 0) {
            int maxSemi = Math.min(len, amp + 10);
            int semi = -1;
            for (int k = amp + 2; k < maxSemi; k++) {
                char c = text.charAt(k);
                if (c == ';') {
                    semi = k;
                    break;
                }
                if (c == '&' || c == ' ' || c == '\n' || c == '\t') {
                    break;
                }
            }
            if (semi > amp + 1) {
                String name = text.substring(amp + 1, semi);
                String repl = NAMED_ENTITY_MAP.get(name);
                if (repl != null) {
                    if (sb == null) {
                        sb = new StringBuilder(len);
                    }
                    sb.append(text, cursor, amp).append(repl);
                    cursor = semi + 1;
                    amp = text.indexOf('&', cursor);
                    continue;
                }
            }
            amp = text.indexOf('&', amp + 1);
        }
        if (sb == null) return text;
        sb.append(text, cursor, len);
        return sb.toString();
    }

    private static int findTagEnd(String html, int from) {
        char quote = '\0';
        int len = html.length();
        for (int i = from; i < len; i++) {
            char c = html.charAt(i);
            if (quote != '\0') {
                if (c == quote) quote = '\0';
            } else {
                if (c == '"' || c == '\'') quote = c;
                else if (c == '>') return i;
            }
        }
        return -1;
    }

    private static int firstWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return i;
        }
        return -1;
    }

    private static void parseTagAttributes(String attrsStr, TagAttrs out) {
        if (attrsStr == null || attrsStr.isEmpty() || attrsStr.indexOf('=') < 0) return;
        int len = attrsStr.length();
        int i = 0;
        while (i < len) {
            while (i < len && (attrsStr.charAt(i) <= ' ' || attrsStr.charAt(i) == '/')) i++;
            if (i >= len) break;
            int nameStart = i;
            while (i < len) {
                char c = attrsStr.charAt(i);
                if (c <= ' ' || c == '=' || c == '/' || c == '>') break;
                i++;
            }
            int nameEnd = i;
            while (i < len && attrsStr.charAt(i) <= ' ') i++;
            if (i >= len) break;
            if (attrsStr.charAt(i) != '=') {
                // Ensure forward progress even on stray characters such as '>' or empty name tokens.
                if (i == nameStart) {
                    i++;
                }
                continue;
            }
            if (nameEnd == nameStart) {
                // Stray '=' with no attribute name: skip past '=' and avoid infinite spin.
                i++;
                continue;
            }
            i++; // skip '='
            while (i < len && attrsStr.charAt(i) <= ' ') i++;
            if (i >= len) break;
            int valStart;
            int valEnd;
            char q = attrsStr.charAt(i);
            if (q == '"' || q == '\'') {
                i++;
                valStart = i;
                int closeQ = attrsStr.indexOf(q, i);
                if (closeQ >= 0) {
                    valEnd = closeQ;
                    i = closeQ + 1;
                } else {
                    valEnd = len;
                    i = len;
                }
            } else {
                valStart = i;
                while (i < len) {
                    char c = attrsStr.charAt(i);
                    if (c <= ' ' || c == '"' || c == '\'' || c == '=' || c == '<' || c == '>' || c == '`') break;
                    i++;
                }
                valEnd = i;
            }
            int nameLen = nameEnd - nameStart;
            if (nameLen == 2 && attrsStr.regionMatches(true, nameStart, "id", 0, 2)) {
                if (out.id == null) out.id = attrsStr.substring(valStart, valEnd);
            } else if (nameLen == 5 && attrsStr.regionMatches(true, nameStart, "class", 0, 5)) {
                if (out.cls == null) out.cls = attrsStr.substring(valStart, valEnd);
            } else if (nameLen == 5 && attrsStr.regionMatches(true, nameStart, "align", 0, 5)) {
                if (out.align == null) out.align = attrsStr.substring(valStart, valEnd);
            } else if (nameLen == 5 && attrsStr.regionMatches(true, nameStart, "style", 0, 5)) {
                if (out.style == null) out.style = attrsStr.substring(valStart, valEnd);
            } else if (nameLen == 4 && attrsStr.regionMatches(true, nameStart, "href", 0, 4)) {
                if (out.href == null) out.href = attrsStr.substring(valStart, valEnd);
            } else if (nameLen == 4 && attrsStr.regionMatches(true, nameStart, "name", 0, 4)) {
                if (out.name == null) out.name = attrsStr.substring(valStart, valEnd);
            }
        }
    }

    public static String extractAttr(String attrsStr, String attrName) {
        if (attrsStr == null || attrsStr.isEmpty() || attrName == null || attrName.isEmpty() || attrsStr.indexOf('=') < 0) {
            return null;
        }
        int targetLen = attrName.length();
        int len = attrsStr.length();
        int i = 0;
        while (i < len) {
            while (i < len && (attrsStr.charAt(i) <= ' ' || attrsStr.charAt(i) == '/')) i++;
            if (i >= len) break;
            int nameStart = i;
            while (i < len) {
                char c = attrsStr.charAt(i);
                if (c <= ' ' || c == '=' || c == '/' || c == '>') break;
                i++;
            }
            int nameEnd = i;
            while (i < len && attrsStr.charAt(i) <= ' ') i++;
            if (i >= len) break;
            if (attrsStr.charAt(i) != '=') {
                // Ensure forward progress even on stray characters such as '>' or empty name tokens.
                if (i == nameStart) {
                    i++;
                }
                continue;
            }
            if (nameEnd == nameStart) {
                // Stray '=' with no attribute name: skip past '=' and avoid infinite spin.
                i++;
                continue;
            }
            i++; // skip '='
            while (i < len && attrsStr.charAt(i) <= ' ') i++;
            if (i >= len) break;
            int valStart;
            int valEnd;
            char q = attrsStr.charAt(i);
            if (q == '"' || q == '\'') {
                i++;
                valStart = i;
                int closeQ = attrsStr.indexOf(q, i);
                if (closeQ >= 0) {
                    valEnd = closeQ;
                    i = closeQ + 1;
                } else {
                    valEnd = len;
                    i = len;
                }
            } else {
                valStart = i;
                while (i < len) {
                    char c = attrsStr.charAt(i);
                    if (c <= ' ' || c == '"' || c == '\'' || c == '=' || c == '<' || c == '>' || c == '`') break;
                    i++;
                }
                valEnd = i;
            }
            if ((nameEnd - nameStart) == targetLen && attrsStr.regionMatches(true, nameStart, attrName, 0, targetLen)) {
                return attrsStr.substring(valStart, valEnd);
            }
        }
        return null;
    }

    private static String trimTrailingNewlines(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == ' ')) {
            end--;
        }
        int start = 0;
        while (start < end && (s.charAt(start) == '\n' || s.charAt(start) == ' ')) {
            start++;
        }
        return s.substring(start, end);
    }

    public static String resolveZipPath(String baseDir, String relativePath) {
        if (relativePath == null) return "";
        String clean = relativePath.trim();
        if (clean.contains("#")) clean = clean.substring(0, clean.indexOf('#'));
        if (clean.contains("?")) clean = clean.substring(0, clean.indexOf('?'));
        try {
            clean = URLDecoder.decode(clean.replace("+", "%2B"), "UTF-8");
        } catch (Exception ignored) {}
        clean = clean.replace("\\", "/");
        boolean isRootRelative = clean.startsWith("/");
        while (clean.startsWith("/")) clean = clean.substring(1);

        String combined = (!isRootRelative && baseDir != null && !baseDir.isEmpty()) ? (baseDir + clean) : clean;
        String[] parts = combined.split("/");
        List<String> resolved = new ArrayList<>();
        for (String p : parts) {
            if (p == null || p.isEmpty() || ".".equals(p)) continue;
            if ("..".equals(p)) {
                if (!resolved.isEmpty()) resolved.remove(resolved.size() - 1);
            } else {
                resolved.add(p);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < resolved.size(); i++) {
            if (i > 0) sb.append("/");
            sb.append(resolved.get(i));
        }
        return sb.toString();
    }

    private static String readZipEntryText(ZipFile zip, String path) {
        return readZipEntryText(zip, path, null);
    }

    private static String readZipEntryText(ZipFile zip, String path, Map<String, ZipEntry> zipEntryIndex) {
        if (zip == null || path == null || path.isEmpty()) return null;
        try {
            ZipEntry entry = null;
            if (zipEntryIndex != null) {
                entry = zipEntryIndex.get(path);
                if (entry == null) {
                    entry = zipEntryIndex.get(path.toLowerCase(Locale.US));
                }
            }
            if (entry == null) {
                entry = zip.getEntry(path);
            }
            if (entry == null && zipEntryIndex == null) {
                Enumeration<? extends ZipEntry> all = zip.entries();
                while (all.hasMoreElements()) {
                    ZipEntry ze = all.nextElement();
                    if (ze.getName().equalsIgnoreCase(path)) {
                        entry = ze;
                        break;
                    }
                }
            }
            if (entry == null || !ArchiveSafetyGuard.isEntrySafeForSizeAndRatio(entry, ArchiveSafetyGuard.MAX_SINGLE_TEXT_ENTRY_BYTES)) {
                return null;
            }
            InputStream is = zip.getInputStream(entry);
            try {
                long sz = entry.getSize();
                int hint = (sz > 0 && sz <= 4 * 1024 * 1024) ? (int) sz : -1;
                return ArchiveSafetyGuard.readStreamToStringBounded(is, 4 * 1024 * 1024, hint);
            } finally {
                is.close();
            }
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Извлекает встроенные в EPUB шрифты (.ttf/.otf) в кэш книги и возвращает карту:
     * keys: "regular", "bold", "italic", "bold_italic" -> пути к локальным файлам.
     */
    public static Map<String, String> extractEpubFonts(ZipFile zip, File destFontsDir) {
        return extractEpubFonts(zip, destFontsDir, null);
    }

    public static Map<String, String> extractEpubFonts(
            ZipFile zip,
            File destFontsDir,
            java.util.concurrent.atomic.AtomicBoolean cancelFlag) {
        Map<String, String> result = new HashMap<>();
        if (zip == null || destFontsDir == null) return result;
        if (cancelFlag != null && cancelFlag.get()) return result;
        try {
            List<ZipEntry> fontEntries = new ArrayList<>();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                if (cancelFlag != null && cancelFlag.get()) return result;
                ZipEntry ze = entries.nextElement();
                String name = ze.getName().toLowerCase(Locale.US);
                if (!ze.isDirectory() && (name.endsWith(".ttf") || name.endsWith(".otf"))
                        && ze.getSize() <= 6L * 1024L * 1024L) {
                    fontEntries.add(ze);
                }
            }
            if (fontEntries.isEmpty()) return result;
            if (!destFontsDir.exists()) destFontsDir.mkdirs();

            // Сортируем по имени для детерминированности; пропускаем моноширинные/иконочные шрифты на роль regular
            Collections.sort(fontEntries, new Comparator<ZipEntry>() {
                @Override
                public int compare(ZipEntry a, ZipEntry b) {
                    return a.getName().compareToIgnoreCase(b.getName());
                }
            });

            int saved = 0;
            for (ZipEntry ze : fontEntries) {
                if (cancelFlag != null && cancelFlag.get()) return result;
                if (saved >= 8) break;
                String lower = ze.getName().toLowerCase(Locale.US);
                String baseName = ze.getName().contains("/")
                        ? ze.getName().substring(ze.getName().lastIndexOf('/') + 1)
                        : ze.getName();
                baseName = baseName.replaceAll("[^a-zA-Z0-9._-]", "_");
                File outFile = ArchiveSafetyGuard.resolveSafeChildFile(destFontsDir, baseName);
                if (!outFile.exists() || outFile.length() == 0) {
                    ArchiveSafetyGuard.copyEntryToFileBounded(zip, ze, destFontsDir, outFile, ArchiveSafetyGuard.MAX_FONT_ENTRY_BYTES);
                }
                if (!outFile.exists() || outFile.length() < 1024
                        || !hasValidFontMagicHeader(outFile)) {
                    try { if (outFile.exists()) outFile.delete(); } catch (Throwable ignored) {}
                    continue;
                }
                saved++;

                String slot = classifyFontSlot(lower);
                if ("regular".equals(slot) && isDecorativeOrMonoFontName(lower)) {
                    continue;
                }
                if (!result.containsKey(slot)) {
                    result.put(slot, outFile.getAbsolutePath());
                }
            }
            if (!result.containsKey("regular")) {
                // Если все шрифты имели суффиксы, берем первый валидный не-моно/не-иконочный
                for (ZipEntry ze : fontEntries) {
                    String lowerFallback = ze.getName().toLowerCase(Locale.US);
                    if (isDecorativeOrMonoFontName(lowerFallback)) continue;
                    String baseName = ze.getName().contains("/")
                            ? ze.getName().substring(ze.getName().lastIndexOf('/') + 1)
                            : ze.getName();
                    baseName = baseName.replaceAll("[^a-zA-Z0-9._-]", "_");
                    File f = new File(destFontsDir, baseName);
                    if (f.exists() && f.length() >= 1024
                            && hasValidFontMagicHeader(f)) {
                        result.put("regular", f.getAbsolutePath());
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed extracting EPUB embedded fonts", t);
        }
        return result;
    }

    private static boolean hasValidFontMagicHeader(File f) {
        if (f == null || !f.exists() || f.length() < 16) return false;
        java.io.FileInputStream fis = null;
        try {
            fis = new java.io.FileInputStream(f);
            byte[] hdr = new byte[4];
            if (fis.read(hdr) != 4) return false;
            boolean sfnt = (hdr[0] == 0x00 && hdr[1] == 0x01 && hdr[2] == 0x00 && hdr[3] == 0x00);
            boolean otf = (hdr[0] == 'O' && hdr[1] == 'T' && hdr[2] == 'T' && hdr[3] == 'O');
            boolean tru = (hdr[0] == 't' && hdr[1] == 'r' && hdr[2] == 'u' && hdr[3] == 'e');
            boolean typ1 = (hdr[0] == 't' && hdr[1] == 'y' && hdr[2] == 'p' && hdr[3] == '1');
            return sfnt || otf || tru || typ1;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (fis != null) {
                EpubParser.closeQuietly(fis);
            }
        }
    }

    private static boolean isDecorativeOrMonoFontName(String lowerName) {
        return lowerName.contains("mono") || lowerName.contains("courier") || lowerName.contains("consol")
                || lowerName.contains("code") || lowerName.contains("icon") || lowerName.contains("awesome")
                || lowerName.contains("symbol") || lowerName.contains("dingbat") || lowerName.contains("wingding");
    }

    private static String classifyFontSlot(String lowerName) {
        boolean isBold = lowerName.contains("bold") || lowerName.contains("-bd") || lowerName.contains("_bd");
        boolean isItalic = lowerName.contains("italic") || lowerName.contains("oblique")
                || lowerName.contains("-it") || lowerName.contains("_it");
        if (isBold && isItalic) return "bold_italic";
        if (isBold) return "bold";
        if (isItalic) return "italic";
        return "regular";
    }

    /**
     * Извлекает текст по внутренней EPUB-ссылке (file.xhtml#anchor или file.xhtml)
     * для отображения во всплывающем окне без перехода с текущей страницы.
     */
    public static String[] extractInternalLinkPreview(File epubFile, String internalTarget) {
        if (epubFile == null || !epubFile.exists() || internalTarget == null || internalTarget.trim().isEmpty()) {
            return null;
        }
        ZipFile zip = null;
        try {
            zip = new ZipFile(epubFile);
            ArchiveSafetyGuard.validateZipArchive(zip);
            String target = internalTarget.trim();
            int hashIdx = target.indexOf('#');
            String filePart = (hashIdx >= 0) ? target.substring(0, hashIdx).trim() : target;
            String anchorPart = (hashIdx >= 0) ? target.substring(hashIdx + 1).trim() : "";
            try {
                anchorPart = URLDecoder.decode(anchorPart, "UTF-8");
            } catch (Exception ignored) {}

            String html = !filePart.isEmpty() ? readZipEntryText(zip, filePart) : null;
            if ((html == null || html.isEmpty()) && !filePart.isEmpty()) {
                // Пробуем поиск по суффиксу пути в архиве
                Enumeration<? extends ZipEntry> all = zip.entries();
                String shortName = filePart.contains("/") ? filePart.substring(filePart.lastIndexOf('/') + 1) : filePart;
                while (all.hasMoreElements()) {
                    ZipEntry ze = all.nextElement();
                    if (ze.getName().endsWith("/" + shortName) || ze.getName().equalsIgnoreCase(shortName)) {
                        html = readZipEntryText(zip, ze.getName());
                        filePart = ze.getName();
                        break;
                    }
                }
            }
            if ((html == null || html.isEmpty()) && filePart.isEmpty() && !anchorPart.isEmpty()) {
                // Локальная ссылка вида #anchor без имени файла: ищем элемент по id в XHTML/HTML главах архива
                String q1 = "id=\"" + anchorPart + "\"";
                String q2 = "id='" + anchorPart + "'";
                Enumeration<? extends ZipEntry> all = zip.entries();
                while (all.hasMoreElements()) {
                    ZipEntry ze = all.nextElement();
                    String zn = ze.getName().toLowerCase(Locale.US);
                    if (!ze.isDirectory() && (zn.endsWith(".xhtml") || zn.endsWith(".html") || zn.endsWith(".htm"))) {
                        String cand = readZipEntryText(zip, ze.getName());
                        if (cand != null && (cand.contains(q1) || cand.contains(q2))) {
                            html = cand;
                            filePart = ze.getName();
                            break;
                        }
                    }
                }
            }
            if (html == null || html.isEmpty()) return null;

            String heading = EpubParser.extractTitle(html, "Ссылка");
            if (!anchorPart.isEmpty()) {
                String anchored = EpubParser.extractElementOrSectionById(html, anchorPart, filePart);
                if (anchored != null && !anchored.isEmpty()) {
                    return new String[]{heading, anchored};
                }
            }

            String clean = stripFormattingTokens(extractRichHtmlText(html, filePart, null));
            clean = clean.replaceAll("\\[IMG:[^\\]]+\\]", "").trim();
            if (clean.length() > 1400) {
                clean = clean.substring(0, 1397).trim() + "…";
            }
            if (clean.isEmpty()) return null;
            return new String[]{heading, clean};
        } catch (Throwable t) {
            Log.w(TAG, "Failed resolving internal EPUB link: " + internalTarget, t);
            return null;
        } finally {
            if (zip != null) {
                EpubParser.closeQuietly(zip);
            }
        }
    }
}
