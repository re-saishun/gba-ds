package id.manandemu.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Environment;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ManandEmu Learning Screen storage + API client.
 * Config lives in the same states/prefs.cfg the native frontend uses
 * (learn_* keys). History/deck are TSV files beside it. The API key is
 * only ever read from prefs.cfg and sent to the user's chosen provider;
 * it is never logged.
 */
public final class LearnStore {
    private final Context ctx;
    private final File prefsFile;
    private final Map<String, String> cfg = new LinkedHashMap<>();

    public LearnStore(Context c) {
        ctx = c.getApplicationContext();
        prefsFile = findPrefs(c);
        reload();
    }

    private static File findPrefs(Context c) {
        File ext = Environment.getExternalStorageDirectory();
        File[] cand = {
                new File(ext, "GBA DS/states/prefs.cfg"),
                new File(c.getExternalFilesDir(null), "states/prefs.cfg"),
                new File(c.getFilesDir(), "states/prefs.cfg"),
        };
        for (File f : cand) if (f != null && f.isFile()) return f;
        return cand[0];
    }

    public synchronized void reload() {
        cfg.clear();
        if (!prefsFile.isFile()) return;
        try (BufferedReader r = new BufferedReader(new FileReader(prefsFile))) {
            String line;
            while ((line = r.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq > 0 && !line.trim().startsWith("#"))
                    cfg.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        } catch (Exception ignored) {}
    }

    public String get(String key, String def) {
        String v = cfg.get(key);
        return v == null || v.isEmpty() ? def : v;
    }

    public boolean getBool(String key, boolean def) {
        String v = cfg.get(key);
        if (v == null) return def;
        return v.equals("1") || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("on");
    }

    public int getInt(String key, int def) {
        try { return Integer.parseInt(cfg.get(key)); } catch (Exception e) { return def; }
    }

    public float getFloat(String key, float def) {
        try { return Float.parseFloat(cfg.get(key)); } catch (Exception e) { return def; }
    }

    /** Write keys into prefs.cfg, keeping every other line (native format). */
    public synchronized void put(Map<String, String> kv) {
        cfg.putAll(kv);
        List<String> kept = new ArrayList<>();
        if (prefsFile.isFile()) {
            try (BufferedReader r = new BufferedReader(new FileReader(prefsFile))) {
                String line;
                while ((line = r.readLine()) != null) {
                    int eq = line.indexOf('=');
                    String key = eq > 0 ? line.substring(0, eq).trim() : "";
                    if (!kv.containsKey(key)) kept.add(line);
                }
            } catch (Exception ignored) {}
        }
        try {
            File parent = prefsFile.getParentFile();
            if (parent != null) parent.mkdirs();
            try (FileWriter w = new FileWriter(prefsFile)) {
                if (kept.isEmpty()) w.write("# written by ManandEmu menus; overrides gba-ds.cfg\n");
                for (String l : kept) w.write(l + "\n");
                for (Map.Entry<String, String> e : kv.entrySet())
                    w.write(e.getKey() + " = " + e.getValue() + "\n");
            }
        } catch (Exception ignored) {}
    }

    public void put1(String k, String v) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(k, v);
        put(m);
    }

