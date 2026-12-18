package com.delivery.assistant;

import android.graphics.Bitmap;

import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.util.concurrent.Executor;
import java.util.regex.Pattern;

/**
 * Native ML Kit OCR for screenshots. It scans the lower offer-card area first,
 * uses the fast Latin model, and only invokes the Chinese model when key fields
 * are missing. The returned text is parsed by the existing JS order parser.
 */
public final class NativeOcr {
    public interface Callback {
        void onComplete(String rawText);
    }

    private static final float CROP_BOTTOM_RATIO = 0.45f;
    private static final int MAX_SIDE = 960;

    private static final Pattern AMOUNT_PATTERN = Pattern.compile(
            "(?<!\\d)\\$?\\s*(\\d{2,4}(?:\\.\\d+)?)(?!\\s*(?:km|公里|公裏|min|分鐘|分钟))",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern KM_PATTERN = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(?:公里|公裏|km)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private final TextRecognizer latinRecognizer = TextRecognition.getClient(
            TextRecognizerOptions.DEFAULT_OPTIONS
    );
    private final TextRecognizer chineseRecognizer = TextRecognition.getClient(
            new ChineseTextRecognizerOptions.Builder().build()
    );

    public void warmup(Executor callbackExecutor) {
        Bitmap sample = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888);
        sample.eraseColor(android.graphics.Color.WHITE);
        latinRecognizer.process(InputImage.fromBitmap(sample, 0))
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

            int cropHeight = Math.max(1, Math.min(height,
                    Math.round(height * CROP_BOTTOM_RATIO)));
            int cropTop = Math.max(0, height - cropHeight);
            cropped = Bitmap.createBitmap(source, 0, cropTop, width, cropHeight);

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
        latinRecognizer.process(image)
                .addOnSuccessListener(callbackExecutor, latinResult -> {
                    String latinText = latinResult == null ? "" : latinResult.getText();
                    if (needsChineseFallback(latinText)) {
                        chineseRecognizer.process(image)
                                .addOnCompleteListener(callbackExecutor, chineseTask -> {
                                    String chineseText = chineseTask.isSuccessful()
                                            && chineseTask.getResult() != null
                                            ? chineseTask.getResult().getText() : "";
                                    String combined = latinText.trim().isEmpty()
                                            ? chineseText
                                            : (chineseText.trim().isEmpty()
                                                ? latinText
                                                : latinText + "\n---\n" + chineseText);
                                    finish(cropped, target, callback, combined);
                                });
                    } else {
                        finish(cropped, target, callback, latinText);
                    }
                })
                .addOnFailureListener(callbackExecutor, error ->
                        finish(cropped, target, callback, ""));
    }

    private boolean needsChineseFallback(String text) {
        if (text == null || text.trim().isEmpty()) return true;
        return !AMOUNT_PATTERN.matcher(text).find()
                || !KM_PATTERN.matcher(text).find();
    }

    private void finish(Bitmap cropped, Bitmap target, Callback callback, String text) {
        if (target != cropped && !target.isRecycled()) target.recycle();
        if (!cropped.isRecycled()) cropped.recycle();
        callback.onComplete(text == null ? "" : text);
    }

    public void close() {
        latinRecognizer.close();
        chineseRecognizer.close();
    }
}
