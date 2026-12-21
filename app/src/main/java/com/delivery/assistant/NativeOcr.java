package com.delivery.assistant;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.util.Base64;
import java.io.ByteArrayOutputStream;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.util.concurrent.Executor;
import java.util.regex.Pattern;

public final class NativeOcr {
    public interface Callback {
        void onComplete(String rawText, String croppedDataUrl);
    }

    public interface KmCallback {
        void onComplete(double km);
    }

    private static final float CROP_BOTTOM_RATIO = 0.52f;
    private static final float CARD_TOP_SHIFT_RATIO = 0.32f;
    private static final int MAX_SIDE = 960;

    // 亮底（小白單）與暗底（夜間模式／深色卡片）門檻
    private static final float WHITE_CARD_BRIGHT_RATIO = 0.35f;
    private static final float DARK_CARD_DARK_RATIO = 0.15f;

    private static final Pattern DOLLAR_AMOUNT_PATTERN = Pattern.compile(
            "\\$\\s*(\\d{2,3}(?:\\.\\d{1,2})?)(?!\\d)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern KM_PATTERN = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(?:公里|公裏|km)(?![A-Za-z])",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern CASH_PAYMENT_PATTERN = Pattern.compile(
            "(現金付款|現金收取|收現金額|收取現金|應收現金|代收現金|現金訂單|現金單|付現|收現|代收|現金)",
            Pattern.CASE_INSENSITIVE
    );

    private final TextRecognizer firstRecognizer =
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);

    private TextRecognizer secondRecognizer;

