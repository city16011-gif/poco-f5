package com.delivery.assistant;

import android.Manifest;
import android.content.ContentResolver;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class MainActivity extends AppCompatActivity {

    private static volatile MainActivity overlayHost;
    private static volatile long lastExpandedOverlaySyncRequestMs = 0L;
    private static boolean overlaySyncInProgress = false;
    private static long overlaySyncGeneration = 0L;
    private static Runnable overlaySyncTimeoutRunnable;
    private static final long OVERLAY_SYNC_TIMEOUT_MS = 900L;
    private static String pendingOverlayPayload;
    // latestQueuedPayload 專門保存最新完整訂單快照；同步指令另行排隊。
    private static String latestQueuedPayload;
    private static String latestQueuedSyncCommand;
    private static volatile Context overlayApplicationContext;
    private static long lastOverlayWakeAttemptMs = 0L;
    private static final Object overlayActionLock = new Object();
    private static final ArrayDeque<OverlayAction> pendingOverlayActions = new ArrayDeque<>();
    private volatile boolean webPageReady = false;

    private static final class OverlayAction {
        final String action, id, stackId, subId;
        OverlayAction(String action, String id, String stackId, String subId) {
            this.action = action;
            this.id = id;
            this.stackId = stackId;
            this.subId = subId;
        }
    }

    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;
    private ContentObserver screenshotObserver;
    private volatile boolean screenshotObserverRegistered = false;
    private volatile long lastScreenshotObserverCallbackMs = 0L;
    private static volatile long lastRescanAttemptMs = 0L;
    private static final long RESCAN_INTERVAL_MS = 110_000L;
    private final Set<String> seenScreenshotIds = new HashSet<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // 亮屏時恢復 WebView，並補掃背景期間漏掉的截圖。
    private final BroadcastReceiver screenWakeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent != null ? intent.getAction() : null;
            if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)) {
                onScreenWokenUp();
            }
        }
    };
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final NativeOcr nativeOcr = new NativeOcr();
    // 背景補公里使用獨立 OCR 與佇列，不占用自動截圖／開單佇列。
    private final NativeOcr kmBackfillOcr = new NativeOcr();
    private final ExecutorService kmBackfillExecutor = Executors.newSingleThreadExecutor();
    private final Executor ocrCallbackExecutor = command -> mainHandler.post(command);
    private final AtomicLong activeOcrSessionId = new AtomicLong(0L);
    private long activityCreatedAtSec = 0L;

    private static final int REQUEST_OVERLAY_PERMISSION = 5502;

    public static void dispatchOverlayAction(android.content.Context context, String action, String id, String stackId, String subId) {
        MainActivity host = overlayHost;
        if (host == null || host.webView == null || !host.webPageReady) {
            synchronized (overlayActionLock) {
                pendingOverlayActions.addLast(new OverlayAction(action, id, stackId, subId));
            }
            try {
                Intent intent = new Intent(context, MainActivity.class);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                context.startActivity(intent);
            } catch (Exception ignored) {
            }
            return;
        }
        host.mainHandler.post(() -> host.executeOverlayAction(action, id, stackId, subId));
    }

    private void executeOverlayAction(String action, String id, String stackId, String subId) {
        if (webView == null || !webPageReady) {
            synchronized (overlayActionLock) {
                pendingOverlayActions.addLast(new OverlayAction(action, id, stackId, subId));
            }
            return;
        }
        boolean cancelAction = "cancel-single".equals(action) || "cancel-sub".equals(action);
        long cancelledSessionId = cancelAction ? cancelOcrSession() : activeOcrSessionId.get();
        String notifyCancel = cancelAction
                ? "if (window.onNativeOcrCancelled) window.onNativeOcrCancelled(" + cancelledSessionId + ");"
                : "";
        String js = "(function(){if(typeof window.handleNativeOverlayAction!=='function')return false;"
                + notifyCancel + "window.handleNativeOverlayAction("
                + org.json.JSONObject.quote(action) + ","
                + org.json.JSONObject.quote(id == null ? "" : id) + ","
                + org.json.JSONObject.quote(stackId == null ? "" : stackId) + ","
                + org.json.JSONObject.quote(subId == null ? "" : subId) + ");return true;})()";
        webView.evaluateJavascript(js, value -> {
            if (!"true".equals(value)) {
                webPageReady = false;
                synchronized (overlayActionLock) {
                    pendingOverlayActions.addFirst(new OverlayAction(action, id, stackId, subId));
                }
            }
        });
    }

    private void flushPendingOverlayActions() {
        if (!webPageReady || webView == null) return;
        while (true) {
            OverlayAction next;
            synchronized (overlayActionLock) {
                next = pendingOverlayActions.pollFirst();
            }
            if (next == null) return;
            executeOverlayAction(next.action, next.id, next.stackId, next.subId);
            if (!webPageReady) return;
        }
    }

    private long beginOcrSession() {
        return activeOcrSessionId.incrementAndGet();
    }

    private long cancelOcrSession() {
        return activeOcrSessionId.incrementAndGet();
    }

    public static void requestExpandedOverlaySync() {
        requestOverlaySync(true, null);
    }

    public static void requestBackgroundOverlaySync(android.content.Context context) {
        requestOverlaySync(false, context);
    }

    private static void requestOverlaySync(boolean resend, android.content.Context context) {
        String payload = resend
                ? "if (typeof window.syncNativeOverlay === 'function') window.syncNativeOverlay(false, true);"
                : "if (typeof window.syncNativeOverlay === 'function') window.syncNativeOverlay();";
        MainActivity host = overlayHost;
        boolean wakeHost = false;
        synchronized (MainActivity.class) {
            if (host == null || !host.webPageReady || host.webView == null) {
                pendingOverlayPayload = payload;
                long now = System.currentTimeMillis();
                if (context != null && now - lastOverlayWakeAttemptMs >= 5_000L) {
                    lastOverlayWakeAttemptMs = now;
                    wakeHost = true;
                }
            } else if (overlaySyncInProgress) {
                latestQueuedSyncCommand = payload;
                return;
            } else {
                pendingOverlayPayload = null;
            }
        }

        if (wakeHost) {
            try {
                Intent intent = new Intent(context, MainActivity.class);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                context.startActivity(intent);
            } catch (Exception ignored) {
            }
        }
        if (host == null || !host.webPageReady || host.webView == null) return;
        startOverlaySync(host, payload);
    }

    private static void startOverlaySync(MainActivity host, String payload) {
        final long syncGeneration;
        final Runnable timeoutRunnable;
        synchronized (MainActivity.class) {
            if (overlaySyncInProgress) {
                latestQueuedSyncCommand = payload;
                return;
            }
            if (host != overlayHost || !host.webPageReady || host.webView == null) {
                pendingOverlayPayload = payload;
                return;
            }
            overlaySyncInProgress = true;
            syncGeneration = ++overlaySyncGeneration;
            timeoutRunnable = () -> finishOverlaySync(syncGeneration);
            overlaySyncTimeoutRunnable = timeoutRunnable;
        }
        host.mainHandler.postDelayed(timeoutRunnable, OVERLAY_SYNC_TIMEOUT_MS);
        boolean posted = host.mainHandler.post(() -> {
            try {
                if (host.webView == null || !host.webPageReady) {
                    synchronized (MainActivity.class) {
                        pendingOverlayPayload = payload;
                    }
                    finishOverlaySync(syncGeneration);
                    return;
                }
                host.webView.evaluateJavascript(payload, value -> {
                    try {
                    } finally {
                        finishOverlaySync(syncGeneration);
                    }
                });
            } catch (Exception ignored) {
                finishOverlaySync(syncGeneration);
            }
        });
        if (!posted) finishOverlaySync(syncGeneration);
    }

    private static void finishOverlaySync(long syncGeneration) {
        Runnable timeoutRunnable;
        String nextPayload = null;
        String nextSnapshot = null;
        MainActivity host;
        synchronized (MainActivity.class) {
            if (!overlaySyncInProgress || syncGeneration != overlaySyncGeneration) return;
            overlaySyncInProgress = false;
            timeoutRunnable = overlaySyncTimeoutRunnable;
            overlaySyncTimeoutRunnable = null;
            host = overlayHost;
            if (latestQueuedSyncCommand != null) {
                if (host != null && host.webPageReady && host.webView != null) {
                    nextPayload = latestQueuedSyncCommand;
                } else {
                    pendingOverlayPayload = latestQueuedSyncCommand;
                }
                latestQueuedSyncCommand = null;
            } else if (pendingOverlayPayload != null && host != null && host.webPageReady && host.webView != null) {
                nextPayload = pendingOverlayPayload;
                pendingOverlayPayload = null;
            }
            if (latestQueuedPayload != null) {
                nextSnapshot = latestQueuedPayload;
                latestQueuedPayload = null;
            }
        }
        if (host != null && timeoutRunnable != null) {
            host.mainHandler.removeCallbacks(timeoutRunnable);
        }
        if (nextPayload != null && host != null) startOverlaySync(host, nextPayload);
        if (nextSnapshot != null) deliverBackgroundOverlaySnapshot(overlayApplicationContext, nextSnapshot);
    }

    private static void pushBackgroundOverlaySnapshot(Context context, String payload) {
        if (payload == null || payload.isEmpty()) return;
        String orderId = "";
        try {
            org.json.JSONObject snapshot = new org.json.JSONObject(payload);
            org.json.JSONArray orders = snapshot.optJSONArray("orders");
            if (orders != null && orders.length() > 0) {
                org.json.JSONObject first = orders.optJSONObject(0);
                if (first != null) orderId = first.optString("id", "");
            }
        } catch (Exception ignored) {
        }
        Context appContext = context != null ? context.getApplicationContext() : overlayApplicationContext;
        synchronized (MainActivity.class) {
            if (appContext != null) overlayApplicationContext = appContext;
        }
        if (!orderId.isEmpty()) {
            MainActivity host = overlayHost;
            Log.d("OVERLAY_PUSH", "open orderId=" + orderId
                    + " serviceInstanceNull=" + !FloatingOverlayService.isRunning()
                    + " hostNull=" + (host == null)
                    + " webReady=" + (host != null && host.webPageReady));
        }
        // 新單完整快照直接走原生背景喚醒，不等待 Activity／WebView 同步鎖。
        deliverBackgroundOverlaySnapshot(appContext, payload);
    }

    private static void deliverBackgroundOverlaySnapshot(Context context, String payload) {
        if (payload == null || payload.isEmpty()) return;
        Context appContext = context != null ? context.getApplicationContext() : overlayApplicationContext;
        if (appContext == null) return;
        FloatingOverlayService.pushBackgroundSnapshot(appContext, payload);
    }

    private static void flushPendingOverlaySync() {
        MainActivity host = overlayHost;
        if (host == null || !host.webPageReady || host.webView == null) return;
        String payload = null;
        synchronized (MainActivity.class) {
            if (overlaySyncInProgress) return;
            if (latestQueuedSyncCommand != null) {
                payload = latestQueuedSyncCommand;
                latestQueuedSyncCommand = null;
            } else if (pendingOverlayPayload != null) {
                payload = pendingOverlayPayload;
                pendingOverlayPayload = null;
            }
        }
        if (payload != null) startOverlaySync(host, payload);
    }

    public static void requestScreenshotRescanIfStale() {
        MainActivity host = overlayHost;
        if (host == null) {
            FloatingOverlayService.restoreLatestSnapshotIfRunning();
            return;
        }
        long now = System.currentTimeMillis();
        long lastCallback = host.lastScreenshotObserverCallbackMs;
        if (lastCallback > 0L && now - lastCallback < RESCAN_INTERVAL_MS) return;
        synchronized (MainActivity.class) {
            if (now - lastRescanAttemptMs < RESCAN_INTERVAL_MS) return;
            lastRescanAttemptMs = now;
        }
        if (!host.hasImageReadPermission()) return;
        if (host.screenshotObserver == null || !host.screenshotObserverRegistered) {
            host.registerScreenshotObserverIfPermitted();
        }
        final long generation = host.activeOcrSessionId.get();
        try {
            host.ioExecutor.execute(() -> host.checkLatestScreenshotAndPush(null, generation));
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    public static void setOverlayActive(boolean active) {
        MainActivity host = overlayHost;
        if (host == null || host.webView == null) return;
        String js = "if (window.setNativeOverlayActive) window.setNativeOverlayActive(" + active + ");";
        host.mainHandler.post(() -> {
            if (host.webView != null) host.webView.evaluateJavascript(js, null);
        });
    }

    private void startFloatingOverlay(String payload) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) return;
        if (FloatingOverlayService.updateIfRunning(payload)) {
            return;
        }
        Intent service = new Intent(this, FloatingOverlayService.class);
        service.putExtra(FloatingOverlayService.EXTRA_PAYLOAD, payload == null ? "{}" : payload);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(service);
            else startService(service);
        } catch (Exception e) {
            setOverlayActive(false);
            Toast.makeText(this, "懸浮服務啟動失敗：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private final ActivityResultLauncher<Intent> overlayPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "懸浮窗權限已開啟", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "尚未開啟懸浮窗權限，懸浮球目前無法跨 APP 顯示", Toast.LENGTH_LONG).show();
                }
            });

    public void openOverlayPermissionPrompt() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)) {
            return;
        }
        Intent intent = new Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getPackageName())
        );
        overlayPermissionLauncher.launch(intent);
    }

    private void checkOverlayPermissionOnStartup() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("需要懸浮窗權限")
                .setMessage("若要讓懸浮球顯示在 Uber Eats 等其他 APP 上方，請允許「顯示在其他 APP 上層」。")
                .setNegativeButton("稍後", (dialog, which) ->
                        Toast.makeText(this, "尚未授權，懸浮球目前只能在外送助手內顯示", Toast.LENGTH_LONG).show())
                .setPositiveButton("前往設定", (dialog, which) -> openOverlayPermissionPrompt())
                .show();
    }

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                registerScreenshotObserverIfPermitted();
                mainHandler.postDelayed(this::checkOverlayPermissionOnStartup, 400);
            });

    private final ActivityResultLauncher<Intent> fileChooserLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (filePathCallback == null) return;
                Uri[] results = null;
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    String dataString = result.getData().getDataString();
                    if (dataString != null) {
                        results = new Uri[]{Uri.parse(dataString)};
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overlayHost = this;
        overlayApplicationContext = getApplicationContext();
        activityCreatedAtSec = System.currentTimeMillis() / 1000L;
        // 同一輪連續截圖共用 OCR session；只有取消／送達流程才使 session 失效。
        activeOcrSessionId.compareAndSet(0L, 1L);
        nativeOcr.warmup(ocrCallbackExecutor);

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF0B0F17);
        setContentView(webView);

        configureWebView();
        requestRequiredPermissions();
        webView.loadUrl("file:///android_asset/index.html");

        IntentFilter screenWakeFilter = new IntentFilter();
        screenWakeFilter.addAction(Intent.ACTION_SCREEN_ON);
        screenWakeFilter.addAction(Intent.ACTION_USER_PRESENT);
        ContextCompat.registerReceiver(
                this,
                screenWakeReceiver,
                screenWakeFilter,
                ContextCompat.RECEIVER_EXPORTED
        );
    }

    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.addJavascriptInterface(new NativeBridge(), "AndroidBridge");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                webPageReady = true;
                registerScreenshotObserverIfPermitted();
                view.evaluateJavascript("if (window.syncNativeOverlay) window.syncNativeOverlay();", null);
                flushPendingOverlaySync();
                flushPendingOverlayActions();
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams fileChooserParams) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("image/*");
                try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, "選擇小白卡截圖"));
                } catch (Exception e) {
                    filePathCallback = null;
                    Toast.makeText(MainActivity.this, "無法開啟相簿，請手動選擇", Toast.LENGTH_SHORT).show();
                    return false;
                }
                return true;
            }
        });
    }

    private void requestRequiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionLauncher.launch(new String[]{
                    Manifest.permission.READ_MEDIA_IMAGES
            });
        } else {
            permissionLauncher.launch(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE
            });
        }
    }

    private boolean hasImageReadPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void registerScreenshotObserverIfPermitted() {
        if (screenshotObserver != null || !hasImageReadPermission()) return;
        seedExistingScreenshotIds();

        screenshotObserver = new ContentObserver(mainHandler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                android.util.Log.d("OCR_OBS", "screenshot trigger entered; runningInstance=" + FloatingOverlayService.isRunning());
                super.onChange(selfChange, uri);
                lastScreenshotObserverCallbackMs = System.currentTimeMillis();
                long generation = activeOcrSessionId.get();
                ioExecutor.execute(() -> checkLatestScreenshotAndPush(uri, generation));
            }
        };
        getContentResolver().registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                screenshotObserver
        );
        screenshotObserverRegistered = true;
        lastScreenshotObserverCallbackMs = System.currentTimeMillis();
    }

    private void onScreenWokenUp() {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.onResume();
                webView.resumeTimers();
            }
            ensureScreenshotObserverAlive();
            scanRecentScreenshotsSince(System.currentTimeMillis() - 150_000L);
            flushPendingAutoScreenshot();
        });
    }

    private void ensureScreenshotObserverAlive() {
        if (!hasImageReadPermission()) return;
        if (screenshotObserver == null) {
            registerScreenshotObserverIfPermitted();
            return;
        }
        if (!screenshotObserverRegistered) {
            try {
                getContentResolver().registerContentObserver(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        true,
                        screenshotObserver
                );
                screenshotObserverRegistered = true;
                lastScreenshotObserverCallbackMs = System.currentTimeMillis();
            } catch (Exception ignored) {
            }
        }
    }

    private void scanRecentScreenshotsSince(long sinceMs) {
        if (!hasImageReadPermission()) return;
        final long generation = activeOcrSessionId.get();
        final long sinceSeconds = Math.max(0L, sinceMs / 1000L);
        try {
            ioExecutor.execute(() -> {
                ContentResolver resolver = getContentResolver();
                Uri collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                String[] projection = new String[]{
                        MediaStore.Images.Media._ID,
                        MediaStore.Images.Media.DISPLAY_NAME,
                        MediaStore.Images.Media.RELATIVE_PATH,
                        MediaStore.Images.Media.DATE_ADDED
                };
                String selection = MediaStore.Images.Media.DATE_ADDED + " >= ?";
                String[] selectionArgs = new String[]{String.valueOf(sinceSeconds)};
                String sortOrder = MediaStore.Images.Media._ID + " ASC";

                try (Cursor cursor = resolver.query(collection, projection, selection, selectionArgs, sortOrder)) {
                    if (cursor == null) return;
                    int idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID);
                    int nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME);
                    int pathCol = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH);
                    while (cursor.moveToNext()) {
                        if (generation != activeOcrSessionId.get()) return;
                        String id = cursor.getString(idCol);
                        String name = cursor.getString(nameCol);
                        String relPath = pathCol >= 0 ? cursor.getString(pathCol) : "";
                        boolean looksLikeScreenshot =
                                (name != null && (name.toLowerCase().contains("screenshot")
                                        || name.contains("截圖") || name.contains("螢幕擷取")))
                                || (relPath != null && (relPath.toLowerCase().contains("screenshot")
                                        || relPath.contains("截圖")));
                        if (id == null || seenScreenshotIds.contains(id) || !looksLikeScreenshot) continue;

                        Uri imageUri = Uri.withAppendedPath(collection, id);
                        String dataUrl = uriToDataUrl(resolver, imageUri);
                        if (dataUrl != null && !dataUrl.isEmpty()
                                && generation == activeOcrSessionId.get()) {
                            pushScreenshotToWebView(
                                    dataUrl,
                                    name != null ? name : "screenshot.png",
                                    generation,
                                    id
                            );
                        }
                    }
                } catch (Exception ignored) {
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private void flushPendingAutoScreenshot() {
        mainHandler.post(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "if (typeof window.flushPendingAutoScreenshot === 'function') window.flushPendingAutoScreenshot();",
                        null
                );
            }
        });
    }

    private void seedExistingScreenshotIds() {
        ioExecutor.execute(() -> {
            ContentResolver resolver = getContentResolver();
            Uri collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            String[] projection = new String[]{MediaStore.Images.Media._ID};
            String sortOrder = MediaStore.Images.Media._ID + " DESC";
            try (Cursor cursor = resolver.query(collection, projection, null, null, sortOrder)) {
                if (cursor != null) {
                    int count = 0;
                    int idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID);
                    while (cursor.moveToNext() && count < 30) {
                        seenScreenshotIds.add(cursor.getString(idCol));
                        count++;
                    }
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void checkLatestScreenshotAndPush(Uri changedUri, long generation) {
        if (generation != activeOcrSessionId.get() || !hasImageReadPermission()) return;
        ContentResolver resolver = getContentResolver();
        Uri collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String[] projection = new String[]{
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.RELATIVE_PATH,
                MediaStore.Images.Media.DATE_ADDED
        };
        String selection = MediaStore.Images.Media.DATE_ADDED + " >= ?";
        String[] selectionArgs = new String[]{String.valueOf(Math.max(0L, activityCreatedAtSec - 5L))};
        String sortOrder = MediaStore.Images.Media._ID + " DESC";

        try (Cursor cursor = resolver.query(collection, projection, selection, selectionArgs, sortOrder)) {
            if (cursor == null || !cursor.moveToFirst()) return;
            String id = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID));
            String name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME));
            int relIdx = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH);
            String relPath = relIdx >= 0 ? cursor.getString(relIdx) : "";

            boolean looksLikeScreenshot =
                    (name != null && (name.toLowerCase().contains("screenshot") || name.contains("截圖") || name.contains("螢幕擷取")))
                            || (relPath != null && (relPath.toLowerCase().contains("screenshot") || relPath.contains("截圖")));

            if (!looksLikeScreenshot && changedUri == null) return;
            if (id == null || seenScreenshotIds.contains(id)) return;

            // 同一輪中的每張新截圖沿用 session，避免後拍截圖讓前一張辨識結果失效。
            long ocrSessionId = generation;
            // 查詢與讀圖固定使用同一個 MediaStore collection URI。
            Uri imageUri = Uri.withAppendedPath(collection, id);
            String dataUrl = uriToDataUrl(resolver, imageUri);
            if (dataUrl != null && !dataUrl.isEmpty()
                    && ocrSessionId == activeOcrSessionId.get()) {
                pushScreenshotToWebView(dataUrl, name != null ? name : "screenshot.png", ocrSessionId, id);
            }
        } catch (Exception ignored) {
        }
    }

    private String uriToDataUrl(ContentResolver resolver, Uri uri) {
        try (InputStream in = resolver.openInputStream(uri);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) return null;
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) != -1) {
                out.write(buf, 0, len);
            }
            String b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
            return "data:image/png;base64," + b64;
        } catch (Exception e) {
            return null;
        }
    }

    private void pushScreenshotToWebView(String dataUrl, String fileName, long generation, String screenshotId) {
        if (dataUrl == null || generation != activeOcrSessionId.get()) return;
        int comma = dataUrl.indexOf(',');
        if (comma < 0) return;
        Bitmap bitmap = null;
        try {
            byte[] bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
            bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        } catch (Exception ignored) {
        }
        if (bitmap == null) return;
        final Bitmap source = bitmap;
        // ioExecutor 逐張等待 OCR 完成，確保連續截圖依拍攝順序送入 WebView。
        CountDownLatch completed = new CountDownLatch(1);
        nativeOcr.recognize(source, ocrCallbackExecutor, (rawText, croppedDataUrl) -> {
            try {
                if (!source.isRecycled()) source.recycle();
                if (generation != activeOcrSessionId.get()) return;
                // 即使原生 OCR 沒讀到文字，也必須先把原始截圖送到 WebView，讓辨識框顯示圖片並可手動補填。
                deliverScreenshotToWebView(dataUrl, fileName, rawText, generation, croppedDataUrl, screenshotId);
            } finally {
                completed.countDown();
            }
        });
        try {
            completed.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void deliverScreenshotToWebView(String dataUrl, String fileName, String nativeOcrText, long generation, String croppedDataUrl, String screenshotId) {
        mainHandler.post(() -> {
            if (webView == null || generation != activeOcrSessionId.get()) return;
            String safeName = org.json.JSONObject.quote(fileName == null ? "screenshot.png" : fileName);
            String safeData = org.json.JSONObject.quote(dataUrl);
            String safeOcr = org.json.JSONObject.quote(nativeOcrText == null ? "" : nativeOcrText);
            String safeCrop = org.json.JSONObject.quote(croppedDataUrl == null ? "" : croppedDataUrl);
            String js = "(function(){if (typeof window.handleAutoScreenshot !== 'function') return false;" +
                    "window.handleAutoScreenshot(" + safeData + ", { fileName: " + safeName +
                    ", nativeOcrText: " + safeOcr + ", nativeOcrCropDataUrl: " + safeCrop +
                    ", sessionId: " + generation + " });return true;})()";
            webView.evaluateJavascript(js, value -> {
                if ("true".equals(value) && screenshotId != null) {
                    seenScreenshotIds.add(screenshotId);
                }
            });
        });
    }

    private void recognizeManualImage(String dataUrl, String requestId, long sessionId) {
        if (dataUrl == null || requestId == null || sessionId != activeOcrSessionId.get()) return;
        ioExecutor.execute(() -> {
            Bitmap bitmap = null;
            try {
                int comma = dataUrl.indexOf(',');
                if (comma < 0) throw new IllegalArgumentException("Invalid image data");
                byte[] bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
                bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            } catch (Exception ignored) {
            }
            if (bitmap == null) {
                deliverManualOcrResult(requestId, sessionId, "", null);
                return;
            }
            if (sessionId != activeOcrSessionId.get()) {
                if (!bitmap.isRecycled()) bitmap.recycle();
                return;
            }
            final Bitmap source = bitmap;
            nativeOcr.recognize(source, ocrCallbackExecutor, (rawText, croppedDataUrl) -> {
                if (!source.isRecycled()) source.recycle();
                if (sessionId != activeOcrSessionId.get()) return;
                deliverManualOcrResult(requestId, sessionId, rawText, croppedDataUrl);
            });
        });
    }

    private void deliverManualOcrResult(String requestId, long sessionId, String rawText, String croppedDataUrl) {
        mainHandler.post(() -> {
            if (webView == null || requestId == null || sessionId != activeOcrSessionId.get()) return;
            String safeId = org.json.JSONObject.quote(requestId);
            String safeSessionId = String.valueOf(sessionId);
            String safeText = org.json.JSONObject.quote(rawText == null ? "" : rawText);
            String safeCrop = org.json.JSONObject.quote(croppedDataUrl == null ? "" : croppedDataUrl);
            webView.evaluateJavascript(
                    "if (typeof window.handleManualNativeOcr === 'function') {" +
                    "window.handleManualNativeOcr(" + safeId + "," + safeSessionId + "," + safeText + "," + safeCrop + ");}",
                    null
            );
        });
    }

    public class NativeBridge {
        @JavascriptInterface
        public long beginOcrSession() {
            return MainActivity.this.beginOcrSession();
        }

        @JavascriptInterface
        public long cancelOcrSession() {
            return MainActivity.this.cancelOcrSession();
        }

        @JavascriptInterface
        public void recognizeManualImage(String dataUrl, String requestId, long sessionId) {
            MainActivity.this.recognizeManualImage(dataUrl, requestId, sessionId);
        }

        @JavascriptInterface
        public void updateOverlay(String payload) {
            pushBackgroundOverlaySnapshot(MainActivity.this, payload);
        }

        @JavascriptInterface
        public void updateOverlayDynamic(String payload) {
            FloatingOverlayService.updateDynamicIfRunning(payload);
        }

        @JavascriptInterface
        public void recognizeBackgroundKm(String dataUrl, String orderId, String stackId, String subId, long sessionId) {
            if (dataUrl == null || dataUrl.isEmpty() || sessionId != activeOcrSessionId.get()) return;
            try {
                kmBackfillExecutor.execute(() -> {
                    Bitmap bitmap = null;
                    try {
                        int comma = dataUrl.indexOf(',');
                        if (comma < 0) return;
                        byte[] bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
                        bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    } catch (Exception ignored) {
                    }
                    if (bitmap == null) return;
                    final Bitmap source = bitmap;
                    if (sessionId != activeOcrSessionId.get()) {
                        if (!source.isRecycled()) source.recycle();
                        return;
                    }
                    kmBackfillOcr.recognizeKmOnly(source, ocrCallbackExecutor, km -> {
                        if (!source.isRecycled()) source.recycle();
                        if (km <= 0 || sessionId != activeOcrSessionId.get() || webView == null) return;
                        String safeOrderId = org.json.JSONObject.quote(orderId == null ? "" : orderId);
                        String safeStackId = org.json.JSONObject.quote(stackId == null ? "" : stackId);
                        String safeSubId = org.json.JSONObject.quote(subId == null ? "" : subId);
                        String js = "if(window.handleBackgroundKmResult)window.handleBackgroundKmResult("
                                + safeOrderId + "," + safeStackId + "," + safeSubId + ","
                                + km + "," + sessionId + ");";
                        webView.evaluateJavascript(js, null);
                    });
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
        }

        @JavascriptInterface
        public void updateOverlayKm(String orderId, String stackId, String subId, double km) {
            FloatingOverlayService.updateKmIfRunning(orderId, stackId, subId, km);
        }

        @JavascriptInterface
        public String saveBackupFile(String fileName, String jsonContent) {
            Uri savedUri = null;
            boolean createdNew = false;
            String folder = android.os.Environment.DIRECTORY_DOCUMENTS;
            String safeName = (fileName == null || fileName.trim().isEmpty())
                    ? "外送專法助手_已結算歷史備份.json"
                    : fileName.replaceAll("[\\\\/:*?\\\"<>|]", "_");
            Uri collection = MediaStore.Files.getContentUri("external");
            try {
                if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
                    return "儲存失敗：此 Android 版本不支援自動寫入 Documents 資料夾";
                }
                String selection = MediaStore.Files.FileColumns.DISPLAY_NAME + " = ? AND "
                        + MediaStore.Files.FileColumns.RELATIVE_PATH + " = ?";
                String[] selectionArgs = new String[]{safeName, folder + "/"};
                try (Cursor cursor = getContentResolver().query(
                        collection,
                        new String[]{MediaStore.Files.FileColumns._ID},
                        selection,
                        selectionArgs,
                        MediaStore.Files.FileColumns._ID + " DESC")) {
                    if (cursor != null && cursor.moveToFirst()) {
                        long id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID));
                        savedUri = Uri.withAppendedPath(collection, String.valueOf(id));
                    }
                }

                if (savedUri == null) {
                    android.content.ContentValues values = new android.content.ContentValues();
                    values.put(MediaStore.Files.FileColumns.DISPLAY_NAME, safeName);
                    values.put(MediaStore.Files.FileColumns.MIME_TYPE, "application/json");
                    values.put(MediaStore.Files.FileColumns.RELATIVE_PATH, folder);
                    savedUri = getContentResolver().insert(collection, values);
                    createdNew = true;
                }
                if (savedUri == null) return "儲存失敗：無法建立檔案";
                try (java.io.OutputStream output = getContentResolver().openOutputStream(savedUri, "wt")) {
                    if (output == null) throw new java.io.IOException("無法開啟輸出串流");
                    output.write((jsonContent == null ? "" : jsonContent).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    output.flush();
                }
                return folder + "/" + safeName;
            } catch (Exception e) {
                if (createdNew && savedUri != null) {
                    try { getContentResolver().delete(savedUri, null, null); } catch (Exception ignored) {}
                }
                return "儲存失敗：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        }

        @JavascriptInterface
        public String saveMonthlyArchive(String fileName, String jsonContent) {
            Uri savedUri = null;
            String folder = android.os.Environment.DIRECTORY_DOWNLOADS + "/外送助手月統計";
            String safeName = (fileName == null || fileName.trim().isEmpty())
                    ? "月統計.json"
                    : fileName.replaceAll("[\\\\/:*?\\\"<>|]", "_");
            try {
                android.content.ContentValues values = new android.content.ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, safeName);
                values.put(MediaStore.Downloads.MIME_TYPE, "application/json");
                values.put(MediaStore.Downloads.RELATIVE_PATH, folder);
                savedUri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (savedUri == null) return "儲存失敗：無法建立檔案";

                try (java.io.OutputStream output = getContentResolver().openOutputStream(savedUri)) {
                    if (output == null) throw new java.io.IOException("無法開啟輸出串流");
                    output.write((jsonContent == null ? "" : jsonContent).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    output.flush();
                }
                return folder + "/" + safeName;
            } catch (Exception e) {
                if (savedUri != null) {
                    try { getContentResolver().delete(savedUri, null, null); } catch (Exception ignored) {}
                }
                return "儲存失敗：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        }

        @JavascriptInterface
        public void requestManualFallback(String reason) {
            mainHandler.post(() -> {
                if (reason != null && !reason.isEmpty()) {
                    Toast.makeText(MainActivity.this, reason, Toast.LENGTH_SHORT).show();
                }
            });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        FloatingOverlayService.setAppVisible(true);
        setOverlayActive(false);
        if (webView != null) {
            webView.postDelayed(() -> webView.evaluateJavascript(
                    "if (window.syncNativeOverlay) window.syncNativeOverlay();", null), 250);
        }
    }

    @Override
    protected void onPause() {
        FloatingOverlayService.setAppVisible(false);
        setOverlayActive(true);
        startFloatingOverlay("{}");
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        try {
            unregisterReceiver(screenWakeReceiver);
        } catch (Exception ignored) {
        }
        if (screenshotObserver != null) {
            try {
                getContentResolver().unregisterContentObserver(screenshotObserver);
            } catch (Exception ignored) {
            }
            screenshotObserver = null;
        }
        screenshotObserverRegistered = false;
        ioExecutor.shutdownNow();
        kmBackfillExecutor.shutdownNow();
        nativeOcr.close();
        kmBackfillOcr.close();
        webPageReady = false;
        if (overlayHost == this) overlayHost = null;
        super.onDestroy();
    }
}
