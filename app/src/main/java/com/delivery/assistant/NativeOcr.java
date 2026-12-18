package com.delivery.assistant;

import android.graphics.Bitmap;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.util.concurrent.Executor;
import java.util.regex.Pattern;

/**
 * Native ML Kit OCR for screenshots. The Latin model runs first.
 * The Chinese model is created and invoked only when amount or distance is missing.
 * The returned text is parsed by the existing JS order parser.
 */
public final class NativeOcr {
    public interface Callback {
        void onComplete(String rawText);
    }

    private static final float CROP_BOTTOM_RATIO = 0.45f;
    private static final int MAX_SIDE = 960;

    private static final float WHITE_CARD_BRIGHT_RATIO = 0.52f;
    private static final float DARK_CARD_DARK_RATIO = 0.58f;
    private static final float CARD_MIN_COVERAGE = 0.45f;

    private static final Pattern AMOUNT_PATTERN = Pattern.compile(
            "(?<!\\d)\\$?\\s*(\\d{2,4}(?:\\.\\d+)?)(?!\\s*(?:km|公里|公裏|min|分鐘|分钟))",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern KM_PATTERN = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(?:公里|公裏|km)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern STACK_OR_CASH_PATTERN = Pattern.compile(
            "(?:夾單|疊單|收取現金|現金|\\+)",
            Pattern.CASE_INSENSITIVE
    );

    private final TextRecognizer firstRecognizer = TextRecognition.getClient(
            TextRecognizerOptions.DEFAULT_OPTIONS
    );

    // Create the fallback recognizer only when it is actually needed.
    private TextRecognizer secondRecognizer;

    public void warmup(Executor callbackExecutor) {
        Bitmap sample = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888);
        sample.eraseColor(android.graphics.Color.WHITE);
        firstRecognizer.process(InputImage.fromBitmap(sample, 0))
                .addOnCompleteListener(callbackExecutor, task -> {
                    if (!sample.isRecycled()) sample.recycle();
                });
    }

    // Automatic screenshots are filtered by the white/black offer-card region.
    // Manual image recognition remains unfiltered.
    public void recognizeAuto(Bitmap source, Executor callbackExecutor, Callback callback) {
        recognizeInternal(source, callbackExecutor, callback, true);
    }

    public void recognize(Bitmap source, Executor callbackExecutor, Callback callback) {
        recognizeInternal(source, callbackExecutor, callback, false);
    }

    private boolean isOrderCardRegion(Bitmap cropped) {
        if (cropped == null || cropped.isRecycled()) return false;
        int width = cropped.getWidth();
        int height = cropped.getHeight();
        if (width < 20 || height < 20) return false;

        int total = 0;
        int white = 0;
        int black = 0;
        int stepX = Math.max(1, width / 120);
        int stepY = Math.max(1, height / 100);

        for (int y = 0; y < height; y += stepY) {
            for (int x = 0; x < width; x += stepX) {
                int pixel = cropped.getPixel(x, y);
                int red = android.graphics.Color.red(pixel);
                int green = android.graphics.Color.green(pixel);
                int blue = android.graphics.Color.blue(pixel);
                int brightness = (red + green + blue) / 3;
                if (brightness >= 215) white++;
                if (brightness <= 48) black++;
                total++;
            }
        }

        if (total == 0) return false;
        float whiteRatio = (float) white / total;
        float darkRatio = (float) black / total;
        return (whiteRatio >= WHITE_CARD_BRIGHT_RATIO
                || darkRatio >= DARK_CARD_DARK_RATIO)
                && Math.max(whiteRatio, darkRatio) >= CARD_MIN_COVERAGE;
    }

    private void recognizeInternal(Bitmap source, Executor callbackExecutor,
                                   Callback callback, boolean filterOrderCard) {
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

            int cropHeight = Math.max(1, Math.min(height,
                    Math.round(height * CROP_BOTTOM_RATIO)));
            int cropTop = Math.max(0, height - cropHeight);
            cropped = Bitmap.createBitmap(source, 0, cropTop, width, cropHeight);

            if (filterOrderCard && !isOrderCardRegion(cropped)) {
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

        // First engine: if amount and distance are both found, finish immediately.
        firstRecognizer.process(image)
                .addOnSuccessListener(callbackExecutor, firstResult -> {
                    String firstText = firstResult == null ? "" : firstResult.getText();

                    if (hasRequiredFields(firstText)) {
                        finish(cropped, target, callback, firstText);
                        return;
                    }

                    // Only missing amount or distance reaches the fallback engine.
                    runSecondRecognizer(image, callbackExecutor, callback,
                            cropped, target);
                })
                .addOnFailureListener(callbackExecutor, error ->
                        // A failed first pass is also treated as missing required fields.
                        runSecondRecognizer(image, callbackExecutor, callback,
                                cropped, target));
    }

    private boolean hasRequiredFields(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        boolean hasAmount = AMOUNT_PATTERN.matcher(text).find();
        boolean hasKm = KM_PATTERN.matcher(text).find();
        boolean hasOrderCue = STACK_OR_CASH_PATTERN.matcher(text).find();
        return (hasAmount && hasKm) || (hasAmount && hasOrderCue);
    }

    private void runSecondRecognizer(
            InputImage image,
            Executor callbackExecutor,
            Callback callback,
            Bitmap cropped,
            Bitmap target
    ) {
        TextRecognizer recognizer = getSecondRecognizer();

        recognizer.process(image)
                .addOnCompleteListener(callbackExecutor, secondTask -> {
                    String secondText = secondTask.isSuccessful()
                            && secondTask.getResult() != null
                            ? secondTask.getResult().getText() : "";
                    finish(cropped, target, callback, secondText);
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
