package id.manandemu.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.HashMap;
import java.util.Map;

/**
 * Pengaturan NDS dari Settings native gba-ds (kategori "Nintendo DS").
 * Native menulisnya ke states/prefs.cfg; di sini dibaca untuk library
 * dan player NDS. Tanpa file itu, pakai default + prefs lama 0.2.0.
 */
final class NdsSettings {
    final int layoutMode;      // 0 berdampingan, 1 bertumpuk
    final boolean controls;
    final float opacity;
    final String folder;       // relatif terhadap penyimpanan internal
    final boolean threaded;    // melonDS threaded renderer
    final boolean jit;         // melonDS ARM JIT
    // ManandEmu 0.6.0
    final boolean singleScreen;
    final String thirdScreen;  // off | second | split
    final int activeScreen;    // 0 Primary 1 Secondary 2 Third
    final int scaleHack;       // 1..4
    final int shaderHack;      // 0..5
    final String hotkeyMod;
    final boolean showFps;     // show_fps
    final String learnCombo;   // learn_combo_button: l1|r1|l2|r2|select|start
    final String touchOverlay; // touch_overlay: auto|on|off (may be null)
    final java.util.Map<String, String> hotkeys; // hk_nds_* action -> button

    private NdsSettings(int layoutMode, boolean controls, float opacity, String folder,
                        boolean threaded, boolean jit, boolean singleScreen, String thirdScreen,
                        int activeScreen, int scaleHack, int shaderHack, String hotkeyMod,
                        java.util.Map<String, String> hotkeys, boolean showFps,
                        String learnCombo, String touchOverlay) {
        this.layoutMode = layoutMode;
        this.controls = controls;
        this.opacity = opacity;
        this.folder = folder;
        this.threaded = threaded;
        this.jit = jit;
        this.singleScreen = singleScreen;
        this.thirdScreen = thirdScreen;
        this.activeScreen = activeScreen;
        this.scaleHack = scaleHack;
        this.shaderHack = shaderHack;
        this.hotkeyMod = hotkeyMod;
        this.hotkeys = hotkeys;
        this.showFps = showFps;
        this.learnCombo = learnCombo;
        this.touchOverlay = touchOverlay;
    }

    static NdsSettings load(Context c) {
        Map<String, String> cfg = readPrefsCfg(c);
        SharedPreferences prefs = c.getSharedPreferences("manandemu", Context.MODE_PRIVATE);
        int layout = prefs.getInt("layout", 0);
        if (layout > 1) layout = 0;
        String l = cfg.get("nds_layout");
        if ("stacked".equals(l)) layout = 1;
        else if ("side".equals(l)) layout = 0;
        boolean controls = !"0".equals(cfg.get("nds_controls"));
        float opacity = prefs.getFloat("alpha", 0.75f);
        try {
            if (cfg.containsKey("nds_opacity"))
                opacity = Integer.parseInt(cfg.get("nds_opacity")) / 100f;
        } catch (NumberFormatException ignored) {}
        if (opacity < 0.2f) opacity = 0.2f;
        if (opacity > 1f) opacity = 1f;
        String folder = cfg.getOrDefault("nds_dir", cfg.getOrDefault("nds_folder", "ROMs/nds"));
        boolean threaded = "1".equals(cfg.get("nds_threaded"));
        boolean jit = !"0".equals(cfg.get("nds_jit"));
        boolean single = "1".equals(cfg.get("single_screen"));
        String third = cfg.getOrDefault("third_screen", "off");
        int active = 0;
        try { active = Integer.parseInt(cfg.getOrDefault("active_screen", "0")); }
        catch (NumberFormatException ignored) {}
        // Legacy 0.6.0 migration once at load: active_screen=2 meant
        // Learning in the Secondary slot. Apply paths must not re-force
        // third_screen, or Toggle Second off could never stick.
        if (active == 2) { active = 0; third = "second"; }
        if (active < 0 || active > 1) active = 0;
        if ("split".equals(third)) third = "second";
        int scaleHack = 1;
        String sh = cfg.getOrDefault("nds_scaling_hack", "1x");
        if (sh.length() > 0 && sh.charAt(0) >= '1' && sh.charAt(0) <= '4')
            scaleHack = sh.charAt(0) - '0';
        int shaderHack = 0;
        switch (cfg.getOrDefault("nds_shader_hack", "none")) {
            case "bilinear": shaderHack = 1; break;
            case "sharp_bilinear": shaderHack = 2; break;
            case "lcd_grid": shaderHack = 3; break;
            case "crt": shaderHack = 4; break;
            case "color_boost": shaderHack = 5; break;
            default: shaderHack = 0;
        }
        java.util.Map<String, String> hk = new java.util.HashMap<>();
        for (Map.Entry<String, String> e : cfg.entrySet())
            if (e.getKey().startsWith("hk_nds_")) hk.put(e.getKey().substring(7), e.getValue());
        // spec aliases
        if (hk.containsKey("quit_game")) hk.put("close_game", hk.get("quit_game"));
        if (hk.containsKey("quit_emu")) hk.put("quit", hk.get("quit_emu"));
        if (hk.containsKey("swap_screens")) hk.put("swap_screen", hk.get("swap_screens"));
        if (hk.containsKey("learning_screen")) hk.put("toggle_second", hk.get("learning_screen"));
        if (hk.containsKey("turn_second_screen")) hk.put("toggle_second", hk.get("turn_second_screen"));
        if (hk.containsKey("toggle")) hk.putIfAbsent("toggle_second", hk.get("toggle"));
        String mod = cfg.getOrDefault("hotkey", "home");
        boolean showFps = "1".equals(cfg.get("show_fps"));
        String combo = cfg.getOrDefault("learn_combo_button", "l1").trim().toLowerCase(java.util.Locale.ROOT);
        return new NdsSettings(layout, controls, opacity, folder, threaded, jit,
                single, third, active, scaleHack, shaderHack, mod, hk,
                showFps, combo, cfg.get("touch_overlay"));
    }

    private static Map<String, String> readPrefsCfg(Context c) {
        Map<String, String> out = new HashMap<>();
        File ext = Environment.getExternalStorageDirectory();
        File[] candidates = {
                new File(ext, "GBA DS/states/prefs.cfg"),
                new File(c.getExternalFilesDir(null), "states/prefs.cfg"),
                new File(c.getFilesDir(), "states/prefs.cfg"),
                new File(ext, "GBA DS/prefs.cfg"),
        };
        for (File f : candidates) {
            if (f == null || !f.isFile()) continue;
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = r.readLine()) != null) {
                    int eq = line.indexOf('=');
                    if (eq > 0) out.put(line.substring(0, eq).trim(),
                            line.substring(eq + 1).trim());
                }
            } catch (Exception ignored) {}
            if (!out.isEmpty()) break;
        }
        return out;
    }
}
