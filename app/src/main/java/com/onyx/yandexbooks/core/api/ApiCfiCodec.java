package com.onyx.yandexbooks.core.api;

import com.onyx.yandexbooks.core.diag.DiagLogger;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Кодек и нормализатор EPUB CFI и ISO-меток для API Яндекс Книг / Bookmate v5.
 * Полностью изолирован от Android SDK и пригоден для прямого тестирования на JVM.
 */
@NullMarked
public final class ApiCfiCodec {

    private static final String TAG = "ApiCfiCodec";
    private static final Pattern P_CFI_SPINE_STEP = Pattern.compile("/(\\d+)(?:\\[([^\\]]+)\\])?");
    private static final Pattern P_CFI_ELEM_DIGIT = Pattern.compile("/(\\d+)");
    private static final Pattern P_CFI_BRACKETS = Pattern.compile("\\[[^\\]]*\\]");

    private ApiCfiCodec() {}

    public static class CfiPosition {
        public final int chapterIndex;
        public final int paragraphIndex;
        public final int charOffset;
        public final String opfItemId;
        public final String rawCfi;

        public CfiPosition(int chapterIndex, int paragraphIndex, @Nullable String rawCfi) {
            this(chapterIndex, paragraphIndex, 0, "", rawCfi);
        }

        public CfiPosition(
                int chapterIndex,
                int paragraphIndex,
                int charOffset,
                @Nullable String opfItemId,
                @Nullable String rawCfi) {
            this.chapterIndex = chapterIndex;
            this.paragraphIndex = paragraphIndex;
            this.charOffset = Math.max(0, charOffset);
            this.opfItemId = opfItemId != null ? opfItemId : "";
            this.rawCfi = rawCfi != null ? rawCfi : "";
        }
    }

    public static CfiPosition parseCfiPosition(@Nullable String cfi) {
        if (cfi == null || cfi.trim().isEmpty()) {
            return new CfiPosition(0, 0, 0, "", "");
        }
        String clean = cfi.trim();
        int bangPos = clean.indexOf('!');
        String spinePart = bangPos >= 0 ? clean.substring(0, bangPos) : clean;
        String elemPart = (bangPos >= 0 && bangPos + 1 < clean.length()) ? clean.substring(bangPos + 1) : "";

        int chapterIndex = 0;
        String opfItemId = "";
        Matcher mSpine = P_CFI_SPINE_STEP.matcher(spinePart);
        int lastSpineNum = -1;
        while (mSpine.find()) {
            try {
                String stepGroup = mSpine.group(1);
                if (stepGroup != null) {
                    lastSpineNum = Integer.parseInt(stepGroup);
                }
                String idGroup = mSpine.group(2);
                if (idGroup != null && !idGroup.isEmpty()) {
                    opfItemId = idGroup;
                }
            } catch (Exception e) {
                DiagLogger.w(TAG, "parseCfiPosition spine step ignored: " + e.getMessage());
            }
        }
        if (lastSpineNum > 0) {
            chapterIndex = Math.max(0, (lastSpineNum / 2) - 1);
        }

        int paragraphIndex = 0;
        int charOffset = 0;
        if (!elemPart.isEmpty()) {
            String normalizedElem = elemPart;
            if (normalizedElem.startsWith("/,")) {
                normalizedElem = normalizedElem.substring(2);
            } else if (normalizedElem.startsWith(",")) {
                normalizedElem = normalizedElem.substring(1);
            }
            int commaIdx = normalizedElem.indexOf(',');
            if (commaIdx > 0) {
                normalizedElem = normalizedElem.substring(0, commaIdx);
            }
            int colonIdx = normalizedElem.indexOf(':');
            String elemPath = (colonIdx >= 0) ? normalizedElem.substring(0, colonIdx) : normalizedElem;
            if (colonIdx >= 0) {
                String rawOffset = normalizedElem.substring(colonIdx + 1);
                StringBuilder digits = new StringBuilder(rawOffset.length());
                for (int i = 0; i < rawOffset.length(); i++) {
                    char ch = rawOffset.charAt(i);
                    if (ch >= '0' && ch <= '9') {
                        digits.append(ch);
                    } else {
                        break;
                    }
                }
                if (digits.length() > 0) {
                    try {
                        charOffset = Integer.parseInt(digits.toString());
                    } catch (NumberFormatException e) {
                        DiagLogger.w(TAG, "parseCfiPosition charOffset ignored: " + e.getMessage());
                    }
                }
            }
            Matcher mElem = P_CFI_ELEM_DIGIT.matcher(elemPath);
            List<Integer> rawSteps = new ArrayList<>();
            while (mElem.find()) {
                try {
                    String g = mElem.group(1);
                    if (g != null) {
                        rawSteps.add(Integer.parseInt(g));
                    }
                } catch (NumberFormatException e) {
                    DiagLogger.w(TAG, "parseCfiPosition elem step ignored: " + e.getMessage());
                }
            }
            int bodyStartStepIdx = 0;
            if (rawSteps.size() >= 2 && rawSteps.get(0) == 2 && rawSteps.get(1) == 4) {
                bodyStartStepIdx = 2;
            } else if (!rawSteps.isEmpty() && rawSteps.get(0) == 4) {
                bodyStartStepIdx = 1;
            }
            int targetElemNum = -1;
            List<Integer> evenAfterBody = new ArrayList<>();
            int lastRawStep = rawSteps.isEmpty() ? -1 : rawSteps.get(rawSteps.size() - 1);
            for (int si = bodyStartStepIdx; si < rawSteps.size(); si++) {
                int n = rawSteps.get(si);
                if (n % 2 == 0 || targetElemNum < 0) {
                    targetElemNum = n;
                }
                if (n % 2 == 0) {
                    evenAfterBody.add(n);
                }
            }
            if (evenAfterBody.size() >= 3 && lastRawStep >= 1 && (lastRawStep % 2 == 1)) {
                int trailingEven = evenAfterBody.get(evenAfterBody.size() - 1);
                int parentEven = evenAfterBody.get(evenAfterBody.size() - 2);
                if (trailingEven == 2 && parentEven >= 4) {
                    targetElemNum = parentEven;
                }
            }
            if (targetElemNum > 0) {
                paragraphIndex = Math.max(0, (targetElemNum / 2) - 1);
            }
        }

        return new CfiPosition(chapterIndex, paragraphIndex, charOffset, opfItemId, clean);
    }

