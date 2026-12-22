package com.delivery.assistant;

import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.util.Base64;
import android.util.Log;
import androidx.core.content.ContextCompat;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.text.SpannableString;
import android.text.style.ForegroundColorSpan;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

public class FloatingOverlayService extends Service {
    private static volatile FloatingOverlayService runningInstance;
    private static final AtomicReference<String> pendingImmediatePayload = new AtomicReference<>();
    private static final Map<String, JSONObject> pendingImages = new ConcurrentHashMap<>();
    private static volatile boolean appVisible = true;
    private static volatile long lastScreenshotEventMs = 0L;
    private final ConcurrentLinkedQueue<Uri> pendingScreenshotEvents = new ConcurrentLinkedQueue<>();

    private ContentObserver screenshotObserver;
    private boolean screenshotObserverRegistered = false;
    private long lastScreenshotRebindMs = 0L;
    private BroadcastReceiver screenWakeReceiver;

    // 截圖讀取與 ML Kit OCR 全部由常駐前景服務執行，不依賴 MainActivity 存活。
    private final NativeOcr backgroundOcr = new NativeOcr();
    private final ExecutorService backgroundOcrExecutor = Executors.newSingleThreadExecutor();
    private final Set<String> backgroundOcrInFlight = ConcurrentHashMap.newKeySet();
    private final Set<String> backgroundOcrProcessed = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<BackgroundOcrResult> pendingBackgroundOcrResults =
            new ConcurrentLinkedQueue<>();

    private static final class BackgroundOcrResult {
        final String dataUrl;
        final String fileName;
        final String rawText;
        final String croppedDataUrl;
        final String screenshotId;
        final String imageUri;
        BackgroundOcrResult(String dataUrl, String fileName, String rawText,
                            String croppedDataUrl, String screenshotId, String imageUri) {
            this.dataUrl = dataUrl;
            this.fileName = fileName;
            this.rawText = rawText;
            this.croppedDataUrl = croppedDataUrl;
            this.screenshotId = screenshotId;
            this.imageUri = imageUri;
        }
    }

    public static void setAppVisible(boolean visible) {
        appVisible = visible;
        FloatingOverlayService service = runningInstance;
        if (service != null) {
            service.handler.post(() -> {
                if (service.root == null) return;
                if (visible) {
                    service.root.setVisibility(View.GONE);
                } else {
                    service.refreshScreenMetrics();
                    if (service.ordersDirty || service.payloadDirty) {
                        if (service.expanded) {
                            service.renderOverlay();
                        } else {
                            service.applyBallQuickState(service.latestPayload);
                        }
                    }
                    service.root.setVisibility(View.VISIBLE);
                    service.syncWindowLayoutIfNeeded();
                }
            });
        }
    }

    public static void flashCountNow(int countValue, boolean hasStack, boolean hasCash) {
        FloatingOverlayService service = runningInstance;
        if (service == null) return;
        service.handler.post(() -> service.applyImmediateCount(countValue, hasStack, hasCash));
    }

    private static final String CHANNEL_ID = "delivery_overlay_channel";
    private static final int NOTIFICATION_ID = 5505;
    public static final String EXTRA_PAYLOAD = "overlay_payload";
    public static final String ACTION_ENSURE_VISIBLE =
            "com.delivery.assistant.ACTION_ENSURE_VISIBLE";
    private static final String SNAPSHOT_PREFS = "floating_overlay_snapshot";
    private static final String SNAPSHOT_KEY = "latest_payload";
    private static final String SERVICE_STATE_PREFS = "floating_overlay_service_state";
    private static final String SERVICE_ALIVE_KEY = "alive";

    private WindowManager windowManager;
    private WindowManager.LayoutParams windowParams;
    private DragRootLayout root;
    private boolean isAddedToWindow = false;
    private LinearLayout header;
    private LinearLayout content;
    private ScrollView scroll;
    private TextView title;
    private TextView count;
    private TextView ballLawDiff;
    private LinearLayout panelHeader;
    private TextView panelStackBadge;
    private boolean expanded = false;
    private boolean foregroundStarted = false;
    private boolean ordersDirty = false;
    private boolean payloadDirty = false;
    private int lastAppliedExpanded = -1;
    private int cachedScreenW = 0;
    private int cachedScreenH = 0;

    private GradientDrawable cachedBallBg;
    private GradientDrawable cachedBallLawDiffBg;
    private GradientDrawable cachedPanelBg;
    private Boolean lastBallHasStack = null;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean dragUpdatePosted = false;
    private int pendingDragX;
    private int pendingDragY;
    private final Runnable applyPendingDrag = () -> {
        dragUpdatePosted = false;
        if (root == null || windowManager == null || windowParams == null) return;
        windowParams.x = pendingDragX;
        windowParams.y = pendingDragY;
        try { windowManager.updateViewLayout(root, windowParams); } catch (Exception ignored) {}
    };

    private final List<TimerLabel> timerLabels = new ArrayList<>();
    private final Map<String, TextView> lawDiffViews = new HashMap<>();
    private final Map<String, ImageView> cropThumbnailViews = new HashMap<>();
    private final List<String> renderedOrderKeys = new ArrayList<>();
    private final Map<String, String> renderedOrderSnapshots = new HashMap<>();
    private final Set<String> lockedImageKeys = new HashSet<>();
    private final ExecutorService imageDecodeExecutor = Executors.newSingleThreadExecutor();
    // 球體與小卡各自接收、排序資料；只有最後更新 Android 畫面時才交回主執行緒。
    private final ExecutorService bubbleReceiveExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService cardReceiveExecutor = Executors.newSingleThreadExecutor();
    private JSONObject latestPayload = new JSONObject();
    private volatile JSONObject lastBubbleSnapshot = new JSONObject();
    private volatile JSONObject lastCardSnapshot = new JSONObject();
    private final Map<String, JSONObject> lastBubbleImages = new ConcurrentHashMap<>();
    private final Map<String, JSONObject> lastCardImages = new ConcurrentHashMap<>();
    private long latestSnapshotVersion = -1L;
    private long latestSnapshotSessionId = -1L;

    private void saveLatestSnapshot() {
        getSharedPreferences(SNAPSHOT_PREFS, MODE_PRIVATE)
                .edit()
                .putString(SNAPSHOT_KEY, latestPayload.toString())
                .apply();
    }

    private void restoreLatestSnapshot() {
        if (latestPayload.length() > 0) return;
        String raw = getSharedPreferences(SNAPSHOT_PREFS, MODE_PRIVATE)
                .getString(SNAPSHOT_KEY, null);
        if (raw == null || raw.trim().isEmpty()) return;
        try {
            JSONObject restored = new JSONObject(raw);
            latestPayload = restored;
            latestSnapshotVersion = restored.optLong("version", -1L);
            latestSnapshotSessionId = restored.optLong("sessionId", -1L);
            payloadDirty = true;
            ordersDirty = true;
            if (!appVisible) {
                applyBallQuickState(latestPayload);
                if (expanded) renderOverlay();
            }
        } catch (Exception ignored) {
        }
    }

    public static void restoreLatestSnapshotIfRunning() {
        FloatingOverlayService service = runningInstance;
        if (service != null) {
            service.handler.post(service::restoreLatestSnapshot);
        }
    }

    private final Runnable screenshotHeartbeat = new Runnable() {
        @Override public void run() {
            MainActivity.requestScreenshotRescanIfStale();
            handler.postDelayed(this, 45_000L);
        }
    };

    private final Runnable overlaySyncHeartbeat = new Runnable() {
        @Override public void run() {
            if (!appVisible) {
                try { MainActivity.requestBackgroundOverlaySync(FloatingOverlayService.this); } catch (Exception ignored) {}
            }
            handler.postDelayed(this, 1_000L);
        }
    };

    private static class TimerLabel {
        final TextView view;
        final long start;
        TimerLabel(TextView view, long start) { this.view = view; this.start = start; }
    }

    private static class DragRootLayout extends LinearLayout {
        private View.OnTouchListener dragTouchListener;
        private MotionEvent dragDownEvent;
        private float downX;
        private float downY;
        private int touchSlop;
        private boolean dragEnabled;
        private boolean dragging;
        private int maxHeightPx;

        DragRootLayout(Context context) {
            super(context);
            touchSlop = Math.round(7f * getResources().getDisplayMetrics().density);
        }

        void setDragTouchListener(View.OnTouchListener listener) {
            dragTouchListener = listener;
        }

        void setDragEnabled(boolean enabled) {
            dragEnabled = enabled;
            if (!enabled) resetDrag();
        }

