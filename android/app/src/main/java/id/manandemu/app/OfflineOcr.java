package id.manandemu.app;

import android.content.Context;
import android.graphics.Bitmap;

import java.lang.reflect.Method;

/**
 * Bundled offline Japanese OCR (ML Kit Text Recognition v2, Japanese
 * model inside the APK). Called through reflection so the app still
 * builds/runs if the ML Kit AARs are absent; when present it runs fully
 * on-device with no API quota. Translation is not available offline:
 * the entry carries the Japanese text (reading/translation empty).
 */
public final class OfflineOcr {
    private OfflineOcr() {}

    public static boolean available() {
        try {
            Class.forName("com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static LearnStore.Entry scan(Context ctx, Bitmap crop, LearnStore store)
            throws Exception {
        if (!available())
            throw new Exception("ML Kit Japanese belum terbundel di build ini. "
                    + "Pilih mode Gemini Flash/Pro/Multi-Pass untuk scan API.");
        // JapaneseTextRecognizerOptions.Builder().build()
        Class<?> optCls = Class.forName(
                "com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions");
        Class<?> builderCls = Class.forName(
                "com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions$Builder");
        Object options = builderCls.getMethod("build").invoke(
                builderCls.getDeclaredConstructor().newInstance());
        // TextRecognition.getClient(options)
        Class<?> trCls = Class.forName("com.google.mlkit.vision.text.TextRecognition");
        Method getClient = null;
        for (Method m : trCls.getMethods())
            if (m.getName().equals("getClient") && m.getParameterCount() == 1) getClient = m;
        Object recognizer = getClient.invoke(null, options);
        // InputImage.fromBitmap(crop, 0)
        Class<?> imgCls = Class.forName("com.google.mlkit.vision.common.InputImage");
        Object image = imgCls.getMethod("fromBitmap", Bitmap.class, int.class)
                .invoke(null, crop, 0);
        // Task<Text> task = recognizer.process(image); Tasks.await(task)
        Object task = recognizer.getClass().getMethod("process", imgCls)
                .invoke(recognizer, image);
        Class<?> tasksCls = Class.forName("com.google.android.gms.tasks.Tasks");
        Object text = tasksCls.getMethod("await", Class.forName("com.google.android.gms.tasks.Task"))
                .invoke(null, task);
        String jp = (String) text.getClass().getMethod("getText").invoke(text);
        try { recognizer.getClass().getMethod("close").invoke(recognizer); }
        catch (Throwable ignored) {}
        if (jp == null || jp.trim().isEmpty())
            throw new Exception("OCR offline tidak membaca teks Jepang di ROI. "
                    + "Geser ROI (Focus Mode) atau coba mode Gemini Pro.");
        LearnStore.Entry e = new LearnStore.Entry();
        e.time = System.currentTimeMillis();
        e.jp = jp.trim();
        e.reading = "";
        e.translation = "(OCR offline: terjemahan butuh mode API)";
        e.vocab = "";
        return e;
    }
}
