package com.idel93.plantework;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.os.Build;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages the offline bundled copy (assets/www) and continuous OTA updates
 * saved in internal storage (filesDir/cached_web) for a single unified WebView origin.
 */
public class WebCacheManager {

    public static final String BASE_HOST = BuildConfig.APP_BASE_HOST;
    public static final String BASE_PATH = normalizeBasePath(BuildConfig.APP_BASE_PATH);
    public static final String BASE_URL = "https://" + BASE_HOST + BASE_PATH;
    public static final String ENTRY_URL = BASE_URL;

    private static String normalizeBasePath(String path) {
        if (path == null || path.trim().isEmpty()) {
            return "/";
        }
        String p = path.trim();
        if (!p.startsWith("/")) p = "/" + p;
        if (!p.endsWith("/")) p = p + "/";
        return p;
    }

    private static final String PREFS_NAME = "plante_work_cache_prefs";
    private static final String KEY_INDEX_HASH = "index_sha256";
    private static final String KEY_INDEX_ETAG = "index_etag";
    private static final String KEY_LAST_CHECK_MS = "last_check_ms";
    private static final String KEY_LAST_APK_VERSION = "last_apk_version_code";

    private static final String CACHE_DIR_NAME = "cached_web";
    private static final String ASSET_DIR_NAME = "www";

    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final int MIN_HTML_BYTES = 5_000;
    private static final int MAX_HTML_BYTES = 5 * 1024 * 1024;
    private static final int MAX_ASSET_BYTES = 10 * 1024 * 1024;

    private static final String[] CORE_ASSETS = {
            "manifest.json",
            "icon-192.png",
            "icon-512.png"
    };

    private static final Pattern RELATIVE_REF_PATTERN = Pattern.compile(
            "(?:src|href)\\s*=\\s*[\"']([^\"'#?]+)[^\"']*[\"']",
            Pattern.CASE_INSENSITIVE
    );

    public enum UpdateStatus {
        UPDATED,
        UP_TO_DATE,
        OFFLINE_OR_ERROR
    }

    private final Context appContext;
    private final AssetManager assetManager;
    private final File cacheDir;
    private final SharedPreferences prefs;

    public WebCacheManager(Context context) {
        this.appContext = context.getApplicationContext();
        this.assetManager = appContext.getAssets();
        this.cacheDir = new File(appContext.getFilesDir(), CACHE_DIR_NAME);
        this.prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);