    public static String buildCanonicalCfiWithDomPath(
            int originalOpfSpineIndex,
            @Nullable String opfItemId,
            @Nullable String domElemPath,
            int charOffset) {
        if (domElemPath != null && domElemPath.startsWith("/4/")) {
            int spineCfiIndex = Math.max(2, (Math.max(0, originalOpfSpineIndex) + 1) * 2);
            int safeChar = Math.max(0, charOffset);
            if (opfItemId != null && !opfItemId.isEmpty()) {
                return String.format(Locale.US, "epubcfi(/6/%d[%s]!%s/1:%d)",
                        spineCfiIndex, opfItemId, domElemPath, safeChar);
            }
            return String.format(Locale.US, "epubcfi(/6/%d!%s/1:%d)",
                    spineCfiIndex, domElemPath, safeChar);
        }
        return buildCanonicalCfi(originalOpfSpineIndex, opfItemId, 0, charOffset);
    }

    public static String buildCanonicalCfi(
            int originalOpfSpineIndex,
            @Nullable String opfItemId,
            int paragraphDomIndex,
            int charOffset) {
        int spineCfiIndex = Math.max(2, (Math.max(0, originalOpfSpineIndex) + 1) * 2);
        int pCfiIndex = Math.max(2, (Math.max(0, paragraphDomIndex) + 1) * 2);
        int safeChar = Math.max(0, charOffset);
        if (opfItemId != null && !opfItemId.isEmpty()) {
            return String.format(Locale.US, "epubcfi(/6/%d[%s]!/4/%d/1:%d)",
                    spineCfiIndex, opfItemId, pCfiIndex, safeChar);
        }
        return String.format(Locale.US, "epubcfi(/6/%d!/4/%d/1:%d)",
                spineCfiIndex, pCfiIndex, safeChar);
    }

    public static String buildCanonicalCfiEnd(
            int originalOpfSpineIndex,
            @Nullable String opfItemId,
            int paragraphDomIndex,
            int charOffset) {
        int safeStart = Math.max(0, charOffset);
        int safeEnd = (safeStart == 0) ? 1 : safeStart;
        return buildCanonicalCfi(originalOpfSpineIndex, opfItemId, paragraphDomIndex, safeEnd);
    }

    public static String buildCanonicalCfiEndFromStart(
            @Nullable String startCfi,
            int fallbackSpine,
            @Nullable String fallbackItemId,
            int fallbackPar,
            int fallbackOffset) {
        if (startCfi != null) {
            String trimmed = startCfi.trim();
            boolean wrapped = trimmed.startsWith("epubcfi(") && trimmed.endsWith(")");
            String inner = wrapped ? trimmed.substring(8, trimmed.length() - 1).trim() : trimmed;
            if (inner.startsWith("/")) {
                int bang = inner.indexOf('!');
                int colon = inner.lastIndexOf(':');
                if (bang > 0 && colon > bang && colon < inner.length() - 1) {
                    String tailAfterColon = inner.substring(colon + 1).trim();
                    StringBuilder numDigits = new StringBuilder();
                    for (int i = 0; i < tailAfterColon.length(); i++) {
                        char ch = tailAfterColon.charAt(i);
                        if (ch >= '0' && ch <= '9') numDigits.append(ch);
                        else break;
                    }
                    if (numDigits.length() > 0) {
                        try {
                            int baseOff = Math.max(0, Integer.parseInt(numDigits.toString()));
                            int safeEnd = (baseOff == 0) ? 1 : baseOff;
                            return "epubcfi(" + inner.substring(0, colon + 1) + safeEnd + ")";
                        } catch (NumberFormatException ignored) {
                            // Fallback to canonical end construction below.
                        }
                    }
                }
            }
        }
        return buildCanonicalCfiEnd(fallbackSpine, fallbackItemId, fallbackPar, fallbackOffset);
    }