        private void resetDrag() {
            dragging = false;
            if (dragDownEvent != null) {
                dragDownEvent.recycle();
                dragDownEvent = null;
            }
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                resetDrag();
                downX = event.getX();
                downY = event.getY();
                dragDownEvent = MotionEvent.obtain(event);
                return false;
            }
            if (action == MotionEvent.ACTION_MOVE && dragEnabled && !dragging) {
                // 展開卡片只允許從最上方標題列拖曳；訂單按鈕與清單滑動
                // 不交給外層攔截，避免子 View 收到 CANCEL 而無法點擊。
                View dragHandle = getChildAt(0);
                boolean startedOnDragHandle = dragHandle != null
                        && dragHandle.getVisibility() == View.VISIBLE
                        && downY >= dragHandle.getTop()
                        && downY <= dragHandle.getBottom();
                if (!startedOnDragHandle) return false;

                float dx = event.getX() - downX;
                float dy = event.getY() - downY;
                if (Math.hypot(dx, dy) > touchSlop) {
                    dragging = true;
                    if (dragTouchListener != null && dragDownEvent != null) {
                        dragTouchListener.onTouch(this, dragDownEvent);
                    }
                    return true;
                }
            }
            return dragging;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (!dragging || dragTouchListener == null) return false;
            dragTouchListener.onTouch(this, event);
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                resetDrag();
            }
            return true;
        }

        void setMaxHeightPx(int heightPx) {
            int next = Math.max(1, heightPx);
            if (maxHeightPx == next) return;
            maxHeightPx = next;
            requestLayout();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (maxHeightPx > 0) {
                int size = MeasureSpec.getSize(heightMeasureSpec);
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                if (mode == MeasureSpec.UNSPECIFIED || size > maxHeightPx) {
                    heightMeasureSpec = MeasureSpec.makeMeasureSpec(
                            maxHeightPx, MeasureSpec.AT_MOST);
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }

    private static class MaxHeightScrollView extends ScrollView {
        private int maxHeightPx;

        MaxHeightScrollView(Context context) {
            super(context);
        }

        void setMaxHeightPx(int heightPx) {
            int next = Math.max(1, heightPx);
            if (maxHeightPx == next) return;
            maxHeightPx = next;
            requestLayout();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (maxHeightPx > 0) {
                int size = MeasureSpec.getSize(heightMeasureSpec);
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                if (mode == MeasureSpec.UNSPECIFIED || size > maxHeightPx) {
                    heightMeasureSpec = MeasureSpec.makeMeasureSpec(
                            maxHeightPx, MeasureSpec.AT_MOST);
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }

    private static String imageBufferKey(String orderId) {
        return orderId;
    }

    public static boolean isRunning() {
        return runningInstance != null;
    }

    public static long getLastScreenshotEventMs() {
        return lastScreenshotEventMs;
    }

    public static void ensureScreenshotObserverRegistered() {
        FloatingOverlayService service = runningInstance;
        if (service != null) service.handler.post(service::registerScreenshotObserverIfPermitted);
    }

    public static void requestScreenshotObserverRebind(String reason) {
        FloatingOverlayService service = runningInstance;
        if (service == null) {
            Log.e("SCREENSHOT_OBSERVER", "rebind_unavailable service_missing reason=" + reason);
            return;
        }
        service.handler.post(() -> {
            long now = System.currentTimeMillis();
            if (now - service.lastScreenshotRebindMs < 15_000L) {
                Log.w("SCREENSHOT_OBSERVER", "rebind_throttled reason=" + reason);
                return;
            }
            service.lastScreenshotRebindMs = now;
            Log.w("SCREENSHOT_OBSERVER", "rebind_start reason=" + reason);
            if (service.screenshotObserver != null) {
                try {
                    service.getContentResolver().unregisterContentObserver(service.screenshotObserver);
                } catch (Exception error) {
                    Log.e("SCREENSHOT_OBSERVER", "rebind_unregister_failed", error);
                }
            }
            service.screenshotObserver = null;
            service.screenshotObserverRegistered = false;
            service.registerScreenshotObserverIfPermitted();
            if (service.screenshotObserverRegistered) {
                Log.i("SCREENSHOT_OBSERVER", "rebind_success");
                service.processLatestScreenshot();
            } else {
                Log.e("SCREENSHOT_OBSERVER", "rebind_failed permission_or_registration");
            }
        });
    }

    public static void flushPendingScreenshotEvents() {
        FloatingOverlayService service = runningInstance;
        if (service == null) return;
        service.handler.post(() -> {
            Uri pending;
            while ((pending = service.pendingScreenshotEvents.poll()) != null) {
                service.processScreenshotUri(pending);
            }
        });
    }

    public static void flushPendingBackgroundOcrResults() {
        FloatingOverlayService service = runningInstance;
        if (service == null) return;
        service.handler.post(service::flushOcrResultsToActivity);
    }

    private void flushOcrResultsToActivity() {
        BackgroundOcrResult result;
        while ((result = pendingBackgroundOcrResults.poll()) != null) {
            if (!MainActivity.onBackgroundOcrCompleted(result.dataUrl, result.fileName,
                    result.rawText, result.croppedDataUrl, result.screenshotId, result.imageUri)) {
                pendingBackgroundOcrResults.add(result);
                break;
            }
        }
    }

    private void processLatestScreenshot() {
        try (Cursor cursor = getContentResolver().query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Images.Media._ID},
                null, null, MediaStore.Images.Media._ID + " DESC")) {
            if (cursor != null && cursor.moveToFirst()) {
                long id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID));
                processScreenshotUri(Uri.withAppendedPath(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, String.valueOf(id)));
            }
        } catch (Exception error) {
            Log.w("BACKGROUND_OCR", "Unable to resolve latest screenshot event", error);
        }
    }

    private void processScreenshotUri(Uri uri) {
        if (uri == null) return;
        String screenshotId = uri.getLastPathSegment();
        if (screenshotId == null || screenshotId.trim().isEmpty()) return;
        if (backgroundOcrProcessed.contains(screenshotId)
                || !backgroundOcrInFlight.add(screenshotId)) return;

        try {
            backgroundOcrExecutor.execute(() -> {
                Bitmap source = null;
                try {
                    String fileName = null;
                    String relativePath = "";
                    try (Cursor cursor = getContentResolver().query(uri,
                            new String[]{MediaStore.Images.Media.DISPLAY_NAME,
                                    MediaStore.Images.Media.RELATIVE_PATH}, null, null, null)) {
                        if (cursor != null && cursor.moveToFirst()) {
                            int nameIndex = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME);
                            int pathIndex = cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH);
                            if (nameIndex >= 0) fileName = cursor.getString(nameIndex);
                            if (pathIndex >= 0) relativePath = cursor.getString(pathIndex);
                        }
                    }
                    boolean looksLikeScreenshot =
                            (fileName != null && (fileName.toLowerCase(Locale.ROOT).contains("screenshot")
                                    || fileName.contains("截圖") || fileName.contains("螢幕擷取")))
                            || (relativePath != null && (relativePath.toLowerCase(Locale.ROOT).contains("screenshot")
                                    || relativePath.contains("截圖")));
                    if (!looksLikeScreenshot) {
                        backgroundOcrProcessed.add(screenshotId);
                        return;
                    }

                    byte[] bytes;
                    try (InputStream input = getContentResolver().openInputStream(uri);
                         ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                        if (input == null) {
                            MainActivity.onBackgroundOcrFailed(uri.toString(), "uri_open_empty");
                            return;
                        }
                        byte[] buffer = new byte[8192];
                        int length;
                        while ((length = input.read(buffer)) != -1) output.write(buffer, 0, length);
                        bytes = output.toByteArray();
                    }
                    source = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    if (source == null) {
                        MainActivity.onBackgroundOcrFailed(uri.toString(), "bitmap_decode_empty");
                        return;
                    }

                    String mime = getContentResolver().getType(uri);
                    if (mime == null || !mime.startsWith("image/")) mime = "image/png";
                    String dataUrl = "data:" + mime + ";base64,"
                            + Base64.encodeToString(bytes, Base64.NO_WRAP);
                    String finalName = fileName == null ? "screenshot.png" : fileName;
                    Bitmap ocrSource = source;
                    backgroundOcr.recognize(ocrSource, backgroundOcrExecutor,
                            (rawText, croppedDataUrl) -> {
                                try {
                                    if (!ocrSource.isRecycled()) ocrSource.recycle();
                                    if (rawText == null || rawText.trim().isEmpty()) {
                                        Log.w("BACKGROUND_OCR", "stage=ocr_empty uri=" + uri);
                                        MainActivity.onBackgroundOcrFailed(uri.toString(), "ocr_empty");
                                        backgroundOcrProcessed.add(screenshotId);
                                        return;
                                    }
                                    BackgroundOcrResult result = new BackgroundOcrResult(
                                            dataUrl, finalName, rawText, croppedDataUrl, screenshotId, uri.toString());
                                    if (!MainActivity.onBackgroundOcrCompleted(dataUrl, finalName,
                                            rawText, croppedDataUrl, screenshotId, uri.toString())) {
                                        pendingBackgroundOcrResults.add(result);
                                    }
                                    backgroundOcrProcessed.add(screenshotId);
                                } finally {
                                    backgroundOcrInFlight.remove(screenshotId);
                                }
                            });
                    source = null;
                } catch (Exception error) {
                    Log.e("BACKGROUND_OCR", "stage=screenshot_ocr_pipeline_failed uri=" + uri, error);
                    MainActivity.onBackgroundOcrFailed(uri.toString(), "screenshot_ocr_pipeline_failed");
                } finally {
                    if (source != null && !source.isRecycled()) source.recycle();
                    if (!backgroundOcrProcessed.contains(screenshotId)) {
                        backgroundOcrInFlight.remove(screenshotId);
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException error) {
            backgroundOcrInFlight.remove(screenshotId);
        }
    }

    private boolean hasImageReadPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_MEDIA_IMAGES)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void registerScreenshotObserverIfPermitted() {
        if (screenshotObserverRegistered || !hasImageReadPermission()) return;
        screenshotObserver = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                super.onChange(selfChange, uri);
                lastScreenshotEventMs = System.currentTimeMillis();
                if (uri != null) {
                    processScreenshotUri(uri);
                } else {
                    processLatestScreenshot();
                }
            }
        };
        try {
            getContentResolver().registerContentObserver(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    true,
                    screenshotObserver
            );
            screenshotObserverRegistered = true;
            lastScreenshotEventMs = System.currentTimeMillis();
        } catch (Exception e) {
            screenshotObserver = null;
            screenshotObserverRegistered = false;
            Log.e("SCREENSHOT_OBSERVER", "Registration failed", e);
        }
    }

    private void registerScreenWakeReceiver() {
        if (screenWakeReceiver != null) return;
        screenWakeReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent != null ? intent.getAction() : null;
                if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)) {
                    MainActivity.onScreenWokenUpFromService();
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        ContextCompat.registerReceiver(this, screenWakeReceiver, filter, ContextCompat.RECEIVER_EXPORTED);
    }

    // 背景完整快照專用：先存最新快照，再直接啟動／喚醒原生懸浮服務，不經 Activity。
    public static boolean pushBackgroundSnapshot(Context context, String payload) {
        if (context == null || payload == null || payload.isEmpty()) return false;
        final JSONObject incoming;
        try { incoming = new JSONObject(payload); } catch (Exception ignored) { return false; }
        if (!incoming.optString("channel", "").isEmpty()) return false;

        Context appContext = context.getApplicationContext();
        pendingImmediatePayload.set(payload);

        // 新單入口一律先確認權限，避免 Service 存活時漏掉權限失效。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && !Settings.canDrawOverlays(appContext)) {
            Log.e("OVERLAY_DIAG", "permission_revoked: 新單快照抵達，但懸浮窗權限未開啟");
            return false;
        }

        FloatingOverlayService service = runningInstance;
        boolean wasMarkedAlive = appContext.getSharedPreferences(
                SERVICE_STATE_PREFS, Context.MODE_PRIVATE)
                .getBoolean(SERVICE_ALIVE_KEY, false);

        Intent intent = new Intent(appContext, FloatingOverlayService.class);
        intent.setAction(ACTION_ENSURE_VISIBLE);
        intent.putExtra(EXTRA_PAYLOAD, payload);

        try {
            if (service == null) {
                Log.w("OVERLAY_DIAG", wasMarkedAlive
                        ? "service_reclaimed: Service 標記仍存活但實例不存在，重新啟動"
                        : "service_missing_start: Service 未啟動，首次喚醒");
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appContext.startForegroundService(intent);
                } else {
                    appContext.startService(intent);
                }
            } else {
                // Service 已存在時送入明確動作；所有 View 操作仍由主線程 onStartCommand 執行。
                Log.d("OVERLAY_DIAG", "service_alive: 發送 ACTION_ENSURE_VISIBLE");
                appContext.startService(intent);
            }
            return true;
        } catch (Exception e) {
            Log.e("OVERLAY_DIAG", "ensure_visible_intent_failed: 嘗試主線程安全喚醒", e);
            if (service != null) {
                return service.handler.post(() -> {
                    if (service != runningInstance) return;
                    service.ensureOverlayReady();
                    String latest = pendingImmediatePayload.get();
                    if (latest != null) {
                        service.applyPayload(latest);
                        pendingImmediatePayload.compareAndSet(latest, null);
                    }
                });
            }
            Log.e("OVERLAY_PUSH", "background service wake failed; snapshot retained", e);
            return false;
        }
    }

    public static boolean updateImmediately(String payload) {
        String raw = payload == null ? "{}" : payload;
        final JSONObject incoming;
        try { incoming = new JSONObject(raw); } catch (Exception ignored) { return false; }

        String channel = incoming.optString("channel", "");
        FloatingOverlayService service = runningInstance;
        boolean written = false;
        if (channel.isEmpty()) {
            // 完整新單快照先保留最新一筆；服務未就緒時由啟動流程接手，已就緒則立即套用。
            pendingImmediatePayload.set(raw);
            if (service != null) {
                written = service.handler.post(() -> {
                    if (service != runningInstance) return;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                            && !Settings.canDrawOverlays(service)) {
                        Log.e("OVERLAY_DIAG", "permission_revoked: 完整新快照無法顯示懸浮球");
                        return;
                    }
                    service.ensureOverlayReady();
                    service.applyPayload(incoming, true);
                    pendingImmediatePayload.compareAndSet(raw, null);
                });
            }
        } else {
            written = service != null && updateIfRunning(raw);
            if (!written) {
                try {
                    incoming.remove("channel");
                    pendingImmediatePayload.set(incoming.toString());
                } catch (Exception ignored) {
                    pendingImmediatePayload.set(raw);
                }
            }
        }

        boolean ballWritten = written && !"card".equals(channel);
        boolean cardWritten = written && !"bubble".equals(channel);
        String orderId = "";
        JSONArray orders = incoming.optJSONArray("orders");
        if (orders != null && orders.length() > 0) {
            JSONObject first = orders.optJSONObject(0);
            if (first != null) {
                orderId = first.optString("id", "");
                JSONArray items = first.optJSONArray("items");
                if (orderId.isEmpty() && items != null && items.length() > 0) {
                    JSONObject firstItem = items.optJSONObject(0);
                    if (firstItem != null) orderId = firstItem.optString("id", "");
                }
            }
        }
        Log.d("OVERLAY_PUSH", "orderId=" + orderId
                + " instanceNull=" + (service == null)
                + " ballWritten=" + ballWritten
                + " cardWritten=" + cardWritten
                + " pendingQueued=" + !written);
        return written;
    }

    private void consumePendingImmediatePayload() {
        String pending = pendingImmediatePayload.get();
        if (pending == null) return;
        String orderId = "";
        try {
            JSONArray orders = new JSONObject(pending).optJSONArray("orders");
            if (orders != null && orders.length() > 0) {
                JSONObject first = orders.optJSONObject(0);
                if (first != null) orderId = first.optString("id", "");
            }
        } catch (Exception ignored) {
        }
        Log.d("OVERLAY_FLUSH", "orderId=" + orderId
                + " instanceNull=" + (runningInstance == null)
                + " rootReady=" + (root != null));
        ensureOverlayReady();
        applyPayload(pending);
        if (!pendingImmediatePayload.compareAndSet(pending, null)) {
            // flush 期間若有更新單槽，立刻接續最新一筆，不留在佇列等待。
            handler.post(this::consumePendingImmediatePayload);
        }
    }

    public static boolean updateIfRunning(String payload) {
        final JSONObject incoming;
        try { incoming = new JSONObject(payload == null ? "{}" : payload); }
        catch (Exception ignored) { return false; }

        FloatingOverlayService service = runningInstance;
        if (service == null) return false;
        String channel = incoming.optString("channel", "");
        ExecutorService receiver = "bubble".equals(channel)
                ? service.bubbleReceiveExecutor
                : ("card".equals(channel) ? service.cardReceiveExecutor : null);

        if (incoming.has("images")) {
            Runnable receiveImages = () -> {
                Map<String, JSONObject> snapshot = readImageSnapshot(incoming);
                if ("bubble".equals(channel)) service.lastBubbleImages.putAll(snapshot);
                if ("card".equals(channel)) service.lastCardImages.putAll(snapshot);
                JSONArray images = incoming.optJSONArray("images");
                if (images != null) {
                    for (int i = 0; i < images.length(); i++) {
                        JSONObject image = images.optJSONObject(i);
                        if (image == null) continue;
                        String orderId = image.optString("orderId",
                                image.optString("id", image.optString("subId", "")));
                        if (orderId.isEmpty() || image.optString("dataUrl", "").isEmpty()) continue;
                        pendingImages.putIfAbsent(imageBufferKey(orderId), image);
                    }
                }
                service.handler.post(service::applyBufferedImages);
            };
            if (receiver != null) receiver.execute(receiveImages);
            else receiveImages.run();
            return true;
        }

        if (receiver != null) {
            // 每個通道在自己的背景佇列接收與複製。
            receiver.execute(() -> {
                try {
                    JSONObject snapshot = new JSONObject(incoming.toString());
                    service.handler.post(() -> service.applyChannelSnapshot(snapshot, channel));
                } catch (Exception ignored) {
                }
            });
            return true;
        }

        if (channel.isEmpty()) {
            // 新訂單完整快照走直接主執行緒推送，不經球／小卡分流佇列。
            return service.handler.post(() -> service.applyPayload(incoming, true));
        }

        String latestPayload = payload == null ? "{}" : payload;
        return service.handler.post(() -> service.applyPayload(latestPayload));
    }

    private static Map<String, JSONObject> readImageSnapshot(JSONObject payload) {
        Map<String, JSONObject> result = new HashMap<>();
        JSONArray images = payload.optJSONArray("images");
        if (images == null) return result;
        for (int i = 0; i < images.length(); i++) {
            JSONObject image = images.optJSONObject(i);
            if (image == null) continue;
            String id = image.optString("orderId", image.optString("id", image.optString("subId", "")));
            if (!id.isEmpty() && !image.optString("dataUrl", "").isEmpty()) result.put(id, image);
        }
        return result;
    }

    private void applyChannelSnapshot(JSONObject snapshot, String channel) {
        if ("bubble".equals(channel)) {
            lastBubbleSnapshot = snapshot;
            if (!appVisible) applyBallQuickState(snapshot);
            return;
        }
        lastCardSnapshot = snapshot;
        applyPayload(snapshot, false);
    }

    public static void updateDynamicIfRunning(String payload) {
        FloatingOverlayService service = runningInstance;
        if (service == null) return;
        service.handler.post(() -> service.applyDynamicPayload(payload));
    }

    public static void updateKmIfRunning(String orderId, String stackId, String subId, double km) {
        FloatingOverlayService service = runningInstance;
        if (service == null || !Double.isFinite(km) || km <= 0) return;
        service.handler.post(() -> service.applyKmPatch(orderId, stackId, subId, km));
    }

    private void applyKmPatch(String orderId, String stackId, String subId, double km) {
        JSONArray orders = latestPayload.optJSONArray("orders");
        if (orders == null) return;
        boolean changed = false;
        for (int i = 0; i < orders.length(); i++) {
            JSONObject order = orders.optJSONObject(i);
            if (order == null) continue;
            if (stackId == null || stackId.isEmpty()) {
                if ("single".equals(order.optString("type"))
                        && orderId != null && orderId.equals(order.optString("id"))
                        && order.optDouble("km", 0) <= 0) {
                    try { order.put("km", String.valueOf(km)); changed = true; } catch (Exception ignored) {}
                }
            } else if ("stack".equals(order.optString("type"))
                    && stackId.equals(order.optString("id"))) {
                JSONArray items = order.optJSONArray("items");
                if (items == null) continue;
                for (int j = 0; j < items.length(); j++) {
                    JSONObject item = items.optJSONObject(j);
                    if (item == null || subId == null || !subId.equals(item.optString("id"))
                            || item.optDouble("km", 0) > 0) continue;
                    try {
                        item.put("km", String.valueOf(km));
                        double totalKm = 0;
                        for (int k = 0; k < items.length(); k++) {
                            JSONObject pending = items.optJSONObject(k);
                            if (pending != null) totalKm += pending.optDouble("km", 0);
                        }
                        order.put("km", String.format(Locale.US, "%.1f", totalKm));
                        changed = true;
                    } catch (Exception ignored) {
                    }
                    break;
                }
            }
            if (changed) break;
        }
        if (!changed) return;
        saveLatestSnapshot();
        ordersDirty = true;
        payloadDirty = true;
        if (expanded && !appVisible) renderOverlay();
    }

    private void applyDynamicPayload(String raw) {
        if (appVisible) return;
        try {
            JSONObject data = new JSONObject(raw == null ? "{}" : raw);
            latestPayload.put("settledLawDiffTotal", data.optDouble("settledLawDiffTotal", 0));
            latestPayload.put("activeLawDiffMap", data.optJSONObject("activeLawDiffMap") == null
                    ? new JSONObject() : data.optJSONObject("activeLawDiffMap"));
            latestPayload.put("lawDiffTotal", data.optDouble("lawDiffTotal", 0));
            latestPayload.put("lawDiff", data.optDouble("lawDiffTotal", 0));
            JSONArray updates = data.optJSONArray("lawDiffs");
            if (updates != null) latestPayload.put("lawDiffs", updates);
            saveLatestSnapshot();
            updateBallLawDiff(data.optDouble("lawDiffTotal", 0));

            if (!expanded || updates == null) return;
            for (int i = 0; i < updates.length(); i++) {
                JSONObject item = updates.optJSONObject(i);
                if (item == null) continue;
                String key = item.optString("key", "");
                TextView view = lawDiffViews.get(key);
                if (view != null) {
                    String nextText = "專法差額 " + item.optString("value", "$0");
                    if (!nextText.contentEquals(view.getText())) {
                        view.setText(nextText);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void preserveCropImages(JSONObject previous, JSONObject incoming) {
        if (previous == null || incoming == null) return;
        JSONArray oldOrders = previous.optJSONArray("orders");
        JSONArray newOrders = incoming.optJSONArray("orders");
        if (oldOrders == null || newOrders == null) return;
        Map<String, JSONObject> imageByOrderId = new HashMap<>();
        for (int i = 0; i < oldOrders.length(); i++) {
            JSONObject oldOrder = oldOrders.optJSONObject(i);
            if (oldOrder == null) continue;
            if ("single".equals(oldOrder.optString("type", "single"))) {
                String id = oldOrder.optString("id", "");
                if (!id.isEmpty() && !oldOrder.optString("ocrCropDataUrl", "").isEmpty()) {
                    imageByOrderId.put(id, oldOrder);
                }
            } else if ("stack".equals(oldOrder.optString("type", ""))) {
                JSONArray oldItems = oldOrder.optJSONArray("items");
                if (oldItems == null) continue;
                for (int j = 0; j < oldItems.length(); j++) {
                    JSONObject oldItem = oldItems.optJSONObject(j);
                    if (oldItem == null) continue;
                    String id = oldItem.optString("id", "");
                    if (!id.isEmpty() && !oldItem.optString("ocrCropDataUrl", "").isEmpty()) {
                        imageByOrderId.put(id, oldItem);
                    }
                }
            }
        }
        if (imageByOrderId.isEmpty()) return;
        for (int i = 0; i < newOrders.length(); i++) {
            JSONObject newOrder = newOrders.optJSONObject(i);
            if (newOrder == null) continue;
            if ("single".equals(newOrder.optString("type", "single"))) {
                preserveOrderImageById(newOrder, imageByOrderId);
            } else if ("stack".equals(newOrder.optString("type", ""))) {
                JSONArray newItems = newOrder.optJSONArray("items");
                if (newItems == null) continue;
                for (int j = 0; j < newItems.length(); j++) {
                    JSONObject newItem = newItems.optJSONObject(j);
                    if (newItem != null) preserveOrderImageById(newItem, imageByOrderId);
                }
            }
        }
    }

    private void preserveOrderImageById(JSONObject target, Map<String, JSONObject> imageByOrderId) {
        String id = target.optString("id", "");
        JSONObject previous = imageByOrderId.get(id);
        if (previous == null) return;
        try {
            if (target.optString("ocrCropDataUrl", "").isEmpty()) {
                target.put("ocrCropDataUrl", previous.optString("ocrCropDataUrl", ""));
            }
            if (target.optString("sourceImageUri", "").isEmpty()) {
                target.put("sourceImageUri", previous.optString("sourceImageUri", ""));
            }
            if (!target.optString("ocrCropDataUrl", "").isEmpty()
                    && !"saved".equals(target.optString("imageStatus", ""))) {
                target.put("imageStatus", "saved");
            }
        } catch (Exception error) {
            Log.e("OVERLAY_IMAGE", "stage=preserve_image_failed orderId=" + id, error);
        }
    }

    private void applyPayload(String raw) {
        final JSONObject incoming;
        try { incoming = new JSONObject(raw == null ? "{}" : raw); }
        catch (Exception ignored) { return; }
        applyPayload(incoming, true);
    }

    private void applyPayload(JSONObject incoming, boolean updateBubble) {
        long incomingVersion = incoming.optLong("version", -1L);
        long incomingSessionId = incoming.optLong("sessionId", -1L);
        // 保留版本防倒退；同版次 session 不一致時記錄原因，方便核對實機同步。
        if (incomingVersion < latestSnapshotVersion) {
            Log.w("FloatingOverlayService",
                    "拒收舊版快照 incomingVersion=" + incomingVersion
                    + ", latestSnapshotVersion=" + latestSnapshotVersion
                    + ", incomingSessionId=" + incomingSessionId
                    + ", latestSnapshotSessionId=" + latestSnapshotSessionId);
            return;
        }
        if (incomingVersion == latestSnapshotVersion
                && incomingSessionId != latestSnapshotSessionId) {
            Log.w("FloatingOverlayService",
                    "拒收同版次 session 不一致 incomingVersion=" + incomingVersion
                    + ", latestSnapshotVersion=" + latestSnapshotVersion
                    + ", incomingSessionId=" + incomingSessionId
                    + ", latestSnapshotSessionId=" + latestSnapshotSessionId);
            return;
        }
        if (incomingVersion != latestSnapshotVersion || incomingSessionId != latestSnapshotSessionId) {
            lockedImageKeys.clear();
        }
        if (incomingVersion > latestSnapshotVersion) {
            latestSnapshotVersion = incomingVersion;
        }
        latestSnapshotSessionId = incomingSessionId;
        preserveCropImages(latestPayload, incoming);
        latestPayload = incoming;
        saveLatestSnapshot();
        payloadDirty = true;
        ordersDirty = true;

        applyBufferedImages();
        if (updateBubble) applyBallQuickState(latestPayload);
        if (appVisible) return;

        if (expanded) renderOverlay();
    }

    private void applyBufferedImages() {
        if (latestSnapshotVersion < 0L) return;
        JSONArray orders = latestPayload.optJSONArray("orders");
        if (orders == null) return;
        for (int i = 0; i < orders.length(); i++) {
            JSONObject order = orders.optJSONObject(i);
            if (order == null) continue;
            String type = order.optString("type", "single");
            if ("single".equals(type)) {
                applyBufferedImageToItem(order, "single", order.optString("id", ""));
            } else if ("stack".equals(type)) {
                JSONArray items = order.optJSONArray("items");
                if (items == null) continue;
                for (int j = 0; j < items.length(); j++) {
                    JSONObject sub = items.optJSONObject(j);
                    if (sub != null) applyBufferedImageToItem(sub, "stack", sub.optString("id", ""));
                }
            }
        }
    }

    private void applyBufferedImageToItem(JSONObject item, String type, String orderId) {
        String key = imageBufferKey(orderId);
        if (lockedImageKeys.contains(key)) {
            pendingImages.remove(key);
            return;
        }
        JSONObject image = pendingImages.remove(key);
        if (image == null) return;
        String dataUrl = image.optString("dataUrl", "");
        if (dataUrl.isEmpty()) {
            Log.w("OVERLAY_IMAGE", "stage=empty_image orderId=" + orderId);
            return;
        }
        if (!item.optString("ocrCropDataUrl", "").isEmpty()) return;
        try {
            item.put("ocrCropDataUrl", dataUrl);
            lockedImageKeys.add(key);
            saveLatestSnapshot();
            updateCropThumbnail(type + ":" + orderId, dataUrl);
        } catch (Exception error) {
            Log.e("OVERLAY_IMAGE", "stage=bind_image_failed orderId=" + orderId, error);
        }
    }

    private void updateCropThumbnail(String viewKey, String dataUrl) {
        ImageView target = cropThumbnailViews.get(viewKey);
        if (target == null || dataUrl == null || dataUrl.isEmpty()) return;
        imageDecodeExecutor.execute(() -> {
            Bitmap bitmap = null;
            try {
                int comma = dataUrl.indexOf(',');
                if (comma >= 0) {
                    byte[] bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
                    bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                }
            } catch (Exception ignored) {
            }
            final Bitmap decoded = bitmap;
            if (decoded == null) return;
            handler.post(() -> {
                if (cropThumbnailViews.get(viewKey) != target || target.getParent() == null) return;
                target.setImageBitmap(decoded);
                target.setTag(decoded);
                target.setVisibility(View.VISIBLE);
            });
        });
    }

    private void applyImmediateCount(int countValue, boolean hasStack, boolean hasCash) {
        if (root == null) {
            createOverlay();
            if (root == null) return;
        }
        appVisible = false;
        refreshScreenMetrics();

        if (panelStackBadge != null) {
            int badgeVis = hasStack ? View.VISIBLE : View.GONE;
            if (panelStackBadge.getVisibility() != badgeVis) {
                panelStackBadge.setVisibility(badgeVis);
            }
        }
        if (title != null) {
            String label = hasStack ? (hasCash ? "夾疊·現金" : "夾疊") : (hasCash ? "現金" : "");
            if (!label.contentEquals(title.getText())) {
                title.setText(label);
            }
            int titleVis = label.isEmpty() ? View.GONE : View.VISIBLE;
            if (title.getVisibility() != titleVis) {
                title.setVisibility(titleVis);
            }
        }
        applyBallStyle(hasStack);

        String countStr = countValue + "單";
        if (count != null && !countStr.contentEquals(count.getText())) {
            count.setText(countStr);
        }
        if (!expanded && header != null && header.getVisibility() != View.VISIBLE) {
            header.setVisibility(View.VISIBLE);
        }
        if (root.getVisibility() != View.VISIBLE) {
            root.setVisibility(View.VISIBLE);
        }
        ordersDirty = true;
        syncWindowLayoutIfNeeded();
    }

    private void applyBallQuickState(JSONObject data) {
        if (root == null || header == null || count == null) return;
        int n = data.optInt("count", 0);
        boolean hasStack = data.optBoolean("hasStack", false);
        boolean hasCash = data.optBoolean("hasCash", false);

        if (panelStackBadge != null) {
            int badgeVis = hasStack ? View.VISIBLE : View.GONE;
            if (panelStackBadge.getVisibility() != badgeVis) {
                panelStackBadge.setVisibility(badgeVis);
            }
        }
        if (title != null) {
            String label = hasStack ? (hasCash ? "夾疊·現金" : "夾疊") : (hasCash ? "現金" : "");
            if (!label.contentEquals(title.getText())) {
                title.setText(label);
            }
            int titleVis = label.isEmpty() ? View.GONE : View.VISIBLE;
            if (title.getVisibility() != titleVis) {
                title.setVisibility(titleVis);
            }
        }
        applyBallStyle(hasStack);

        String countStr = n + "單";
        if (!countStr.contentEquals(count.getText())) {
            count.setText(countStr);
        }
        updateBallLawDiff(data.optDouble("lawDiff", 0));
        if (!appVisible && !expanded && root.getVisibility() != View.VISIBLE) {
            root.setVisibility(View.VISIBLE);
        }
        // 文字或可見狀態有變動時，Android 視圖會自行更新；不額外觸發整個視窗重排。
    }

    private void updateBallLawDiff(double total) {
        if (ballLawDiff == null || header == null) return;

        if (expanded) return;
        double retainedTotal = Double.isFinite(total) ? Math.max(0d, total) : 0d;
        if (cachedBallLawDiffBg == null) {
            cachedBallLawDiffBg = new GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{Color.rgb(71, 85, 105), Color.rgb(15, 23, 42)});
            cachedBallLawDiffBg.setCornerRadius(dp(999));
            cachedBallLawDiffBg.setStroke(dp(1), Color.rgb(148, 163, 184));
            ballLawDiff.setBackground(cachedBallLawDiffBg);
        }

        boolean visible = retainedTotal > 0d;
        int visibility = visible ? View.VISIBLE : View.GONE;
        if (ballLawDiff.getVisibility() != visibility) {
            ballLawDiff.setVisibility(visibility);
        }
        if (visible) {
            String text = "+$" + String.format(Locale.getDefault(), "%.0f", retainedTotal);
            if (!text.contentEquals(ballLawDiff.getText())) {
                ballLawDiff.setText(text);
            }

            if (!expanded) {
                int digits = Math.min(4, String.format(Locale.US, "%.0f", retainedTotal).length());
                int horizontalPadding = dp(digits <= 2 ? 5 : (digits == 3 ? 9 : 12));
                if (ballLawDiff.getPaddingLeft() != horizontalPadding
                        || ballLawDiff.getPaddingRight() != horizontalPadding) {
                    ballLawDiff.setPadding(horizontalPadding, dp(2),
                            horizontalPadding, dp(2));
                }
            }
        }

        // 展開小卡期間不調整徽章尺寸；收合後才套用最新尺寸。
        if (!expanded) {
            ViewGroup.LayoutParams params = header.getLayoutParams();
            if (params != null) {
                int desiredHeight = dp(visible ? 82 : 64);
                if (params.height != desiredHeight) {
                    params.height = desiredHeight;
                    header.setLayoutParams(params);
                }
            }
        }
    }

    private void applyBallStyle(boolean hasStack) {
        if (header == null) return;
        if (cachedBallBg == null) {
            cachedBallBg = new GradientDrawable();
            cachedBallBg.setCornerRadius(dp(999));
            header.setBackground(cachedBallBg);
        }
        if (lastBallHasStack != null && lastBallHasStack == hasStack) return;
        lastBallHasStack = hasStack;
        cachedBallBg.setColor(hasStack ? Color.rgb(146, 64, 14) : Color.rgb(47, 128, 237));
        cachedBallBg.setStroke(dp(2), hasStack
                ? Color.rgb(251, 191, 36)
                : Color.argb(71, 255, 255, 255));
    }

    private GradientDrawable getPanelBg() {
        if (cachedPanelBg == null) {
            cachedPanelBg = new GradientDrawable();
            cachedPanelBg.setColor(Color.rgb(19, 27, 41));
            cachedPanelBg.setCornerRadius(dp(12));
            cachedPanelBg.setStroke(dp(1), Color.rgb(59, 82, 117));
        }
        return cachedPanelBg;
    }

    private void refreshScreenMetrics() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        cachedScreenW = dm.widthPixels;
        cachedScreenH = dm.heightPixels;
    }

    private void syncWindowLayoutIfNeeded() {
        if (root == null || windowManager == null || windowParams == null) return;
        int desiredW = expanded ? dp(328) : WindowManager.LayoutParams.WRAP_CONTENT;
        int desiredH = expanded ? WindowManager.LayoutParams.WRAP_CONTENT : dp(64);
        if (windowParams.width != desiredW || windowParams.height != desiredH) {
            windowParams.width = desiredW;
            windowParams.height = desiredH;
            try { windowManager.updateViewLayout(root, windowParams); } catch (Exception ignored) {}
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        boolean wasMarkedAlive = getSharedPreferences(SERVICE_STATE_PREFS, MODE_PRIVATE)
                .getBoolean(SERVICE_ALIVE_KEY, false);
        if (wasMarkedAlive) Log.w("OVERLAY_DIAG", "service_recreated_after_reclaim: Service 被系統回收後重新建立");
        getSharedPreferences(SERVICE_STATE_PREFS, MODE_PRIVATE).edit()
                .putBoolean(SERVICE_ALIVE_KEY, true).apply();
        runningInstance = this;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        refreshScreenMetrics();
        createNotificationChannel();
        startForegroundCompat();
        createOverlay();
        backgroundOcr.warmup(backgroundOcrExecutor);
        registerScreenshotObserverIfPermitted();
        registerScreenWakeReceiver();
        flushPendingScreenshotEvents();
        restoreLatestSnapshot();
        consumePendingImmediatePayload();
        handler.postDelayed(timerTicker, 1000);
        handler.postDelayed(screenshotHeartbeat, 45_000L);
        handler.postDelayed(overlaySyncHeartbeat, 1_000L);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        registerScreenshotObserverIfPermitted();
        registerScreenWakeReceiver();

        if (intent != null && ACTION_ENSURE_VISIBLE.equals(intent.getAction())) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    && !Settings.canDrawOverlays(this)) {
                Log.e("OVERLAY_DIAG", "permission_revoked: Service 收到喚醒要求但權限已失效");
                return START_STICKY;
            }

            ensureOverlayReady();
            String raw = intent.getStringExtra(EXTRA_PAYLOAD);
            if (raw != null) {
                applyPayload(raw);
                pendingImmediatePayload.compareAndSet(raw, null);
            } else {
                consumePendingImmediatePayload();
            }
            Log.d("OVERLAY_DIAG", "ensure_visible_called: 已處理新單喚醒要求");
            return START_STICKY;
        }

        consumePendingImmediatePayload();
        if (intent != null) {
            String raw = intent.getStringExtra(EXTRA_PAYLOAD);
            if (raw != null) applyPayload(raw);
        }
        return START_STICKY;
    }

    private void startForegroundCompat() {
        if (foregroundStarted) return;
        Notification notification;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notification = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                    .setContentTitle("外送專法助手")
                    .setContentText("跨 APP 懸浮球正在執行")
                    .setOngoing(true)
                    .build();
        } else {
            notification = new Notification.Builder(this)
                    .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                    .setContentTitle("外送專法助手")
                    .setContentText("跨 APP 懸浮球正在執行")
                    .setOngoing(true)
                    .build();
        }
        startForeground(NOTIFICATION_ID, notification);
        foregroundStarted = true;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "跨 APP 懸浮球", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("外送專法助手跨畫面懸浮控制");
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.createNotificationChannel(channel);
        }
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void createOverlay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && !Settings.canDrawOverlays(this)) {
            Log.e("OVERLAY_DIAG", "permission_revoked: createOverlay 無法建立懸浮球");
            return;
        }
        if (root != null) {
            attachOverlayIfNeeded();
            return;
        }

        root = new DragRootLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.TRANSPARENT);
        root.setElevation(dp(12));

        header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setGravity(Gravity.CENTER);
        header.setPadding(dp(12), 0, dp(12), 0);
        applyBallStyle(false);
        header.setMinimumWidth(dp(68));
        header.setMinimumHeight(dp(66));

        title = new TextView(this);
        title.setText("");
        title.setVisibility(View.GONE);
        title.setGravity(Gravity.CENTER);
        title.setTextColor(Color.WHITE);
        title.setTextSize(14);
        title.setTypeface(null, Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(-1, -2));

        count = new TextView(this);
        count.setText("0單");
        count.setGravity(Gravity.CENTER);
        count.setTextColor(Color.WHITE);
        count.setTextSize(14);
        count.setTypeface(null, Typeface.BOLD);
        header.addView(count, new LinearLayout.LayoutParams(-1, -2));

        ballLawDiff = new TextView(this);
        ballLawDiff.setGravity(Gravity.CENTER);
        ballLawDiff.setTextColor(Color.rgb(253, 224, 71));
        ballLawDiff.setTextSize(14);
        ballLawDiff.setTypeface(null, Typeface.BOLD);
        ballLawDiff.setSingleLine(true);
        ballLawDiff.setMaxWidth(dp(90));
        ballLawDiff.setBackgroundColor(Color.TRANSPARENT);
        ballLawDiff.setPadding(dp(5), dp(2), dp(5), dp(2));
        ballLawDiff.setVisibility(View.GONE);
        LinearLayout.LayoutParams lawDiffLp = new LinearLayout.LayoutParams(-2, -2);
        lawDiffLp.topMargin = dp(2);
        header.addView(ballLawDiff, lawDiffLp);
        root.addView(header, new LinearLayout.LayoutParams(-2, dp(66)));

        panelHeader = new LinearLayout(this);
        panelHeader.setOrientation(LinearLayout.HORIZONTAL);
        panelHeader.setGravity(Gravity.CENTER_VERTICAL);
        panelHeader.setPadding(dp(10), dp(7), dp(6), dp(4));
        TextView panelTitle = new TextView(this);
        panelTitle.setText("迷你懸浮卡片");
        panelTitle.setTextColor(Color.WHITE);
        panelTitle.setTextSize(14);
        panelTitle.setTypeface(null, Typeface.BOLD);
        panelHeader.addView(panelTitle, new LinearLayout.LayoutParams(0, -2, 1));

        View.OnTouchListener dragListener = createCardDragTouchListener();
        root.setDragTouchListener(dragListener);

        panelStackBadge = makeBadge("夾疊", Color.rgb(146, 64, 14));
        panelHeader.addView(panelStackBadge, new LinearLayout.LayoutParams(-2, -2));
        Button addOne = makeButton("+單", Color.rgb(35, 48, 68));
        addOne.setOnClickListener(v -> sendAction("seed-single", "", "", ""));
        panelHeader.addView(addOne, new LinearLayout.LayoutParams(dp(48), dp(32)));
        Button collapse = makeButton("收合", Color.rgb(35, 48, 68));
        LinearLayout.LayoutParams collapseLp = new LinearLayout.LayoutParams(dp(52), dp(32));
        collapseLp.leftMargin = dp(4);
        panelHeader.addView(collapse, collapseLp);
        collapse.setOnClickListener(v -> { expanded = false; updateExpandedState(true); });
        root.addView(panelHeader, new LinearLayout.LayoutParams(dp(328), -2));
        panelHeader.setVisibility(View.GONE);

        scroll = new MaxHeightScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(10), dp(2), dp(10), dp(10));
        scroll.setFillViewport(true);
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(dp(328), 1));
        scroll.setVisibility(View.GONE);

        header.setOnTouchListener(new View.OnTouchListener() {
            private float downX, downY;
            private int startX, startY;
            private boolean moved;

            @Override public boolean onTouch(View v, MotionEvent event) {
                if (windowParams == null) return false;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        refreshScreenMetrics();
                        downX = event.getRawX();
                        downY = event.getRawY();
                        startX = windowParams.x;
                        startY = windowParams.y;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - downX;
                        float dy = event.getRawY() - downY;
                        if (!moved && Math.hypot(dx, dy) > dp(7)) moved = true;
                        if (moved) {
                            int maxX = Math.max(0, cachedScreenW - dp(68));
                            int maxY = Math.max(0, cachedScreenH - dp(66));
                            scheduleDragUpdate(
                                    Math.max(0, Math.min(maxX, startX + Math.round(dx))),
                                    Math.max(0, Math.min(maxY, startY + Math.round(dy))));
                            return true;
                        }
                        return false;
                    case MotionEvent.ACTION_UP:
                        flushPendingDrag();
                        if (!moved) {
                            expanded = !expanded;
                            if (expanded) {
                                restoreLatestSnapshot();
                                if (!appVisible) renderOverlay();
                            }
                            try { MainActivity.requestExpandedOverlaySync(); } catch (Exception ignored) {}
                            updateExpandedState(true);
                        }
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        flushPendingDrag();
                        moved = false;
                        return true;
                }
                return false;
            }
        });

        windowParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, dp(66),
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        windowParams.gravity = Gravity.TOP | Gravity.LEFT;
        windowParams.x = Math.max(0, cachedScreenW - dp(78));
        windowParams.y = dp(180);
        attachOverlayIfNeeded();
    }

    // 僅由 Service 主線程呼叫；不建立執行緒、不使用鎖，也不碰計時器。
    private void ensureOverlayReady() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && !Settings.canDrawOverlays(this)) {
            Log.e("OVERLAY_DIAG", "permission_revoked: ensureOverlayReady 被權限阻擋");
            return;
        }
        if (root == null) {
            Log.w("OVERLAY_DIAG", "window_not_attached: root 不存在，重新建立懸浮球");
            createOverlay();
        } else {
            attachOverlayIfNeeded();
        }
    }

    private void attachOverlayIfNeeded() {
        if (root == null || windowManager == null || windowParams == null) {
            Log.w("OVERLAY_DIAG", "window_not_attached: root/WindowManager/LayoutParams 尚未就緒");
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && !Settings.canDrawOverlays(this)) {
            Log.e("OVERLAY_DIAG", "permission_revoked: addView 前權限檢查失敗");
            return;
        }

        if (isAddedToWindow && root.isAttachedToWindow()) {
            // 旗標與真實掛載狀態一致，不重複 addView。
        } else if (root.isAttachedToWindow()) {
            isAddedToWindow = true;
        } else {
            // 以 View 真實掛載狀態為準，避免舊旗標阻止重新掛載。
            isAddedToWindow = false;
            try {
                windowManager.addView(root, windowParams);
                isAddedToWindow = true;
                Log.i("OVERLAY_DIAG", "window_attached: 懸浮球 View 已掛載");
            } catch (IllegalStateException e) {
                isAddedToWindow = root.isAttachedToWindow();
                Log.e("OVERLAY_DIAG", "window_attach_illegal_state: addView 未完成", e);
                if (!isAddedToWindow) return;
            } catch (Exception e) {
                isAddedToWindow = root.isAttachedToWindow();
                Log.e("OVERLAY_DIAG", "window_attach_failed: addView 失敗", e);
                if (!isAddedToWindow) return;
            }
        }

        int visibility = appVisible ? View.GONE : View.VISIBLE;
        if (root.getVisibility() != visibility) root.setVisibility(visibility);

        // 重新掛載時沿用 latestPayload 與既有差額保存機制，不重設累計值。
        applyBallQuickState(latestPayload);

        if (appVisible) {
            Log.d("OVERLAY_DIAG", "show_not_called: APP 前景時依既有規則保持 GONE");
        } else if (root.getVisibility() == View.VISIBLE) {
            Log.i("OVERLAY_DIAG", "overlay_show: 懸浮球已顯示");
        } else {
            Log.w("OVERLAY_DIAG", "overlay_not_visible: 已掛載但未顯示");
        }
    }

    private View.OnTouchListener createCardDragTouchListener() {
        return new View.OnTouchListener() {
            private float downX, downY;
            private int startX, startY;
            private boolean moved;

            @Override public boolean onTouch(View v, MotionEvent event) {
                if (windowParams == null || !expanded) return false;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        refreshScreenMetrics();
                        downX = event.getRawX();
                        downY = event.getRawY();
                        startX = windowParams.x;
                        startY = windowParams.y;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - downX;
                        float dy = event.getRawY() - downY;
                        if (!moved && Math.hypot(dx, dy) > dp(7)) moved = true;
                        if (moved) {
                            int cardWidth = root != null && root.getWidth() > 0
                                    ? root.getWidth() : dp(328);
                            int cardHeight = root != null && root.getHeight() > 0
                                    ? root.getHeight() : dp(240);
                            int maxX = Math.max(0, cachedScreenW - cardWidth);
                            int maxY = Math.max(0, cachedScreenH - cardHeight);
                            scheduleDragUpdate(
                                    Math.max(0, Math.min(maxX, startX + Math.round(dx))),
                                    Math.max(0, Math.min(maxY, startY + Math.round(dy))));
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        flushPendingDrag();
                        moved = false;
                        return true;
                }
                return false;
            }
        };
    }

    private void scheduleDragUpdate(int x, int y) {
        pendingDragX = x;
        pendingDragY = y;
        if (dragUpdatePosted || root == null) return;
        dragUpdatePosted = true;
        root.postOnAnimation(applyPendingDrag);
    }

    private void flushPendingDrag() {
        if (!dragUpdatePosted) return;
        if (root != null) root.removeCallbacks(applyPendingDrag);
        applyPendingDrag.run();
    }

    private void updateExpandedState(boolean forceLayoutSync) {
        if (root == null || scroll == null || windowParams == null) return;
        if (expanded && ordersDirty && !appVisible) {
            renderOverlay();
            return;
        }
        int nextState = expanded ? 1 : 0;
        root.setDragEnabled(expanded);
        header.setVisibility(expanded ? View.GONE : View.VISIBLE);
        if (!expanded) {
            updateBallLawDiff(latestPayload.optDouble("lawDiff",
                    latestPayload.optDouble("lawDiffTotal", 0)));
        }
        panelHeader.setVisibility(expanded ? View.VISIBLE : View.GONE);
        scroll.setVisibility(expanded ? View.VISIBLE : View.GONE);

        LinearLayout.LayoutParams scrollParams = (LinearLayout.LayoutParams) scroll.getLayoutParams();
        int screenHeightDp = Math.round(cachedScreenH / getResources().getDisplayMetrics().density);
        int panelMaxHeightDp = Math.max(120, Math.round(screenHeightDp * 0.64f) - 54);
        ((MaxHeightScrollView) scroll).setMaxHeightPx(dp(panelMaxHeightDp));
        int desiredScrollH = expanded ? WindowManager.LayoutParams.WRAP_CONTENT : 1;
        if (scrollParams.height != desiredScrollH) {
            scrollParams.height = desiredScrollH;
            scroll.setLayoutParams(scrollParams);
        }

        if (lastAppliedExpanded != nextState) {
            lastAppliedExpanded = nextState;
            root.setBackground(expanded ? getPanelBg() : null);
            int pad = expanded ? dp(1) : 0;
            root.setPadding(pad, pad, pad, pad);
        }
        // 只在實際尺寸不同時更新視窗，避免展開或封包更新時重複 updateViewLayout。
        syncWindowLayoutIfNeeded();
    }

    private void renderOverlay() {
        if (root == null) {
            createOverlay();
            if (root == null) return;
        }
        applyBallQuickState(latestPayload);
        if (!expanded || appVisible) {
            ordersDirty = true;
            return;
        }

        JSONArray orders = latestPayload.optJSONArray("orders");
        View.OnTouchListener cardDrag = createCardDragTouchListener();
        List<String> nextKeys = new ArrayList<>();
        if (orders != null) {
            for (int i = 0; i < orders.length(); i++) {
                JSONObject order = orders.optJSONObject(i);
                if (order == null) continue;
                nextKeys.add(orderRenderKey(order));
            }
        }

        // 訂單順序與數量沒變時，只重建內容確實有變動的那一張卡。
        boolean sameStructure = !nextKeys.isEmpty() && nextKeys.equals(renderedOrderKeys)
                && content.getChildCount() == nextKeys.size();
        if (sameStructure) {
            for (int i = 0; i < orders.length(); i++) {
                JSONObject order = orders.optJSONObject(i);
                if (order == null) continue;
                String key = orderRenderKey(order);
                String snapshot = order.toString();
                if (snapshot.equals(renderedOrderSnapshots.get(key))) continue;

                View oldCard = content.getChildAt(i);
                try {
                    String oldSnapshot = renderedOrderSnapshots.get(key);
                    JSONObject oldOrder = oldSnapshot == null ? order : new JSONObject(oldSnapshot);
                    clearOrderViewRegistrations(oldOrder, oldCard);
                } catch (Exception ignored) {
                    clearOrderViewRegistrations(order, oldCard);
                }
                content.removeViewAt(i);
                addOrder(order, cardDrag);
                View newCard = content.getChildAt(content.getChildCount() - 1);
                ViewGroup.LayoutParams params = newCard.getLayoutParams();
                content.removeView(newCard);
                content.addView(newCard, i, params);
                renderedOrderSnapshots.put(key, snapshot);
            }
        } else {
            timerLabels.clear();
            lawDiffViews.clear();
            cropThumbnailViews.clear();
            renderedOrderKeys.clear();
            renderedOrderSnapshots.clear();
            content.removeAllViews();

            if (orders == null || orders.length() == 0) {
                TextView empty = new TextView(this);
                empty.setText("目前沒有進行中訂單");
                empty.setTextColor(Color.LTGRAY);
                empty.setTextSize(12);
                empty.setPadding(dp(6), dp(10), dp(6), dp(10));
                content.addView(empty);
            } else {
                for (int i = 0; i < orders.length(); i++) {
                    JSONObject order = orders.optJSONObject(i);
                    if (order == null) continue;
                    String key = orderRenderKey(order);
                    renderedOrderKeys.add(key);
                    renderedOrderSnapshots.put(key, order.toString());
                    addOrder(order, cardDrag);
                }
            }
        }
        ordersDirty = false;
        payloadDirty = false;
        updateExpandedState(true);
    }

    private String orderRenderKey(JSONObject order) {
        return order.optString("type", "single") + ":" + order.optString("id", "");
    }

    private void clearOrderViewRegistrations(JSONObject order, View oldCard) {
        for (int i = timerLabels.size() - 1; i >= 0; i--) {
            if (isChildView(timerLabels.get(i).view, oldCard)) timerLabels.remove(i);
        }
        String type = order.optString("type", "single");
        String id = order.optString("id", "");
        if ("single".equals(type)) {
            lawDiffViews.remove("single:" + id);
            cropThumbnailViews.remove("single:" + id);
        } else if ("stack".equals(type)) {
            JSONArray items = order.optJSONArray("items");
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null) continue;
                    String subId = item.optString("id", "");
                    lawDiffViews.remove("stackItem:" + subId);
                    cropThumbnailViews.remove("stack:" + subId);
                }
            }
        }
    }

    private boolean isChildView(View child, View ancestor) {
        View current = child;
        while (current != null) {
            if (current == ancestor) return true;
            ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
        }
        return false;
    }

    private void addOrder(JSONObject order, View.OnTouchListener cardDrag) {
        String type = order.optString("type", "single");
        String id = order.optString("id", "");
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(9), dp(8), dp(9), dp(8));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.rgb(35, 46, 64));
        cardBg.setCornerRadius(dp(9));
        cardBg.setStroke(dp(1), Color.rgb(59, 82, 117));
        card.setBackground(cardBg);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = dp(5);
        content.addView(card, cardLp);

        LinearLayout headingRow = new LinearLayout(this);
        headingRow.setOrientation(LinearLayout.HORIZONTAL);
        headingRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = new TextView(this);
        if (type.equals("stack")) {
            String stackHeading = "夾疊單 · " + order.optInt("pending", 0) + "單 · $" + order.optString("amount", "0");
            SpannableString coloredHeading = new SpannableString(stackHeading);
            int typeEnd = "夾疊單".length();
            int countStart = stackHeading.indexOf("· ") + 2;
            int countEnd = stackHeading.indexOf("單", countStart) + 1;
            int amountStart = stackHeading.lastIndexOf("$");
            coloredHeading.setSpan(new ForegroundColorSpan(Color.rgb(192, 132, 252)), 0, typeEnd, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE);
            coloredHeading.setSpan(new ForegroundColorSpan(Color.WHITE), countStart, countEnd, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE);
            coloredHeading.setSpan(new ForegroundColorSpan(Color.rgb(253, 224, 71)), amountStart, stackHeading.length(), SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE);
            heading.setText(coloredHeading);
        } else {
            heading.setText("$" + order.optString("amount", "0") + " ·");
            heading.setTextColor(Color.rgb(253, 224, 71));
        }
        heading.setTextSize(13);
        heading.setTypeface(null, Typeface.BOLD);
        headingRow.addView(heading, new LinearLayout.LayoutParams(-2, -2));
        if (type.equals("single")) {
            TextView kmLabel = new TextView(this);
            kmLabel.setText(order.optString("km", "0") + "km");
            kmLabel.setTextColor(Color.WHITE);
            kmLabel.setTextSize(13);
            kmLabel.setTypeface(null, Typeface.BOLD);
            LinearLayout.LayoutParams kmLp = new LinearLayout.LayoutParams(-2, -2);
            kmLp.leftMargin = dp(3);
            headingRow.addView(kmLabel, kmLp);
            addRateBadge(headingRow, order);
        } else if (type.equals("stack")) {
            JSONArray stackItems = order.optJSONArray("items");
            double totalKm = 0;
            if (stackItems != null) {
                for (int i = 0; i < stackItems.length(); i++) {
                    JSONObject stackItem = stackItems.optJSONObject(i);
                    if (stackItem != null) totalKm += stackItem.optDouble("km", 0);
                }
            }
            JSONObject stackRateData = new JSONObject();
            try {
                stackRateData.put("amount", order.optDouble("amount", 0));
                stackRateData.put("km", totalKm);
            } catch (Exception ignored) {
            }
            addStackRateText(headingRow, stackRateData);
        }
        addCropThumbnail(headingRow, order.optString("ocrCropDataUrl", ""), type + ":" + id);
        card.addView(headingRow);

        if (type.equals("single")) {
            addTimer(card, order.optLong("start", 0L));
            TextView law = new TextView(this);
            law.setText("專法差額 " + order.optString("lawDiff", "$0"));
            law.setTextColor(Color.rgb(96, 165, 250));
            law.setTextSize(15);
            card.addView(law);
            lawDiffViews.put(type + ":" + id, law);
            addInfoBadges(card, order);

            addActionRow(card,
                    "取消單", "cancel-single", id, "", "",
                    order.optBoolean("picked", false) ? "已取餐" : "待取餐",
                    "toggle-picked-single", id, "", "",
                    "送達", "deliver-single", id, "", "");
        } else {
            JSONArray items = order.optJSONArray("items");
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject sub = items.optJSONObject(i);
                    if (sub == null) continue;

                    LinearLayout subCard = new LinearLayout(this);
                    subCard.setOrientation(LinearLayout.VERTICAL);
                    subCard.setPadding(dp(8), dp(7), dp(8), dp(7));
                    GradientDrawable subBg = new GradientDrawable();
                    subBg.setColor(Color.rgb(20, 34, 52));
                    subBg.setCornerRadius(dp(8));
                    subBg.setStroke(dp(1), Color.rgb(59, 82, 117));
                    subCard.setBackground(subBg);
                    LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-1, -2);
                    subLp.topMargin = dp(6);

                    LinearLayout subHeadingRow = new LinearLayout(this);
                    subHeadingRow.setOrientation(LinearLayout.HORIZONTAL);
                    subHeadingRow.setGravity(Gravity.CENTER_VERTICAL);
                    TextView subTitle = new TextView(this);
                    subTitle.setText("子單 #" + sub.optInt("number", i + 1)
                            + "  $" + sub.optString("amount", "0") + " ·");
                    subTitle.setTextColor(Color.LTGRAY);
                    subTitle.setTextSize(12);
                    subHeadingRow.addView(subTitle, new LinearLayout.LayoutParams(-2, -2));
                    TextView subKmLabel = new TextView(this);
                    subKmLabel.setText(sub.optString("km", "0") + "km");
                    subKmLabel.setTextColor(Color.LTGRAY);
                    subKmLabel.setTextSize(12);
                    LinearLayout.LayoutParams subKmLp = new LinearLayout.LayoutParams(-2, -2);
                    subKmLp.leftMargin = dp(3);
                    subHeadingRow.addView(subKmLabel, subKmLp);
                    addCropThumbnail(subHeadingRow, sub.optString("ocrCropDataUrl", ""), "stack:" + sub.optString("id", ""));
                    subCard.addView(subHeadingRow);

                    // 每筆子單在自己的子卡內顯示自己的計時，使用該子單接單時間。
                    // 子單計時只使用自己的接單時間，不得退回外層夾疊單時間。
                    addTimer(subCard, sub.optLong("start", 0L));

                    String subId = sub.optString("id", "").trim();
                    TextView subLaw = new TextView(this);
                    subLaw.setText("專法差額 " + sub.optString("lawDiff", "$0"));
                    subLaw.setTextColor(Color.rgb(96, 165, 250));
                    subLaw.setTextSize(13);
                    subCard.addView(subLaw);
                    if (!subId.isEmpty()) {
                        lawDiffViews.put("stackItem:" + subId, subLaw);
                    }

                    int subNumber = sub.optInt("number", i + 1);
                    if (subNumber == 2 && sub.optBoolean("fromPlus", false)) {
                        subCard.addView(makeBadge("夾/疊", Color.rgb(146, 64, 14)));
                    } else if (subNumber >= 3) {
                        subCard.addView(makeBadge("夾", Color.rgb(146, 64, 14)));
                    }

                    addInfoBadges(subCard, sub);
                    addActionRow(subCard,
                            "取消單", "cancel-sub", "", id, subId,
                            sub.optBoolean("picked", false) ? "已取餐" : "待取餐",
                            "toggle-picked-sub", "", id, subId,
                            "送達", "deliver-sub", "", id, subId);

                    card.addView(subCard, subLp);
                }
            }
            addActionRow(card, "整組送達", "deliver-stack-all", "", id, "",
                    "", "", "", "", "");
        }
    }

    private void addStackRateText(LinearLayout parent, JSONObject item) {
        double amount = item.optDouble("amount", 0);
        double km = item.optDouble("km", 0);
        double target = latestPayload.optDouble("kmRateTarget", 18);
        double rate = km > 0 ? amount / km : 0;

        String text = km > 0
                ? String.format(Locale.getDefault(), "$%.1f/km", rate)
                : "無公里";
        int textColor = km > 0 && rate < target
                ? Color.rgb(248, 113, 113)
                : (km > 0 && rate > target
                    ? Color.rgb(96, 165, 250)
                    : Color.WHITE);

        TextView label = new TextView(this);
        label.setText(text);
        label.setTextColor(textColor);
        label.setTextSize(13);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.leftMargin = dp(5);
        parent.addView(label, lp);
    }

    private void addRateBadge(LinearLayout parent, JSONObject item) {
        double amount = item.optDouble("amount", 0);
        double km = item.optDouble("km", 0);
        double target = latestPayload.optDouble("kmRateTarget", 18);
        double rate = km > 0 ? amount / km : 0;

        String text = km > 0
                ? String.format(Locale.getDefault(), "$%.1f/km", rate)
                : "無公里";
        int background = km > 0 && rate < target
                ? Color.rgb(220, 38, 38)
                : (km > 0 && rate > target
                    ? Color.rgb(37, 99, 235)
                    : Color.rgb(35, 50, 75));

        TextView badge = new TextView(this);
        badge.setText(text);
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(13);
        badge.setPadding(dp(5), dp(2), dp(5), dp(2));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(background);
        bg.setCornerRadius(dp(10));
        badge.setBackground(bg);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.leftMargin = dp(5);
        parent.addView(badge, lp);
    }

    private void addCropThumbnail(LinearLayout parent, String dataUrl, String viewKey) {
        ImageView thumbnail = new ImageView(this);
        thumbnail.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbnail.setBackgroundColor(Color.rgb(12, 18, 28));
        thumbnail.setPadding(dp(2), dp(2), dp(2), dp(2));
        LinearLayout.LayoutParams thumbLp = new LinearLayout.LayoutParams(dp(58), dp(58));
        thumbLp.leftMargin = dp(6);
        parent.addView(thumbnail, thumbLp);
        thumbnail.setVisibility(View.GONE);
        cropThumbnailViews.put(viewKey, thumbnail);
        if (dataUrl != null && !dataUrl.isEmpty()) {
            int separator = viewKey.indexOf(':');
            String orderId = separator >= 0 ? viewKey.substring(separator + 1) : viewKey;
            lockedImageKeys.add(imageBufferKey(orderId));
        }
        thumbnail.setOnClickListener(v -> {
            Object tag = thumbnail.getTag();
            if (!(tag instanceof Bitmap)) return;
            ImageView enlarged = new ImageView(this);
            enlarged.setImageBitmap((Bitmap) tag);
            enlarged.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int maxWidth = Math.min(dp(340), Math.max(dp(220), cachedScreenW - dp(40)));
            int maxHeight = Math.min(dp(560), Math.max(dp(280), cachedScreenH - dp(180)));
            enlarged.setAdjustViewBounds(true);
            enlarged.setMaxWidth(maxWidth);
            enlarged.setMaxHeight(maxHeight);
            AlertDialog dialog = new AlertDialog.Builder(this)
                    .setView(enlarged)
                    .setPositiveButton("關閉", null)
                    .create();
            if (dialog.getWindow() != null) {
                dialog.getWindow().setType(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE);
            }
            dialog.show();
        });
        if (dataUrl != null && !dataUrl.isEmpty()) updateCropThumbnail(viewKey, dataUrl);
    }

    private void addInfoBadges(LinearLayout parent, JSONObject item) {
        LinearLayout badges = new LinearLayout(this);
        badges.setOrientation(LinearLayout.HORIZONTAL);
        badges.setGravity(Gravity.CENTER_VERTICAL);
        badges.setPadding(0, dp(3), 0, dp(2));
        boolean hasAny = false;
        double bonus = item.optDouble("bonus", 0);
        if (bonus > 0 || item.optBoolean("hasBonusKeyword", false)) {
            String bonusText = bonus > 0
                    ? "報酬含加成 $" + String.format(Locale.getDefault(), "%.2f", bonus)
                    : "報酬含加成";
            TextView bonusBadge = makeBadge(bonusText, Color.rgb(126, 87, 194));
            bonusBadge.setTextSize(13);
            badges.addView(bonusBadge);
            hasAny = true;
        }
        double cash = item.optDouble("cash", 0);
        if (cash > 0 || item.optBoolean("hasCashKeyword", false)) {
            badges.addView(makeBadge(cash > 0
                    ? "現金 $" + String.format(Locale.getDefault(), "%.0f", cash) : "現金",
                    Color.rgb(22, 101, 92)));
            hasAny = true;
        }
        if (item.optBoolean("picked", false)) {
            badges.addView(makeBadge("已取餐", Color.rgb(30, 64, 175)));
            hasAny = true;
        }
        if (hasAny) parent.addView(badges);
    }

    private TextView makeBadge(String text, int color) {
        TextView badge = new TextView(this);
        badge.setText(text);
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(11);
        badge.setPadding(dp(6), dp(2), dp(6), dp(2));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(10));
        badge.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = dp(4);
        badge.setLayoutParams(lp);
        return badge;
    }

    private void addTimer(LinearLayout parent, long start) {
        TextView timer = new TextView(this);
        timer.setTextColor(Color.WHITE);
        timer.setTextSize(18);
        timer.setTypeface(null, Typeface.BOLD);
        parent.addView(timer);
        timerLabels.add(new TimerLabel(timer, start));
        updateTimer(timer, start);
    }

    private void updateTimer(TextView view, long start) {
        long sec = Math.max(0, (System.currentTimeMillis() - start) / 1000L);
        long h = sec / 3600, m = (sec % 3600) / 60, s = sec % 60;
        String next = String.format(Locale.getDefault(), "%02d:%02d:%02d", h, m, s);
        if (!next.contentEquals(view.getText())) {
            view.setText(next);
        }
    }

    private void addActionRow(LinearLayout parent,
                              String firstText, String firstAction, String firstId, String firstStack, String firstSub,
                              String secondText, String secondAction, String secondId, String secondStack, String secondSub) {
        addActionRow(parent, firstText, firstAction, firstId, firstStack, firstSub,
                secondText, secondAction, secondId, secondStack, secondSub,
                "", "", "", "", "");
    }

    private void addActionRow(LinearLayout parent,
                              String firstText, String firstAction, String firstId, String firstStack, String firstSub,
                              String secondText, String secondAction, String secondId, String secondStack, String secondSub,
                              String thirdText, String thirdAction, String thirdId, String thirdStack, String thirdSub) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(5), 0, 0);
        String[] labels = {firstText, secondText, thirdText};
        String[] actions = {firstAction, secondAction, thirdAction};
        String[] ids = {firstId, secondId, thirdId};
        String[] stacks = {firstStack, secondStack, thirdStack};
        String[] subs = {firstSub, secondSub, thirdSub};
        for (int i = 0; i < labels.length; i++) {
            if (labels[i] == null || labels[i].isEmpty()) continue;
            final int index = i;
            int color = ("cancel-sub".equals(actions[i]) || "cancel-single".equals(actions[i])) ? Color.rgb(220, 38, 38)
                    : (("toggle-picked-sub".equals(actions[i]) || "toggle-picked-single".equals(actions[i])) && "已取餐".equals(labels[i]) ? Color.rgb(251, 146, 60)
                    : (i == 0 ? Color.rgb(180, 83, 9)
                    : (i == 1 ? Color.rgb(22, 163, 74) : Color.rgb(37, 99, 235))));
            Button button = makeButton(labels[i], color);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(36), 1);
            if (row.getChildCount() > 0) lp.leftMargin = dp(4);
            row.addView(button, lp);
            button.setOnClickListener(v -> sendAction(actions[index], ids[index], stacks[index], subs[index]));
        }
        if (row.getChildCount() > 0) parent.addView(row);
    }

    private Button makeButton(String text, int color) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextSize(12);
        button.setAllCaps(false);
        button.setTextColor(Color.WHITE);
        button.setPadding(dp(3), 0, dp(3), 0);
        button.setMinHeight(dp(32));
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(color));
        return button;
    }

    private void sendAction(String action, String id, String stack, String sub) {
        MainActivity.dispatchOverlayAction(this, action, id, stack, sub);
    }

    private final Runnable timerTicker = new Runnable() {
        @Override public void run() {
            for (TimerLabel item : timerLabels) updateTimer(item.view, item.start);
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    public void onDestroy() {
        getSharedPreferences(SERVICE_STATE_PREFS, MODE_PRIVATE).edit()
                .putBoolean(SERVICE_ALIVE_KEY, false).apply();
        if (runningInstance == this) runningInstance = null;
        bubbleReceiveExecutor.shutdownNow();
        cardReceiveExecutor.shutdownNow();
        imageDecodeExecutor.shutdownNow();
        backgroundOcrExecutor.shutdownNow();
        backgroundOcr.close();
        handler.removeCallbacks(timerTicker);
        handler.removeCallbacks(screenshotHeartbeat);
        if (screenshotObserver != null) {
            try { getContentResolver().unregisterContentObserver(screenshotObserver); } catch (Exception ignored) {}
            screenshotObserver = null;
        }
        screenshotObserverRegistered = false;
        if (screenWakeReceiver != null) {
            try { unregisterReceiver(screenWakeReceiver); } catch (Exception ignored) {}
            screenWakeReceiver = null;
        }
        MainActivity.setOverlayActive(false);
        if (root != null && windowManager != null) {
            if (root.isAttachedToWindow() || isAddedToWindow) {
                try {
                    windowManager.removeViewImmediate(root);
                } catch (Exception e) {
                    Log.w("OVERLAY_DIAG", "window_remove_failed: Service 銷毀時移除 View 失敗", e);
                }
            }
            isAddedToWindow = false;
            root = null;
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