    /* ---- daily API limit ---- */

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    /** Reset the counter when the local day changed since last use. */
    public synchronized void checkDailyReset() {
        reload();
        String last = get("learn_api_last_used", "");
        if (!last.startsWith(today()) && getInt("learn_api_daily_count", 0) != 0) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("learn_api_daily_count", "0");
            put(m);
        }
    }

    public int dailyLimit() { return Math.max(0, getInt("learn_api_daily_limit", 100)); }
    public int dailyCount() { checkDailyReset(); return getInt("learn_api_daily_count", 0); }
    public boolean limitReached() { return dailyLimit() > 0 && dailyCount() >= dailyLimit(); }
    public String quotaText() { return dailyCount() + " / " + dailyLimit() + " req today"; }

    public synchronized void recordRequest() {
        checkDailyReset();
        Map<String, String> m = new LinkedHashMap<>();
        m.put("learn_api_daily_count", String.valueOf(getInt("learn_api_daily_count", 0) + 1));
        m.put("learn_api_last_used",
                new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(new Date()));
        put(m);
    }

    /* ---- history / deck (TSV beside prefs.cfg) ---- */

    public static final class Entry {
        public long time;
        public String jp = "", reading = "", translation = "", vocab = "";
        String toTsv() {
            return time + "\t" + esc(jp) + "\t" + esc(reading) + "\t" + esc(translation) + "\t" + esc(vocab);
        }
        static Entry fromTsv(String line) {
            String[] f = line.split("\t", -1);
            if (f.length < 4) return null;
            Entry e = new Entry();
            try { e.time = Long.parseLong(f[0]); } catch (Exception ignored) {}
            e.jp = unesc(f[1]); e.reading = unesc(f[2]); e.translation = unesc(f[3]);
            e.vocab = f.length > 4 ? unesc(f[4]) : "";
            return e;
        }
        private static String esc(String s) {
            return s == null ? "" : s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n");
        }
        private static String unesc(String s) {
            return s.replace("\\n", "\n").replace("\\t", "\t").replace("\\\\", "\\");
        }
    }

    private File dataFile(String name) {
        File parent = prefsFile.getParentFile();
        return new File(parent != null ? parent : ctx.getFilesDir(), name);
    }

    public List<Entry> loadEntries(String name) {
        List<Entry> out = new ArrayList<>();
        File f = dataFile(name);
        if (!f.isFile()) return out;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                Entry e = Entry.fromTsv(line);
                if (e != null) out.add(e);
            }
        } catch (Exception ignored) {}
        return out;
    }

    public void appendEntry(String name, Entry e) {
        try {
            File f = dataFile(name);
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            try (FileWriter w = new FileWriter(f, true)) { w.write(e.toTsv() + "\n"); }
        } catch (Exception ignored) {}
    }

    public List<Entry> history() { return loadEntries("learning_history.tsv"); }
    public List<Entry> deck() { return loadEntries("learning_deck.tsv"); }
    public void addHistory(Entry e) { if (getBool("learn_history", true)) appendEntry("learning_history.tsv", e); }
    public void addToDeck(Entry e) { appendEntry("learning_deck.tsv", e); }

    /** Export deck as Anki-importable CSV to Download/. Returns path or error. */
    public String exportDeckCsv() {
        List<Entry> cards = deck();
        if (cards.isEmpty()) return "Deck masih kosong.";
        String deckName = get("learn_anki_deck", "ManandEmu").replaceAll("[^A-Za-z0-9_-]", "_");
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File out = new File(dir, "ManandEmu-" + deckName + ".csv");
        try {
            dir.mkdirs();
            try (FileWriter w = new FileWriter(out)) {
                w.write("#separator:Comma\n#html:false\n#deck:" + get("learn_anki_deck", "ManandEmu") + "\n");
                w.write("Front,Back,Tags\n");
                for (Entry e : cards) {
                    String front = e.jp + (e.reading.isEmpty() ? "" : "\n" + e.reading);
                    String back = e.translation + (e.vocab.isEmpty() ? "" : "\n" + e.vocab);
                    w.write(csv(front) + "," + csv(back) + ",manandemu\n");
                }
            }
            return "Export " + cards.size() + " kartu ke " + out.getAbsolutePath()
                    + " (impor di Anki: File > Import).";
        } catch (Exception ex) {
            return "Export gagal: " + ex.getMessage();
        }
    }

    private static String csv(String s) {
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    /* ---- API: OCR + furigana + translation in one vision request ---- */

    public String provider() { return get("learn_api_provider", get("learn_api", "off")); }
    public String endpoint() { return get("learn_api_endpoint", get("learn_endpoint", "")); }
    public String apiKey() { return get("learn_api_key", ""); }

    /** OCR mode: gemini_flash | gemini_pro | multipass | mlkit_offline
     * (legacy api_vision -> flash, mlkit -> offline). */
    public String ocrMode() {
        String m = get("learn_ocr_engine", get("learn_ocr", "gemini_flash"));
        if ("api_vision".equals(m) || "off".equals(m)) return "gemini_flash";
        if ("mlkit".equals(m)) return "mlkit_offline";
        return m;
    }

    private String prompt() {
        boolean furi = getBool("learn_furigana", true);
        boolean precise = !"gemini_flash".equals(ocrMode());
        return "You are OCR for a Japanese retro game dialog screenshot"
                + (precise ? " with tiny pixel font (8x8/12x12 glyphs, jagged edges). "
                        + "Transcribe EXACTLY: keep punctuation, dakuten/handakuten, "
                        + "small kana, difficult kanji and any furigana printed by the game; "
                        + "never guess or autocomplete words; if a glyph is ambiguous pick "
                        + "the reading that fits the pixel shapes. "
                        + ("multipass".equals(ocrMode())
                           ? "Two images are attached: the original ROI and a high-contrast "
                             + "threshold version of the same ROI; compare both. " : "")
                        : ". Read ALL Japanese text in the image exactly. ")
                + "Reply ONLY with JSON, no markdown: "
                + "{\"japanese\":\"...\",\"reading\":\"" + (furi ? "full hiragana reading with furigana for kanji" : "")
                + "\",\"translation\":\"natural Indonesian translation\","
                + "\"vocab\":[{\"word\":\"...\",\"reading\":\"...\",\"meaning\":\"Indonesian meaning\"}]}. "
                + "If there is no Japanese text, japanese must be empty string.";
    }

    /** High-contrast threshold copy for Multi-Pass OCR. */
    public static Bitmap threshold(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);
        long sum = 0;
        for (int v : px) sum += ((v >> 16) & 0xFF) * 3 + ((v >> 8) & 0xFF) * 6 + (v & 0xFF);
        int mean = (int) (sum / Math.max(1, px.length) / 10);
        for (int i = 0; i < px.length; i++) {
            int v = px[i];
            int lum = (((v >> 16) & 0xFF) * 3 + ((v >> 8) & 0xFF) * 6 + (v & 0xFF)) / 10;
            // Contrast stretch around the mean, then hard threshold.
            int out = lum < mean ? 0xFF000000 : 0xFFFFFFFF;
            px[i] = out;
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
    }

    private static String pngB64(Bitmap b) {
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, png); // lossless: kanji strokes stay sharp
        return Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP);
    }

    private static String http(String method, String url, String body, String bearer) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        if (bearer != null) c.setRequestProperty("Authorization", "Bearer " + bearer);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = c.getResponseCode();
        InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (is != null) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        }
        String text = bos.toString("UTF-8");
        if (code < 200 || code >= 300)
            throw new Exception("HTTP " + code + ": " + text.substring(0, Math.min(300, text.length())));
        return text;
    }

    /** Test the configured provider/key. Returns a human result; never logs the key. */
    public String testConnection() {
        String p = provider(), key = apiKey();
        if ("off".equals(p)) return "Provider masih Off. Pilih Gemini/Groq/Custom dulu.";
        if (key.isEmpty()) return "API key kosong.";
        try {
            if ("gemini".equals(p)) {
                String base = endpoint().isEmpty()
                        ? "https://generativelanguage.googleapis.com" : endpoint();
                http("GET", base + "/v1beta/models?key=" + key, null, null);
            } else {
                String base = endpoint().isEmpty() ? "https://api.groq.com/openai/v1" : endpoint();
                http("GET", base.replaceAll("/+$", "") + "/models", null, key);
            }
            return "Koneksi OK (" + p + "). Kuota: " + quotaText();
        } catch (Exception e) {
            return "Koneksi gagal: " + e.getMessage();
        }
    }

    /** Scan a cropped dialog bitmap. Blocking; call off the UI thread. */
    public Entry scan(Bitmap crop) throws Exception {
        String p = provider(), key = apiKey();
        if ("off".equals(p)) throw new Exception("Translation API masih Off (Settings > Learning Screen).");
        if (key.isEmpty()) throw new Exception("API key kosong. Isi di Learning Screen > Settings > API key.");
        if (limitReached()) throw new Exception("Limit harian tercapai (" + quotaText() + "). Naikkan di Settings atau tunggu besok.");

        String mode = ocrMode();
        String b64 = pngB64(crop);
        String b64b = "multipass".equals(mode) ? pngB64(threshold(crop)) : null;
        String reply;
        if ("gemini".equals(p)) {
            String base = endpoint().isEmpty()
                    ? "https://generativelanguage.googleapis.com" : endpoint();
            JSONArray parts = new JSONArray().put(new JSONObject().put("text", prompt()));
            parts.put(new JSONObject().put("inline_data", new JSONObject()
                    .put("mime_type", "image/png").put("data", b64)));
            if (b64b != null) parts.put(new JSONObject().put("inline_data", new JSONObject()
                    .put("mime_type", "image/png").put("data", b64b)));
            JSONObject content = new JSONObject().put("parts", parts);
            JSONObject body = new JSONObject()
                    .put("contents", new JSONArray().put(content));
            String url = base.replaceAll("/+$", "")
                    + "/v1beta/models/" + ("gemini_pro".equals(mode) || "multipass".equals(mode)
                            ? "gemini-2.5-pro" : "gemini-2.5-flash")
                    + ":generateContent?key=" + key;
            JSONObject resp = new JSONObject(http("POST", url, body.toString(), null));
            reply = resp.getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts")
                    .getJSONObject(0).getString("text");
        } else {
            String base = endpoint().isEmpty() ? "https://api.groq.com/openai/v1" : endpoint();
            base = base.replaceAll("/+$", "");
            String url = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
            String model = "groq".equals(p)
                    ? "meta-llama/llama-4-scout-17b-16e-instruct" : "gpt-4o-mini";
            JSONObject textPart = new JSONObject().put("type", "text").put("text", prompt());
            JSONArray contentArr = new JSONArray().put(textPart);
            contentArr.put(new JSONObject().put("type", "image_url")
                    .put("image_url", new JSONObject().put("url", "data:image/png;base64," + b64)));
            if (b64b != null) contentArr.put(new JSONObject().put("type", "image_url")
                    .put("image_url", new JSONObject().put("url", "data:image/png;base64," + b64b)));
            JSONObject msg = new JSONObject().put("role", "user")
                    .put("content", contentArr);
            JSONObject body = new JSONObject().put("model", model)
                    .put("messages", new JSONArray().put(msg)).put("temperature", 0.1);
            JSONObject resp = new JSONObject(http("POST", url, body.toString(), key));
            reply = resp.getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content");
        }
        Entry e = parseReply(reply);
        recordRequest(); // only a successful (HTTP 200) scan counts
        return e;
    }

    private Entry parseReply(String reply) throws Exception {
        String t = reply.trim();
        int a = t.indexOf('{'), b = t.lastIndexOf('}');
        if (a < 0 || b <= a) throw new Exception("Respons API tidak berisi JSON: "
                + t.substring(0, Math.min(200, t.length())));
        JSONObject o = new JSONObject(t.substring(a, b + 1));
        Entry e = new Entry();
        e.time = System.currentTimeMillis();
        e.jp = o.optString("japanese", "").trim();
        e.reading = o.optString("reading", "").trim();
        e.translation = o.optString("translation", "").trim();
        StringBuilder vocab = new StringBuilder();
        JSONArray v = o.optJSONArray("vocab");
        if (v != null) {
            for (int i = 0; i < v.length(); i++) {
                JSONObject w = v.optJSONObject(i);
                if (w == null) continue;
                if (vocab.length() > 0) vocab.append("\n");
                vocab.append(w.optString("word", ""));
                String r = w.optString("reading", "");
                if (!r.isEmpty()) vocab.append(" (").append(r).append(")");
                vocab.append(" — ").append(w.optString("meaning", ""));
            }
        }
        e.vocab = vocab.toString();
        if (e.jp.isEmpty()) throw new Exception("Tidak ada teks Jepang terbaca di area fokus. Geser ROI lewat Focus Mode.");
        return e;
    }
}
