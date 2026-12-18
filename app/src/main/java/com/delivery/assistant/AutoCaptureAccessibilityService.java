package com.delivery.assistant;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;

public class AutoCaptureAccessibilityService extends AccessibilityService {
    private static final String UBER_DRIVER_PACKAGE = "com.ubercab.driver";
    private static volatile String foregroundPackage = "";
    private static volatile boolean connected = false;

    public static boolean isUberDriverForeground() {
        return connected && UBER_DRIVER_PACKAGE.equals(foregroundPackage);
    }

    public static boolean isServiceConnected() {
        return connected;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        connected = true;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getPackageName() == null) return;
        foregroundPackage = event.getPackageName().toString();
    }

    @Override
    public void onInterrupt() {
        foregroundPackage = "";
    }

    @Override
    public void onDestroy() {
        connected = false;
        foregroundPackage = "";
        super.onDestroy();
    }
}
