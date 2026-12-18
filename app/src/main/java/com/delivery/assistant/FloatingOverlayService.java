package com.delivery.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class FloatingOverlayService extends Service {
    private static volatile FloatingOverlayService runningInstance;
    private static volatile boolean appVisible = true;

    public static void setAppVisible(boolean visible) {
        appVisible = visible;
        FloatingOverlayService service = runningInstance;
        if (service != null) {
            service.handler.post(() -> {
                if (service.root != null) {
                    service.root.setVisibility(visible ? View.GONE : View.VISIBLE);
                }
            });
        }
    }
    private static final String CHANNEL_ID = "delivery_overlay_channel";
    private static final int NOTIFICATION_ID = 5505;
    public static final String EXTRA_PAYLOAD = "overlay_payload";

    private WindowManager windowManager;
    private WindowManager.LayoutParams windowParams;
    private LinearLayout root;
    private LinearLayout header;
    private LinearLayout content;
    private ScrollView scroll;
    private TextView title;
    private TextView count;
    private LinearLayout panelHeader;
    private TextView panelStackBadge;
    private boolean expanded = false;
    private boolean foregroundStarted = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    // Coalesce touch MOVE events to one WindowManager update per display frame.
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
    private final Object payloadLock = new Object();
    private String pendingPayload;
    private boolean payloadUpdatePosted = false;
    private final Runnable applyPendingPayload = new Runnable() {
        @Override public void run() {
            String payload;
            synchronized (payloadLock) {
                payload = pendingPayload;
                pendingPayload = null;
                payloadUpdatePosted = false;
            }
            if (payload != null) applyPayload(payload);
        }
    };
    private JSONObject latestPayload = new JSONObject();

    private static class TimerLabel {
        final TextView view;
        final long start;
        TimerLabel(TextView view, long start) { this.view = view; this.start = start; }
    }

    private static class MaxHeightScrollView extends ScrollView {
        private int maxHeightPx;

        MaxHeightScrollView(Context context) {
            super(context);
        }

        void setMaxHeightPx(int heightPx) {
            maxHeightPx = Math.max(1, heightPx);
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

    public static boolean updateIfRunning(String payload) {
        FloatingOverlayService service = runningInstance;
        if (service == null) return false;
        synchronized (service.payloadLock) {
            service.pendingPayload = payload == null ? "{}" : payload;
            if (!service.payloadUpdatePosted) {
                service.payloadUpdatePosted = true;
                service.handler.post(service.applyPendingPayload);
            }
        }
        return true;
    }

    public static void updateDynamicIfRunning(String payload) {
        FloatingOverlayService service = runningInstance;
        if (service == null) return;
        service.handler.post(() -> service.applyDynamicPayload(payload));
    }

    private void applyDynamicPayload(String raw) {
        try {
            JSONObject data = new JSONObject(raw == null ? "{}" : raw);
            JSONArray updates = data.optJSONArray("lawDiffs");
            if (updates == null) return;
            for (int i = 0; i < updates.length(); i++) {
                JSONObject item = updates.optJSONObject(i);
                if (item == null) continue;
                String key = item.optString("key", "");
                TextView view = lawDiffViews.get(key);
                if (view != null) {
                    view.setText("專法差額 " + item.optString("value", "待計算"));
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void applyPayload(String raw) {
        try { latestPayload = new JSONObject(raw == null ? "{}" : raw); }
        catch (Exception ignored) { latestPayload = new JSONObject(); }
        renderOverlay();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        runningInstance = this;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        createNotificationChannel();
        startForegroundCompat();
        createOverlay();
        handler.post(timerTicker);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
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
        if (root != null || !android.provider.Settings.canDrawOverlays(this)) return;

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.TRANSPARENT);
        root.setElevation(dp(12));

        header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setGravity(Gravity.CENTER);
        header.setPadding(dp(10), dp(0), dp(10), dp(0));
        android.graphics.drawable.GradientDrawable ballBackground =
                new android.graphics.drawable.GradientDrawable();
        ballBackground.setColor(Color.rgb(47, 128, 237));
        ballBackground.setCornerRadius(dp(999));
        ballBackground.setStroke(dp(2), Color.argb(71, 255, 255, 255));
        header.setBackground(ballBackground);
        header.setMinimumWidth(dp(66));
        header.setMinimumHeight(dp(64));

        title = new TextView(this);
        title.setText("");
        title.setVisibility(View.GONE);
        title.setGravity(Gravity.CENTER);
        title.setTextColor(Color.WHITE);
        title.setTextSize(14);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        header.addView(title, new LinearLayout.LayoutParams(-1, -2));

        count = new TextView(this);
        count.setText("0單");
        count.setGravity(Gravity.CENTER);
        count.setTextColor(Color.WHITE);
        count.setTextSize(14);
        count.setTypeface(null, android.graphics.Typeface.BOLD);
        header.addView(count, new LinearLayout.LayoutParams(-1, -2));
        root.addView(header, new LinearLayout.LayoutParams(-2, dp(64)));

        panelHeader = new LinearLayout(this);
        panelHeader.setOrientation(LinearLayout.HORIZONTAL);
        panelHeader.setGravity(Gravity.CENTER_VERTICAL);
        panelHeader.setPadding(dp(10), dp(7), dp(6), dp(4));
        TextView panelTitle = new TextView(this);
        panelTitle.setText("迷你懸浮卡片");
        panelTitle.setTextColor(Color.WHITE);
        panelTitle.setTextSize(14);
        panelTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        panelHeader.addView(panelTitle, new LinearLayout.LayoutParams(0, -2, 1));
        // 展開時整張懸浮卡片皆可拖曳；按鈕由各自 click listener 處理。
        panelHeader.setOnTouchListener(createCardDragTouchListener());
        root.setOnTouchListener(createCardDragTouchListener());
        panelStackBadge = makeBadge("夾疊", Color.rgb(146, 64, 14));
        panelHeader.addView(panelStackBadge, new LinearLayout.LayoutParams(-2, -2));
        Button addOne = makeButton("+單", Color.rgb(35, 48, 68));
        addOne.setOnClickListener(v -> sendAction("seed-single", "", "", ""));
        panelHeader.addView(addOne, new LinearLayout.LayoutParams(dp(48), dp(32)));
        Button collapse = makeButton("收合", Color.rgb(35, 48, 68));
        LinearLayout.LayoutParams collapseLp = new LinearLayout.LayoutParams(dp(52), dp(32));
        collapseLp.leftMargin = dp(4);
        panelHeader.addView(collapse, collapseLp);
        collapse.setOnClickListener(v -> { expanded = false; updateExpandedState(); });
        root.addView(panelHeader, new LinearLayout.LayoutParams(dp(328), -2));
        panelHeader.setVisibility(View.GONE);

        scroll = new MaxHeightScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(10), dp(2), dp(10), dp(10));
        scroll.setFillViewport(true);
        scroll.addView(content);
        // 卡片內容區也可拖曳；觸控手勢由整張懸浮卡共用的拖曳處理器接手。
        scroll.setOnTouchListener(createCardDragTouchListener());
        content.setOnTouchListener(createCardDragTouchListener());
        root.addView(scroll, new LinearLayout.LayoutParams(dp(328), dp(1)));
        scroll.setVisibility(View.GONE);

        header.setOnTouchListener(new View.OnTouchListener() {
            private float downX, downY;
            private int startX, startY;
            private boolean moved;
            @Override public boolean onTouch(View v, MotionEvent event) {
                if (windowParams == null) return false;
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getRawX(); downY = event.getRawY();
                        startX = windowParams.x; startY = windowParams.y;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - downX;
                        float dy = event.getRawY() - downY;
                        if (!moved && Math.hypot(dx, dy) > dp(7)) moved = true;
                        if (moved) {
                            scheduleDragUpdate(
                                    Math.max(0, startX + Math.round(dx)),
                                    Math.max(0, startY + Math.round(dy)));
                            return true;
                        }
                        return false;
                    case MotionEvent.ACTION_UP:
                        flushPendingDrag();
                        if (!moved) {
                            expanded = !expanded;
                            updateExpandedState();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        return true;
                }
                return false;
            }
        });

        windowParams = new WindowManager.LayoutParams(
                -2, dp(64),
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        windowParams.gravity = Gravity.TOP | Gravity.LEFT;
        windowParams.x = Math.max(0, getResources().getDisplayMetrics().widthPixels - dp(78));
        windowParams.y = dp(180);
        try {
            windowManager.addView(root, windowParams);
            root.setVisibility(appVisible ? View.GONE : View.VISIBLE);
            renderOverlay();
        } catch (Exception e) {
            root = null;
            stopSelf();
        }
    }

    private View.OnTouchListener createCardDragTouchListener() {
        return new View.OnTouchListener() {
            private float downX, downY;
            private int startX, startY;
            private boolean moved;

            @Override public boolean onTouch(View v, MotionEvent event) {
                if (windowParams == null || !expanded) return false;
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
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
                                    ? root.getWidth() : windowParams.width;
                            int cardHeight = root != null && root.getHeight() > 0
                                    ? root.getHeight() : windowParams.height;
                            int maxX = Math.max(0, getResources().getDisplayMetrics().widthPixels
                                    - cardWidth);
                            int maxY = Math.max(0, getResources().getDisplayMetrics().heightPixels
                                    - cardHeight);
                            scheduleDragUpdate(
                                    Math.max(0, Math.min(maxX, startX + Math.round(dx))),
                                    Math.max(0, Math.min(maxY, startY + Math.round(dy))));
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        flushPendingDrag();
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

    private void updateExpandedState() {
        if (root == null || scroll == null || windowParams == null) return;
        header.setVisibility(expanded ? View.GONE : View.VISIBLE);
        panelHeader.setVisibility(expanded ? View.VISIBLE : View.GONE);
        scroll.setVisibility(expanded ? View.VISIBLE : View.GONE);
        count.setText(countText(expanded));
        LinearLayout.LayoutParams scrollParams = (LinearLayout.LayoutParams) scroll.getLayoutParams();
        int screenHeightDp = Math.round(getResources().getDisplayMetrics().heightPixels
                / getResources().getDisplayMetrics().density);
        int panelMaxHeightDp = Math.max(120, Math.round(screenHeightDp * 0.64f) - 54);
        ((MaxHeightScrollView) scroll).setMaxHeightPx(dp(panelMaxHeightDp));
        scrollParams.height = expanded ? WindowManager.LayoutParams.WRAP_CONTENT : 1;
        scroll.setLayoutParams(scrollParams);
        android.graphics.drawable.GradientDrawable panelBg = new android.graphics.drawable.GradientDrawable();
        panelBg.setColor(Color.rgb(19, 27, 41));
        panelBg.setCornerRadius(dp(12));
        panelBg.setStroke(dp(1), Color.rgb(59, 82, 117));
        root.setBackground(expanded ? panelBg : null);
        root.setPadding(expanded ? dp(1) : 0, expanded ? dp(1) : 0,
                expanded ? dp(1) : 0, expanded ? dp(1) : 0);
        windowParams.width = expanded ? dp(328) : Math.max(dp(66), header.getMeasuredWidth());
        windowParams.height = expanded ? WindowManager.LayoutParams.WRAP_CONTENT : dp(64);
        try { windowManager.updateViewLayout(root, windowParams); } catch (Exception ignored) {}
    }

    private String countText(boolean showArrow) {
        int n = latestPayload.optInt("count", 0);
        return n + "單";
    }

    private void renderOverlay() {
        if (root == null) {
            createOverlay();
            if (root == null) return;
        }
        JSONArray orders = latestPayload.optJSONArray("orders");
        int n = latestPayload.optInt("count", 0);
        boolean hasStack = latestPayload.optBoolean("hasStack", false);
        boolean hasCash = latestPayload.optBoolean("hasCash", false);
        panelStackBadge.setVisibility(hasStack ? View.VISIBLE : View.GONE);
        title.setText(hasStack ? (hasCash ? "夾疊·現金" : "夾疊") : (hasCash ? "現金" : ""));
        title.setVisibility((hasStack || hasCash) ? View.VISIBLE : View.GONE);
        android.graphics.drawable.GradientDrawable ballBackground =
                new android.graphics.drawable.GradientDrawable();
        ballBackground.setColor(hasStack ? Color.rgb(146, 64, 14) : Color.rgb(47, 128, 237));
        ballBackground.setCornerRadius(dp(999));
        ballBackground.setStroke(dp(2), hasStack ? Color.rgb(251, 191, 36) : Color.argb(71, 255, 255, 255));
        header.setBackground(ballBackground);
        count.setText(countText(expanded));
        timerLabels.clear();
        lawDiffViews.clear();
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
                addOrder(order);
            }
        }
        updateExpandedState();
    }

    private void addOrder(JSONObject order) {
        String type = order.optString("type", "single");
        String id = order.optString("id", "");
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(9), dp(8), dp(9), dp(8));
        android.graphics.drawable.GradientDrawable cardBg = new android.graphics.drawable.GradientDrawable();
        cardBg.setColor(Color.rgb(35, 46, 64));
        cardBg.setCornerRadius(dp(9));
        cardBg.setStroke(dp(1), Color.rgb(59, 82, 117));
        card.setBackground(cardBg);
        card.setOnTouchListener(createCardDragTouchListener());
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = dp(5);
        content.addView(card, cardLp);

        TextView heading = new TextView(this);
        heading.setText(type.equals("stack")
                ? "夾疊單 · " + order.optInt("pending", 0) + "單 · $" + order.optString("amount", "0") + " · " + order.optString("km", "0") + "km"
                : "$" + order.optString("amount", "0") + " · " + order.optString("km", "0") + "km");
        heading.setTextColor(Color.WHITE);
        heading.setTextSize(13);
        heading.setTypeface(null, android.graphics.Typeface.BOLD);
        card.addView(heading);

        addTimer(card, order.optLong("start", 0L));
        TextView law = new TextView(this);
        law.setText("專法差額 " + order.optString("lawDiff", "待計算"));
        law.setTextColor(Color.rgb(96, 165, 250));
        law.setTextSize(15);
        card.addView(law);
        lawDiffViews.put(type + ":" + id, law);

        addInfoBadges(card, order);
        if (type.equals("single")) {
            addActionRow(card,
                    "取消單", "cancel-single", id, "", "",
                    order.optBoolean("picked", false) ? "取消取餐" : "標記已取餐",
                    "toggle-picked-single", id, "", "",
                    "送達", "deliver-single", id, "", "");
        } else {
            JSONArray items = order.optJSONArray("items");
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject sub = items.optJSONObject(i);
                    if (sub == null) continue;
                    TextView subTitle = new TextView(this);
                    subTitle.setText("子單 #" + sub.optInt("number", i + 1) + "  $" + sub.optString("amount", "0") + " · " + sub.optString("km", "0") + "km");
                    subTitle.setTextColor(Color.LTGRAY);
                    subTitle.setTextSize(12);
                    subTitle.setPadding(0, dp(6), 0, 0);
                    card.addView(subTitle);
                    int subNumber = sub.optInt("number", i + 1);
                    if (subNumber == 2 && sub.optBoolean("fromPlus", false)) {
                        card.addView(makeBadge("夾/疊", Color.rgb(146, 64, 14)));
                    } else if (subNumber >= 3) {
                        card.addView(makeBadge("夾", Color.rgb(146, 64, 14)));
                    }
                    addInfoBadges(card, sub);
                    addActionRow(card,
                            "取消單", "cancel-sub", "", id, sub.optString("id", ""),
                            sub.optBoolean("picked", false) ? "取消取餐" : "標記已取餐",
                            "toggle-picked-sub", "", id, sub.optString("id", ""),
                            "送達", "deliver-sub", "", id, sub.optString("id", ""));
                }
            }
            addActionRow(card, "整組送達", "deliver-stack-all", "", id, "",
                    "", "", "", "", "");
        }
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
                    ? "報酬含加成" + String.format(Locale.getDefault(), "%.2f", bonus)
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
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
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
        timer.setTypeface(null, android.graphics.Typeface.BOLD);
        parent.addView(timer);
        timerLabels.add(new TimerLabel(timer, start));
        updateTimer(timer, start);
    }

    private void updateTimer(TextView view, long start) {
        long sec = Math.max(0, (System.currentTimeMillis() - start) / 1000L);
        long h = sec / 3600, m = (sec % 3600) / 60, s = sec % 60;
        view.setText(String.format(Locale.getDefault(), "%02d:%02d:%02d", h, m, s));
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
            int color = i == 0 ? Color.rgb(180, 83, 9)
                    : (i == 1 ? Color.rgb(22, 163, 74) : Color.rgb(37, 99, 235));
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
        MainActivity.dispatchOverlayAction(action, id, stack, sub);
    }

    private final Runnable timerTicker = new Runnable() {
        @Override public void run() {
            for (TimerLabel item : timerLabels) updateTimer(item.view, item.start);
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    public void onDestroy() {
        handler.removeCallbacks(timerTicker);
        if (runningInstance == this) runningInstance = null;
        MainActivity.setOverlayActive(false);
        if (root != null && windowManager != null) {
            try { windowManager.removeView(root); } catch (Exception ignored) {}
            root = null;
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
