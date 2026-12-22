package com.idel93.plantework;

import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Main container activity for the hybrid Online/Offline Plante-work Android app.
 *
 * Uses a single unified origin (https://idel93.github.io/Plante-work/) so localStorage
 * is preserved identically whether online, offline, or across automatic OTA updates.
 */
public class MainActivity extends AppCompatActivity {

    private static final long AUTO_RECHECK_INTERVAL_MS = 2 * 60 * 1000L;

    private WebView webView;
    private SwipeRefreshLayout swipeRefresh;
    private View statusDot;
    private TextView statusText;

    private WebCacheManager cacheManager;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService updateExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService downloadExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean updateInProgress = new AtomicBoolean(false);
    private long lastPromptedVersionCode = -1L;
    private boolean isDestroyedSafe = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        View rootLayout = findViewById(R.id.root_layout);
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout, (v, windowInsets) -> {
            Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(insets.left, insets.top, insets.right, insets.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        cacheManager = new WebCacheManager(this);
        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);

        swipeRefresh = findViewById(R.id.swipe_refresh);
        webView = findViewById(R.id.webview);
        statusDot = findViewById(R.id.status_dot);
        statusText = findViewById(R.id.status_text);
        ImageButton btnRefresh = findViewById(R.id.btn_refresh);

        configureSwipeRefresh();
        configureWebView();
        configureBackNavigation();

        btnRefresh.setOnClickListener(v -> triggerUpdateCheck(true));

        // Load immediately from cached/bundled local copy under the unified HTTPS origin
        webView.loadUrl(WebCacheManager.ENTRY_URL);

        // Register live network observer so reconnecting triggers an instant OTA update check
        registerNetworkCallback();

        // Check for online updates immediately in the background
        if (isNetworkAvailable()) {
            triggerUpdateCheck(false);
        } else {
            showOfflineStatus();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (isNetworkAvailable()) {
            long elapsed = System.currentTimeMillis() - cacheManager.getLastCheckTimestamp();
            if (elapsed > AUTO_RECHECK_INTERVAL_MS) {
                triggerUpdateCheck(false);
            }
        } else {
            showOfflineStatus();
        }
    }

    @Override
    protected void onDestroy() {
        isDestroyedSafe = true;
        unregisterNetworkCallback();
        updateExecutor.shutdownNow();
        downloadExecutor.shutdownNow();
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }

    private void configureSwipeRefresh() {
        swipeRefresh.setColorSchemeColors(
                Color.parseColor("#F59E0B"),
                Color.parseColor("#059669"),
                Color.parseColor("#0F172A")
        );
        swipeRefresh.setOnChildScrollUpCallback((parent, child) -> webView.getScrollY() > 0);
        swipeRefresh.setOnRefreshListener(() -> triggerUpdateCheck(true));
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportMultipleWindows(false);

        webView.setBackgroundColor(Color.parseColor("#F1F5F9"));
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new HybridWebViewClient());
    }

    private void configureBackNavigation() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    finish();
                }
            }
        });
    }

    private void triggerUpdateCheck(boolean manual) {
        if (!isNetworkAvailable()) {
            showOfflineStatus();
            swipeRefresh.setRefreshing(false);
            if (manual) {
                Toast.makeText(this, R.string.toast_offline, Toast.LENGTH_SHORT).show();
            }
            return;
        }

        if (!updateInProgress.compareAndSet(false, true)) {
            return;
        }

        if (manual && !swipeRefresh.isRefreshing()) {
            swipeRefresh.setRefreshing(true);
        }

        showCheckingStatus();
        updateExecutor.execute(() -> {
            WebCacheManager.UpdateStatus status = cacheManager.checkForUpdates(manual);
            AppUpdateChecker.ReleaseInfo availableRelease =
                    AppUpdateChecker.fetchAvailableRelease(cacheManager.getAppVersionCode());
            updateInProgress.set(false);
            mainHandler.post(() -> {
                if (isDestroyedSafe || isFinishing()) {
                    return;
                }
                swipeRefresh.setRefreshing(false);
                switch (status) {
                    case UPDATED:
                        showUpdatedStatus();
                        webView.reload();
                        Toast.makeText(
                                MainActivity.this,
                                R.string.toast_updated,
                                Toast.LENGTH_LONG
                        ).show();
                        mainHandler.postDelayed(() -> {
                            if (!isDestroyedSafe && !isFinishing()) {
                                if (isNetworkAvailable()) {
                                    showOnlineStatus();
                                } else {
                                    showOfflineStatus();
                                }
                            }
                        }, 4000L);
                        break;
                    case UP_TO_DATE:
                        showOnlineStatus();
                        if (manual && availableRelease == null) {
                            Toast.makeText(
                                    MainActivity.this,
                                    R.string.toast_up_to_date,
                                    Toast.LENGTH_SHORT
                            ).show();
                        }
                        break;
                    case OFFLINE_OR_ERROR:
                        showOfflineStatus();
                        if (manual && availableRelease == null) {
                            Toast.makeText(
                                    MainActivity.this,
                                    R.string.toast_offline,
                                    Toast.LENGTH_SHORT
                            ).show();
                        }
                        break;
                }

                if (availableRelease != null
                        && (manual || availableRelease.forceUpdate || availableRelease.versionCode != lastPromptedVersionCode)) {
                    lastPromptedVersionCode = availableRelease.versionCode;
                    AppUpdateChecker.showUpdateDialog(
                            MainActivity.this,
                            availableRelease,
                            downloadExecutor,
                            mainHandler
                    );
                }
            });
        });
    }

    private void registerNetworkCallback() {
        if (connectivityManager == null) return;
        NetworkRequest request = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(@NonNull Network network) {
                mainHandler.post(() -> {
                    if (!isDestroyedSafe && !isFinishing()) {
                        triggerUpdateCheck(false);
                    }
                });
            }

            @Override
            public void onLost(@NonNull Network network) {
                mainHandler.post(() -> {
                    if (!isDestroyedSafe && !isFinishing() && !isNetworkAvailable()) {
                        showOfflineStatus();
                    }
                });
            }
        };
        try {
            connectivityManager.registerNetworkCallback(request, networkCallback);
        } catch (SecurityException | IllegalArgumentException ignored) {
            // Safe fallback if system rejects callback registration
        }
    }

    private void unregisterNetworkCallback() {
        if (connectivityManager != null && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (IllegalArgumentException ignored) {
                // Already unregistered
            }
            networkCallback = null;
        }
    }

    private boolean isNetworkAvailable() {
        if (connectivityManager == null) return false;
        Network active = connectivityManager.getActiveNetwork();
        if (active == null) return false;
        NetworkCapabilities caps = connectivityManager.getNetworkCapabilities(active);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    private void showOnlineStatus() {
        statusDot.setBackgroundResource(R.drawable.dot_online);
        statusText.setText(R.string.status_online);
    }

    private void showOfflineStatus() {
        statusDot.setBackgroundResource(R.drawable.dot_offline);
        statusText.setText(R.string.status_offline);
    }

    private void showCheckingStatus() {
        statusDot.setBackgroundResource(R.drawable.dot_syncing);
        statusText.setText(R.string.status_checking);
    }

    private void showUpdatedStatus() {
        statusDot.setBackgroundResource(R.drawable.dot_online);
        statusText.setText(R.string.status_updated);
    }

    private class HybridWebViewClient extends WebViewClient {

        @Nullable
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if (uri == null || !"GET".equalsIgnoreCase(request.getMethod())) {
                return super.shouldInterceptRequest(view, request);
            }

            String host = uri.getHost();
            String path = uri.getPath();
            if (host == null || !host.equalsIgnoreCase(WebCacheManager.BASE_HOST)) {
                return super.shouldInterceptRequest(view, request);
            }

            String relativePath = cacheManager.toSafeRelativePath(path);
            if (relativePath == null) {
                return super.shouldInterceptRequest(view, request);
            }

            // Let our native updater exclusively manage offline caching & OTA updates
            if (relativePath.equals("sw.js")) {
                return buildNoStoreResponse(
                        "application/javascript",
                        "utf-8",
                        cacheManager.openManagedServiceWorkerStub()
                );
            }

            InputStream stream = cacheManager.openLocalResource(relativePath);
            if (stream == null && isNetworkAvailable()) {
                stream = cacheManager.fetchAndCacheResource(relativePath);
            }

            if (stream != null) {
                String mime = WebCacheManager.guessMimeType(relativePath);
                String encoding = WebCacheManager.isTextMime(mime) ? "utf-8" : null;
                return buildNoStoreResponse(mime, encoding, stream);
            }

            return super.shouldInterceptRequest(view, request);
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if (uri == null) return false;

            String scheme = uri.getScheme();
            String host = uri.getHost();
            String path = uri.getPath();

            boolean isInternalAppUrl = ("https".equalsIgnoreCase(scheme))
                    && WebCacheManager.BASE_HOST.equalsIgnoreCase(host)
                    && cacheManager.toSafeRelativePath(path) != null;

            if (isInternalAppUrl) {
                return false;
            }

            // Open external links (WhatsApp, tel, mailto, external sites) in native apps
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, uri);
                startActivity(intent);
            } catch (ActivityNotFoundException ignored) {
                // No handler installed
            }
            return true;
        }

        private WebResourceResponse buildNoStoreResponse(
                String mimeType,
                @Nullable String encoding,
                InputStream data
        ) {
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store, no-cache, must-revalidate");
            headers.put("Pragma", "no-cache");
            headers.put("Access-Control-Allow-Origin", "*");
            return new WebResourceResponse(
                    mimeType,
                    encoding,
                    200,
                    "OK",
                    headers,
                    data
            );
        }
    }
}
