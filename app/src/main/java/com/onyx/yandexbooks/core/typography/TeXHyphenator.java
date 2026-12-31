package com.onyx.yandexbooks.core.typography;

import android.content.Context;

import com.onyx.yandexbooks.core.diag.DiagLogger;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Реализация алгоритма переноса слов Франклина-Ляна (TeX Hyphenation).
 * Поддерживает полные открытые словарные таблицы паттернов RU (LPPL, hyph-ru)
 * и EN (hyph-en-us) с ленивой загрузкой из assets/hyphen/*.pat.gz и компактным
 * LRU-кэшем, плюс резервную слоговую эвристику.
 */
public class TeXHyphenator {

    private static final String TAG = "TeXHyphenator";
    private static final String VOWELS_RU = "аеёиоуыэюя";
    private static final String VOWELS_EN = "aeiouy";
    private static final String CONSONANTS_RU = "бвгджзйклмнпрстфхцчшщ";
    private static final String SIGNS_RU = "ьъ";

    private static TeXHyphenator instance;

    private static class HyphenLruCache<K, V> extends java.util.LinkedHashMap<K, V> {
        private static final long serialVersionUID = 1L;
        private final int maxEntries;

        HyphenLruCache(int initialCapacity, float loadFactor, int maxEntries) {
            super(initialCapacity, loadFactor, true);
            this.maxEntries = maxEntries;
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
            return size() > maxEntries;
        }
    }

    private final Map<String, List<Integer>> hyphenCache = new HyphenLruCache<String, List<Integer>>(512, 0.75f, 2048);

    private volatile Context appContext;
    private volatile Map<String, byte[]> ruPatterns;
    private volatile int ruMaxPatternLen = 0;
    private volatile boolean ruLoadAttempted = false;

    private volatile Map<String, byte[]> enPatterns;
    private volatile int enMaxPatternLen = 0;
    private volatile boolean enLoadAttempted = false;

    public static synchronized TeXHyphenator getInstance() {
        if (instance == null) {
            instance = new TeXHyphenator();
        }
        return instance;
    }

    private TeXHyphenator() {}

    public void init(Context context) {
        if (context != null) {
            this.appContext = context.getApplicationContext();
        }
    }

    public boolean isRussianTableLoaded() {
        return ruPatterns != null && !ruPatterns.isEmpty();
    }

    public boolean isEnglishTableLoaded() {
        return enPatterns != null && !enPatterns.isEmpty();
    }

    /**
     * Загрузка таблиц паттернов напрямую из потоков (для JUnit-тестов и инициализации без Context).
     */
    public synchronized void loadPatternsFromStreams(InputStream ruStream, InputStream enStream) {
        if (ruStream != null) {
            int[] maxLen = new int[]{0};
            Map<String, byte[]> loaded = parsePatternStream(ruStream, maxLen);
            if (!loaded.isEmpty()) {
                this.ruPatterns = loaded;
                this.ruMaxPatternLen = maxLen[0];
                this.ruLoadAttempted = true;
            }
        }
        if (enStream != null) {
            int[] maxLen = new int[]{0};
            Map<String, byte[]> loaded = parsePatternStream(enStream, maxLen);
            if (!loaded.isEmpty()) {
                this.enPatterns = loaded;
                this.enMaxPatternLen = maxLen[0];
                this.enLoadAttempted = true;
            }
        }
        clearCache();
    }