        if (!cacheDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            cacheDir.mkdirs();
        }
        resetCacheIfApkUpgraded();
    }

    private void resetCacheIfApkUpgraded() {
        long currentVersion = getAppVersionCode();
        long previousVersion = prefs.getLong(KEY_LAST_APK_VERSION, -1L);
        if (previousVersion != -1L && currentVersion > previousVersion) {
            deleteRecursive(cacheDir);
            //noinspection ResultOfMethodCallIgnored
            cacheDir.mkdirs();
            prefs.edit()
                    .remove(KEY_INDEX_HASH)
                    .remove(KEY_INDEX_ETAG)
                    .putLong(KEY_LAST_APK_VERSION, currentVersion)
                    .apply();
        } else if (previousVersion == -1L) {
            prefs.edit().putLong(KEY_LAST_APK_VERSION, currentVersion).apply();
        }
    }

    public long getAppVersionCode() {
        try {
            PackageInfo info = appContext.getPackageManager()
                    .getPackageInfo(appContext.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return info.getLongVersionCode();
            }
            //noinspection deprecation
            return info.versionCode;
        } catch (PackageManager.NameNotFoundException e) {
            return 1L;
        }
    }

    public long getLastCheckTimestamp() {
        return prefs.getLong(KEY_LAST_CHECK_MS, 0L);
    }

    /**
     * Normalizes a request path under BASE_PATH into a safe relative path,
     * returning null if it escapes the app directory.
     */
    public String toSafeRelativePath(String path) {
        if (path == null) return null;
        String baseNoSlash = BASE_PATH.length() > 1
                ? BASE_PATH.substring(0, BASE_PATH.length() - 1)
                : BASE_PATH;
        if (!path.startsWith(BASE_PATH)) {
            if (path.equals(baseNoSlash)) {
                return "index.html";
            }
            return null;
        }
        String rel = path.substring(BASE_PATH.length());
        while (rel.startsWith("/")) {
            rel = rel.substring(1);
        }
        if (rel.isEmpty()) {
            return "index.html";
        }
        if (rel.contains("..") || rel.contains("\\") || rel.startsWith(".git")) {
            return null;
        }
        return rel;
    }

    /**
     * Opens the best available local copy of a relative path:
     * 1) OTA-updated copy in internal storage
     * 2) Bundled copy inside APK assets/www
     */
    public InputStream openLocalResource(String relativePath) {
        String safe = sanitizeRelativePath(relativePath);
        if (safe == null) return null;

        File cached = new File(cacheDir, safe);
        if (isInsideCacheDir(cached) && cached.isFile() && cached.length() > 0) {
            try {
                return new FileInputStream(cached);
            } catch (IOException ignored) {
                // Fall through to bundled asset
            }
        }

        try {
            return assetManager.open(ASSET_DIR_NAME + "/" + safe);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Returns a harmless empty script for sw.js inside the WebView so Chromium's
     * Service Worker never shadows or fights the native OTA updater.
     */
    public InputStream openManagedServiceWorkerStub() {
        byte[] stub = "// Offline cache and updates are managed natively by the Android app.\n"
                .getBytes(StandardCharsets.UTF_8);
        return new ByteArrayInputStream(stub);
    }

    /**
     * Fetches a missing relative resource on demand and persists it to cacheDir.
     */
    public InputStream fetchAndCacheResource(String relativePath) {
        String safe = sanitizeRelativePath(relativePath);
        if (safe == null || safe.equals("sw.js")) return null;
        try {
            byte[] data = downloadBytes(BASE_URL + safe, null, MAX_ASSET_BYTES).data;
            if (data != null && data.length > 0) {
                writeAtomically(safe, data);
                return new ByteArrayInputStream(data);
            }
        } catch (IOException ignored) {
            // Device may be offline or file may not exist on server
        }
        return null;
    }

    /**
     * Checks GitHub Pages for a newer version of index.html (and companion assets).
     * Never overwrites a working local copy unless the downloaded HTML passes validation.
     */
    public UpdateStatus checkForUpdates(boolean forceRefresh) {
        try {
            String activeHash = getActiveIndexHash();
            String savedEtag = forceRefresh ? null : prefs.getString(KEY_INDEX_ETAG, null);
            String url = ENTRY_URL + "?_ts=" + System.currentTimeMillis();

            DownloadResult result = downloadBytes(url, savedEtag, MAX_HTML_BYTES);
            prefs.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply();

            if (result.statusCode == HttpURLConnection.HTTP_NOT_MODIFIED) {
                return UpdateStatus.UP_TO_DATE;
            }

            if (result.statusCode != HttpURLConnection.HTTP_OK || result.data == null) {
                return UpdateStatus.OFFLINE_OR_ERROR;
            }

            if (result.contentType != null && !result.contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
                return UpdateStatus.OFFLINE_OR_ERROR;
            }

            if (!isValidHtml(result.data)) {
                return UpdateStatus.OFFLINE_OR_ERROR;
            }

            String newHash = sha256(result.data);
            if (newHash.equals(activeHash)) {
                if (result.etag != null && !result.etag.isEmpty()) {
                    prefs.edit().putString(KEY_INDEX_ETAG, result.etag).apply();
                }
                return UpdateStatus.UP_TO_DATE;
            }

            // Persist updated index.html atomically
            writeAtomically("index.html", result.data);

            // Best-effort refresh of core and referenced companion assets
            String html = new String(result.data, StandardCharsets.UTF_8);
            syncCompanionAssets(html);

            SharedPreferences.Editor editor = prefs.edit()
                    .putString(KEY_INDEX_HASH, newHash);
            if (result.etag != null && !result.etag.isEmpty()) {
                editor.putString(KEY_INDEX_ETAG, result.etag);
            } else {
                editor.remove(KEY_INDEX_ETAG);
            }
            editor.apply();

            return UpdateStatus.UPDATED;
        } catch (IOException e) {
            return UpdateStatus.OFFLINE_OR_ERROR;
        }
    }

    private void syncCompanionAssets(String html) {
        Set<String> targets = new HashSet<>(Arrays.asList(CORE_ASSETS));
        Matcher matcher = RELATIVE_REF_PATTERN.matcher(html);
        while (matcher.find()) {
            String raw = matcher.group(1);
            if (raw == null) continue;
            raw = raw.trim();
            if (raw.isEmpty()
                    || raw.startsWith("http://")
                    || raw.startsWith("https://")
                    || raw.startsWith("//")
                    || raw.startsWith("data:")
                    || raw.startsWith("mailto:")
                    || raw.startsWith("tel:")
                    || raw.startsWith("javascript:")) {
                continue;
            }
            if (raw.startsWith("./")) {
                raw = raw.substring(2);
            }
            if (raw.equals("index.html") || raw.equals("sw.js")) {
                continue;
            }
            String safe = sanitizeRelativePath(raw);
            if (safe != null) {
                targets.add(safe);
            }
        }

        for (String relPath : targets) {
            try {
                String url = BASE_URL + relPath + "?_ts=" + System.currentTimeMillis();
                DownloadResult res = downloadBytes(url, null, MAX_ASSET_BYTES);
                if (res.statusCode == HttpURLConnection.HTTP_OK && res.data != null && res.data.length > 0) {
                    writeAtomically(relPath, res.data);
                }
            } catch (IOException ignored) {
                // Non-fatal: keep existing cached/bundled copy
            }
        }
    }

    private boolean isValidHtml(byte[] bytes) {
        if (bytes.length < MIN_HTML_BYTES || bytes.length > MAX_HTML_BYTES) {
            return false;
        }
        String html = new String(bytes, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
        return html.contains("<html")
                && html.contains("</html>")
                && html.contains("<body")
                && html.contains("</body>")
                && html.contains("<script");
    }

    private String getActiveIndexHash() {
        String stored = prefs.getString(KEY_INDEX_HASH, null);
        if (stored != null && !stored.isEmpty()) {
            return stored;
        }
        try (InputStream is = openLocalResource("index.html")) {
            if (is == null) return "";
            byte[] data = readAllBytes(is, MAX_HTML_BYTES);
            String hash = sha256(data);
            prefs.edit().putString(KEY_INDEX_HASH, hash).apply();
            return hash;
        } catch (IOException e) {
            return "";
        }
    }

    private DownloadResult downloadBytes(String urlString, String ifNoneMatch, int maxBytes) throws IOException {
        String currentUrl = urlString;
        for (int redirects = 0; redirects < 5; redirects++) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(currentUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setUseCaches(false);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate");
                conn.setRequestProperty("Pragma", "no-cache");
                conn.setRequestProperty("User-Agent", "PlanteWorkAndroid/1.2");
                if (ifNoneMatch != null && !ifNoneMatch.isEmpty()) {
                    conn.setRequestProperty("If-None-Match", ifNoneMatch);
                }

                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307
                        || code == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isEmpty()) {
                        return new DownloadResult(code, null, null, null);
                    }
                    currentUrl = new URL(url, location).toString();
                    continue;
                }

                String contentType = conn.getContentType();
                String etag = conn.getHeaderField("ETag");

                if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    return new DownloadResult(code, contentType, etag, null);
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    return new DownloadResult(code, contentType, etag, null);
                }

                try (InputStream is = conn.getInputStream()) {
                    byte[] data = readAllBytes(is, maxBytes);
                    return new DownloadResult(code, contentType, etag, data);
                }
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        throw new IOException("Too many redirects");
    }

    private void writeAtomically(String relativePath, byte[] data) throws IOException {
        File target = new File(cacheDir, relativePath);
        if (!isInsideCacheDir(target)) {
            throw new IOException("Invalid cache target path");
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Could not create cache directory");
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.flush();
            fos.getFD().sync();
        }
        if (target.exists() && !target.delete()) {
            // Best-effort overwrite fallback if delete fails on older FS
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(data);
                fos.flush();
                fos.getFD().sync();
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Atomic rename failed for " + relativePath);
        }
    }

    private String sanitizeRelativePath(String rel) {
        if (rel == null) return null;
        String clean = rel.trim();
        while (clean.startsWith("./")) clean = clean.substring(2);
        while (clean.startsWith("/")) clean = clean.substring(1);
        if (clean.isEmpty() || clean.contains("..") || clean.contains("\\")) {
            return null;
        }
        return clean;
    }

    private boolean isInsideCacheDir(File target) {
        try {
            String base = cacheDir.getCanonicalPath() + File.separator;
            String candidate = target.getCanonicalPath();
            return candidate.startsWith(base);
        } catch (IOException e) {
            return false;
        }
    }

    private static byte[] readAllBytes(InputStream is, int maxBytes) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int total = 0;
        int n;
        while ((n = is.read(chunk)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("Downloaded file exceeds limit");
            }
            buffer.write(chunk, 0, n);
        }
        return buffer.toByteArray();
    }

    private static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.ROOT, "%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return String.valueOf(Arrays.hashCode(data));
        }
    }

    private static void deleteRecursive(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    public static String guessMimeType(String relativePath) {
        String lower = relativePath.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".json")) return "application/manifest+json";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".ico")) return "image/x-icon";
        if (lower.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    public static boolean isTextMime(String mime) {
        return mime.startsWith("text/")
                || mime.equals("application/javascript")
                || mime.equals("application/manifest+json")
                || mime.equals("image/svg+xml");
    }

    private static final class DownloadResult {
        final int statusCode;
        final String contentType;
        final String etag;
        final byte[] data;

        DownloadResult(int statusCode, String contentType, String etag, byte[] data) {
            this.statusCode = statusCode;
            this.contentType = contentType;
            this.etag = etag;
            this.data = data;
        }
    }
}
