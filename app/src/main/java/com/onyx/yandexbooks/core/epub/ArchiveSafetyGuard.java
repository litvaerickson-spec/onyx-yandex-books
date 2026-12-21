package com.onyx.yandexbooks.core.epub;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Центральный барьер безопасности для EPUB/FB2/ZIP/XML:
 * защита от Zip-Slip (path traversal), ZIP-бомб (число записей, размер и коэффициент сжатия),
 * DoS при чтении потоков и XXE/Billion-Laughs в XML.
 */
public final class ArchiveSafetyGuard {

    public static final int MAX_ZIP_ENTRIES = 8192;
    public static final int MAX_SINGLE_TEXT_ENTRY_BYTES = 16 * 1024 * 1024;
    public static final int MAX_FB2_STREAM_BYTES = 24 * 1024 * 1024;
    public static final long MAX_FONT_ENTRY_BYTES = 6L * 1024L * 1024L;
    public static final long MAX_IMAGE_ENTRY_BYTES = 20L * 1024L * 1024L;
    public static final long MAX_COMPRESSION_RATIO = 120L;
    private static final java.nio.charset.Charset UTF_8 = java.nio.charset.Charset.forName("UTF-8");
    private static final java.nio.charset.Charset ISO_8859_1 = java.nio.charset.Charset.forName("ISO-8859-1");