    private void ensureTableLoaded(boolean russian) {
        if (russian) {
            if (ruLoadAttempted) return;
            synchronized (this) {
                if (ruLoadAttempted) return;
                ruLoadAttempted = true;
                Context ctx = appContext;
                if (ctx == null) return;
                InputStream raw = null;
                GZIPInputStream gz = null;
                try {
                    raw = ctx.getAssets().open("hyphen/hyph_ru.pat.gz");
                    gz = new GZIPInputStream(raw);
                    int[] maxLen = new int[]{0};
                    Map<String, byte[]> map = parsePatternStream(gz, maxLen);
                    if (!map.isEmpty()) {
                        ruPatterns = map;
                        ruMaxPatternLen = maxLen[0];
                    }
                } catch (Throwable t) {
                    DiagLogger.w(TAG, "RU hyphen asset load failed: " + t.getMessage());
                } finally {
                    closeQuiet(gz);
                    closeQuiet(raw);
                }
            }
        } else {
            if (enLoadAttempted) return;
            synchronized (this) {
                if (enLoadAttempted) return;
                enLoadAttempted = true;
                Context ctx = appContext;
                if (ctx == null) return;
                InputStream raw = null;
                GZIPInputStream gz = null;
                try {
                    raw = ctx.getAssets().open("hyphen/hyph_en.pat.gz");
                    gz = new GZIPInputStream(raw);
                    int[] maxLen = new int[]{0};
                    Map<String, byte[]> map = parsePatternStream(gz, maxLen);
                    if (!map.isEmpty()) {
                        enPatterns = map;
                        enMaxPatternLen = maxLen[0];
                    }
                } catch (Throwable t) {
                    DiagLogger.w(TAG, "EN hyphen asset load failed: " + t.getMessage());
                } finally {
                    closeQuiet(gz);
                    closeQuiet(raw);
                }
            }
        }
    }

