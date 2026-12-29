package id.manandemu.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ManandEmu Third Screen (Learning Screen): in-game panel with
 * Current / History / Deck / Settings tabs, Focus Mode ROI selector,
 * OCR scan via the user's API provider, history + deck + CSV export.
 * Used over both the GBA (SDL) and NDS (melonDS) players; the host
 * supplies a Primary Screen capture.
 */
public final class LearningPanel extends FrameLayout {
    public interface CaptureProvider {
        /** Async: deliver a Primary Screen bitmap (or null) on any thread. */
        void capture(Callback cb);
        interface Callback { void onBitmap(Bitmap b); }
    }

    private final Activity activity;
    private final LearnStore store;
    private final CaptureProvider capture;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout content;
    private ScrollView contentScroll;
    private AlertDialog setupDialog;
    private final IconTab[] tabBtns = new IconTab[4];
    private TextView status;
    private int tab = 0; // 0 Current 1 History 2 Deck 3 Settings
    private int selIndex = 0; // combo cursor over actionable content items
    private View selView; // currently highlighted item (foreground cleared on move)
    private LearnStore.Entry current;
    private final RectF primaryRect = new RectF(); // Primary content box, parent px (0.6.5 ROI)
    private boolean scanning;
    private String mode = "second";
    private RoiView roiView;
    private final Runnable autoScan = new Runnable() {
        @Override public void run() {
            if (getVisibility() == VISIBLE && store.getBool("learn_auto_scan", false)) {
                scan();
                handler.postDelayed(this, 8000);
            }
        }
    };