    public void warmup(Executor callbackExecutor) {
        Bitmap sample = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888);
        sample.eraseColor(Color.WHITE);
        firstRecognizer.process(InputImage.fromBitmap(sample, 0))
                .addOnCompleteListener(callbackExecutor, task -> {
                    if (!sample.isRecycled()) sample.recycle();
                });
    }

    public void recognize(Bitmap source, Executor callbackExecutor, Callback callback) {
        recognize(source, callbackExecutor, callback, true);
    }

    // 手動選圖不受自動截圖的卡片外觀／訂單關鍵字門檻限制；
    // 是否建立訂單仍由既有金額解析規則決定。
    public void recognizeManual(Bitmap source, Executor callbackExecutor, Callback callback) {
        recognize(source, callbackExecutor, callback, false);
    }

    private void recognize(Bitmap source, Executor callbackExecutor, Callback callback,
                           boolean enforceOrderScreenFilter) {
        if (source == null || source.isRecycled()) {
            callback.onComplete("", null);
            return;
        }

        final Bitmap cropped;
        final Bitmap target;

        try {
            int width = source.getWidth();
            int height = source.getHeight();

            if (width <= 0 || height <= 0) {
                callback.onComplete("", null);
                return;
            }

            int baseHeight = Math.max(1, Math.min(height,
                    Math.round(height * CROP_BOTTOM_RATIO)));
            int topShift = Math.max(0, Math.round(height * CARD_TOP_SHIFT_RATIO));
            int cropTop = Math.max(0, height - baseHeight - topShift);
            int cropHeight = Math.max(1, Math.min(height - cropTop, baseHeight + topShift));

            cropped = Bitmap.createBitmap(source, 0, cropTop, width, cropHeight);

            if (enforceOrderScreenFilter && !isOrderCardRegion(cropped)) {
                if (!cropped.isRecycled()) cropped.recycle();
                callback.onComplete("", null);
                return;
            }

            int longest = Math.max(cropped.getWidth(), cropped.getHeight());
            if (longest > MAX_SIDE) {
                float scale = (float) MAX_SIDE / (float) longest;
                target = Bitmap.createScaledBitmap(
                        cropped,
                        Math.max(1, Math.round(cropped.getWidth() * scale)),
                        Math.max(1, Math.round(cropped.getHeight() * scale)),
                        true
                );
            } else {
                target = cropped;
            }
        } catch (Exception error) {
            callback.onComplete("", null);
            return;
        }

        InputImage image = InputImage.fromBitmap(target, 0);

        firstRecognizer.process(image)
                .addOnSuccessListener(callbackExecutor, firstResult -> {
                    String firstText = firstResult == null ? "" : firstResult.getText();
                    runSecondRecognizer(image, callbackExecutor, callback, cropped, target, firstText, enforceOrderScreenFilter);
                })
                .addOnFailureListener(callbackExecutor, error ->
                        runSecondRecognizer(image, callbackExecutor, callback, cropped, target, "", enforceOrderScreenFilter));
    }

    // 背景補公里只辨識原始截圖指定 ROI，不執行完整訂單 OCR，也不改動原圖。
    public void recognizeKmOnly(Bitmap source, Executor callbackExecutor, KmCallback callback) {
        if (source == null || source.isRecycled()) {
            callback.onComplete(0);
            return;
        }

        final Bitmap roi;
        try {
            int width = source.getWidth();
            int height = source.getHeight();
            int left = Math.max(0, Math.round(width * 0.15f));
            int top = Math.max(0, Math.round(height * 0.68f));
            int roiWidth = Math.max(1, Math.min(width - left, Math.round(width * 0.80f)));
            int roiHeight = Math.max(1, Math.min(height - top, Math.round(height * 0.10f)));
            roi = Bitmap.createBitmap(source, left, top, roiWidth, roiHeight);
        } catch (Exception error) {
            callback.onComplete(0);
            return;
        }

        InputImage image = InputImage.fromBitmap(roi, 0);
        firstRecognizer.process(image)
                .addOnSuccessListener(callbackExecutor, firstResult -> {
                    String firstText = firstResult == null ? "" : firstResult.getText();
                    recognizeKmWithSecond(image, roi, callbackExecutor, callback, firstText);
                })
                .addOnFailureListener(callbackExecutor, error ->
                        recognizeKmWithSecond(image, roi, callbackExecutor, callback, ""));
    }

    private void recognizeKmWithSecond(
            InputImage image, Bitmap roi, Executor callbackExecutor,
            KmCallback callback, String firstText
    ) {
        getSecondRecognizer().process(image)
                .addOnCompleteListener(callbackExecutor, secondTask -> {
                    String secondText = secondTask.isSuccessful() && secondTask.getResult() != null
                            ? secondTask.getResult().getText() : "";
                    String combined = (firstText + "\n" + secondText).trim();
                    java.util.regex.Matcher matcher = KM_PATTERN.matcher(combined);
                    double km = 0;
                    while (matcher.find()) {
                        try {
                            double candidate = Double.parseDouble(matcher.group(1));
                            if (candidate > 0 && candidate <= 100) {
                                km = candidate;
                                break;
                            }
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    if (!roi.isRecycled()) roi.recycle();
                    callback.onComplete(km);
                });
    }

    private boolean isOrderCardRegion(Bitmap bmp) {
        if (bmp == null || bmp.isRecycled()) return false;

        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int stepX = Math.max(1, w / 24);
        int stepY = Math.max(1, h / 18);

        int total = 0;
        int brightCount = 0;
        int darkCount = 0;

        int startY = Math.round(h * 0.12f);
        int endY = Math.round(h * 0.92f);

        for (int y = startY; y < endY; y += stepY) {
            for (int x = stepX; x < w - stepX; x += stepX) {
                int pixel = bmp.getPixel(x, y);
                float lum = 0.299f * Color.red(pixel)
                        + 0.587f * Color.green(pixel)
                        + 0.114f * Color.blue(pixel);
                total++;
                if (lum >= 195f) brightCount++;
                if (lum <= 120f) darkCount++;
            }
        }

        if (total == 0) return false;

        float brightRatio = (float) brightCount / total;
        float darkRatio = (float) darkCount / total;

        return brightRatio >= WHITE_CARD_BRIGHT_RATIO
                || darkRatio >= DARK_CARD_DARK_RATIO;
    }

    // 金額以外還必須出現外送訂單畫面線索，避免一般截圖中的金額誤開單。
    private boolean hasOrderScreenFeatures(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String normalized = text.toLowerCase(java.util.Locale.ROOT);
        return normalized.contains("uber eats")
                || normalized.contains("外送")
                || normalized.contains("訂單")
                || normalized.contains("取餐")
                || normalized.contains("送達")
                ;
    }

    private boolean hasValidDollarAmount(String text) {
        if (text == null || text.trim().isEmpty()) return false;

        java.util.regex.Matcher matcher = DOLLAR_AMOUNT_PATTERN.matcher(text);
        while (matcher.find()) {
            try {
                double amount = Double.parseDouble(matcher.group(1));
                if (amount >= 25.0 && amount <= 999.0) {
                    return true;
                }
            } catch (NumberFormatException ignored) {
                // Ignore malformed OCR amount tokens.
            }
        }
        return false;
    }

    private void runSecondRecognizer(
            InputImage image,
            Executor callbackExecutor,
            Callback callback,
            Bitmap cropped,
            Bitmap target,
            String firstText,
            boolean enforceOrderScreenFilter
    ) {
        TextRecognizer recognizer = getSecondRecognizer();

        recognizer.process(image)
                .addOnCompleteListener(callbackExecutor, secondTask -> {
                    String secondText = secondTask.isSuccessful() && secondTask.getResult() != null
                            ? secondTask.getResult().getText() : "";

                    String candidate = (firstText + "\n" + secondText).trim();
                    String filtered = !enforceOrderScreenFilter
                            || (hasValidDollarAmount(candidate) && hasOrderScreenFeatures(candidate))
                            ? candidate : "";

                    finish(cropped, target, callback, filtered);
                });
    }

    private synchronized TextRecognizer getSecondRecognizer() {
        if (secondRecognizer == null) {
            secondRecognizer = TextRecognition.getClient(
                    new ChineseTextRecognizerOptions.Builder().build()
            );
        }
        return secondRecognizer;
    }

    private void finish(Bitmap cropped, Bitmap target, Callback callback, String text) {
        String croppedDataUrl = null;
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            // target 就是 ML Kit 實際辨識的 Bitmap（必要時已縮放至 MAX_SIDE）。
            if (target != null && !target.isRecycled()
                    && target.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                croppedDataUrl = "data:image/png;base64,"
                        + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP);
            }
        } catch (Exception ignored) {
        }
        if (target != null && target != cropped && !target.isRecycled()) target.recycle();
        if (cropped != null && !cropped.isRecycled()) cropped.recycle();
        callback.onComplete(text == null ? "" : text, croppedDataUrl);
    }

    public synchronized void close() {
        firstRecognizer.close();
        if (secondRecognizer != null) {
            secondRecognizer.close();
            secondRecognizer = null;
        }
    }
}