    private static Map<String, byte[]> parsePatternStream(InputStream in, int[] outMaxKeyLen) {
        Map<String, byte[]> map = new HashMap<>(4096);
        int maxLen = 0;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(in, "UTF-8"), 16384);
            String line;
            StringBuilder keyBuf = new StringBuilder(16);
            byte[] tmpLevels = new byte[32];
            while ((line = br.readLine()) != null) {
                String pat = line.trim();
                if (pat.isEmpty() || pat.startsWith("%")) continue;
                keyBuf.setLength(0);
                int kLen = 0;
                int lastDigit = 0;
                boolean hasDigit = false;
                for (int i = 0; i < pat.length(); i++) {
                    char ch = pat.charAt(i);
                    if (ch >= '0' && ch <= '9') {
                        lastDigit = ch - '0';
                        hasDigit = true;
                    } else {
                        if (kLen < tmpLevels.length) {
                            tmpLevels[kLen] = (byte) (hasDigit ? lastDigit : 0);
                        }
                        keyBuf.append(ch);
                        kLen++;
                        lastDigit = 0;
                        hasDigit = false;
                    }
                }
                if (kLen == 0) continue;
                byte[] levels = new byte[kLen + 1];
                int copyLen = Math.min(kLen, tmpLevels.length);
                System.arraycopy(tmpLevels, 0, levels, 0, copyLen);
                levels[kLen] = (byte) (hasDigit ? lastDigit : 0);
                map.put(keyBuf.toString(), levels);
                if (kLen > maxLen) maxLen = kLen;
            }
        } catch (Throwable t) {
            DiagLogger.w(TAG, "parsePatternStream failed: " + t.getMessage());
        } finally {
            closeQuiet(br);
        }
        outMaxKeyLen[0] = maxLen;
        return map;
    }

    private static void closeQuiet(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Throwable ignored) {
            // close silently
        }
    }

    public void clearCache() {
        synchronized (hyphenCache) {
            hyphenCache.clear();
        }
    }

    /**
     * Возвращает список индексов в слове, где допустим перенос.
     * Например, для "приложение" -> [3, 5, 7] ("при-ло-же-ние").
     * Строго соблюдает правила орфографии: минимум 2 буквы до и 2 после переноса,
     * наличие гласной в каждой части слова и защита ь/ъ/й.
     */
    public List<Integer> getHyphenationPoints(String word) {
        if (word == null || word.length() < 4) {
            return new ArrayList<>();
        }

        int len = word.length();
        int letterStart = 0;
        while (letterStart < len && !Character.isLetter(word.charAt(letterStart))) {
            letterStart++;
        }
        int letterEnd = len;
        while (letterEnd > letterStart && !Character.isLetter(word.charAt(letterEnd - 1))) {
            letterEnd--;
        }
        int coreLen = letterEnd - letterStart;
        if (coreLen < 4) {
            return new ArrayList<>();
        }

        String lowerCore = word.substring(letterStart, letterEnd).toLowerCase();
        List<Integer> corePoints;
        synchronized (hyphenCache) {
            corePoints = hyphenCache.get(lowerCore);
        }

        if (corePoints == null) {
            corePoints = computeHyphenationPoints(lowerCore);
            synchronized (hyphenCache) {
                hyphenCache.put(lowerCore, corePoints);
            }
        }

        if (letterStart == 0) {
            return new ArrayList<>(corePoints);
        }
        List<Integer> shifted = new ArrayList<>(corePoints.size());
        for (int idx : corePoints) {
            shifted.add(letterStart + idx);
        }
        return shifted;
    }

    private List<Integer> computeHyphenationPoints(String lowerCore) {
        List<Integer> out = new ArrayList<>();
        int coreLen = lowerCore.length();
        // Обрабатываем каждый непрерывный буквенный сегмент отдельно (дефисы, тире и \u00A0 разделяют сегменты)
        int pos = 0;
        while (pos < coreLen) {
            while (pos < coreLen && !Character.isLetter(lowerCore.charAt(pos))) {
                if (lowerCore.charAt(pos) == '-') {
                    int prevStart = pos;
                    while (prevStart > 0 && Character.isLetter(lowerCore.charAt(prevStart - 1))) {
                        prevStart--;
                    }
                    int nextEnd = pos + 1;
                    while (nextEnd < coreLen && Character.isLetter(lowerCore.charAt(nextEnd))) {
                        nextEnd++;
                    }
                    if ((pos - prevStart) >= 2 && (nextEnd - (pos + 1)) >= 2
                            && hasAnyVowel(lowerCore, prevStart, pos)
                            && hasAnyVowel(lowerCore, pos + 1, nextEnd)) {
                        out.add(pos + 1);
                    }
                }
                pos++;
            }
            int segStart = pos;
            while (pos < coreLen && Character.isLetter(lowerCore.charAt(pos))) {
                pos++;
            }
            int segEnd = pos;
            int segLen = segEnd - segStart;
            if (segLen < 4) continue;

            String seg = lowerCore.substring(segStart, segEnd);
            boolean isRu = looksCyrillic(seg);
            boolean isEn = !isRu && looksLatin(seg);

            List<Integer> segPts = null;
            if (isRu) {
                ensureTableLoaded(true);
                if (ruPatterns != null && !ruPatterns.isEmpty()) {
                    segPts = applyLiangPatterns(seg, ruPatterns, ruMaxPatternLen, 2, 2, true);
                }
            } else if (isEn) {
                ensureTableLoaded(false);
                if (enPatterns != null && !enPatterns.isEmpty()) {
                    segPts = applyLiangPatterns(seg, enPatterns, enMaxPatternLen, 2, 3, false);
                }
            }

            if (segPts == null && isRu) {
                segPts = fallbackRussianSyllablePoints(seg);
            }
            if (segPts != null) {
                for (int i = 0; i < segPts.size(); i++) {
                    out.add(segStart + segPts.get(i));
                }
            }
        }
        return out;
    }

    private List<Integer> applyLiangPatterns(
            String word,
            Map<String, byte[]> patterns,
            int maxPatLen,
            int leftMin,
            int rightMin,
            boolean russianRules) {
        int n = word.length();
        String padded = "." + word + ".";
        int pLen = padded.length();
        byte[] points = new byte[pLen + 1];

        for (int i = 0; i < pLen; i++) {
            int maxEnd = Math.min(pLen, i + maxPatLen);
            for (int j = i + 1; j <= maxEnd; j++) {
                byte[] levels = patterns.get(padded.substring(i, j));
                if (levels != null) {
                    for (int k = 0; k < levels.length && (i + k) < points.length; k++) {
                        if (levels[k] > points[i + k]) {
                            points[i + k] = levels[k];
                        }
                    }
                }
            }
        }

        List<Integer> res = new ArrayList<>();
        for (int idx = leftMin; idx <= n - rightMin; idx++) {
            // Индекс idx в word соответствует границе idx + 1 в padded ("." + word + ".")
            if ((points[idx + 1] & 1) == 1) {
                if (russianRules) {
                    char nextCh = word.charAt(idx);
                    if (SIGNS_RU.indexOf(nextCh) >= 0 || nextCh == 'й') {
                        continue;
                    }
                }
                if (!hasAnyVowel(word, 0, idx) || !hasAnyVowel(word, idx, n)) {
                    continue;
                }
                res.add(idx);
            }
        }
        return res;
    }

    private List<Integer> fallbackRussianSyllablePoints(String seg) {
        List<Integer> corePoints = new ArrayList<>();
        int segLen = seg.length();
        for (int i = 2; i <= segLen - 2; i++) {
            char c1 = seg.charAt(i - 1);
            char c2 = seg.charAt(i);
            if (SIGNS_RU.indexOf(c2) >= 0 || c2 == 'й') {
                continue;
            }
            boolean validBySyllable = false;
            char c3 = (i + 1 < segLen) ? seg.charAt(i + 1) : '\0';
            if (isVowelRu(c1) && isConsonantRu(c2) && c3 != '\0' && isVowelRu(c3)) {
                validBySyllable = true;
            } else if (isConsonantRu(c1) && isConsonantRu(c2) && c3 != '\0' && isVowelRu(c3)
                    && i >= 2 && isVowelRu(seg.charAt(i - 2))) {
                if (c1 != 'й') {
                    validBySyllable = true;
                }
            } else if ((SIGNS_RU.indexOf(c1) >= 0 || c1 == 'й') && isConsonantRu(c2)) {
                validBySyllable = true;
            }
            if (!validBySyllable) continue;
            if (!hasAnyVowel(seg, 0, i) || !hasAnyVowel(seg, i, segLen)) continue;
            corePoints.add(i);
        }
        return corePoints;
    }

    private static boolean looksCyrillic(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '\u0400' && c <= '\u04FF') return true;
        }
        return false;
    }

    private static boolean looksLatin(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) return false;
        }
        return true;
    }

    private boolean hasAnyVowel(String s, int start, int end) {
        for (int k = start; k < end; k++) {
            char c = s.charAt(k);
            if (VOWELS_RU.indexOf(c) >= 0 || VOWELS_EN.indexOf(c) >= 0) return true;
        }
        return false;
    }

    private boolean isVowelRu(char c) {
        return VOWELS_RU.indexOf(c) >= 0;
    }

    private boolean isConsonantRu(char c) {
        return CONSONANTS_RU.indexOf(c) >= 0;
    }

    /**
     * Разделяет длинное слово под допустимую оставшуюся ширину.
     * Возвращает массив из 2 элементов: [первая_часть_с_дефисом, остаток] или null, если перенос невозможен.
     */
    public String[] splitWordForWidth(String word, float availableWidth, TextWidthMeasurer measurer) {
        List<Integer> points = getHyphenationPoints(word);
        if (points.isEmpty()) {
            return null;
        }

        for (int i = points.size() - 1; i >= 0; i--) {
            int splitIdx = points.get(i);
            String rawPrefix = word.substring(0, splitIdx);
            String firstPart = rawPrefix.endsWith("-") ? rawPrefix : (rawPrefix + "-");
            float partWidth = measurer.measureWidth(firstPart);

            if (partWidth <= availableWidth) {
                String secondPart = word.substring(splitIdx);
                return new String[]{firstPart, secondPart};
            }
        }

        return null;
    }

    public interface TextWidthMeasurer {
        float measureWidth(String text);
    }
}
