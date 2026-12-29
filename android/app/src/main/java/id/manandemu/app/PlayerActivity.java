package id.manandemu.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;
import android.content.Context;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;

/**
 * ManandEmu player: dual-screen layout di satu layar HP + tombol floating.
 * Layout native: 0 berdampingan (layar kedua kiri, game kanan),
 * 1 bertumpuk, 2 game saja + panel companion Jepang di kanan/bawah.
 */
public class PlayerActivity extends Activity implements SurfaceHolder.Callback {
    public static final String EXTRA_SYSTEM = "system";
    public static final String EXTRA_GAME_PATH = "game_path";

    private CoreRegistry.Core core;
    private String gamePath;
    private SurfaceView surfaceView;
    private TextView statusView;
    private FrameLayout root;
    private LearningPanel learning;
    private boolean singleScreen;
    private int activeScreen; // 0 Primary 1 Secondary 2 Third
    private String thirdScreen = "second";
    private NdsSettings settings;
    private FrameLayout controls;
    private int layoutMode = 0;
    private float controlsAlpha = 0.75f;
    private boolean coreThreaded, coreJit;
    private int coreScale = 1, coreShader = 0;
    private volatile boolean running = false;
    private boolean startedOnce = false;
    private boolean errorShown = false;
    private Thread emuThread, audioThread;
    private volatile int coreSampleRate = 32728;
    private AudioTrack audioTrack;
    private volatile int inputMask = 0;
    private volatile int motionMask = 0; // hat + left stick as D-pad
    private TextView fpsView;
    private boolean showFps;
    private String overlayMode = "auto"; // auto | on | off
    private InputManager inputManager;
    private InputManager.InputDeviceListener deviceListener;
    private final Handler fpsHandler = new Handler(Looper.getMainLooper());
    private long fpsLastFrames = -1;
    private long fpsLastTime;
    private final Runnable fpsTick = new Runnable() {
        @Override public void run() {
            updateFps();
            if (showFps) fpsHandler.postDelayed(this, 500);
        }
    };

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 0.6.2: isolated :nds process; log every stage so a force close
        // leaves its last stage in GBA DS/nds_crash.log.
        NdsLog.installCrashHandler(this, "PlayerActivity");
        NdsLog.stage(this, "PlayerActivity.onCreate game="
                + getIntent().getStringExtra(EXTRA_GAME_PATH));
        try { NativeHost.nativeSetCrashLog(NdsLog.logFile(this).getAbsolutePath()); }
        catch (Throwable t) { NdsLog.stage(this, "nativeSetCrashLog gagal: " + t); }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        core = CoreRegistry.byId(getIntent().getStringExtra(EXTRA_SYSTEM));
        gamePath = getIntent().getStringExtra(EXTRA_GAME_PATH);
        NdsSettings nds = NdsSettings.load(this);
        settings = nds;
        layoutMode = nds.layoutMode;
        controlsAlpha = nds.opacity;
        singleScreen = nds.singleScreen;
        activeScreen = nds.activeScreen;
        thirdScreen = nds.thirdScreen;
        // activeScreen/thirdScreen already legacy-normalized in
        // NdsSettings.load (2 -> 0 + Learning in Secondary, once).
        showFps = nds.showFps;
        overlayMode = nds.touchOverlay;
        if (overlayMode == null) overlayMode = "auto";
        if (!nds.controls && !"on".equals(overlayMode)) overlayMode = "off";
        coreThreaded = nds.threaded; coreJit = nds.jit;
        coreScale = nds.scaleHack; coreShader = nds.shaderHack;
        NativeHost.nativeSetVisual(nds.scaleHack, nds.shaderHack);

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000); // residual letterbox blends, no tinted border
        getWindow().setBackgroundDrawable(
                new android.graphics.drawable.ColorDrawable(0xFF000000));
        surfaceView = new SurfaceView(this);
        // Explicit presentation: opaque surface under the window views
        // (Learning/controls draw above it), never on top of them.
        surfaceView.setZOrderOnTop(false);
        surfaceView.setZOrderMediaOverlay(false);
        surfaceView.getHolder().setFormat(android.graphics.PixelFormat.OPAQUE);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(-1, -1));
        surfaceView.setOnTouchListener((v, e) -> {
            float x = e.getX() / Math.max(1, v.getWidth());
            float y = e.getY() / Math.max(1, v.getHeight());
            boolean pressed = e.getAction() != MotionEvent.ACTION_UP
                    && e.getAction() != MotionEvent.ACTION_CANCEL;
            // Petakan sentuhan layar bawah ke koordinat frame (sumber bertumpuk).
            float fx = x, fy = y;
            if (learningOn()) return true; // Secondary slot is Learning, no DS touch
            if (singleScreen && activeScreen == 1) { fy = 0.5f + y / 2; }
            else if (!singleScreen && layoutMode == 0) {
                // Secondary (touch) right by default, left after Swap
                fx = activeScreen == 1 ? Math.min(1, x * 2)
                                       : Math.max(0, x * 2 - 1);
                fy = 0.5f + y / 2;
            } else if (!singleScreen && layoutMode == 1) {
                fy = activeScreen == 1 ? y / 2 : 0.5f + y / 2;
            }
            NativeHost.nativeSetPointer(fx, fy, pressed);
            return true;
        });

        learning = new LearningPanel(this, cb -> {
            int[] px = new int[256 * 192];
            int dim = NativeHost.nativeCaptureTop(px);
            if (dim == 0) { cb.onBitmap(null); return; }
            int w = dim >> 16, h = dim & 0xFFFF;
            cb.onBitmap(android.graphics.Bitmap.createBitmap(px, w, h,
                    android.graphics.Bitmap.Config.ARGB_8888));
        });
        root.addView(learning, new FrameLayout.LayoutParams(-1, -1));
        learning.setTranslationZ(0); // game-screen layer, under the menu

        statusView = new TextView(this);
        statusView.setText(core.systemName + " — memuat…");
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(12);
        statusView.setBackgroundColor(0x66000000);
        statusView.setPadding(dp(8), dp(3), dp(8), dp(3));
        FrameLayout.LayoutParams sl = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        sl.topMargin = dp(6);
        root.addView(statusView, sl);

        controls = buildControls();
        controls.setTranslationZ(dp(16)); // menu/controls always above Learning
        statusView.setTranslationZ(dp(8));
        root.addView(controls, new FrameLayout.LayoutParams(-1, -1));
        // Menu button lives outside the touch overlay: it stays reachable
        // when the overlay auto-hides (physical gamepad connected).
        Button menuBtn = new Button(this);
        menuBtn.setText("☰");
        menuBtn.setTextColor(Color.WHITE);
        menuBtn.setTextSize(18);
        menuBtn.setBackground(circle(0x553A3A4A));
        menuBtn.setOnClickListener(v -> showMenu());
        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(dp(48), dp(48),
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        mlp.topMargin = dp(10);
        menuBtn.setTranslationZ(dp(20));
        root.addView(menuBtn, mlp);
        // FPS overlay (show_fps): small pixel/monospace, top corner.
        fpsView = new TextView(this);
        fpsView.setText("FPS --");
        fpsView.setTextColor(Color.WHITE);
        fpsView.setTextSize(11);
        fpsView.setTypeface(android.graphics.Typeface.MONOSPACE,
                android.graphics.Typeface.BOLD);
        fpsView.setBackgroundColor(0x66000000);
        fpsView.setPadding(dp(6), dp(2), dp(6), dp(2));
        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.TOP | Gravity.START);
        flp.leftMargin = dp(8); flp.topMargin = dp(8);
        fpsView.setTranslationZ(dp(20));
        fpsView.setVisibility(showFps ? View.VISIBLE : View.GONE);
        root.addView(fpsView, flp);
        refreshOverlayVisibility();
        registerDeviceListener();
        if (showFps) fpsHandler.post(fpsTick);
        setContentView(root);
        root.post(this::applyLayout);
    }

    private GradientDrawable circle(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        d.setStroke(dp(1), 0x66FFFFFF);
        return d;
    }

    private Button padButton(String label, int buttonId, int sizeDp) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setTextSize(sizeDp > 56 ? 17 : 13);
        b.setBackground(circle(0x553A3A4A));
        b.setPadding(0, 0, 0, 0);
        b.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_POINTER_DOWN:
                    inputMask |= (1 << buttonId);
                    v.setBackground(circle(0x885B4BC4));
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_POINTER_UP:
                case MotionEvent.ACTION_CANCEL:
                    inputMask &= ~(1 << buttonId);
                    v.setBackground(circle(0x553A3A4A));
                    break;
            }
            sendInput();
            return true;
        });
        b.setLayoutParams(new FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return b;
    }

    private Button padPill(String label, int buttonId, int widthDp, int heightDp) {
        Button b = padButton(label, buttonId, heightDp);
        b.setLayoutParams(new FrameLayout.LayoutParams(dp(widthDp), dp(heightDp)));
        return b;
    }

    private void place(View v, int gravity, int left, int top, int right, int bottom) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
        lp.gravity = gravity;
        lp.leftMargin = dp(left); lp.topMargin = dp(top);
        lp.rightMargin = dp(right); lp.bottomMargin = dp(bottom);
        controls.addView(v, lp);
    }

    private FrameLayout buildControls() {
        controls = new FrameLayout(this);
        final int S = 56, M = 14; // uniform cell, grid spacing == S
        // D-pad cross (bottom-left)
        place(padButton("▲", NativeHost.BTN_UP, S), Gravity.BOTTOM | Gravity.LEFT, M + S, 0, 0, M + 2 * S);
        place(padButton("▼", NativeHost.BTN_DOWN, S), Gravity.BOTTOM | Gravity.LEFT, M + S, 0, 0, M);
        place(padButton("◀", NativeHost.BTN_LEFT, S), Gravity.BOTTOM | Gravity.LEFT, M, 0, 0, M + S);
        place(padButton("▶", NativeHost.BTN_RIGHT, S), Gravity.BOTTOM | Gravity.LEFT, M + 2 * S, 0, 0, M + S);
        // ABXY diamond (bottom-right), same grid mirrored
        place(padButton("X", NativeHost.BTN_X, S), Gravity.BOTTOM | Gravity.RIGHT, 0, 0, M + S, M + 2 * S);
        place(padButton("B", NativeHost.BTN_B, S), Gravity.BOTTOM | Gravity.RIGHT, 0, 0, M + S, M);
        place(padButton("Y", NativeHost.BTN_Y, S), Gravity.BOTTOM | Gravity.RIGHT, 0, 0, M + 2 * S, M + S);
        place(padButton("A", NativeHost.BTN_A, S), Gravity.BOTTOM | Gravity.RIGHT, 0, 0, M, M + S);
        // L/R pills (top corners)
        place(padPill("L", NativeHost.BTN_L, 72, 44), Gravity.TOP | Gravity.LEFT, M, M, 0, 0);
        place(padPill("R", NativeHost.BTN_R, 72, 44), Gravity.TOP | Gravity.RIGHT, 0, M, M, 0);
        // SEL/START symmetric pills in a centered row
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(padPill("SEL", NativeHost.BTN_SELECT, 72, 40),
                new LinearLayout.LayoutParams(dp(72), dp(40)));
        row.addView(new View(this), new LinearLayout.LayoutParams(dp(16), 1));
        row.addView(padPill("START", NativeHost.BTN_START, 72, 40),
                new LinearLayout.LayoutParams(dp(72), dp(40)));
        FrameLayout.LayoutParams rowLp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        rowLp.bottomMargin = dp(14);
        controls.addView(row, rowLp);
        controls.setAlpha(controlsAlpha);
        return controls;
    }

    /* ---- touch overlay visibility (auto hides with a physical pad) ---- */
    private static boolean hasGamepad() {
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice d = InputDevice.getDevice(id);
            if (d == null || d.isVirtual()) continue;
            int src = d.getSources();
            if ((src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                    || (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
                return true;
            }
        }
        return false;
    }

    private void refreshOverlayVisibility() {
        if (controls == null) return;
        boolean show = "on".equals(overlayMode)
                || (!"off".equals(overlayMode) && !hasGamepad()); // auto
        controls.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
    }

    private void registerDeviceListener() {
        try {
            inputManager = (InputManager) getSystemService(Context.INPUT_SERVICE);
            if (inputManager == null) return;
            deviceListener = new InputManager.InputDeviceListener() {
                @Override public void onInputDeviceAdded(int id) { refreshOverlayVisibility(); }
                @Override public void onInputDeviceRemoved(int id) { refreshOverlayVisibility(); }
                @Override public void onInputDeviceChanged(int id) { refreshOverlayVisibility(); }
            };
            inputManager.registerInputDeviceListener(deviceListener,
                    new Handler(Looper.getMainLooper()));
        } catch (Exception ignored) {}
    }

    /* ---- FPS overlay from nativeStats frames= ---- */
    private void updateFps() {
        if (fpsView == null || !showFps) return;
        try {
            String stats = NativeHost.nativeStats();
            long frames = -1;
            if (stats != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("frames=(\\d+)").matcher(stats);
                if (m.find()) frames = Long.parseLong(m.group(1));
            }
            long now = System.currentTimeMillis();
            if (frames >= 0 && fpsLastFrames >= 0 && now > fpsLastTime) {
                double fps = (frames - fpsLastFrames) * 1000.0 / (now - fpsLastTime);
                fpsView.setText("FPS " + Math.round(fps));
            }
            if (frames >= 0) { fpsLastFrames = frames; fpsLastTime = now; }
        } catch (Throwable ignored) {}
    }

    private void setShowFps(boolean on) {
        showFps = on;
        putCfg("show_fps", on ? "1" : "0");
        fpsLastFrames = -1;
        if (fpsView != null) fpsView.setVisibility(on ? View.VISIBLE : View.GONE);
        fpsHandler.removeCallbacks(fpsTick);
        if (on) fpsHandler.post(fpsTick);
    }

    /* 0.6.4 Quick Menu: same categories/order as the Settings menu
     * (Game, Display, Screens, Controls, Speed and sound, Core
     * Settings). Core Settings shows only the running core — here
     * melonDS, in the exact melonDS Core Settings order; the main
     * Settings shows GBA + melonDS. Values read/write prefs.cfg. */
    private QuickMenu quickMenu;
    private int menuPage;

    private void showMenu() {
        if (isFinishing() || (quickMenu != null && quickMenu.isShowing())) return;
        inputMask = 0; /* nothing stays held in the game under the menu */
        motionMask = 0;
        sendInput();
        quickMenu = new QuickMenu(this, this::showMenuPage);
        showMenuPage(0);
        quickMenu.show();
    }

    private void menuList(String title, String[] items,
                          java.util.function.IntConsumer onPick) {
        if (quickMenu != null) quickMenu.page(menuPage, items, onPick);
    }

    private void putCfg(String k, String v) {
        java.util.Map<String, String> m = new java.util.LinkedHashMap<>();
        m.put(k, v);
        new LearnStore(this).put(m);
    }

    private void showMenuPage(int page) {
        menuPage = page;
        LearnStore store = new LearnStore(this);
        switch (page) {
            case 0: // Game
                menuList("Game", new String[]{
                        "Resume",
                        "Swap Screen",
                        learningOn() ? "Toggle Second: ke Secondary game"
                                     : "Toggle Second: ke Learning",
                        "Quit Game (kembali ke library)", "Quit Emulator"}, w -> {
                    if (w == 1) swapScreen();
                    else if (w == 2) {
                        toggleSecond();
                    } else if (w == 3) finish();
                    else if (w == 4) quitEmulator();
                });
                break;
            case 1: // Display (melonDS visual hacks, same values as Core page)
                menuList("Display", new String[]{
                        "Scaling Hack: " + coreScale + "x",
                        "Shader Hack: " + new String[]{"none", "bilinear",
                            "sharp_bilinear", "lcd_grid", "crt", "color_boost"}[coreShader],
                        "Layout: " + (layoutMode == 0 ? "Berdampingan" : "Bertumpuk"),
                        singleScreen ? "Single Screen Mode: On" : "Single Screen Mode: Off"}, w -> {
                    if (w == 0) cycleScale();
                    else if (w == 1) cycleShader();
                    else if (w == 2) {
                        layoutMode = layoutMode == 0 ? 1 : 0;
                        singleScreen = false;
                        getSharedPreferences("manandemu", MODE_PRIVATE).edit()
                                .putInt("layout", layoutMode).apply();
                        putCfg("nds_layout", layoutMode == 0 ? "side" : "stacked");
                        persistScreens(); applyLayout();
                    } else toggleSingle();
                    showMenuPage(1);
                });
                break;
            case 2: // Screens: General + Learning (Settings order)
                menuList("Screens", new String[]{
                        "Single Screen Mode: " + (singleScreen ? "On" : "Off"),
                        "Active screen: " + (activeScreen == 1 ? "Secondary" : "Primary"),
                        "Learning Screen: " + (learningOn() ? "On (Secondary slot)" : "Off (game secondary)"),
                        "OCR engine: " + store.ocrMode(),
                        "Furigana: " + (store.getBool("learn_furigana", true) ? "On" : "Off"),
                        "Translation API: " + store.provider(),
                        "Auto-scan: " + (store.getBool("learn_auto_scan", false) ? "On" : "Off"),
                        "API key, test & daily limit ›"}, w -> {
                    if (w == 0) toggleSingle();
                    else if (w == 1) swapScreen();
                    else if (w == 2) {
                        toggleSecond();
                    } else if (w == 3) {
                        String[] modes = {"gemini_flash", "gemini_pro", "multipass", "mlkit_offline"};
                        int i = java.util.Arrays.asList(modes).indexOf(store.ocrMode());
                        putCfg("learn_ocr_engine", modes[(i + 1) % modes.length]);
                    } else if (w == 4) putCfg("learn_furigana",
                            store.getBool("learn_furigana", true) ? "0" : "1");
                    else if (w == 5) {
                        String[] prov = {"gemini", "groq", "custom", "off"};
                        int i = java.util.Arrays.asList(prov).indexOf(store.provider());
                        putCfg("learn_api_provider", prov[(i + 1) % prov.length]);
                    } else if (w == 6) putCfg("learn_auto_scan",
                            store.getBool("learn_auto_scan", false) ? "0" : "1");
                    else if (w == 7) { learning.showSetup(); return; }
                    showMenuPage(2);
                });
                break;
            case 3: // Controls
                menuList("Controls", new String[]{
                        "Touch overlay: " + overlayMode
                                + (controls.getVisibility() == View.VISIBLE ? " (tampil)" : " (sembunyi)"),
                        "Opacity tombol: " + Math.round(controlsAlpha * 100) + "%",
                        "Hotkeys (Nintendo DS): hk_nds_* di prefs.cfg"}, w -> {
                    if (w == 0) {
                        boolean show = controls.getVisibility() != View.VISIBLE;
                        overlayMode = show ? "on" : "off";
                        refreshOverlayVisibility();
                        putCfg("nds_controls", show ? "1" : "0");
                        putCfg("touch_overlay", show ? "auto" : "off");
                    } else if (w == 1) {
                        controlsAlpha = controlsAlpha >= 0.95f ? 0.4f : controlsAlpha + 0.2f;
                        controls.setAlpha(controlsAlpha);
                        getSharedPreferences("manandemu", MODE_PRIVATE).edit()
                                .putFloat("alpha", controlsAlpha).apply();
                        putCfg("nds_opacity", String.valueOf(Math.round(controlsAlpha * 100)));
                    }
                    showMenuPage(3);
                });
                break;
            case 4: // Speed and sound
                menuList("Speed and sound", new String[]{
                        "Status: " + NativeHost.nativeStats(),
                        "Threaded Renderer: " + (coreThreaded ? "On" : "Off") + " (berlaku start berikut)",
                        "ARM JIT: " + (coreJit ? "On" : "Off") + " (berlaku start berikut)"}, w -> {
                    if (w == 1) { coreThreaded = !coreThreaded;
                        putCfg("nds_threaded", coreThreaded ? "1" : "0"); }
                    else if (w == 2) { coreJit = !coreJit;
                        putCfg("nds_jit", coreJit ? "1" : "0"); }
                    showMenuPage(4);
                });
                break;
            default: // Core Settings: melonDS only, exact Settings order
                menuList("melonDS Core Settings", new String[]{
                        "Core: melonDS (melondsds_libretro)",
                        "Scaling Hack: " + coreScale + "x",
                        "Shader Hack: " + new String[]{"none", "bilinear",
                            "sharp_bilinear", "lcd_grid", "crt", "color_boost"}[coreShader],
                        "Single Screen Mode: " + (singleScreen ? "On" : "Off"),
                        "Learning Screen: " + (learningOn() ? "On (Secondary slot)" : "Off"),
                        "Layout: " + (layoutMode == 0 ? "Berdampingan" : "Bertumpuk"),
                        "Touch overlay: " + overlayMode
                                + (controls.getVisibility() == View.VISIBLE ? " (tampil)" : " (sembunyi)"),
                        "Opacity tombol: " + Math.round(controlsAlpha * 100) + "%",
                        "Threaded Renderer: " + (coreThreaded ? "On" : "Off"),
                        "ARM JIT: " + (coreJit ? "On" : "Off"),
                        "Show FPS: " + (showFps ? "On" : "Off")}, w -> {
                    if (w == 1) cycleScale();
                    else if (w == 2) cycleShader();
                    else if (w == 3) toggleSingle();
                    else if (w == 4) {
                        toggleSecond();
                    } else if (w == 5) {
                        layoutMode = layoutMode == 0 ? 1 : 0;
                        singleScreen = false;
                        putCfg("nds_layout", layoutMode == 0 ? "side" : "stacked");
                        persistScreens(); applyLayout();
                    } else if (w == 6) {
                        boolean show = controls.getVisibility() != View.VISIBLE;
                        overlayMode = show ? "on" : "off";
                        refreshOverlayVisibility();
                        putCfg("nds_controls", show ? "1" : "0");
                        putCfg("touch_overlay", show ? "auto" : "off");
                    } else if (w == 7) {
                        controlsAlpha = controlsAlpha >= 0.95f ? 0.4f : controlsAlpha + 0.2f;
                        controls.setAlpha(controlsAlpha);
                        putCfg("nds_opacity", String.valueOf(Math.round(controlsAlpha * 100)));
                    } else if (w == 8) { coreThreaded = !coreThreaded;
                        putCfg("nds_threaded", coreThreaded ? "1" : "0"); }
                    else if (w == 9) { coreJit = !coreJit;
                        putCfg("nds_jit", coreJit ? "1" : "0"); }
                    else if (w == 10) setShowFps(!showFps);
                    showMenuPage(5);
                });
        }
    }

    private void cycleScale() {
        coreScale = coreScale % 4 + 1;
        putCfg("nds_scaling_hack", coreScale + "x");
        NativeHost.nativeSetVisual(coreScale, coreShader);
    }

    private void cycleShader() {
        coreShader = (coreShader + 1) % 6;
        putCfg("nds_shader_hack", new String[]{"none", "bilinear",
                "sharp_bilinear", "lcd_grid", "crt", "color_boost"}[coreShader]);
        NativeHost.nativeSetVisual(coreScale, coreShader);
    }

    private void persistScreens() {
        java.util.Map<String, String> m = new java.util.LinkedHashMap<>();
        m.put("single_screen", singleScreen ? "1" : "0");
        m.put("active_screen", String.valueOf(activeScreen));
        m.put("third_screen", thirdScreen);
        new LearnStore(this).put(m);
    }

    /** Learning actually showing now. thirdScreen stays "second" while
     *  Single is on, so it is the remembered Secondary content and
     *  returning to Dual restores Learning (also across restarts:
     *  single_screen=1 + third_screen=second persists as-is). */
    private boolean learningOn() {
        return !singleScreen && !"off".equals(thirdScreen);
    }

    private void toggleSingle() {
        // Never touch thirdScreen here: exiting Learning to Single and
        // coming back to Dual must restore the Secondary slot as it was.
        singleScreen = !singleScreen;
        persistScreens();
        applyLayout();
        statusView.setText(singleScreen ? "Single Screen Mode"
                : learningOn() ? "Dual Screen + Learning" : "Dual/Multi Screen Mode");
    }

    /** Toggle Second: Secondary slot content game <-> Learning.
     *  Works from every state, incl. Learning open and Single. */
    private void toggleSecond() {
        if (learningOn()) {
            thirdScreen = "off"; // -> Dual, game Secondary
        } else {
            thirdScreen = "second";
            singleScreen = false; // from Single/Dual -> Dual + Learning
        }
        persistScreens(); applyLayout();
        statusView.setText(learningOn() ? "Learning Screen" : "Secondary game");
    }

    private void swapScreen() {
        // Exchange Primary and Secondary; Learning stays in Secondary slot.
        activeScreen = activeScreen == 1 ? 0 : 1;
        persistScreens();
        applyLayout();
        statusView.setText(activeScreen == 0 ? "Primary first" : "Secondary first");
    }

    private boolean quitAll;
    private void quitEmulator() {
        // We are the :nds process: ask the frontend process to quit too
        // (broadcast extra), then finish; SRAM saves on emu-thread exit.
        quitAll = true;
        NdsLog.stage(this, "quitEmulator requested");
        finish();
    }

    private void applyLayout() {
        int w = root.getWidth(), h = root.getHeight();
        if (w == 0 || h == 0) return;
        boolean landscape = w >= h;
        // No state forcing here: applyLayout only renders the state the
        // toggles set (forcing single/third here undid the toggles).
        if (singleScreen) {
            surfaceView.setLayoutParams(new FrameLayout.LayoutParams(w, h));
            learning.hidePanel();
            NativeHost.nativeSetViewport(w, h, activeScreen == 1 ? 3 : 2);
        } else if (learningOn()) {
            // 0.6.7: full-bleed halves, zero margin/gap: the old ~49%
            // boxes + root background showed as a thick black divider
            // (and a tinted frame) between/around the two boxes.
            // Swap Screen exchanges the physical positions only.
            boolean swapped = activeScreen == 1;
            int bw, bh, priX, priY, secX, secY;
            if (landscape) {
                bw = w / 2; bh = h;
                priX = swapped ? w - bw : 0; secX = swapped ? 0 : w - bw;
                priY = secY = 0;
            } else {
                bw = w; bh = h / 2;
                priY = swapped ? h - bh : 0; secY = swapped ? 0 : h - bh;
                priX = secX = 0;
            }
            FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(bw, bh);
            sp.leftMargin = priX; sp.topMargin = priY;
            surfaceView.setLayoutParams(sp);
            NativeHost.nativeSetViewport(bw, bh, 2); // Primary (top screen) only
            learning.showPanel("slotpx:" + secX + "," + secY + "," + bw + "," + bh
                    + "," + priX + "," + priY + "," + bw + "," + bh);
        } else {
            learning.hidePanel();
            surfaceView.setLayoutParams(new FrameLayout.LayoutParams(w, h));
            // host layouts: 4 = Primary left/Secondary right,
            // 0 = swapped; 1 = Primary top, 5 = swapped stacked.
            int lay = layoutMode == 1 ? (activeScreen == 1 ? 5 : 1)
                                      : (activeScreen == 1 ? 0 : 4);
            NativeHost.nativeSetViewport(w, h, lay);
        }
        root.requestLayout();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        NdsLog.stage(this, "surfaceCreated " + holder.getSurfaceFrame());
        if (startedOnce) {
            // Surface recreated under the running core: swap the window,
            // never restart (restart raced nativeStop -> black screen).
            try { NativeHost.nativeSetSurface(holder.getSurface()); }
            catch (Throwable t) { NdsLog.stage(this, "nativeSetSurface gagal: " + t); }
            root.post(this::applyLayout);
            return;
        }
        startEmulation(holder);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        root.post(this::applyLayout);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        NdsLog.stage(this, "surfaceDestroyed finishing=" + isFinishing());
        if (isFinishing()) {
            stopEmulationAsync(); // never join emu thread on UI thread
        } else {
            // Keep the core running; detach the window until the new
            // surface arrives (frames keep capturing for OCR meanwhile).
            try { NativeHost.nativeSetSurface(null); }
            catch (Throwable t) { NdsLog.stage(this, "nativeSetSurface(null) gagal: " + t); }
        }
    }

    private void startEmulation(SurfaceHolder holder) {
        if (running || startedOnce) return;
        startedOnce = true;
        File systemDir = new File(getFilesDir(), "system/" + core.systemId);
        File saveDir = new File(getFilesDir(), "saves/" + core.systemId);
        systemDir.mkdirs(); saveDir.mkdirs();
        running = true;
        NdsSettings nds = NdsSettings.load(this);
        NativeHost.nativeSetCoreOption("melonds_threaded_renderer",
                nds.threaded ? "enabled" : "disabled");
        NativeHost.nativeSetCoreOption("melonds_jit_enable",
                nds.jit ? "enabled" : "disabled");
        emuThread = new Thread(null, () -> {
            NdsLog.stage(this, "emu thread: nativeStart core=" + core.path(this));
            String result = NativeHost.nativeStart(core.path(this), gamePath,
                    systemDir.getAbsolutePath(), saveDir.getAbsolutePath(), holder.getSurface());
            NdsLog.stage(this, "nativeStart result: " + result);
            runOnUiThread(() -> statusView.setText(core.systemName + ": " + result));
            if (!result.startsWith("OK")) {
                running = false;
                // Jangan diam-diam mental ke menu: tampilkan sebabnya.
                runOnUiThread(() -> showError("Game NDS gagal dimuat",
                        result + "\n\nGame: " + gamePath
                                + "\nCore: " + core.path(this)
                                + "\n\nTekan COPY LOG dan kirim isinya untuk "
                                + "diperbaiki (detail di GBA DS/nds_error.log)."));
                return;
            }
            // Watchdog: core jalan tapi tidak menghasilkan gambar / minta berhenti.
            new Thread(() -> {
                try { Thread.sleep(4000); } catch (InterruptedException ignored) {}
                if (!running) return;
                String stats = NativeHost.nativeStats();
                if (stats.contains("shutdown=1") || stats.startsWith("frames=0 ")
                        || stats.contains("nonblack=0 ")) {
                    runOnUiThread(() -> showError("Game NDS tidak berjalan",
                            "Core termuat tapi layar hitam.\n\n"
                                    + stats + "\nGame: " + gamePath
                                    + "\n\nKirim file GBA DS/nds_boot.log untuk diagnosa."));
                }
            }, "manandemu-watchdog").start();
            runOnUiThread(this::applyLayout);
            NativeHost.nativeLoadRam(sramPath());
            coreSampleRate = (int) statValue(result, "rate=", 32728);
            double fps = statValue(result, "fps=", 59.83);
            startAudio();
            long frameNanos = (long) (1_000_000_000L / fps);
            long next = System.nanoTime();
            while (running) {
                NativeHost.nativeRunFrame();
                next += frameNanos;
                long wait = next - System.nanoTime();
                if (wait > 0) java.util.concurrent.locks.LockSupport.parkNanos(wait);
                else if (wait < -4 * frameNanos) next = System.nanoTime(); /* too far behind */
            }
            NdsLog.stage(this, "emu loop ended, saving SRAM + nativeStop");
            NativeHost.nativeSaveRam(sramPath());
            NativeHost.nativeStop();
            NdsLog.stage(this, "emu thread done");
        }, "manandemu-emu", 8 * 1024 * 1024);
        emuThread.start();
    }

    /** A number after key in nativeStart's "OK 256x384 fps=59.83 rate=32728". */
    private static double statValue(String s, String key, double def) {
        int i = s.indexOf(key);
        if (i < 0) return def;
        int a = i + key.length(), b = s.indexOf(' ', a);
        try {
            double v = Double.parseDouble(s.substring(a, b < 0 ? s.length() : b));
            return v > 0 ? v : def;
        } catch (NumberFormatException e) { return def; }
    }

    private String sramPath() { return gamePath + ".srm"; }

    /** 0.6.5: retro error dialog (same style as the crash popup) with
     *  Copy Log; the message is also appended to GBA DS/nds_error.log.
     *  A load failure is a host/core problem to report, never a reason
     *  to tell the user to try another ROM. */
    /** COPY LOG payload: message + fresh nativeStats + env summary. */
    private String errorLogText(String title, String message) {
        String stats;
        try { stats = NativeHost.nativeStats(); }
        catch (Throwable t) { stats = "nativeStats gagal: " + t; }
        return title + "\n" + message
                + "\n\n--- stats/env ---"
                + "\nstats: " + stats
                + "\ncore: " + (core == null ? "?" : core.systemName + " " + core.path(this))
                + "\ngame: " + gamePath
                + "\nlayout=" + layoutMode + " single=" + singleScreen
                + " active=" + activeScreen + " third=" + thirdScreen
                + " learning=" + learningOn()
                + "\nsurface: " + (surfaceView == null ? "?"
                        : surfaceView.getWidth() + "x" + surfaceView.getHeight())
                + "\ndevice: " + android.os.Build.MANUFACTURER + " "
                + android.os.Build.MODEL + " Android " + android.os.Build.VERSION.RELEASE
                + " (SDK " + android.os.Build.VERSION.SDK_INT + ")"
                + "\ntime: " + new java.util.Date();
    }

    private void showError(String title, String message) {
        if (errorShown || isFinishing()) return;
        errorShown = true;
        statusView.setText(title);
        String logText = errorLogText(title, message);
        try {
            java.io.File log = new java.io.File(NdsLog.logFile(this).getParentFile(),
                    "nds_error.log");
            try (java.io.FileWriter fw = new java.io.FileWriter(log, true)) {
                fw.write(logText + "\n---\n");
            }
        } catch (Exception ignored) {}
        float d = getResources().getDisplayMetrics().density;
        java.util.function.IntFunction<Integer> dp = v -> (int) (v * d);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp.apply(14), dp.apply(12), dp.apply(14), dp.apply(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF121526); bg.setStroke(dp.apply(3), 0xFF4A5282);
        bg.setCornerRadius(0);
        box.setBackground(bg);
        TextView t = new TextView(this);
        t.setText("■ " + title.toUpperCase(java.util.Locale.ROOT));
        t.setTypeface(android.graphics.Typeface.MONOSPACE,
                android.graphics.Typeface.BOLD);
        t.setTextColor(0xFFFFE28A); t.setTextSize(14);
        box.addView(t);
        TextView msg = new TextView(this);
        msg.setText(message);
        msg.setTypeface(android.graphics.Typeface.MONOSPACE);
        msg.setTextColor(0xFFE8E8F4); msg.setTextSize(11);
        msg.setBackgroundColor(0xFF0D101D);
        msg.setPadding(dp.apply(8), dp.apply(8), dp.apply(8), dp.apply(8));
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(msg);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, dp.apply(240));
        slp.topMargin = dp.apply(8);
        box.addView(scroll, slp);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp.apply(10), 0, 0);
        Button copy = new Button(this); copy.setText("[ COPY LOG ]");
        Button back = new Button(this); back.setText("[ KEMBALI KE LIBRARY ]");
        Button stay = new Button(this); stay.setText("[ TETAP ]");
        for (Button b : new Button[]{copy, back, stay}) {
            b.setTypeface(android.graphics.Typeface.MONOSPACE,
                    android.graphics.Typeface.BOLD);
            b.setTextColor(0xFFE8E8F4); b.setTextSize(11); b.setAllCaps(false);
            GradientDrawable bd = new GradientDrawable();
            bd.setColor(0xFF1E2238); bd.setStroke(dp.apply(2), 0xFF6C5CE7);
            bd.setCornerRadius(0);
            b.setBackground(bd);
        }
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, -2, 1.4f);
        blp.leftMargin = dp.apply(8);
        row.addView(back, blp);
        LinearLayout.LayoutParams stp = new LinearLayout.LayoutParams(0, -2, 0.8f);
        stp.leftMargin = dp.apply(8);
        row.addView(stay, stp);
        box.addView(row);
        AlertDialog dlg = new AlertDialog.Builder(this).setView(box).create();
        copy.setOnClickListener(v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(
                    android.content.ClipData.newPlainText("ManandEmu nds_error.log", logText));
            android.widget.Toast.makeText(this, "Log tersalin ke clipboard",
                    android.widget.Toast.LENGTH_SHORT).show();
        });
        back.setOnClickListener(v -> { dlg.dismiss(); finish(); });
        stay.setOnClickListener(v -> dlg.dismiss());
        dlg.show();
        if (dlg.getWindow() != null)
            dlg.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(0xFF0D101D));
    }

    private void startAudio() {
        int sampleRate = coreSampleRate; /* melonDS DS: 32728 Hz, not 44100 */
        int minBuffer = AudioTrack.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        audioTrack = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(Math.max(minBuffer * 2, sampleRate / 4)).build();
        audioTrack.play();
        audioThread = new Thread(() -> {
            short[] buffer = new short[2048];
            while (running) {
                int read = NativeHost.nativeReadAudio(buffer);
                if (read > 0) audioTrack.write(buffer, 0, read);
                else {
                    try { Thread.sleep(5); } catch (InterruptedException ignored) {}
                }
            }
        }, "manandemu-audio");
        audioThread.start();
    }

    private void stopEmulation() {
        running = false;
        if (emuThread != null && emuThread != Thread.currentThread()) {
            try { emuThread.join(3000); } catch (InterruptedException ignored) {}
            emuThread = null;
        }
        if (audioTrack != null) {
            try { audioTrack.stop(); audioTrack.release(); } catch (Exception ignored) {}
            audioTrack = null;
        }
    }

    /** Stop without blocking the UI thread; SRAM saves on emu-thread exit. */
    private void stopEmulationAsync() {
        running = false;
        final Thread t = emuThread;
        emuThread = null;
        if (audioTrack != null) {
            try { audioTrack.stop(); audioTrack.release(); } catch (Exception ignored) {}
            audioTrack = null;
        }
        if (t != null) new Thread(() -> {
            try { t.join(3000); } catch (InterruptedException ignored) {}
        }, "manandemu-stop").start();
    }

    @Override
    protected void onDestroy() {
        NdsLog.stage(this, "PlayerActivity.onDestroy");
        fpsHandler.removeCallbacks(fpsTick);
        try {
            if (inputManager != null && deviceListener != null)
                inputManager.unregisterInputDeviceListener(deviceListener);
        } catch (Exception ignored) {}
        // Save SRAM on a side thread, then tell the frontend process we
        // are done (broadcast crosses the :nds process boundary; the old
        // direct JNI call only touched this process's copy of the flag).
        final Thread t = emuThread;
        running = false;
        emuThread = null;
        new Thread(() -> {
            if (t != null) {
                try { t.join(3000); } catch (InterruptedException ignored) {}
            }
            NdsLog.stage(this, "broadcast NDS_FINISHED");
            android.content.Intent i = new android.content.Intent(
                    io.github.kyannon.gbads.GbaDsActivity.ACTION_NDS_FINISHED);
            i.setPackage(getPackageName());
            i.putExtra("quit", quitAll);
            sendBroadcast(i);
            if (quitAll) android.os.Process.killProcess(android.os.Process.myPid());
        }, "manandemu-finish").start();
        if (audioTrack != null) {
            try { audioTrack.stop(); audioTrack.release(); } catch (Exception ignored) {}
            audioTrack = null;
        }
        super.onDestroy();
    }

    private int keyForButtonName(String name) {
        if (name == null) return -1;
        name = name.trim().toLowerCase(java.util.Locale.ROOT)
                .replace("button_", "").replace("dpad_", "");
        switch (name) {
            case "home": case "guide": case "mode":
                return KeyEvent.KEYCODE_BUTTON_MODE;
            case "a": return KeyEvent.KEYCODE_BUTTON_A;
            case "b": return KeyEvent.KEYCODE_BUTTON_B;
            case "x": return KeyEvent.KEYCODE_BUTTON_X;
            case "y": return KeyEvent.KEYCODE_BUTTON_Y;
            case "l": case "l1": return KeyEvent.KEYCODE_BUTTON_L1;
            case "r": case "r1": return KeyEvent.KEYCODE_BUTTON_R1;
            case "l2": return KeyEvent.KEYCODE_BUTTON_L2;
            case "r2": return KeyEvent.KEYCODE_BUTTON_R2;
            case "l3": return KeyEvent.KEYCODE_BUTTON_THUMBL;
            case "r3": return KeyEvent.KEYCODE_BUTTON_THUMBR;
            case "start": return KeyEvent.KEYCODE_BUTTON_START;
            case "select": return KeyEvent.KEYCODE_BUTTON_SELECT;
            case "up": return KeyEvent.KEYCODE_DPAD_UP;
            case "down": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "left": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "right": return KeyEvent.KEYCODE_DPAD_RIGHT;
            default: return -1;
        }
    }

    private boolean modHeld = false;
    private boolean muted = false;

    private void saveScreenshot() {
        int[] px = new int[256 * 192];
        int dim = NativeHost.nativeCaptureTop(px);
        if (dim == 0) return;
        int w = dim >> 16, h = dim & 0xFFFF;
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(px, w, h,
                android.graphics.Bitmap.Config.ARGB_8888);
        java.io.File dir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_PICTURES);
        java.io.File out = new java.io.File(dir, "ManandEmu-" + System.currentTimeMillis() + ".png");
        try {
            dir.mkdirs();
            try (java.io.FileOutputStream os = new java.io.FileOutputStream(out)) {
                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, os);
            }
            statusView.setText("Screenshot: " + out.getName());
        } catch (Exception e) {
            statusView.setText("Screenshot gagal");
        }
    }

    /** Per-core hotkeys (hk_nds_*): hotkey button held + action button. */
    private boolean handleHotkey(KeyEvent event) {
        if (settings == null) return false;
        int modKey = keyForButtonName(settings.hotkeyMod);
        if (modKey < 0) modKey = KeyEvent.KEYCODE_BUTTON_SELECT;
        if (event.getKeyCode() == modKey) {
            modHeld = event.getAction() == KeyEvent.ACTION_DOWN;
            return false; // modifier may still reach the game when tapped
        }
        if (!modHeld || event.getAction() != KeyEvent.ACTION_DOWN
                || event.getRepeatCount() > 0) return false; // hold != toggle spam
        for (java.util.Map.Entry<String, String> e : settings.hotkeys.entrySet()) {
            if (keyForButtonName(e.getValue()) != event.getKeyCode()) continue;
            learnComboUsed = true; // releasing the combo must not pulse to the game
            switch (e.getKey()) {
                case "quit": quitEmulator(); return true;
                case "close_game": finish(); return true;
                case "toggle_single_screen": toggleSingle(); return true;
                case "swap_screen": swapScreen(); return true;
                case "toggle_second": toggleSecond(); return true;
                case "quick_menu": showMenu(); return true;
                case "mute":
                    if (audioTrack != null) {
                        muted = !muted;
                        audioTrack.setVolume(muted ? 0f : 1f);
                        statusView.setText(muted ? "Mute" : "Suara on");
                    }
                    return true;
                case "screenshot": saveScreenshot(); return true;
                default: return false;
            }
        }
        return false;
    }

    /* ---- Learning combo (learn_combo_button, default L1) ----
     * Panel visible + combo held: D-pad/A/B drive Learning, blocked
     * from inputMask; combo tapped alone pulses to the game so L still
     * works. No combo / panel hidden: input is 100% the game's. */
    private boolean learnComboHeld;
    private boolean learnComboUsed;
    private int learnComboKeyCode = KeyEvent.KEYCODE_BUTTON_L1;

    private int learnComboKey() {
        String v = settings == null ? "l1" : settings.learnCombo;
        switch (v == null ? "l1" : v) {
            case "r1": return KeyEvent.KEYCODE_BUTTON_R1;
            case "l2": return KeyEvent.KEYCODE_BUTTON_L2;
            case "r2": return KeyEvent.KEYCODE_BUTTON_R2;
            case "select": return KeyEvent.KEYCODE_BUTTON_SELECT;
            case "start": return KeyEvent.KEYCODE_BUTTON_START;
            default: return KeyEvent.KEYCODE_BUTTON_L1;
        }
    }

    private static boolean isLearnPanelKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_BUTTON_B:
                return true;
            default:
                return false;
        }
    }

    private void sendInput() {
        NativeHost.nativeSetInput(inputMask | motionMask);
    }

    private boolean handleLearnCombo(KeyEvent event) {
        boolean panelVisible = learning != null && learning.isPanelVisible();
        if (!panelVisible && !learnComboHeld) return false;
        int key = event.getKeyCode();
        int combo = learnComboHeld ? learnComboKeyCode : learnComboKey();
        if (key == combo) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0 && !learnComboHeld) {
                    learnComboHeld = true;
                    learnComboUsed = false;
                    learnComboKeyCode = key;
                    // Diverting input: clear D-pad/A/B so nothing sticks.
                    int clear = (1 << NativeHost.BTN_UP) | (1 << NativeHost.BTN_DOWN)
                            | (1 << NativeHost.BTN_LEFT) | (1 << NativeHost.BTN_RIGHT)
                            | (1 << NativeHost.BTN_A) | (1 << NativeHost.BTN_B);
                    inputMask &= ~clear;
                    motionMask = 0;
                    sendInput();
                }
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                boolean pulse = learnComboHeld && !learnComboUsed;
                learnComboHeld = false;
                motionMask = 0; // re-read from the next motion event
                int button = mapKey(key);
                if (pulse && button >= 0) {
                    inputMask |= (1 << button);
                    sendInput();
                    root.postDelayed(() -> {
                        inputMask &= ~(1 << button);
                        sendInput();
                    }, 80);
                }
                return true;
            }
            return true;
        }
        if (learnComboHeld && panelVisible && isLearnPanelKey(key)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                learnComboUsed = true;
                if (event.getRepeatCount() == 0) learning.handleComboKey(key);
            }
            return true;
        }
        return false;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // Hotkeys first: the Learning combo used to swallow them when
        // the hotkey modifier == learn_combo_button (both L1/Select),
        // when the action button was D-pad/A/B, or when the action
        // button was the combo button itself (mod + L1). That left
        // toggle_second/toggle_single_screen dead while Learning was
        // open, reachable only via Quick Menu. handleHotkey only
        // consumes a configured mod+action; the modifier itself and
        // every non-hotkey key fall through to the Learning combo.
        if (handleHotkey(event)) return true;
        if (handleLearnCombo(event)) return true;
        int button = mapKey(event.getKeyCode());
        if (button >= 0) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) inputMask |= (1 << button);
            else if (event.getAction() == KeyEvent.ACTION_UP) inputMask &= ~(1 << button);
            sendInput();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    /** Physical gamepad D-pad hat + left stick as D-pad. While the
     * Learning combo is held, new directions drive the panel instead. */
    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        int src = event.getSource();
        if ((src & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK
                && (src & InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD) {
            return super.onGenericMotionEvent(event);
        }
        float hx = event.getAxisValue(MotionEvent.AXIS_HAT_X);
        float hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        float sx = event.getAxisValue(MotionEvent.AXIS_X);
        float sy = event.getAxisValue(MotionEvent.AXIS_Y);
        float x = Math.abs(hx) > 0.5f ? hx : sx;
        float y = Math.abs(hy) > 0.5f ? hy : sy;
        int mask = 0;
        if (x < -0.5f) mask |= (1 << NativeHost.BTN_LEFT);
        if (x > 0.5f) mask |= (1 << NativeHost.BTN_RIGHT);
        if (y < -0.5f) mask |= (1 << NativeHost.BTN_UP);
        if (y > 0.5f) mask |= (1 << NativeHost.BTN_DOWN);
        if (learnComboHeld && learning != null && learning.isPanelVisible()) {
            int fresh = mask & ~motionMask;
            if (fresh != 0) {
                learnComboUsed = true;
                if ((fresh & (1 << NativeHost.BTN_LEFT)) != 0)
                    learning.handleComboKey(KeyEvent.KEYCODE_DPAD_LEFT);
                if ((fresh & (1 << NativeHost.BTN_RIGHT)) != 0)
                    learning.handleComboKey(KeyEvent.KEYCODE_DPAD_RIGHT);
                if ((fresh & (1 << NativeHost.BTN_UP)) != 0)
                    learning.handleComboKey(KeyEvent.KEYCODE_DPAD_UP);
                if ((fresh & (1 << NativeHost.BTN_DOWN)) != 0)
                    learning.handleComboKey(KeyEvent.KEYCODE_DPAD_DOWN);
            }
            motionMask = mask; // tracked for edges, not sent to the game
            return true;
        }
        if (mask != motionMask) {
            motionMask = mask;
            sendInput();
        }
        return true;
    }

    private int mapKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP: return NativeHost.BTN_UP;
            case KeyEvent.KEYCODE_DPAD_DOWN: return NativeHost.BTN_DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT: return NativeHost.BTN_LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return NativeHost.BTN_RIGHT;
            case KeyEvent.KEYCODE_BUTTON_A: return NativeHost.BTN_A;
            case KeyEvent.KEYCODE_BUTTON_B: return NativeHost.BTN_B;
            case KeyEvent.KEYCODE_BUTTON_X: return NativeHost.BTN_X;
            case KeyEvent.KEYCODE_BUTTON_Y: return NativeHost.BTN_Y;
            case KeyEvent.KEYCODE_BUTTON_L1: return NativeHost.BTN_L;
            case KeyEvent.KEYCODE_BUTTON_R1: return NativeHost.BTN_R;
            case KeyEvent.KEYCODE_BUTTON_START: return NativeHost.BTN_START;
            case KeyEvent.KEYCODE_BUTTON_SELECT: return NativeHost.BTN_SELECT;
            default: return -1;
        }
    }
}
