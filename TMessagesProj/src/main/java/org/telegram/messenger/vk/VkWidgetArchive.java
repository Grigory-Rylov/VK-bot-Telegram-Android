package org.telegram.messenger.vk;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/** Unpacks a .widgethtml.tar.gz delivered by the VK bot into its HTML. */
public final class VkWidgetArchive {
    public static final int MAX_HTML_BYTES = 1024 * 1024;
    public static final int MAX_ARCHIVE_BYTES = 8 * 1024 * 1024;
    public static final int MAX_ENTRIES = 64;

    private VkWidgetArchive() {
    }

    public static String extractHtml(byte[] archive) {
        Map<String, byte[]> entries = extractEntries(archive);
        byte[] htmlBytes = entries.get("index.html");
        if (htmlBytes == null) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                String key = entry.getKey().toLowerCase();
                if (key.endsWith(".html") || key.endsWith(".htm")) {
                    htmlBytes = entry.getValue();
                    break;
                }
            }
        }
        if (htmlBytes == null) throw new IllegalArgumentException("archive has no .html file");
        if (htmlBytes.length > MAX_HTML_BYTES) throw new IllegalArgumentException("HTML is too large");
        String html = new String(htmlBytes, StandardCharsets.UTF_8);
        if (html.indexOf('\0') >= 0) throw new IllegalArgumentException("HTML contains NUL");
        return html;
    }

    public static Map<String, byte[]> extractEntries(byte[] archive) {
        if (archive == null || archive.length > MAX_ARCHIVE_BYTES) {
            throw new IllegalArgumentException("archive is too large");
        }
        Map<String, byte[]> files = new LinkedHashMap<>();
        long[] budget = new long[]{MAX_ARCHIVE_BYTES};
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(archive))) {
            readTar(gz, files, budget);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("cannot unpack tar.gz: " + e.getMessage(), e);
        }
        return files;
    }

    private static void readTar(InputStream input, Map<String, byte[]> out, long[] budget) throws Exception {
        String longName = null;
        String paxPath = null;
        while (true) {
            byte[] header = readBlock(input);
            if (header == null) return;
            boolean allZero = true;
            for (byte b : header) {
                if (b != 0) {
                    allZero = false;
                    break;
                }
            }
            if (allZero) return;
            String name = cString(header, 0, 100);
            String prefix = cString(header, 345, 155);
            long size = parseOctal(header, 124, 12);
            char typeFlag = (char) (header[156] & 0xff);
            String fullName = paxPath != null ? paxPath : longName != null ? longName : !prefix.isEmpty() ? prefix + "/" + name : name;
            byte[] data = readData(input, size, budget);
            if (typeFlag == 'L') {
                longName = new String(data, StandardCharsets.UTF_8).replace("\0", "").replaceAll("\\n+$", "");
                paxPath = null;
            } else if (typeFlag == 'x' || typeFlag == 'g') {
                String path = parsePaxPath(data);
                if (path != null) paxPath = path;
            } else if (typeFlag == '0' || typeFlag == '\0' || typeFlag == '7') {
                String path = normalize(fullName);
                if (path != null) {
                    if (out.size() >= MAX_ENTRIES) throw new IllegalArgumentException("too many files in archive");
                    out.put(path, data);
                }
                longName = null;
                paxPath = null;
            } else {
                longName = null;
                paxPath = null;
            }
        }
    }

    private static String normalize(String name) {
        String n = name.startsWith("./") ? name.substring(2) : name;
        if (n.isEmpty() || n.startsWith("/")) return null;
        for (String part : n.split("/")) {
            if ("..".equals(part)) return null;
        }
        return n;
    }

    private static String parsePaxPath(byte[] data) {
        String text = new String(data, StandardCharsets.UTF_8);
        for (String record : text.split("\n")) {
            int space = record.indexOf(' ');
            if (space <= 0) continue;
            String body = record.substring(space + 1);
            if (body.startsWith("path=")) return body.substring(5);
        }
        return null;
    }

    private static byte[] readBlock(InputStream input) throws Exception {
        byte[] block = new byte[512];
        int read = 0;
        while (read < 512) {
            int n = input.read(block, read, 512 - read);
            if (n < 0) {
                if (read == 0) return null;
                throw new IllegalArgumentException("truncated tar");
            }
            read += n;
        }
        return block;
    }

    private static byte[] readData(InputStream input, long size, long[] budget) throws Exception {
        if (size < 0 || size > MAX_HTML_BYTES) throw new IllegalArgumentException("bad file size in archive: " + size);
        if (size > budget[0]) throw new IllegalArgumentException("unpacked archive is too large");
        budget[0] -= size;
        byte[] bytes = new byte[(int) size];
        int read = 0;
        while (read < bytes.length) {
            int n = input.read(bytes, read, bytes.length - read);
            if (n < 0) throw new IllegalArgumentException("truncated tar");
            read += n;
        }
        int padding = (int) ((512 - (size % 512)) % 512);
        if (padding > 0) {
            byte[] skip = new byte[padding];
            int skipped = 0;
            while (skipped < padding) {
                int n = input.read(skip, skipped, padding - skipped);
                if (n < 0) throw new IllegalArgumentException("truncated tar");
                skipped += n;
            }
        }
        return bytes;
    }

    private static long parseOctal(byte[] block, int offset, int length) {
        long value = 0;
        for (int i = offset; i < offset + length; i++) {
            int c = block[i] & 0xff;
            if (c == 0 || c == ' ') break;
            if (c < '0' || c > '7') return 0;
            value = value * 8 + (c - '0');
        }
        return value;
    }

    private static String cString(byte[] block, int offset, int length) {
        int end = offset;
        int limit = offset + length;
        while (end < limit && block[end] != 0) end++;
        return new String(block, offset, end - offset, StandardCharsets.UTF_8);
    }

    /** zlib-compress HTML the way Telegram widget payloads are carried. */
    public static byte[] compressHtml(String html) {
        byte[] input = html.getBytes(StandardCharsets.UTF_8);
        java.util.zip.Deflater deflater = new java.util.zip.Deflater(java.util.zip.Deflater.BEST_COMPRESSION);
        deflater.setInput(input);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(input.length);
        byte[] buffer = new byte[4096];
        while (!deflater.finished()) {
            int n = deflater.deflate(buffer);
            out.write(buffer, 0, n);
        }
        deflater.end();
        return out.toByteArray();
    }
}