    public static String generateCfi(int chapterIndex, int paragraphIndex) {
        int itemNum = Math.max(2, (chapterIndex + 1) * 2);
        int pNum = Math.max(2, (paragraphIndex + 1) * 2);
        return "epubcfi(/6/" + itemNum + "!/4/" + pNum + "/1:0)";
    }

    public static String generateCfiEnd(int chapterIndex, int paragraphIndex) {
        return buildCanonicalCfiEnd(chapterIndex, null, paragraphIndex, 0);
    }

    public static String normalizeOutgoingCfi(@Nullable String rawCfi, int chapterIndex, int paragraphIndex) {
        if (rawCfi == null || rawCfi.trim().isEmpty()) {
            return generateCfi(chapterIndex, paragraphIndex);
        }
        String trimmed = rawCfi.trim();
        if (trimmed.startsWith("epubcfi(")) {
            return trimmed;
        }
        if (trimmed.startsWith("/")) {
            return "epubcfi(" + trimmed + ")";
        }
        return trimmed;
    }

    /**
     * Нормализует CFI для нативного GraphQL ProgressUpdated и REST Bookmate v5:
     * живой сервер Яндекс Книг принимает чистый путь вида "/6/8!/2/4/2/1:0"
     * без обёртки "epubcfi(...)", без "[id]" и без range-суффикса.
     */
    public static String stripEpubCfiWrapper(@Nullable String cfi) {
        if (cfi == null) return "";
        String s = cfi.trim();
        if (s.startsWith("epubcfi(") && s.endsWith(")") && s.length() > 9) {
            s = s.substring(8, s.length() - 1).trim();
        }
        int bangIdx = s.indexOf('!');
        if (bangIdx > 0 && bangIdx + 1 < s.length()) {
            String prefix = s.substring(0, bangIdx + 1);
            String tail = s.substring(bangIdx + 1);
            if (tail.startsWith("/,")) {
                tail = tail.substring(2);
            } else if (tail.startsWith(",")) {
                tail = tail.substring(1);
            }
            int nextComma = tail.indexOf(',');
            if (nextComma > 0) {
                tail = tail.substring(0, nextComma);
            }
            s = prefix + tail;
        }
        if (s.indexOf('[') >= 0) {
            s = P_CFI_BRACKETS.matcher(s).replaceAll("");
        }
        int postBangIdx = s.indexOf('!');
        if (postBangIdx > 0 && postBangIdx + 3 < s.length()) {
            String tailAfterBang = s.substring(postBangIdx + 1);
            if (tailAfterBang.startsWith("/4/")) {
                s = s.substring(0, postBangIdx + 1) + "/2" + tailAfterBang;
            }
        }
        int colonIdx = s.lastIndexOf(':');
        if (colonIdx > 0) {
            String beforeColon = s.substring(0, colonIdx);
            int lastSlash = beforeColon.lastIndexOf('/');
            if (lastSlash >= 0 && lastSlash + 1 < beforeColon.length()) {
                String lastStepStr = beforeColon.substring(lastSlash + 1);
                try {
                    int lastStep = Integer.parseInt(lastStepStr);
                    if (lastStep >= 2 && (lastStep % 2 == 0)) {
                        s = beforeColon + "/1" + s.substring(colonIdx);
                    }
                } catch (NumberFormatException ignored) {
                    // Non-numeric final step is left unchanged.
                }
            }
        }
        return s;
    }

    public static String formatIsoWithTimezone(long timestamp) {
        long effectiveTs = timestamp > 0L ? timestamp : System.currentTimeMillis();
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
        TimeZone tz = TimeZone.getDefault();
        sdf.setTimeZone(tz);
        String base = sdf.format(new Date(effectiveTs));
        int offsetMillis = tz.getOffset(effectiveTs);
        int offsetHours = Math.abs(offsetMillis) / (3600 * 1000);
        int offsetMins = (Math.abs(offsetMillis) % (3600 * 1000)) / (60 * 1000);
        String sign = offsetMillis >= 0 ? "+" : "-";
        return String.format(Locale.US, "%s%s%02d:%02d", base, sign, offsetHours, offsetMins);
    }

    public static String generateSessionId() {
        return UUID.randomUUID().toString();
    }
}