    private static final Pattern UNSAFE_DOCTYPE_BLOCK =
            Pattern.compile("(?is)<!DOCTYPE\\b[^\\[>]*\\[.*?\\]\\s*>");
    private static final Pattern UNSAFE_DOCTYPE_SIMPLE =
            Pattern.compile("(?is)<!DOCTYPE\\b[^>]*>");
    private static final Pattern UNSAFE_ENTITY_DECL =
            Pattern.compile("(?is)<!ENTITY\\b[^>]*>");
    private static final Pattern EXTRACT_ENTITY_NAME =
            Pattern.compile("(?i)<!ENTITY\\s+%?\\s*([A-Za-z_:][A-Za-z0-9._:-]*)\\b");
    private static final Pattern HTML_XML_CHARSET_PATTERN =
            Pattern.compile("(?i)(?:encoding|charset)\\s*=\\s*[\"']?([A-Za-z0-9._:-]+)");
    private static final Set<String> STANDARD_ENTITIES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "amp", "lt", "gt", "quot", "apos", "nbsp", "shy",
            "mdash", "ndash", "hellip", "laquo", "raquo", "ldquo", "rdquo", "lsquo", "rsquo",
            "bdquo", "sbquo", "copy", "reg", "trade", "deg", "times", "divide", "plusmn",
            "sect", "para", "bull", "middot", "ensp", "emsp", "thinsp", "euro", "mdash"
    )));

    private ArchiveSafetyGuard() {}

    public static boolean isSafeEntryName(String entryName) {
        if (entryName == null || entryName.isEmpty() || entryName.length() > 1024) {
            return false;
        }
        int len = entryName.length();
        char first = entryName.charAt(0);
        if (first == '/' || first == '\\') {
            return false;
        }
        if (len >= 2 && Character.isLetter(first) && entryName.charAt(1) == ':') {
            return false;
        }
        int segStart = 0;
        for (int i = 0; i <= len; i++) {
            char c = (i < len) ? entryName.charAt(i) : '/';
            if (c == '\0') {
                return false;
            }
            if (c == '/' || c == '\\') {
                int segLen = i - segStart;
                if (segLen == 2 && entryName.charAt(segStart) == '.' && entryName.charAt(segStart + 1) == '.') {
                    return false;
                }
                segStart = i + 1;
            }
        }
        return true;
    }

    public static File resolveSafeChildFile(File baseDir, String entryName) throws IOException {
        if (baseDir == null || !isSafeEntryName(entryName)) {
            throw new SecurityException("Unsafe archive entry path");
        }
        String cleanRel = entryName.replace('\\', '/');
        File candidate = new File(baseDir, cleanRel);
        String baseCanonical = baseDir.getCanonicalPath();
        String targetCanonical = candidate.getCanonicalPath();
        String prefix = baseCanonical.endsWith(File.separator) ? baseCanonical : (baseCanonical + File.separator);
        if (!targetCanonical.startsWith(prefix)) {
            throw new SecurityException("Blocked Zip-Slip traversal: " + entryName);
        }
        return candidate;
    }

    public static boolean isEntrySafeForSizeAndRatio(ZipEntry entry, long maxUncompressedBytes) {
        if (entry == null) return false;
        if (!isSafeEntryName(entry.getName())) return false;
        long size = entry.getSize();
        long comp = entry.getCompressedSize();
        if (maxUncompressedBytes > 0L && size > maxUncompressedBytes) {
            return false;
        }
        if (size > 256L * 1024L && comp > 0L) {
            long ratio = size / Math.max(1L, comp);
            if (ratio > MAX_COMPRESSION_RATIO) {
                return false;
            }
        }
        return true;
    }

    public static void validateZipArchive(ZipFile zip) throws IOException {
        if (zip == null) {
            throw new IOException("Null zip archive");
        }
        int declaredSize = zip.size();
        if (declaredSize > MAX_ZIP_ENTRIES) {
            throw new SecurityException("Archive exceeds MAX_ZIP_ENTRIES: " + declaredSize);
        }
        int counted = 0;
        long totalDeclared = 0L;
        Enumeration<? extends ZipEntry> en = zip.entries();
        while (en.hasMoreElements()) {
            ZipEntry entry = en.nextElement();
            counted++;
            if (counted > MAX_ZIP_ENTRIES) {
                throw new SecurityException("Archive exceeded MAX_ZIP_ENTRIES during iteration");
            }
            if (!isEntrySafeForSizeAndRatio(entry, 64L * 1024L * 1024L)) {
                throw new SecurityException("Blocked unsafe ZIP entry: " + entry.getName());
            }
            long sz = entry.getSize();
            if (sz > 0L) {
                totalDeclared += sz;
                if (totalDeclared > 256L * 1024L * 1024L) {
                    throw new SecurityException("Archive declared uncompressed size exceeds limit");
                }
            }
        }
    }

    public static byte[] readStreamBounded(InputStream is, int maxBytes) throws IOException {
        return readStreamBounded(is, maxBytes, -1);
    }

    public static byte[] readStreamBounded(InputStream is, int maxBytes, int sizeHint) throws IOException {
        if (is == null || maxBytes <= 0) {
            return new byte[0];
        }
        if (sizeHint > 0 && sizeHint <= maxBytes) {
            byte[] direct = new byte[sizeHint];
            int total = 0;
            while (total < sizeHint) {
                int n = is.read(direct, total, sizeHint - total);
                if (n <= 0) {
                    if (total == 0) {
                        return new byte[0];
                    }
                    return Arrays.copyOf(direct, total);
                }
                total += n;
            }
            // Check if stream has extra bytes beyond declared sizeHint
            int extraByte = is.read();
            if (extraByte < 0) {
                return direct;
            }
            if (sizeHint >= maxBytes) {
                throw new IOException("Stream exceeded safe byte cap (" + maxBytes + " bytes)");
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(maxBytes, sizeHint + 8192));
            baos.write(direct, 0, sizeHint);
            baos.write(extraByte);
            total = sizeHint + 1;
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) {
                if (total + n > maxBytes) {
                    throw new IOException("Stream exceeded safe byte cap (" + maxBytes + " bytes)");
                }
                baos.write(buf, 0, n);
                total += n;
            }
            return baos.toByteArray();
        }
        int initCap = Math.min(32768, maxBytes);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(initCap);
        byte[] buf = new byte[16384];
        int total = 0;
        int n;
        while ((n = is.read(buf)) > 0) {
            if (total + n > maxBytes) {
                throw new IOException("Stream exceeded safe byte cap (" + maxBytes + " bytes)");
            }
            baos.write(buf, 0, n);
            total += n;
        }
        return baos.toByteArray();
    }

    public static String readStreamToStringBounded(InputStream is, int maxBytes) throws IOException {
        return readStreamToStringBounded(is, maxBytes, -1);
    }

    public static String readStreamToStringBounded(InputStream is, int maxBytes, int sizeHint) throws IOException {
        byte[] data = readStreamBounded(is, maxBytes, sizeHint);
        return decodeTextBytes(data);
    }

    private static boolean containsAsciiIgnoreCase(byte[] data, int len, String needleLower) {
        int nLen = needleLower.length();
        if (nLen == 0 || len < nLen) return false;
        char first = needleLower.charAt(0);
        int limit = len - nLen;
        for (int i = 0; i <= limit; i++) {
            int b = data[i] & 0xFF;
            if (b >= 'A' && b <= 'Z') b += 32;
            if (b == first) {
                boolean ok = true;
                for (int k = 1; k < nLen; k++) {
                    int bk = data[i + k] & 0xFF;
                    if (bk >= 'A' && bk <= 'Z') bk += 32;
                    if (bk != needleLower.charAt(k)) {
                        ok = false;
                        break;
                    }
                }
                if (ok) return true;
            }
        }
        return false;
    }

    public static String decodeTextBytes(byte[] data) {
        if (data == null || data.length == 0) return "";
        int offset = 0;
        String charset = "UTF-8";
        if (data.length >= 2 && (data[0] & 0xFF) == 0xFE && (data[1] & 0xFF) == 0xFF) {
            charset = "UTF-16BE";
            offset = 2;
        } else if (data.length >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xFE) {
            charset = "UTF-16LE";
            offset = 2;
        } else if (data.length >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF) {
            charset = "UTF-8";
            offset = 3;
        } else {
            String utf16NoBom = detectBomlessUtf16Charset(data);
            if (utf16NoBom != null) {
                charset = utf16NoBom;
            } else {
                int probeLen = Math.min(data.length, 1024);
                if (containsAsciiIgnoreCase(data, probeLen, "charset")
                        || containsAsciiIgnoreCase(data, probeLen, "encoding")) {
                    String probe = new String(data, 0, probeLen, ISO_8859_1);
                    Matcher m = HTML_XML_CHARSET_PATTERN.matcher(probe);
                    while (m.find()) {
                        String cand = m.group(1);
                        if (cand != null) {
                            String trimmed = cand.trim();
                            if ("UTF-8".equalsIgnoreCase(trimmed) || "UTF8".equalsIgnoreCase(trimmed)) {
                                charset = "UTF-8";
                                break;
                            }
                            try {
                                if (java.nio.charset.Charset.isSupported(trimmed)) {
                                    charset = trimmed;
                                    break;
                                }
                            } catch (Throwable ignored) {
                                // Ignore malformed charset token
                            }
                        }
                    }
                }
            }
        }
        try {
            String text = "UTF-8".equalsIgnoreCase(charset)
                    ? new String(data, offset, data.length - offset, UTF_8)
                    : new String(data, offset, data.length - offset, charset);
            return text.startsWith("\uFEFF") ? text.substring(1) : text;
        } catch (Throwable ignored) {
            return new String(data, offset, data.length - offset, UTF_8);
        }
    }

    public static String detectBomlessUtf16Charset(byte[] data) {
        if (data == null || data.length < 4) return null;
        int sample = Math.min(data.length & ~1, 64);
        int evenZeros = 0;
        int oddZeros = 0;
        for (int i = 0; i < sample; i += 2) {
            if (data[i] == 0) evenZeros++;
            if (data[i + 1] == 0) oddZeros++;
        }
        int pairs = sample / 2;
        if (evenZeros >= Math.max(2, pairs / 3) && oddZeros <= pairs / 6) {
            return "UTF-16BE";
        }
        if (oddZeros >= Math.max(2, pairs / 3) && evenZeros <= pairs / 6) {
            return "UTF-16LE";
        }
        return null;
    }

    public static void copyEntryToFileBounded(ZipFile zip, ZipEntry entry, File baseDir, File outFile, long maxBytes)
            throws IOException {
        if (zip == null || entry == null || outFile == null) {
            throw new IOException("Invalid copy arguments");
        }
        if (baseDir != null) {
            String baseCan = baseDir.getCanonicalPath();
            String outCan = outFile.getCanonicalPath();
            String prefix = baseCan.endsWith(File.separator) ? baseCan : (baseCan + File.separator);
            if (!outCan.startsWith(prefix)) {
                throw new SecurityException("Output path outside base dir");
            }
        }
        if (!isEntrySafeForSizeAndRatio(entry, maxBytes)) {
            throw new SecurityException("ZIP entry fails size/ratio guard: " + entry.getName());
        }
        InputStream is = zip.getInputStream(entry);
        FileOutputStream fos = new FileOutputStream(outFile);
        try {
            byte[] buf = new byte[8192];
            long total = 0L;
            int r;
            while ((r = is.read(buf)) > 0) {
                total += r;
                if (total > maxBytes) {
                    throw new IOException("Entry extracted bytes exceeded cap (" + maxBytes + ")");
                }
                fos.write(buf, 0, r);
            }
            fos.flush();
        } finally {
            closeQuietly(fos);
            closeQuietly(is);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable t) {
                System.err.println("ArchiveSafetyGuard close warning: " + t.getMessage());
            }
        }
    }

    public static String sanitizeXmlAgainstXxe(String xml) {
        if (xml == null || xml.isEmpty()) return "";
        String lower = xml.toLowerCase(Locale.US);
        if (!lower.contains("<!doctype") && !lower.contains("<!entity")) {
            return xml;
        }
        java.util.List<String> strippedEntities = new java.util.ArrayList<String>();
        java.util.regex.Matcher entMatcher = EXTRACT_ENTITY_NAME.matcher(xml);
        while (entMatcher.find()) {
            String ename = entMatcher.group(1);
            if (ename != null && !ename.isEmpty()) {
                strippedEntities.add(ename);
            }
        }
        String sanitized = UNSAFE_DOCTYPE_BLOCK.matcher(xml).replaceAll("");
        sanitized = UNSAFE_DOCTYPE_SIMPLE.matcher(sanitized).replaceAll("");
        sanitized = UNSAFE_ENTITY_DECL.matcher(sanitized).replaceAll("");
        for (int i = 0; i < strippedEntities.size(); i++) {
            String ename = strippedEntities.get(i);
            if (STANDARD_ENTITIES.contains(ename.toLowerCase(Locale.US))) {
                continue;
            }
            String ref = "&" + ename + ";";
            if (sanitized.contains(ref)) {
                sanitized = sanitized.replace(ref, "");
            }
        }
        return sanitized;
    }

    private static void setFactoryFeatureQuiet(XmlPullParserFactory factory, String feature, boolean value) {
        try {
            factory.setFeature(feature, value);
        } catch (Throwable t) {
            // Feature unsupported on this XmlPullParser provider (ignored safely)
            assert true;
        }
    }

    private static void setParserFeatureQuiet(XmlPullParser parser, String feature, boolean value) {
        try {
            parser.setFeature(feature, value);
        } catch (Throwable t) {
            // Feature unsupported on this XmlPullParser instance (ignored safely)
            assert true;
        }
    }

    public static void configureSafeXmlPullParser(XmlPullParserFactory factory, XmlPullParser parser) {
        if (factory != null) {
            try {
                factory.setNamespaceAware(false);
                factory.setValidating(false);
            } catch (Throwable t) {
                assert true;
            }
            setFactoryFeatureQuiet(factory, "http://xmlpull.org/v1/doc/features.html#process-docdecl", false);
            setFactoryFeatureQuiet(factory, "http://apache.org/xml/features/disallow-doctype-decl", true);
            setFactoryFeatureQuiet(factory, "http://xml.org/sax/features/external-general-entities", false);
            setFactoryFeatureQuiet(factory, "http://xml.org/sax/features/external-parameter-entities", false);
        }
        if (parser != null) {
            setParserFeatureQuiet(parser, "http://xmlpull.org/v1/doc/features.html#process-docdecl", false);
            setParserFeatureQuiet(parser, "http://xmlpull.org/v1/doc/features.html#process-namespaces", false);
        }
    }
}
