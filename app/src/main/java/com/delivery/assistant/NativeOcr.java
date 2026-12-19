package com.delivery.assistant;

import android.graphics.Bitmap;
import android.graphics.Color;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.util.concurrent.Executor;
import java.util.regex.Pattern;

public final class NativeOcr {
    public interface Callback {
        void onComplete(String rawText);
    }

    private static final float CROP_BOTTOM_RATIO = 0.52f;
    private static final float CARD_TOP_SHIFT_RATIO = 0.32f;
    private static final int MAX_SIDE = 960;

    // 亮底（小白單）與暗底（夜間模式／深色卡片）門檻
    private static final float WHITE_CARD_BRIGHT_RATIO = 0.35f;
    private static final float DARK_CARD_DARK_RATIO = 0.15f;

    private static final Pattern AMOUNT_PATTERN = Pattern.compile(
            "(?<!\\d)\\$?\\s*(\\d{2,4}(?:\\.\\d+)?)(?!\\s*(?:km|公里|公裏|min|分鐘|分钟))",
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

    private static final Pattern ADD_ORDER_PATTERN = Pattern.compile(
            "新增\\s*(?:外送\\s*)?訂單|\\+|＋",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern DELIVERY_CUE_PATTERN = Pattern.compile(
            "外送",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern MONEY_MARKER_PATTERN = Pattern.compile(
            "\\$|預估報酬|預估收入|行程費用|基本報酬|總計|報酬|金額|費用",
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
        if (source == null || source.isRecycled()) {
            callback.onComplete("");
            return;
        }

        final Bitmap cropped;
        final Bitmap target;

        try {
            int width = source.getWidth();
            int height = source.getHeight();

            if (width <= 0 || height <= 0) {
                callback.onComplete("");
                return;
            }

            int baseHeight = Math.max(1, Math.min(height,
                    Math.round(height * CROP_BOTTOM_RATIO)));
            int topShift = Math.max(0, Math.round(height * CARD_TOP_SHIFT_RATIO));
            int cropTop = Math.max(0, height - baseHeight - topShift);
            int cropHeight = Math.max(1, Math.min(height - cropTop, baseHeight + topShift));

            cropped = Bitmap.createBitmap(source, 0, cropTop, width, cropHeight);

            if (!isOrderCardRegion(cropped)) {
                if (!cropped.isRecycled()) cropped.recycle();
                callback.onComplete("");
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
            callback.onComplete("");
            return;
        }

        InputImage image = InputImage.fromBitmap(target, 0);

        firstRecognizer.process(image)
                .addOnSuccessListener(callbackExecutor, firstResult -> {
                    String firstText = firstResult == null ? "" : firstResult.getText();
                    if (hasRequiredFields(firstText)) {
                        finish(cropped, target, callback, firstText);
                        return;
                    }
                    runSecondRecognizer(image, callbackExecutor, callback, cropped, target, firstText);
                })
                .addOnFailureListener(callbackExecutor, error ->
                        runSecondRecognizer(image, callbackExecutor, callback, cropped, target, ""));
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

    private boolean hasRequiredFields(String text) {
        if (text == null || text.trim().isEmpty()) return false;

        boolean hasKm = KM_PATTERN.matcher(text).find();
        boolean hasCashPayment = CASH_PAYMENT_PATTERN.matcher(text).find();
        boolean hasAddOrder = ADD_ORDER_PATTERN.matcher(text).find();
        boolean hasDeliveryCue = DELIVERY_CUE_PATTERN.matcher(text).find();
        boolean hasMoneyMarker = MONEY_MARKER_PATTERN.matcher(text).find();
        boolean hasAmount = AMOUNT_PATTERN.matcher(text).find();

        return hasKm && hasCashPayment && hasAddOrder
                && hasDeliveryCue && hasMoneyMarker && hasAmount;
    }

    private void runSecondRecognizer(
            InputImage image,
            Executor callbackExecutor,
            Callback callback,
            Bitmap cropped,
            Bitmap target,
            String firstText
    ) {
        TextRecognizer recognizer = getSecondRecognizer();

        recognizer.process(image)
                .addOnCompleteListener(callbackExecutor, secondTask -> {
                    String secondText = secondTask.isSuccessful() && secondTask.getResult() != null
                            ? secondTask.getResult().getText() : "";

                    String candidate = !secondText.trim().isEmpty() ? secondText : firstText;
                    String filtered = hasRequiredFields(candidate) ? candidate : "";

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
        if (target != cropped && !target.isRecycled()) target.recycle();
        if (!cropped.isRecycled()) cropped.recycle();
        callback.onComplete(text == null ? "" : text);
    }

    public synchronized void close() {
        firstRecognizer.close();
        if (secondRecognizer != null) {
            secondRecognizer.close();
            secondRecognizer = null;
        }
    }
}