    public LearningPanel(Activity a, CaptureProvider cap) {
        super(a);
        activity = a;
        capture = cap;
        store = new LearnStore(a);
        // Flat fill only: the old bezel stroke + CRT vignette/bevel
        // drew a thick dark/tinted outline around the panel.
        setBackgroundColor(0xFF121526);
        setVisibility(GONE);
        setFocusable(true);
        setFocusableInTouchMode(true);

        // CRT/pixel-matrix overlay locked inside the Secondary bezel slot:
        // scanlines + vignette drawn over the panel, touches pass through.
        CrtView crt = new CrtView(a);
        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        addView(root, new LayoutParams(-1, -1));

        TextView title = new TextView(a);
        title.setText("学 LEARN");
        title.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        title.setTextColor(Color.WHITE);
        title.setTextSize(14);
        title.setPadding(dp(10), dp(6), dp(10), dp(0));
        root.addView(title);

        status = new TextView(a);
        status.setTextColor(0xFFB8B8CC);
        status.setTypeface(android.graphics.Typeface.MONOSPACE);
        status.setTextSize(9);
        status.setPadding(dp(10), 0, dp(10), dp(4));
        root.addView(status);

        LinearLayout tabs = new LinearLayout(a);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        // 0.6.5: 4 retro pixel icon tabs (home/book/deck/gear), no text
        // to clip. Content descriptions keep them identifiable.
        String[] names = {"Current", "History", "Deck", "Settings"};
        for (int i = 0; i < names.length; i++) {
            final int t = i;
            IconTab b = new IconTab(a, i);
            b.setContentDescription(names[i]);
            b.setOnClickListener(v -> { tab = t; rebuild(); });
            tabBtns[i] = b;
            tabs.addView(b, new LinearLayout.LayoutParams(0, dp(34), 1));
        }
        root.addView(tabs);

        ScrollView scroll = new ScrollView(a);
        contentScroll = scroll;
        content = new LinearLayout(a);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(6), dp(4), dp(6), dp(6));
        content.setBackgroundColor(0xFF0D101D);
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        addView(crt, new LayoutParams(-1, -1));
        crt.bringToFront();
    }


    /** Retro pixel icon tab: 0 home, 1 book, 2 deck of cards, 3 gear.
     *  Drawn as chunky blocks on a 16x16 grid, no anti-aliasing. */
    final class IconTab extends View {
        private final int kind;
        private boolean active;
        IconTab(Activity a, int kind) {
            super(a); this.kind = kind;
            setClickable(true); setFocusable(true);
        }
        void setActive(boolean on) { active = on; invalidate(); }
        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            Paint bg = new Paint();
            bg.setColor(active ? 0xFF2A2F52 : 0xFF1E2238);
            c.drawRect(0, 0, w, h, bg);
            Paint edge = new Paint(); edge.setColor(0xFF4A5282);
            c.drawRect(0, h - 2, w, h, edge); // bottom rule only, no box outline
            if (active) { // RPG cursor bar under the active icon
                Paint cur = new Paint(); cur.setColor(0xFFFFE28A);
                c.drawRect(w / 4, h - 5, w * 3 / 4, h - 2, cur);
            }
            int cell = Math.max(1, Math.min(w, h) / 18);
            int ox = (w - cell * 16) / 2, oy = (h - cell * 16) / 2;
            Paint ink = new Paint();
            ink.setColor(active ? 0xFFFFE28A : 0xFFB8B8CC);
            String[] rows = ICONS[kind];
            for (int y = 0; y < 16; y++)
                for (int x = 0; x < 16; x++)
                    if (rows[y].charAt(x) == '#')
                        c.drawRect(ox + x * cell, oy + y * cell,
                                ox + (x + 1) * cell, oy + (y + 1) * cell, ink);
        }
    }
    private static final String[][] ICONS = {
        { // home
            "................",".......##.......","......####......",".....######.....",
            "....########....","...##########...","..############..",".##############.",
            "....##....##....","....##....##....","....##.##.##....","....##.##.##....",
            "....##.##.##....","....########....","................","................"},
        { // book
            "................","..#####..#####..",".#######.#######",".##...####...##.",
            ".##....##....##.",".##....##....##.",".##....##....##.",".##....##....##.",
            ".##....##....##.",".##....##....##.",".##....##....##.",".##....##....##.",
            ".#######.#######","..#####..#####..","................","................"},
        { // deck of cards
            "................",".....########...",".....#......#...",".....#.####.#...",
            "..########....#.","..#......#....#.","..#.####.#....#.","..#......#####..",
            "..#.####.#......","..#......#......","..#.####.#......","..#......#......",
            "..########......","................","................","................"},
        { // gear
            "................",".......##.......","...#...##...#...","....#..##..#....",
            ".....######.....","..############..","...###....###...",".####..##..####.",
            ".####..##..####.","...###....###...","..############..",".....######.....",
            "....#..##..#....","...#...##...#...",".......##.......","................"},
    };

    /** Scanlines + pixel grid only (no border/vignette). */
    static final class CrtView extends View {
        CrtView(Activity a) { super(a); setClickable(false); setFocusable(false); }
        @Override public boolean onTouchEvent(MotionEvent e) { return false; }
        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            Paint line = new Paint();
            line.setColor(0x2A000000);
            for (int y = 0; y < h; y += 4) c.drawRect(0, y, w, y + 2, line);
            Paint grid = new Paint();
            grid.setColor(0x14000000);
            for (int x = 0; x < w; x += 4) c.drawRect(x, 0, x + 1, h, grid);
            // No vignette/bevel border: it read as a thick black frame.
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    /** mode: second | split | full. Positions the panel in its parent. */
    public void showPanel(String m) {
        mode = m == null ? "second" : m;
        store.reload();
        store.checkDailyReset();
        setVisibility(VISIBLE);
        requestFocus();
        post(this::applyMode);
        rebuild();
        handler.removeCallbacks(autoScan);
        if (store.getBool("learn_auto_scan", false)) handler.postDelayed(autoScan, 8000);
    }

    public void hidePanel() {
        setVisibility(GONE);
        handler.removeCallbacks(autoScan);
        if (roiView != null) roiView.setVisibility(GONE);
    }

    public boolean isPanelVisible() { return getVisibility() == VISIBLE; }

    /** Learning combo (hold learn_combo_button + this key, routed by the
     * host activity; the game never sees it): Left/Right switch tab,
     * Up/Down move the cursor over the tab's actionable items
     * (highlighted, wraps, scrolls into view), A executes the selected
     * item, B = close dialog/ROI, else back to Current. */
    public boolean handleComboKey(int keyCode) {
        if (!isPanelVisible()) return false;
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                tab = (tab + 3) % 4; rebuild(); return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                tab = (tab + 1) % 4; rebuild(); return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                moveSelection(-1); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                moveSelection(1); return true;
            case KeyEvent.KEYCODE_BUTTON_A: {
                java.util.List<View> items = collectActions();
                if (!items.isEmpty()) {
                    View sel = items.get(Math.min(selIndex, items.size() - 1));
                    sel.requestFocus();
                    sel.performClick();
                    // Click may rebuild (index reset there) or not
                    // (checkbox): re-apply the cursor either way.
                    post(() -> refreshSelection(false));
                } else if (tab == 0) scan();
                return true;
            }
            case KeyEvent.KEYCODE_BUTTON_B:
                if (setupDialog != null && setupDialog.isShowing()) {
                    setupDialog.dismiss(); return true;
                }
                if (roiView != null && roiView.getVisibility() == VISIBLE) {
                    roiView.setVisibility(GONE); return true;
                }
                if (tab != 0) { tab = 0; rebuild(); }
                return true;
            default:
                return false;
        }
    }

    /** Actionable items of the active tab, top to bottom: buttons,
     *  checkboxes (a Button subclass) and History list entries (also
     *  Buttons). EditText (History search) is touch/keyboard only. */
    private java.util.List<View> collectActions() {
        java.util.List<View> out = new java.util.ArrayList<>();
        collectActions(content, out);
        return out;
    }

    private void collectActions(View v, java.util.List<View> out) {
        if (v == null || v.getVisibility() != VISIBLE) return;
        if (v instanceof Button) { // includes CheckBox
            if (v.isEnabled()) out.add(v);
            return;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++)
                collectActions(g.getChildAt(i), out);
        }
    }

    private void moveSelection(int dir) {
        java.util.List<View> items = collectActions();
        if (items.isEmpty()) { // nothing actionable: old scroll behaviour
            if (contentScroll != null) contentScroll.smoothScrollBy(0, dir * dp(120));
            return;
        }
        selIndex = Math.floorMod(selIndex + dir, items.size()); // wrap
        applySelection(items, true);
    }

    /** Re-highlight after a rebuild/list refill. reset=true: cursor to
     *  the first item (tab switch / rebuild / search refill). */
    private void refreshSelection(boolean reset) {
        if (reset) selIndex = 0;
        java.util.List<View> items = collectActions();
        if (items.isEmpty()) { clearSelection(); return; }
        selIndex = Math.max(0, Math.min(selIndex, items.size() - 1));
        applySelection(items, reset);
    }

    private void clearSelection() {
        if (selView != null) selView.setForeground(null);
        selView = null;
    }

    private void applySelection(java.util.List<View> items, boolean scroll) {
        clearSelection();
        View sel = items.get(selIndex);
        selView = sel;
        // Foreground overlay: thick yellow cursor + tint, original
        // button/checkbox background untouched underneath.
        android.graphics.drawable.GradientDrawable cur =
                new android.graphics.drawable.GradientDrawable();
        cur.setColor(0x33FFE28A);
        cur.setStroke(dp(3), 0xFFFFE28A);
        cur.setCornerRadius(dp(4));
        sel.setForeground(cur);
        if (!isPanelVisible()) return; // highlight ready, don't steal focus/scroll
        sel.requestFocus();
        if (scroll && contentScroll != null) {
            int top = 0;
            for (View v = sel; v != null && v != content;
                    v = v.getParent() instanceof View ? (View) v.getParent() : null)
                top += v.getTop();
            final int y = Math.max(0, top - dp(8));
            contentScroll.post(() -> contentScroll.smoothScrollTo(0, y));
        }
    }

    private void applyMode() {
        View parent = (View) getParent();
        if (parent == null) return;
        int w = parent.getWidth(), h = parent.getHeight();
        if (w == 0 || h == 0) return;
        LayoutParams lp;
        if (mode.startsWith("slot:")) {
            // Exact Secondary Screen slot from the native layout:
            // slot:x,y,w,h,viewW,viewH[,priX,priY,priW,priH] (SDL coords).
            // 0.6.5: the Primary content box rides along so Focus Mode
            // ratios are relative to the game picture, not the phone.
            String[] p = mode.substring(5).split(",");
            float sx = (float) w / Math.max(1, Integer.parseInt(p[4]));
            float sy = (float) h / Math.max(1, Integer.parseInt(p[5]));
            lp = new LayoutParams(Math.max(1, (int) (Integer.parseInt(p[2]) * sx)),
                    Math.max(1, (int) (Integer.parseInt(p[3]) * sy)));
            lp.leftMargin = (int) (Integer.parseInt(p[0]) * sx);
            lp.topMargin = (int) (Integer.parseInt(p[1]) * sy);
            if (p.length >= 10)
                primaryRect.set(Integer.parseInt(p[6]) * sx, Integer.parseInt(p[7]) * sy,
                        (Integer.parseInt(p[6]) + Integer.parseInt(p[8])) * sx,
                        (Integer.parseInt(p[7]) + Integer.parseInt(p[9])) * sy);
            else mirrorPrimary(w, h, lp);
        } else if (mode.startsWith("slotpx:")) {
            String[] p = mode.substring(7).split(",");
            lp = new LayoutParams(Integer.parseInt(p[2]), Integer.parseInt(p[3]));
            lp.leftMargin = Integer.parseInt(p[0]);
            lp.topMargin = Integer.parseInt(p[1]);
            if (p.length >= 8)
                primaryRect.set(Integer.parseInt(p[4]), Integer.parseInt(p[5]),
                        Integer.parseInt(p[4]) + Integer.parseInt(p[6]),
                        Integer.parseInt(p[5]) + Integer.parseInt(p[7]));
            else mirrorPrimary(w, h, lp);
        } else {
            // Fallback: Secondary picture box (3:2) centred in its half,
            // same margins as the logo/map box — never full-height sidebar.
            int hw = w >= h ? w / 2 : w, hh = w >= h ? h : h / 2;
            int bw = Math.min(hw, hh * 3 / 2), bh = bw * 2 / 3;
            if (bh > hh) { bh = hh; bw = bh * 3 / 2; }
            lp = new LayoutParams(bw, bh);
            lp.leftMargin = (w >= h ? w - hw : 0) + (hw - bw) / 2;
            lp.topMargin = (w >= h ? 0 : h - hh) + (hh - bh) / 2;
            mirrorPrimary(w, h, lp);
        }
        setLayoutParams(lp);
    }

    /** Primary box = Secondary box mirrored to the other half. */
    private void mirrorPrimary(int w, int h, LayoutParams lp) {
        if (w >= h)
            primaryRect.set(w - lp.leftMargin - lp.width, lp.topMargin,
                    w - lp.leftMargin, lp.topMargin + lp.height);
        else
            primaryRect.set(lp.leftMargin, h - lp.topMargin - lp.height,
                    lp.leftMargin + lp.width, h - lp.topMargin);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent e) {
        // Panel-focus path (e.g. GBA host): same cursor as the combo.
        if (getVisibility() == VISIBLE) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    tab = (tab + 3) % 4; rebuild(); return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    tab = (tab + 1) % 4; rebuild(); return true;
                case KeyEvent.KEYCODE_DPAD_UP: moveSelection(-1); return true;
                case KeyEvent.KEYCODE_DPAD_DOWN: moveSelection(1); return true;
                case KeyEvent.KEYCODE_BUTTON_A:
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                    return handleComboKey(KeyEvent.KEYCODE_BUTTON_A);
            }
        }
        return super.onKeyDown(keyCode, e);
    }

    private TextView text(String s, int size, int color) {
        TextView t = new TextView(activity);
        t.setText(s);
        // 0.6.4: body/content smaller so it fits the Secondary box
        // proportionally (container and title size unchanged).
        // 0.6.5: one compact pixel size scale everywhere in the panel
        t.setTextSize(size >= 20 ? 15 : size >= 14 ? 12 : 10);
        t.setTextColor(color);
        t.setPadding(0, dp(4), 0, dp(4));
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        t.setPaintFlags(t.getPaintFlags() & ~Paint.ANTI_ALIAS_FLAG);
        content.addView(t);
        return t;
    }

    private Button button(String label, OnClickListener l) {
        Button b = new Button(activity);
        b.setText(label);
        b.setTextSize(11);
        b.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        b.setTextColor(0xFFE8E8F4);
        b.setAllCaps(false);
        android.graphics.drawable.GradientDrawable bd =
                new android.graphics.drawable.GradientDrawable();
        bd.setColor(0xFF1E2238); bd.setStroke(dp(2), 0xFF6C5CE7); bd.setCornerRadius(dp(4));
        b.setBackground(bd);
        b.setOnClickListener(l);
        content.addView(b);
        return b;
    }

    private void styleCheck(CheckBox c) {
        c.setTextColor(0xFFE8E8F4);
        c.setTextSize(11);
        c.setTypeface(android.graphics.Typeface.MONOSPACE);
    }

    private void rebuild() {
        for (int i = 0; i < 4; i++)
            if (tabBtns[i] != null) tabBtns[i].setActive(i == tab);
        clearSelection();
        selIndex = 0;
        content.removeAllViews();
        status.setText(store.provider() + "  " + store.dailyCount() + "/" + store.dailyLimit()
                + "  •  " + store.get("learn_anki_deck", "ManandEmu"));
        switch (tab) {
            case 1: buildHistory(); break;
            case 2: buildDeck(); break;
            case 3: buildSettings(); break;
            default: buildCurrent(); break;
        }
        post(() -> refreshSelection(true)); // cursor visible from the start
    }

    private void buildCurrent() {
        button(scanning ? "[ SCANNING… ]" : "[ SCAN DIALOG ]", v -> scan());
        text("Area fokus (ROI) diatur lewat Settings > Focus Mode. "
                + "Auto-scan: " + (store.getBool("learn_auto_scan", false) ? "On (8 dtk)" : "Off"),
                12, 0xFFB8B8CC);
        if (current == null) {
            text("Belum ada hasil scan. Arahkan ROI ke kotak dialog, lalu Scan.", 15, Color.WHITE);
            return;
        }
        text(current.jp, 24, Color.WHITE);
        if (store.getBool("learn_furigana", true) && !current.reading.isEmpty())
            text(current.reading, 16, 0xFFC9B8FF);
        text(current.translation, 17, 0xFFE8E8F4);
        if (!current.vocab.isEmpty()) {
            text("Kosakata", 15, 0xFFC9B8FF);
            text(current.vocab, 15, Color.WHITE);
        }
        button("💾 Save to Deck (" + store.get("learn_anki_deck", "ManandEmu") + ")", v -> {
            store.addToDeck(current);
            toast("Tersimpan ke deck.");
        });
    }

    private void buildHistory() {
        EditText search = new EditText(activity);
        search.setHint("Cari riwayat…");
        search.setTextColor(Color.WHITE);
        search.setHintTextColor(0xFF8888AA);
        search.setTextSize(11);
        search.setTypeface(android.graphics.Typeface.MONOSPACE);
        search.setBackgroundColor(0xFF1E2238);
        content.addView(search);
        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        content.addView(list);
        Runnable fill = () -> {
            list.removeAllViews();
            String q = search.getText().toString().trim();
            List<LearnStore.Entry> all = store.history();
            int shown = 0;
            for (int i = all.size() - 1; i >= 0 && shown < 100; i--) {
                LearnStore.Entry e = all.get(i);
                if (!q.isEmpty() && !e.jp.contains(q) && !e.translation.contains(q)) continue;
                shown++;
                Button b = new Button(activity);
                b.setText(e.jp + "\n" + e.translation);
                b.setTextSize(11);
                b.setAllCaps(false);
                b.setTypeface(android.graphics.Typeface.MONOSPACE);
                b.setTextColor(0xFFE8E8F4);
                android.graphics.drawable.GradientDrawable hd =
                        new android.graphics.drawable.GradientDrawable();
                hd.setColor(0xFF1E2238); hd.setStroke(dp(1), 0xFF4A5282);
                b.setBackground(hd);
                b.setGravity(Gravity.START);
                b.setOnClickListener(v -> { current = e; tab = 0; rebuild(); });
                list.addView(b);
            }
            if (shown == 0) {
                TextView t = new TextView(activity);
                t.setText("Riwayat kosong.");
                t.setTextColor(0xFFB8B8CC);
                list.addView(t);
            }
            post(() -> refreshSelection(true)); // list refilled: cursor to top entry
        };
        search.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) { fill.run(); }
            public void afterTextChanged(android.text.Editable s) {}
        });
        fill.run();
    }

    private void buildDeck() {
        List<LearnStore.Entry> cards = store.deck();
        text(cards.size() + " kartu di deck " + store.get("learn_anki_deck", "ManandEmu"),
                16, Color.WHITE);
        button("⬇ Export Deck (CSV untuk Anki)", v ->
                new Thread(() -> {
                    String r = store.exportDeckCsv();
                    handler.post(() -> toast(r));
                }).start());
        for (int i = cards.size() - 1; i >= 0; i--) {
            LearnStore.Entry e = cards.get(i);
            text("• " + e.jp + " — " + e.translation, 14, 0xFFE8E8F4);
        }
    }

    private void buildSettings() {
        CheckBox furi = new CheckBox(activity);
        furi.setText("Furigana");
        styleCheck(furi);
        furi.setChecked(store.getBool("learn_furigana", true));
        furi.setOnCheckedChangeListener((v, on) -> {
            store.put1("learn_furigana", on ? "1" : "0");
            rebuild();
        });
        content.addView(furi);

        CheckBox auto = new CheckBox(activity);
        auto.setText("Auto-scan (tiap 8 detik)");
        styleCheck(auto);
        auto.setChecked(store.getBool("learn_auto_scan", false));
        auto.setOnCheckedChangeListener((v, on) -> {
            store.put1("learn_auto_scan", on ? "1" : "0");
            handler.removeCallbacks(autoScan);
            if (on) handler.postDelayed(autoScan, 8000);
        });
        content.addView(auto);

        button("OCR engine/mode: " + ocrModeLabel(store.ocrMode()), v -> {
            String[] modes = {"gemini_flash", "gemini_pro", "multipass", "mlkit_offline"};
            int idx = 0;
            for (int i = 0; i < modes.length; i++) if (modes[i].equals(store.ocrMode())) idx = i;
            String next = modes[(idx + 1) % modes.length];
            java.util.Map<String, String> m = new LinkedHashMap<>();
            m.put("learn_ocr_engine", next); m.put("learn_ocr", next);
            store.put(m);
            rebuild();
        });
        CheckBox contrast = new CheckBox(activity);
        contrast.setText("Contrast/sharpness boost sebelum OCR");
        styleCheck(contrast);
        contrast.setChecked(store.getBool("learn_ocr_contrast", true));
        contrast.setOnCheckedChangeListener((v, on) ->
                store.put1("learn_ocr_contrast", on ? "1" : "0"));
        content.addView(contrast);
        button("Bahasa sumber: " + store.get("learn_source_lang", "ja"), v -> {
            String next = "ja".equals(store.get("learn_source_lang", "ja")) ? "auto" : "ja";
            store.put1("learn_source_lang", next);
            rebuild();
        });
        text("Sisa limit API hari ini: " + store.quotaText(), 15, Color.WHITE);
        button("🔑 API key, provider & test connection", v -> showSetup());
        button("🎯 Focus Mode (atur ROI OCR)", v -> startFocusMode());
        float[] r0 = roi();
        text(String.format(java.util.Locale.US, "ROI: x=%.2f y=%.2f w=%.2f h=%.2f",
                r0[0], r0[1], r0[2], r0[3]), 12, 0xFFB8B8CC);
    }

    /** API setup dialog: masked key + Show/Hide, provider, endpoint, deck, limit, test. */
    public void showSetup() {
        store.reload();
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(10), dp(20), dp(10));

        TextView quota = new TextView(activity);
        quota.setText("Kuota hari ini: " + store.quotaText());
        form.addView(quota);

        final String[] providers = {"off", "gemini", "groq", "custom"};
        final int[] pIdx = {0};
        for (int i = 0; i < providers.length; i++)
            if (providers[i].equals(store.provider())) pIdx[0] = i;
        Button providerBtn = new Button(activity);
        providerBtn.setText("Provider: " + providers[pIdx[0]]);
        providerBtn.setOnClickListener(v -> {
            pIdx[0] = (pIdx[0] + 1) % providers.length;
            providerBtn.setText("Provider: " + providers[pIdx[0]]);
        });
        form.addView(providerBtn);

        EditText endpoint = new EditText(activity);
        endpoint.setHint("Endpoint (kosong = default provider)");
        endpoint.setText(store.endpoint());
        form.addView(endpoint);

        EditText key = new EditText(activity);
        key.setHint("API key");
        key.setText(store.apiKey());
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        form.addView(key);

        CheckBox show = new CheckBox(activity);
        show.setText("Show API key");
        show.setOnCheckedChangeListener((v, on) -> key.setInputType(InputType.TYPE_CLASS_TEXT
                | (on ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                      : InputType.TYPE_TEXT_VARIATION_PASSWORD)));
        form.addView(show);

        EditText deck = new EditText(activity);
        deck.setHint("Anki deck");
        deck.setText(store.get("learn_anki_deck", "ManandEmu"));
        form.addView(deck);

        EditText limit = new EditText(activity);
        limit.setHint("Limit harian (req)");
        limit.setInputType(InputType.TYPE_CLASS_NUMBER);
        limit.setText(String.valueOf(store.dailyLimit()));
        form.addView(limit);

        Runnable save = () -> {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("learn_api_provider", providers[pIdx[0]]);
            m.put("learn_api", providers[pIdx[0]]);
            m.put("learn_api_endpoint", endpoint.getText().toString().trim());
            m.put("learn_endpoint", endpoint.getText().toString().trim());
            m.put("learn_api_key", key.getText().toString().trim());
            m.put("learn_anki_deck", deck.getText().toString().trim());
            m.put("learn_api_daily_limit", limit.getText().toString().trim());
            if (!"off".equals(providers[pIdx[0]])) {
                m.put("learn_ocr_engine", "api_vision");
                m.put("learn_ocr", "api_vision");
            }
            store.put(m);
        };

        AlertDialog.Builder dlgBuilder = new AlertDialog.Builder(activity)
                .setTitle("Learning Screen — API")
                .setView(new ScrollView(activity) {{ addView(form); }})
                .setPositiveButton("Simpan", (d, w) -> { save.run(); rebuild(); toast("Tersimpan ke prefs.cfg."); })
                .setNeutralButton("Test Connection", (d, w) -> {
                    save.run();
                    toast("Menguji koneksi…");
                    new Thread(() -> {
                        String r = store.testConnection();
                        handler.post(() -> {
                            toast(r);
                            quota.setText("Kuota hari ini: " + store.quotaText());
                        });
                    }).start();
                })
                .setNegativeButton("Batal", null);
        setupDialog = dlgBuilder.create();
        setupDialog.show();
    }


    /** ROI ratios 0..1 relative to the Primary game picture.
     *  0.6.5: pre-0.6.5 ratios were relative to the whole phone screen
     *  while the crop read the raw framebuffer, so the box the user
     *  picked and the area OCR'd never matched (right side cut off).
     *  learn_roi_v=2 marks the new meaning; older values reset to the
     *  dialog default instead of silently cropping the wrong place. */
    private float[] roi() {
        if (!"2".equals(store.get("learn_roi_v", "")))
            return new float[]{0.05f, 0.62f, 0.90f, 0.33f};
        float x = clamp01(store.getFloat("learn_roi_x", 0.05f));
        float y = clamp01(store.getFloat("learn_roi_y", 0.62f));
        float w = Math.max(0.05f, Math.min(1 - x, store.getFloat("learn_roi_w", 0.90f)));
        float h = Math.max(0.05f, Math.min(1 - y, store.getFloat("learn_roi_h", 0.33f)));
        return new float[]{x, y, w, h};
    }
    private static float clamp01(float v) { return Math.max(0, Math.min(0.95f, v)); }

    /* ---- Focus Mode ROI ---- */

    private void startFocusMode() {
        View parent = (View) getParent();
        if (!(parent instanceof FrameLayout)) { toast("Focus Mode tidak tersedia di sini."); return; }
        if (roiView == null) {
            roiView = new RoiView(activity);
            ((FrameLayout) parent).addView(roiView, new LayoutParams(-1, -1));
        }
        float[] r0 = roi();
        roiView.begin(r0[0], r0[1], r0[2], r0[3], new RectF(primaryRect),
                (x, y, w, h) -> {
                    Map<String, String> m = new LinkedHashMap<>();
                    m.put("learn_roi_x", fmt(x));
                    m.put("learn_roi_y", fmt(y));
                    m.put("learn_roi_w", fmt(w));
                    m.put("learn_roi_h", fmt(h));
                    m.put("learn_roi_v", "2");
                    store.put(m);
                    toast("ROI tersimpan.");
                    showPanel(mode);
                    tab = 3;
                    rebuild();
                });
        setVisibility(GONE); // see the game under the rectangle
    }

    private static String fmt(float v) {
        return String.format(java.util.Locale.US, "%.3f", Math.max(0, Math.min(1, v)));
    }

    /** Adjustable rectangle over the Primary Screen: drag inside to move,
     *  drag a corner to resize, Done saves ratios 0..1. */
    static final class RoiView extends View {
        interface Done { void onDone(float x, float y, float w, float h); }
        private final RectF r = new RectF(0.05f, 0.62f, 0.95f, 0.95f); // ratios in Primary picture
        private final RectF pri = new RectF(); // Primary content box, view px
        private Done done;
        private int dragCorner = -1; // 0 TL 1 TR 2 BL 3 BR, -2 move
        private float lastX, lastY;

        RoiView(Activity a) { super(a); setVisibility(GONE); }

        void begin(float x, float y, float w, float h, RectF primary, Done d) {
            r.set(x, y, x + w, y + h);
            pri.set(primary);
            done = d;
            setVisibility(VISIBLE);
            bringToFront();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            int W = getWidth(), H = getHeight();
            if (pri.width() <= 0) pri.set(0, 0, W, H);
            float x0 = pri.left + r.left * pri.width(), x1 = pri.left + r.right * pri.width();
            float y0 = pri.top + r.top * pri.height(), y1 = pri.top + r.bottom * pri.height();
            Paint dim = new Paint();
            dim.setColor(0x66000000);
            c.drawRect(0, 0, W, y0, dim);
            c.drawRect(0, y1, W, H, dim);
            c.drawRect(0, y0, x0, y1, dim);
            c.drawRect(x1, y0, W, y1, dim);
            Paint priEdge = new Paint();
            priEdge.setColor(0x554A5282);
            priEdge.setStyle(Paint.Style.STROKE);
            priEdge.setStrokeWidth(2);
            c.drawRect(pri, priEdge);
            Paint edge = new Paint();
            edge.setColor(0xFF8B7CFF);
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeWidth(4);
            c.drawRect(x0, y0, x1, y1, edge);
            Paint dot = new Paint();
            dot.setColor(0xFF8B7CFF);
            float[][] corners = {{x0, y0}, {x1, y0}, {x0, y1}, {x1, y1}};
            for (float[] p : corners) c.drawCircle(p[0], p[1], 22, dot);
            Paint label = new Paint();
            label.setColor(Color.WHITE);
            label.setTypeface(android.graphics.Typeface.MONOSPACE);
            label.setTextSize(34);
            c.drawText("Focus: geser kotak / tarik sudut, sentuh 2 jari selesai",
                    30, 52, label);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (pri.width() <= 0) pri.set(0, 0, getWidth(), getHeight());
            // touch -> ratio inside the Primary picture (clamped), the
            // exact space cropRoi multiplies by the framebuffer size
            float x = clamp((e.getX() - pri.left) / pri.width(), 0, 1);
            float y = clamp((e.getY() - pri.top) / pri.height(), 0, 1);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_POINTER_DOWN:
                    finish();
                    return true;
                case MotionEvent.ACTION_DOWN: {
                    if (e.getEventTime() - e.getDownTime() < 10 && lastX > 0
                            && Math.abs(x - lastX) < 0.05 && Math.abs(y - lastY) < 0.05
                            && System.currentTimeMillis() - lastTap < 400) {
                        finish();
                        return true;
                    }
                    lastTap = System.currentTimeMillis();
                    float[][] corners = {{r.left, r.top}, {r.right, r.top},
                            {r.left, r.bottom}, {r.right, r.bottom}};
                    dragCorner = -2;
                    for (int i = 0; i < 4; i++) {
                        if (Math.abs(x - corners[i][0]) < 0.07 && Math.abs(y - corners[i][1]) < 0.07) {
                            dragCorner = i;
                            break;
                        }
                    }
                    lastX = x; lastY = y;
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    float dx = x - lastX, dy = y - lastY;
                    if (dragCorner == -2) {
                        float w = r.width(), h = r.height();
                        r.left = clamp(r.left + dx, 0, 1 - w);
                        r.top = clamp(r.top + dy, 0, 1 - h);
                        r.right = r.left + w;
                        r.bottom = r.top + h;
                    } else if (dragCorner >= 0) {
                        if (dragCorner == 0 || dragCorner == 2) r.left = clamp(x, 0, r.right - 0.05f);
                        else r.right = clamp(x, r.left + 0.05f, 1);
                        if (dragCorner == 0 || dragCorner == 1) r.top = clamp(y, 0, r.bottom - 0.05f);
                        else r.bottom = clamp(y, r.top + 0.05f, 1);
                    }
                    lastX = x; lastY = y;
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    dragCorner = -1;
                    return true;
            }
            return true;
        }

        private long lastTap;
        private static float clamp(float v, float lo, float hi) {
            return Math.max(lo, Math.min(hi, v));
        }
        private void finish() {
            setVisibility(GONE);
            if (done != null) done.onDone(r.left, r.top, r.width(), r.height());
        }
    }

    /* ---- scan ---- */

    private static String ocrModeLabel(String m) {
        switch (m) {
            case "gemini_pro": return "Gemini 2.5 Pro (High-Precision Pixel OCR)";
            case "multipass": return "Multi-Pass High-Contrast OCR";
            case "mlkit_offline": return "Bundled Offline OCR (ML Kit Japanese)";
            default: return "Gemini 2.5 Flash (Fast Vision)";
        }
    }

    public void scan() {
        if (scanning) return;
        scanning = true;
        rebuild();
        capture.capture(bitmap -> {
            if (bitmap == null) {
                handler.post(() -> {
                    scanning = false;
                    toast("Capture layar gagal.");
                    rebuild();
                });
                return;
            }
            new Thread(() -> {
                try {
                    Bitmap crop = cropRoi(bitmap);
                    LearnStore.Entry e = "mlkit_offline".equals(store.ocrMode())
                            ? OfflineOcr.scan(activity, crop, store)
                            : store.scan(crop);
                    store.addHistory(e);
                    handler.post(() -> {
                        current = e;
                        scanning = false;
                        tab = 0;
                        rebuild();
                    });
                } catch (Exception ex) {
                    handler.post(() -> {
                        scanning = false;
                        toast(ex.getMessage());
                        rebuild();
                    });
                }
            }, "manandemu-ocr").start();
        });
    }

    private Bitmap cropRoi(Bitmap src) {
        // src is the raw core framebuffer (240x160 GBA / 256x192 NDS);
        // roi() ratios are relative to that same picture, so this crop
        // is exactly the Focus Mode box.
        float[] r0 = roi();
        int W = src.getWidth(), H = src.getHeight();
        int x = Math.max(0, Math.min(W - 8, Math.round(r0[0] * W)));
        int y = Math.max(0, Math.min(H - 8, Math.round(r0[1] * H)));
        int w = Math.max(8, Math.min(W - x, Math.round(r0[2] * W)));
        int h = Math.max(8, Math.min(H - y, Math.round(r0[3] * H)));
        Bitmap crop = Bitmap.createBitmap(src, x, y, w, h);
        // Retro pixel pre-processing: nearest-neighbour upscale 3-4x so
        // 8x8/12x12 dialog glyphs become large and sharp (never bilinear).
        int scale = w < 320 ? 4 : w < 640 ? 3 : Math.max(1, Math.min(2, 1280 / w));
        if (scale > 1)
            crop = Bitmap.createScaledBitmap(crop, w * scale, h * scale, false);
        if (store.getBool("learn_ocr_contrast", true)) crop = contrastBoost(crop);
        return crop;
    }

    /** Contrast + sharpness boost: separates dialog text from patterned
     * backgrounds (e.g. speckled Harvest Moon dialog boxes). */
    private static Bitmap contrastBoost(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);
        for (int i = 0; i < px.length; i++) {
            int v = px[i];
            int r = stretch((v >> 16) & 0xFF), g = stretch((v >> 8) & 0xFF), b = stretch(v & 0xFF);
            px[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
    }

    private static int stretch(int v) {
        int out = (int) ((v - 128) * 1.35f + 128);
        return Math.max(0, Math.min(255, out));
    }

    private void toast(String s) {
        Toast.makeText(activity, s, Toast.LENGTH_LONG).show();
    }
}
