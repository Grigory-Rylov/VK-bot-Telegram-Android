package org.telegram.messenger.vk;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import androidx.core.content.FileProvider;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.Map;

/** Saves and opens HTML archives delivered as {@code <name>.html.tar.gz}. */
public final class VkHtmlArchive {
    private VkHtmlArchive() {
    }

    public static final class SavedHtml {
        public final Uri uri;
        public final String displayName;
        public final String displayPath;

        SavedHtml(Uri uri, String displayName, String displayPath) {
            this.uri = uri;
            this.displayName = displayName;
            this.displayPath = displayPath;
        }
    }

    public static boolean isHtmlArchiveName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".html.tar.gz") || lower.endsWith(".widgethtml.tar.gz");
    }

    public static String archiveBaseName(String name) {
        String base = name == null ? "" : name;
        String lower = base.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html.tar.gz")) {
            base = base.substring(0, base.length() - ".html.tar.gz".length());
        } else if (lower.endsWith(".widgethtml.tar.gz")) {
            base = base.substring(0, base.length() - ".widgethtml.tar.gz".length());
        } else if (lower.endsWith(".tar.gz")) {
            base = base.substring(0, base.length() - ".tar.gz".length());
        }
        return sanitizeSegment(base, "html");
    }

    public static String findMainHtml(Map<String, byte[]> entries) {
        if (entries == null || entries.isEmpty()) return null;
        for (String name : entries.keySet()) {
            if ("index.html".equalsIgnoreCase(name)) return name;
        }
        for (String name : entries.keySet()) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".html") || lower.endsWith(".htm")) return name;
        }
        return null;
    }

    public static SavedHtml saveToDownloads(Context context, String archiveName, Map<String, byte[]> entries) throws IOException {
        if (entries == null || entries.isEmpty()) throw new IOException("archive is empty");
        String mainEntry = findMainHtml(entries);
        if (mainEntry == null) throw new IOException("archive has no .html file");

        String base = archiveBaseName(archiveName);
        boolean singleHtml = entries.size() == 1;
        String commonPrefix = singleHtml ? "" : commonDirectory(entries.keySet());

        Uri mainUri = null;
        String mainDisplayName = null;
        String mainDisplayPath = null;

        for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
            String entryName = entry.getKey();
            String relativeEntry = entryName;
            if (!commonPrefix.isEmpty() && relativeEntry.startsWith(commonPrefix)) {
                relativeEntry = relativeEntry.substring(commonPrefix.length());
            }
            String safeEntry = sanitizeEntry(relativeEntry);
            if (safeEntry == null) continue;

            int slash = safeEntry.lastIndexOf('/');
            String parent = slash >= 0 ? safeEntry.substring(0, slash) : "";
            String displayName = slash >= 0 ? safeEntry.substring(slash + 1) : safeEntry;
            String relativeDir;
            if (singleHtml) {
                relativeDir = "tg-bk-bot";
                displayName = base + ".html";
            } else {
                relativeDir = "tg-bk-bot/" + base + (parent.isEmpty() ? "" : "/" + parent);
            }

            Uri uri = saveFile(context, relativeDir, displayName, mimeTypeFor(displayName), entry.getValue());
            if (entryName.equals(mainEntry)) {
                mainUri = uri;
                mainDisplayName = displayName;
                mainDisplayPath = Environment.DIRECTORY_DOWNLOADS + "/" + relativeDir + "/" + displayName;
            }
        }

        if (mainUri == null) throw new IOException("main HTML not saved");
        return new SavedHtml(mainUri, mainDisplayName, mainDisplayPath);
    }

    public static boolean isReadable(Context context, Uri uri) {
        if (context == null || uri == null) return false;
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            return in != null;
        } catch (Exception e) {
            return false;
        }
    }

    public static void openHtml(Activity activity, Uri uri, String displayName) {
        if (activity == null || uri == null) return;
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri("", uri));
        intent.setDataAndType(uri, "text/html");
        if (launchPreferredBrowser(activity, intent)) {
            return;
        }
        try {
            activity.startActivityForResult(Intent.createChooser(intent, null), 500);
            return;
        } catch (Exception e) {
            FileLog.e("VkHtmlArchive: cannot open HTML via content URI", e);
        }
        try {
            File cacheDir = new File(activity.getCacheDir(), "vk_html");
            if (!cacheDir.exists()) cacheDir.mkdirs();
            File cacheFile = new File(cacheDir, sanitizeSegment(displayName, "page.html"));
            try (InputStream in = activity.getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(cacheFile)) {
                if (in == null) return;
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            }
            AndroidUtilities.openForView(cacheFile, cacheFile.getName(), "text/html", activity, null, false);
        } catch (Exception e) {
            FileLog.e("VkHtmlArchive: cannot open HTML fallback", e);
        }
    }

    private static boolean launchPreferredBrowser(Activity activity, Intent intent) {
        String[] preferred = {
                "com.android.chrome",
                "com.yandex.browser.beta",
                "com.yandex.browser",
                "com.opera.browser",
                "com.android.browser",
                "com.android.htmlviewer"
        };
        for (String pkg : preferred) {
            Intent direct = new Intent(intent);
            direct.setPackage(pkg);
            try {
                activity.startActivityForResult(direct, 500);
                return true;
            } catch (ActivityNotFoundException ignored) {
                // Browser is not installed; try the next known package.
            } catch (Exception e) {
                FileLog.e("VkHtmlArchive: cannot launch " + pkg, e);
            }
        }
        return false;
    }

    private static Uri saveFile(Context context, String relativeDir, String displayName,
                                String mimeType, byte[] data) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = context.getContentResolver();
            Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            String relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + relativeDir;
            if (!relativePath.endsWith("/")) relativePath += "/";
            String selection = MediaStore.Downloads.DISPLAY_NAME + "=? AND " + MediaStore.Downloads.RELATIVE_PATH + "=?";
            String[] args = new String[]{displayName, relativePath};
            try (Cursor cursor = resolver.query(collection, new String[]{MediaStore.Downloads._ID}, selection, args, null)) {
                if (cursor != null) {
                    while (cursor.moveToNext()) {
                        long id = cursor.getLong(0);
                        resolver.delete(android.content.ContentUris.withAppendedId(collection, id), null, null);
                    }
                }
            }
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, displayName);
            values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
            values.put(MediaStore.Downloads.RELATIVE_PATH, relativePath);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = resolver.insert(collection, values);
            if (uri == null) throw new IOException("MediaStore insert failed");
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) throw new IOException("MediaStore openOutputStream failed");
                out.write(data);
            }
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            File publicFile = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    relativeDir + "/" + displayName);
            if (publicFile.exists()) {
                try {
                    return FileProvider.getUriForFile(context, ApplicationLoader.getApplicationId() + ".provider", publicFile);
                } catch (Exception e) {
                    FileLog.e("VkHtmlArchive: FileProvider URI failed", e);
                }
            }
            return uri;
        }

        File base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File dir = new File(base, relativeDir);
        if (!dir.exists()) dir.mkdirs();
        File file = new File(dir, displayName);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
        }
        return FileProvider.getUriForFile(context, ApplicationLoader.getApplicationId() + ".provider", file);
    }

    private static String mimeTypeFor(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        int dot = lower.lastIndexOf('.');
        if (dot >= 0) {
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(lower.substring(dot + 1));
            if (mime != null && !mime.isEmpty()) return mime;
        }
        return "application/octet-stream";
    }

    private static String commonDirectory(Iterable<String> names) {
        String common = null;
        for (String name : names) {
            int slash = name.lastIndexOf('/');
            String dir = slash >= 0 ? name.substring(0, slash) : "";
            if (common == null) {
                common = dir;
            } else {
                while (!common.isEmpty() && !(dir.equals(common) || dir.startsWith(common + "/"))) {
                    int idx = common.lastIndexOf('/');
                    common = idx >= 0 ? common.substring(0, idx) : "";
                }
            }
            if (common.isEmpty()) return "";
        }
        return common.isEmpty() ? "" : common + "/";
    }

    private static String sanitizeEntry(String entry) {
        if (entry == null) return null;
        String normalized = entry.startsWith("./") ? entry.substring(2) : entry;
        if (normalized.isEmpty() || normalized.startsWith("/")) return null;
        StringBuilder out = new StringBuilder();
        for (String part : normalized.split("/")) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return null;
            if (out.length() > 0) out.append('/');
            out.append(sanitizeSegment(part, "file"));
        }
        return out.toString();
    }

    private static String sanitizeSegment(String value, String fallback) {
        if (value == null) return fallback;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"'
                    || c == '<' || c == '>' || c == '|' || c < 32) {
                out.append('_');
            } else {
                out.append(c);
            }
        }
        String result = out.toString().trim();
        while (result.startsWith(".")) result = result.substring(1);
        return result.isEmpty() ? fallback : result;
    }
}
