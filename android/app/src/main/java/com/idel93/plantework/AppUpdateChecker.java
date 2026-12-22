package com.idel93.plantework;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.core.content.FileProvider;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

/**
 * Checks version.json for major APK releases and guides the user through
 * direct in-place downloading and installation (no uninstall required when signed
 * with the same keystore and higher versionCode).
 */
public class AppUpdateChecker {

    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 30000;
    private static final int MAX_JSON_BYTES = 64 * 1024;
    private static final long MAX_APK_BYTES = 100L * 1024L * 1024L;

    public static final class ReleaseInfo {
        public final long versionCode;
        public final String versionName;
        public final String apkUrl;
        public final boolean forceUpdate;
        public final String notes;

        ReleaseInfo(long versionCode, String versionName, String apkUrl, boolean forceUpdate, String notes) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.apkUrl = apkUrl;
            this.forceUpdate = forceUpdate;
            this.notes = notes;
        }
    }

    private AppUpdateChecker() {
    }

    /**
     * Fetches BASE_URL/version.json and returns ReleaseInfo only if a newer APK
     * version with a valid HTTPS download URL is published.
     */
    public static ReleaseInfo fetchAvailableRelease(long currentVersionCode) {
        HttpURLConnection conn = null;
        try {
            String urlString = WebCacheManager.BASE_URL + "version.json?_ts=" + System.currentTimeMillis();
            URL url = new URL(urlString);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(12000);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate");
            conn.setRequestProperty("Pragma", "no-cache");

            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }

            byte[] data;
            try (InputStream is = conn.getInputStream()) {
                data = readLimited(is, MAX_JSON_BYTES);
            }
            JSONObject obj = new JSONObject(new String(data, StandardCharsets.UTF_8));
            long remoteCode = obj.optLong("versionCode", -1L);
            String remoteName = obj.optString("versionName", "").trim();
            String apkUrl = obj.optString("apkUrl", "").trim();
            boolean forceUpdate = obj.optBoolean("forceUpdate", false);
            String notes = obj.optString("notes", "").trim();

            if (remoteCode <= currentVersionCode) {
                return null;
            }
            if (!apkUrl.toLowerCase(Locale.ROOT).startsWith("https://")) {
                return null;
            }
            if (remoteName.isEmpty()) {
                remoteName = String.valueOf(remoteCode);
            }
            return new ReleaseInfo(remoteCode, remoteName, apkUrl, forceUpdate, notes);
        } catch (IOException | JSONException e) {
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * Shows the Arabic update prompt dialog offering direct in-app download & install
     * or opening the direct link in the browser.
     */
    public static void showUpdateDialog(
            Activity activity,
            ReleaseInfo info,
            ExecutorService executor,
            Handler mainHandler
    ) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }

        StringBuilder msg = new StringBuilder();
        if (!info.notes.isEmpty()) {
            msg.append(info.notes);
        }
        msg.append(activity.getString(R.string.update_dialog_note_footer));

        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.update_dialog_title, info.versionName))
                .setMessage(msg.toString())
                .setCancelable(!info.forceUpdate)
                .setPositiveButton(R.string.update_dialog_install, (d, w) -> {
                    if (canInstallPackages(activity)) {
                        downloadAndInstall(activity, info, executor, mainHandler);
                    } else {
                        showInstallPermissionDialog(activity, info);
                    }
                })
                .setNeutralButton(R.string.update_dialog_browser, (d, w) -> openUrlInBrowser(activity, info.apkUrl));

        if (!info.forceUpdate) {
            builder.setNegativeButton(R.string.update_dialog_later, null);
        }

        builder.show();
    }

    private static boolean canInstallPackages(Activity activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return activity.getPackageManager().canRequestPackageInstalls();
        }
        return true;
    }

    private static void showInstallPermissionDialog(Activity activity, ReleaseInfo info) {
        new AlertDialog.Builder(activity)
                .setTitle(R.string.update_permission_title)
                .setMessage(R.string.update_permission_msg)
                .setPositiveButton(R.string.update_permission_open, (d, w) -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        try {
                            Intent intent = new Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + activity.getPackageName())
                            );
                            activity.startActivity(intent);
                        } catch (ActivityNotFoundException e) {
                            openUrlInBrowser(activity, info.apkUrl);
                        }
                    }
                })
                .setNeutralButton(R.string.update_dialog_browser, (d, w) -> openUrlInBrowser(activity, info.apkUrl))
                .setNegativeButton(R.string.update_cancel, null)
                .show();
    }

    private static void downloadAndInstall(
            Activity activity,
            ReleaseInfo info,
            ExecutorService executor,
            Handler mainHandler
    ) {
        int pad = Math.round(20 * activity.getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad / 2);

        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        progressBar.setIndeterminate(true);
        progressBar.setMax(100);

        TextView percentText = new TextView(activity);
        percentText.setGravity(Gravity.CENTER_HORIZONTAL);
        percentText.setPadding(0, pad / 2, 0, 0);
        percentText.setText(activity.getString(R.string.update_downloading_progress, 0));

        box.addView(progressBar);
        box.addView(percentText);

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.update_downloading_title)
                .setView(box)
                .setCancelable(false)
                .create();
        dialog.show();

        executor.execute(() -> {
            File apkFile = null;
            HttpURLConnection conn = null;
            try {
                File updatesDir = new File(activity.getCacheDir(), "updates");
                if (!updatesDir.exists() && !updatesDir.mkdirs()) {
                    throw new IOException("Cannot create updates directory");
                }
                // Clear old downloaded APKs first
                File[] oldFiles = updatesDir.listFiles();
                if (oldFiles != null) {
                    for (File f : oldFiles) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }

                String safeName = info.versionName.replaceAll("[^a-zA-Z0-9._-]", "_");
                apkFile = new File(updatesDir, "PlanteWork-v" + safeName + ".apk");
                File tmpFile = new File(updatesDir, "update.apk.tmp");

                URL url = new URL(info.apkUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setInstanceFollowRedirects(true);
                conn.setUseCaches(false);

                int code = conn.getResponseCode();
                if (code != HttpURLConnection.HTTP_OK) {
                    throw new IOException("HTTP " + code);
                }

                long totalLength = conn.getContentLengthLong();
                long downloaded = 0L;
                int lastPercent = -1;
                byte[] header = new byte[4];
                int headerRead = 0;

                try (InputStream is = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(tmpFile)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        if (headerRead < 4) {
                            int copy = Math.min(4 - headerRead, n);
                            System.arraycopy(buf, 0, header, headerRead, copy);
                            headerRead += copy;
                        }
                        downloaded += n;
                        if (downloaded > MAX_APK_BYTES) {
                            throw new IOException("APK exceeds max size");
                        }
                        fos.write(buf, 0, n);

                        if (totalLength > 0) {
                            int pct = (int) Math.min(100L, (downloaded * 100L) / totalLength);
                            if (pct != lastPercent) {
                                lastPercent = pct;
                                int finalPct = pct;
                                mainHandler.post(() -> {
                                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                                        progressBar.setIndeterminate(false);
                                        progressBar.setProgress(finalPct);
                                        percentText.setText(activity.getString(R.string.update_downloading_progress, finalPct));
                                    }
                                });
                            }
                        }
                    }
                    fos.flush();
                    fos.getFD().sync();
                }

                // Verify APK magic header (ZIP: PK\x03\x04)
                if (headerRead < 4 || header[0] != 0x50 || header[1] != 0x4B || header[2] != 0x03 || header[3] != 0x04) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                    throw new IOException("Downloaded file is not a valid APK");
                }

                if (!tmpFile.renameTo(apkFile)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                    throw new IOException("Could not finalize APK file");
                }

                File finalApk = apkFile;
                mainHandler.post(() -> {
                    if (dialog.isShowing()) {
                        dialog.dismiss();
                    }
                    launchApkInstaller(activity, finalApk, info.apkUrl);
                });
            } catch (IOException e) {
                if (apkFile != null && apkFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    apkFile.delete();
                }
                mainHandler.post(() -> {
                    if (dialog.isShowing()) {
                        dialog.dismiss();
                    }
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        new AlertDialog.Builder(activity)
                                .setTitle(activity.getString(R.string.update_dialog_title, info.versionName))
                                .setMessage(R.string.update_download_failed)
                                .setPositiveButton(R.string.update_dialog_browser, (d, w) -> openUrlInBrowser(activity, info.apkUrl))
                                .setNegativeButton(R.string.update_cancel, null)
                                .show();
                    }
                });
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        });
    }

    private static void launchApkInstaller(Activity activity, File apkFile, String fallbackUrl) {
        try {
            Uri apkUri = FileProvider.getUriForFile(
                    activity,
                    activity.getPackageName() + ".fileprovider",
                    apkFile
            );
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (IllegalArgumentException | ActivityNotFoundException e) {
            openUrlInBrowser(activity, fallbackUrl);
        }
    }

    private static void openUrlInBrowser(Activity activity, String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            activity.startActivity(intent);
        } catch (ActivityNotFoundException ignored) {
            // No browser installed
        }
    }

    private static byte[] readLimited(InputStream is, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = is.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("Response exceeds limit");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
