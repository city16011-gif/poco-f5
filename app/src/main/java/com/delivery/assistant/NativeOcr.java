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

    public interface CropCallback {
        void onComplete(String rawText, Bitmap recognizedCrop);
    }

    private static final float CROP_BOTTOM_RATIO = 0.52f;
    private static final float CARD_TOP_SHIFT_RATIO = 0.32f;
    private static final int MAX_SIDE = 960;

    // 亮底（小白單）與暗底（夜間模式／深色卡片）門檻
    private static final float WHITE_CARD_BRIGHT_RATIO = 0.35f;
    private static final float DARK_CARD_DARK_RATIO = 0.15f;

    private static final Pattern DOLLAR_AMOUNT_PATTERN = Pattern.compile(
            "\\$\\s*(\\d{2,4}(?:\\.\\d{1,2})?)",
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
        recognizeWithCrop(source, callbackExecutor, (rawText, recognizedCrop) -> {
            if (recognizedCrop != null && !recognizedCrop.isRecycled()) recognizedCrop.recycle();
            callback.onComplete(rawText);
        });
    }

    public void recognizeWithCrop(Bitmap source, Executor callbackExecutor, CropCallback callback) {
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

            if (!isOrderCardRegion(cropped)) {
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
        java.util.regex.Matcher matcher = DOLLAR_AMOUNT_PATTERN.matcher(text);
        boolean hasValidDollarAmount = false;
        while (matcher.find()) {
            try {
                double amount = Double.parseDouble(matcher.group(1));
                if (amount >= 25.0 && amount <= 1500.0) {
                    hasValidDollarAmount = true;
                    break;
                }
            } catch (NumberFormatException ignored) {
                // Ignore malformed OCR amount tokens.
            }
        }
        return hasKm && hasValidDollarAmount;
    }

    private void runSecondRecognizer(
            InputImage image,
            Executor callbackExecutor,
            CropCallback callback,
            Bitmap cropped,
            Bitmap target,
            String firstText
    ) {
        TextRecognizer recognizer = getSecondRecognizer();

        recognizer.process(image)
                .addOnCompleteListener(callbackExecutor, secondTask -> {
                    String secondText = secondTask.isSuccessful() && secondTask.getResult() != null
                            ? secondTask.getResult().getText() : "";

                    String candidate = (firstText + "\n" + secondText).trim();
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

    private void finish(Bitmap cropped, Bitmap target, CropCallback callback, String text) {
        Bitmap preview = null;
        String resultText = text == null ? "" : text;
        if (!resultText.isEmpty() && target != null && !target.isRecycled()) {
            try {
                preview = target.copy(Bitmap.Config.ARGB_8888, false);
            } catch (Exception ignored) {
                preview = null;
            }
        }
        if (target != cropped && !target.isRecycled()) target.recycle();
        if (!cropped.isRecycled()) cropped.recycle();
        callback.onComplete(resultText, preview);
    }

    public synchronized void close() {
        firstRecognizer.close();
        if (secondRecognizer != null) {
            secondRecognizer.close();
            secondRecognizer = null;
        }
    }
}