package io.github.kyannon.gbads;

import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInstaller;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.system.ErrnoException;
import android.system.Os;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;

import org.libsdl.app.SDLActivity;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * The game. SDL draws on the display this activity is on; the other display
 * gets a {@link SecondScreen} (a Presentation) that the native code draws
 * into.
 *
 * Intent extra "rom": a ROM path to play (e.g. adb shell am start -n
 * io.github.kyannon.gbads/.LauncherActivity --es rom /storage/emulated/0/ROMs/gba/x.gba).
 */
public class GbaDsActivity extends SDLActivity {
    private static final String TAG = "GBADS";
    private SecondScreen second;

    /** The game activity in this process, if one is running (this class or
     * {@link GbaDsHereActivity}): the launcher sends a new request to it,
     * in its task, rather than starting a second one. */
    static volatile GbaDsActivity running;

    /**
     * SDL turns a gamepad's BACK key into the controller button it calls
     * "back", which is also what SELECT is, so a handheld with both keys (the
     * AYN Thor) gives the game one button for the two: Back counted as Select
     * (a hotkey remap took it for Select; in a game it pressed Select). When
     * the pad has a Select key of its own, Back is sent on as the keyboard
     * Back key instead, which the native side reads as HOME (ui.c). A pad with
     * only one of the two keeps SDL's way.
     */
    /* ---- ManandEmu Learning combo (learn_combo_button, default L1) ----
     * Panel visible + combo held: D-pad/A/B drive the Learning Screen
     * (handleComboKey) and never reach the game; the combo itself is
     * swallowed. Combo tapped alone is replayed to the game as a short
     * pulse, so L still works.
     * 0.6.7: a hotkey chord is never eaten. While the hotkey button
     * (prefs "hotkey", default Back/Home) is held, a button bound to a
     * hotkey action (hk_gba_* / hotkey_*, esp. toggle_second and
     * toggle_single_screen) passes straight to native even if it is
     * the combo button or a panel key -- previously L1 was swallowed
     * here, so Toggle Second/Single did nothing in-game while Learning
     * was open (only the Quick Menu worked), and the release pulse
     * could re-trigger it. Pressing the hotkey button while the combo
     * is already held likewise replays the combo to native at once. */
    private boolean learnComboHeld;
    private boolean learnComboUsed;
    private boolean learnComboNative; /* combo replayed to native: its UP passes too, no pulse */
    private int learnComboKeyCode = KeyEvent.KEYCODE_BUTTON_L1;
    private boolean hotkeyModHeld;
    private int hotkeyModCache = -1;
    private long hotkeyCacheAt;
    private final java.util.HashSet<Integer> hotkeyActionCache = new java.util.HashSet<>();
    private final java.util.HashSet<Integer> hotkeyNativeKeys = new java.util.HashSet<>();

    private String pref(String key, String def) {
        try {
            return new id.manandemu.app.LearnStore(this).get(key, def)
                    .trim().toLowerCase(java.util.Locale.ROOT);
        } catch (Exception ignored) { return def; }
    }

    private int readLearnComboKey() {
        switch (pref("learn_combo_button", "l1")) {
            case "r1": return KeyEvent.KEYCODE_BUTTON_R1;
            case "l2": return KeyEvent.KEYCODE_BUTTON_L2;
            case "r2": return KeyEvent.KEYCODE_BUTTON_R2;
            case "select": return KeyEvent.KEYCODE_BUTTON_SELECT;
            case "start": return KeyEvent.KEYCODE_BUTTON_START;
            default: return KeyEvent.KEYCODE_BUTTON_L1;
        }
    }

    /* prefs button name (hotkeys.c) -> Android keycode, -1 if none */
    private static int buttonKeyCode(String v) {
        switch (v) {
            case "a": return KeyEvent.KEYCODE_BUTTON_A;
            case "b": return KeyEvent.KEYCODE_BUTTON_B;
            case "x": return KeyEvent.KEYCODE_BUTTON_X;
            case "y": return KeyEvent.KEYCODE_BUTTON_Y;
            case "start": return KeyEvent.KEYCODE_BUTTON_START;
            case "select": return KeyEvent.KEYCODE_BUTTON_SELECT;
            case "l": case "l1": return KeyEvent.KEYCODE_BUTTON_L1;
            case "r": case "r1": return KeyEvent.KEYCODE_BUTTON_R1;
            case "l2": return KeyEvent.KEYCODE_BUTTON_L2;
            case "r2": return KeyEvent.KEYCODE_BUTTON_R2;
            case "l3": return KeyEvent.KEYCODE_BUTTON_THUMBL;
            case "r3": return KeyEvent.KEYCODE_BUTTON_THUMBR;
            case "up": return KeyEvent.KEYCODE_DPAD_UP;
            case "down": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "left": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "right": return KeyEvent.KEYCODE_DPAD_RIGHT;
            default: return -1;
        }
    }

    private int hotkeyModKeyCode() {
        long now = android.os.SystemClock.uptimeMillis();
        if (hotkeyModCache >= 0 && now - hotkeyCacheAt < 2000) return hotkeyModCache;
        hotkeyCacheAt = now;
        hotkeyActionCache.clear();
        switch (pref("hotkey", "home")) {
            case "select": case "back": return hotkeyModCache = KeyEvent.KEYCODE_BUTTON_SELECT;
            case "start": return hotkeyModCache = KeyEvent.KEYCODE_BUTTON_START;
            case "l3": return hotkeyModCache = KeyEvent.KEYCODE_BUTTON_THUMBL;
            case "r3": return hotkeyModCache = KeyEvent.KEYCODE_BUTTON_THUMBR;
            default: return hotkeyModCache = KeyEvent.KEYCODE_BACK; /* HOME on Android */
        }
    }

    /* Bound to a hotkey action? Per-core hk_gba_* wins over hotkey_*.
     * Defaults (config.c) only matter for the actions that have one. */
    private boolean isHotkeyActionKey(int key) {
        if (!hotkeyActionCache.isEmpty()) return hotkeyActionCache.contains(key);
        String[][] acts = {
            {"toggle_second", "none"}, {"toggle_single_screen", "none"},
            {"learning_screen", "none"}, {"toggle", "a"}, {"swap_screen", "up"},
            {"quick_menu", "x"}, {"save_state", "r"}, {"load_state", "l"},
            {"shader", "down"}, {"close_game", "b"}, {"quit", "start"},
            {"rewind_toggle", "none"}, {"fast_forward_toggle", "none"}};
        for (String[] a : acts) {
            String v = pref("hk_gba_" + a[0], "");
            if (v.isEmpty()) v = pref("hotkey_" + a[0], a[1]);
            int kc = buttonKeyCode(v);
            if (kc >= 0) hotkeyActionCache.add(kc);
        }
        return hotkeyActionCache.contains(key);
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

    private static boolean isDpadKey(int keyCode) {
        return keyCode >= KeyEvent.KEYCODE_DPAD_UP && keyCode <= KeyEvent.KEYCODE_DPAD_RIGHT;
    }

    /** True when the event was consumed by the Learning combo. */
    private boolean handleLearnCombo(KeyEvent event) {
        int key = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        boolean up = event.getAction() == KeyEvent.ACTION_UP;
        boolean panelVisible = learningPanel != null && learningPanel.isPanelVisible();
        if (!panelVisible && !learnComboHeld && !hotkeyModHeld) return false;
        /* Track the hotkey button (observed, never consumed here). If it
         * lands while the combo is held and the combo is a hotkey action
         * button, hand the combo to native now so the chord registers. */
        if (key == hotkeyModKeyCode()) {
            if (down && event.getRepeatCount() == 0) {
                hotkeyModHeld = true;
                if (learnComboHeld && !learnComboNative
                        && isHotkeyActionKey(learnComboKeyCode)) {
                    learnComboNative = true;
                    learnComboUsed = true; /* no release pulse */
                    SDLActivity.onNativeKeyDown(learnComboKeyCode);
                }
            } else if (up) hotkeyModHeld = false;
            if (!learnComboHeld && !(panelVisible && down && key == readLearnComboKey())) return false;
            /* hotkey button == combo button: fall through to combo logic */
        }
        /* A hotkey chord in progress: action buttons are native's, even
         * the combo button / panel keys. Their UPs pass too. */
        if (hotkeyNativeKeys.contains(key)) {
            if (up) hotkeyNativeKeys.remove(key);
            return false;
        }
        if (hotkeyModHeld && down && event.getRepeatCount() == 0
                && key != hotkeyModKeyCode() && isHotkeyActionKey(key)) {
            hotkeyNativeKeys.add(key);
            if (key == learnComboKeyCode) learnComboNative = true;
            return false;
        }
        if (!learnComboHeld) {
            // Only a possible combo button needs the prefs.cfg read.
            switch (key) {
                case KeyEvent.KEYCODE_BUTTON_L1: case KeyEvent.KEYCODE_BUTTON_R1:
                case KeyEvent.KEYCODE_BUTTON_L2: case KeyEvent.KEYCODE_BUTTON_R2:
                case KeyEvent.KEYCODE_BUTTON_SELECT: case KeyEvent.KEYCODE_BUTTON_START:
                    break;
                default:
                    return false;
            }
        }
        int combo = learnComboHeld ? learnComboKeyCode : readLearnComboKey();
        if (key == combo) {
            if (down) {
                if (event.getRepeatCount() == 0 && !learnComboHeld) {
                    learnComboHeld = true;
                    learnComboUsed = false;
                    learnComboNative = false;
                    learnComboKeyCode = key;
                    // Release any panel key the game may still hold, so
                    // diverting input cannot leave it stuck down.
                    for (int k : new int[]{KeyEvent.KEYCODE_DPAD_LEFT,
                            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP,
                            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_BUTTON_A,
                            KeyEvent.KEYCODE_BUTTON_B}) {
                        SDLActivity.onNativeKeyUp(k);
                    }
                }
                return true;
            }
            if (up) {
                boolean pulse = learnComboHeld && !learnComboUsed && !learnComboNative;
                boolean nativeUp = learnComboNative;
                learnComboHeld = false;
                learnComboNative = false;
                if (nativeUp) return false; /* native saw the DOWN: it gets the UP */
                if (pulse) {
                    // Tap alone: give the button to the game as a pulse
                    // (~80 ms, several frames, so polling cannot miss it).
                    final int k = key;
                    SDLActivity.onNativeKeyDown(k);
                    new Handler(Looper.getMainLooper()).postDelayed(
                            () -> SDLActivity.onNativeKeyUp(k), 80);
                }
                return true;
            }
            return true;
        }
        if (learnComboHeld && panelVisible && isLearnPanelKey(key)) {
            if (down) {
                learnComboUsed = true;
                /* Up/Down (and Left/Right) repeat while held so the
                 * highlight keeps moving; A/B fire once per press. */
                if (event.getRepeatCount() == 0 || isDpadKey(key))
                    learningPanel.handleComboKey(key);
            }
            return true; /* down, repeats and up: never the game's */
        }
        return false;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (handleLearnCombo(event)) return true;
        /* Whatever holds view focus (a touched text field, a button), a
         * gamepad key goes to the game surface while Learning is up. */
        if (learningPanel != null && learningPanel.isPanelVisible() && mSurface != null
                && (event.getSource() & (InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_JOYSTICK
                        | InputDevice.SOURCE_DPAD) & ~InputDevice.SOURCE_CLASS_MASK) != 0
                && !(event.getKeyCode() == KeyEvent.KEYCODE_BACK && padHasBackAndSelect(event))
                && !mSurface.hasFocus()) {
            mSurface.requestFocus();
        }
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && padHasBackAndSelect(event)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                SDLActivity.onNativeKeyDown(KeyEvent.KEYCODE_BACK);
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                SDLActivity.onNativeKeyUp(KeyEvent.KEYCODE_BACK);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private int learnHatX, learnHatY;

    /* Many pads report the D-pad as a hat axis, not as keys. */
    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if ((event.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
            int x = Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_X));
            int y = Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_Y));
            if (learnComboHeld && learningPanel != null && learningPanel.isPanelVisible()) {
                if (x != 0 && x != learnHatX) learningPanel.handleComboKey(
                        x < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT);
                if (y != 0 && y != learnHatY) learningPanel.handleComboKey(
                        y < 0 ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN);
                if (x != 0 || y != 0) learnComboUsed = true;
                learnHatX = x;
                learnHatY = y;
                return true; /* never the game's while the combo is held */
            }
            learnHatX = x;
            learnHatY = y;
        }
        return super.dispatchGenericMotionEvent(event);
    }

    private static boolean padHasBackAndSelect(KeyEvent event) {
        InputDevice d = event.getDevice();
        if (d == null) return false;
        int pad = InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_JOYSTICK | InputDevice.SOURCE_DPAD;
        if ((d.getSources() & pad) == 0) return false; /* (the system's own Back key and a mouse's are left alone) */
        boolean[] has = d.hasKeys(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BUTTON_SELECT);
        return has.length == 2 && has[0] && has[1];
    }

    @Override
    protected void onCreate(Bundle state) {
        running = this;
        Trace.start(this, "GbaDsActivity");
        final long tCreate = Trace.ms();
        Trace.log(this, "GbaDsActivity.onCreate begins (task " + getTaskId() + ", " + getClass().getSimpleName() + ", display "
                + getWindowManager().getDefaultDisplay().getDisplayId() + ")");
        /* before SDL starts the native thread: where config, states and the log go */
        File home = dataFolder();
        try {
            Os.setenv("GBADS_HOME", home.getAbsolutePath(), true);
            /* data-folder.cfg there: the folder the player chose instead (android.c android_data_setup) */
            Os.setenv("GBADS_APP_FILES", getFilesDir().getAbsolutePath(), true);
            /* without All files access the native side says where files go instead (game.c files_access_missing) */
            Os.setenv("GBADS_FILES_ACCESS", Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager() ? "1" : "0", true);
        } catch (ErrnoException e) {
            Log.e(TAG, "setenv: " + e);
        }
        Log.i(TAG, "GBA DS " + BuildConfig.VERSION_NAME + ", data in " + home);
        /* launch.log: the steps up to the native side's own log, so a start
         * that dies before gba-ds.log exists can still be followed */
        LauncherActivity.launchLog(this, "starting GBA DS " + BuildConfig.VERSION_NAME + " on " + Build.MANUFACTURER + " "
                + Build.MODEL + " (" + Build.HARDWARE + "), Android " + Build.VERSION.RELEASE + " (API "
                + Build.VERSION.SDK_INT + "), ABIs " + java.util.Arrays.toString(Build.SUPPORTED_ABIS)
                + ", data in " + home);
        /* before the window is laid out: on a Surface Duo a landscape lock
         * here takes a spanned app back to one screen (issue #48) */
        setRequestedOrientation(orientationWanted());
        long tSuper = Trace.since(this, "GbaDsActivity.onCreate: data folder, orientation", tCreate);
        super.onCreate(state);
        tSuper = Trace.since(this, "SDLActivity.onCreate (loads libSDL2.so and libmain.so, makes the surface; the native thread starts when the surface is ready)", tSuper);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FloatingControls.install(this); /* ManandEmu touch overlay */
        installLearningPanel(); /* ManandEmu Third Screen */
        LauncherActivity.launchLog(this, mBrokenLibraries ? "native libraries didn't load (SDL shows why)" : "native libraries loaded");
        if (!mBrokenLibraries) {
            openSecondScreen();
            watchDisplays();
        }
        Trace.since(this, "GbaDsActivity.onCreate: the second screen opened", tSuper);
        IntentFilter f = new IntentFilter(INSTALL_STATUS);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(installStatus, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(installStatus, f);
    }

    /**
     * "GBA DS" on the internal storage, where people can reach it (cheats,
     * overlays, screenshots, save states), laid out like the ROCKNIX install
     * folder. Needs All files access; without it, the app's own folder.
     * Data from builds that used the app's folder is copied over once.
     * This is the default: a folder the player chose instead (Settings >
     * Folders) is set up by the native side (android_data_setup), and then
     * "GBA DS" isn't made.
     */
    private File dataFolder() {
        File appDir = getExternalFilesDir(null);
        if (appDir == null) appDir = getFilesDir();
        File shared = new File(Environment.getExternalStorageDirectory(), "GBA DS");
        boolean canShare = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
        String now = LauncherActivity.dataFolderSetting(this, "data_dir_now");
        if (canShare && now != null && !new File(now).equals(shared) && !shared.isDirectory()) return shared;
        if (!canShare || !(shared.isDirectory() || shared.mkdirs())) {
            Log.w(TAG, "no All files access: data stays in " + appDir);
            appDir.mkdirs();
            return appDir;
        }
        File oldStates = new File(appDir, "states"), newStates = new File(shared, "states");
        if (oldStates.isDirectory() && !newStates.exists()) {
            Log.i(TAG, "moving " + oldStates + " to " + newStates);
            if (copyTree(oldStates, newStates)) deleteTree(oldStates);
        }
        return shared;
    }

    private static boolean copyTree(File from, File to) {
        if (from.isDirectory()) {
            if (!to.isDirectory() && !to.mkdirs()) return false;
            File[] list = from.listFiles();
            boolean ok = true;
            if (list != null) for (File f : list) ok &= copyTree(f, new File(to, f.getName()));
            return ok;
        }
        try (InputStream is = new FileInputStream(from); OutputStream os = new FileOutputStream(to)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = is.read(buf)) > 0; ) os.write(buf, 0, n);
            return true;
        } catch (IOException e) {
            Log.e(TAG, "copying " + from + ": " + e);
            return false;
        }
    }

    private static void deleteTree(File f) {
        File[] list = f.listFiles();
        if (list != null) for (File c : list) deleteTree(c);
        f.delete();
    }

    @Override
    protected String[] getLibraries() {
        return new String[] { "SDL2", "main" };
    }

    private String currentRom; /* the game started with (null: the game list) */
    private Intent switchTo;   /* a frontend asked for another game: restart with it */

    @Override
    protected String[] getArguments() {
        String rom = getIntent() != null ? getIntent().getStringExtra("rom") : null;
        if (rom != null && !rom.isEmpty()) {
            Log.i(TAG, "rom from intent: " + rom);
            Trace.log(this, "GbaDsActivity: the game to start is " + rom);
            currentRom = rom;
            return new String[] { rom };
        }
        return new String[0];
    }

    /** Already running and started again (app icon, or a frontend with a game). */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String rom = intent.getStringExtra("rom");
        if (rom == null || rom.equals(currentRom)) return; /* just brought to the front */
        Log.i(TAG, "asked for another game (" + rom + "): closing this one first");
        switchTo = new Intent(this, LauncherActivity.class).putExtra("rom", rom).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        /* the game saves its resume point and returns from main; SDL then finishes this activity */
        SDLActivity.nativeSendQuit();
    }

    /* ------------------------------------------------------------ orientation */

    /** Another display beside this activity's (the one openSecondScreen uses). */
    private boolean hasSecondDisplay() {
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        int mine = getWindowManager().getDefaultDisplay().getDisplayId();
        for (Display d : dm.getDisplays()) if (d.getDisplayId() != mine && LauncherActivity.bigEnough(d)) return true;
        return false;
    }

    /**
     * Two displays (RG DS, AYN Thor, Retroid Pocket Duo...): landscape, as
     * before. One display (a phone, or a Surface Duo, whose two screens are
     * one display; issue #48): whichever way the player holds it, both ways
     * round (a controller's cable can be on either side), keeping the
     * player's rotation lock. The native side lays the screens out from the
     * window's shape (ui.c layout_screens).
     */
    private int orientationWanted() {
        boolean two = hasSecondDisplay();
        String mode = rotationMode();
        int o;
        if (two) o = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
        else if (mode.equals("portrait")) o = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
        else if (mode.equals("landscape")) o = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        else o = ActivityInfo.SCREEN_ORIENTATION_FULL_USER;
        Log.i(TAG, two ? "two displays: landscape"
                : "one display: " + (mode.equals("auto") ? "any orientation (the rotation lock is kept)" : mode + " (Settings > Rotation)"));
        return o;
    }

    /**
     * Settings > Rotation (issue #60): "auto" (follow the phone, the default),
     * "portrait" or "landscape", kept in rotation.cfg in the app's own storage
     * (read here before the native side starts; the native side writes it, as
     * with data-folder.cfg). Only used with one display.
     */
    private String rotationMode() {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(new File(getFilesDir(), "rotation.cfg")))) {
            String l = r.readLine();
            if (l != null) {
                l = l.trim();
                if (l.equals("portrait") || l.equals("landscape")) return l;
            }
        } catch (java.io.IOException e) {
            /* none: auto */
        }
        return "auto";
    }

    /** Called by the native side when Settings > Rotation changes (the file is written already). */
    /**
     * Whether the app with that package name is installed (from the game
     * thread: src/android.c android_package_installed). On Android 11+ only
     * packages named in the manifest's <queries> are visible: Settings >
     * System's RAOfflineProxy row (PR #115).
     */
    @SuppressWarnings("deprecation")
    public boolean isPackageInstalled(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return false;
        } catch (RuntimeException e) {
            Log.w(TAG, "package check failed for " + pkg, e);
            return false;
        }
    }

    public void applyRotation(String mode) {
        runOnUiThread(() -> setRequestedOrientation(orientationWanted()));
    }

    /** SDL asks when it makes the window (its hint: LandscapeLeft, ui.c). */
    @Override
    public void setOrientationBis(int w, int h, boolean resizable, String hint) {
        setRequestedOrientation(orientationWanted());
    }

    /* ------------------------------------------------------------ a display comes or goes (issue #90) */

    /* The game reads the displays once, and the native side lays the screens
     * out once (ui.c), so a second display that appears (a USB-C screen
     * plugged in, or woken, after the game started) or goes is taken in by
     * starting the game again with the new layout: it saves the player's
     * place first (nativeRelayout) and loads it on the way back in, whatever
     * Save on quit and Auto-load say. */
    static native void nativeRelayout();

    /** ManandEmu 0.6.3: last raw Primary frame (ARGB) for OCR; w<<16|h or 0. */
    static native int nativeCaptureFrame(int[] out);

    private final Handler displayHandler = new Handler(Looper.getMainLooper());
    private DisplayManager.DisplayListener displayListener;
    private boolean layoutTwo;        /* whether a second display was there when the game started */
    private int layoutSecondId = -1;  /* the display it was given, and its size then */
    private final Point layoutSecondSize = new Point();
    private boolean relaunching;
    private boolean inBackground;

    private final Runnable displayCheck = this::checkDisplays;

    private void watchDisplays() {
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        layoutTwo = hasSecondDisplay();
        Display chosen = chooseSecondDisplay(false);
        if (chosen != null) {
            layoutSecondId = chosen.getDisplayId();
            chosen.getRealSize(layoutSecondSize);
        }
        displayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int id) {
                Log.i(TAG, "display " + id + " added");
                displayChanged();
            }

            @Override
            public void onDisplayRemoved(int id) {
                Log.i(TAG, "display " + id + " removed");
                displayChanged();
            }

            @Override
            public void onDisplayChanged(int id) {
                if (id == layoutSecondId) displayChanged();
            }
        };
        dm.registerDisplayListener(displayListener, displayHandler);
    }

    /** Events come in bursts (a display added, then changed, then its state): look once they settle. */
    private void displayChanged() {
        displayHandler.removeCallbacks(displayCheck);
        displayHandler.postDelayed(displayCheck, 1000);
    }

    private void checkDisplays() {
        if (relaunching || isFinishing() || isDestroyed()) return;
        if (inBackground) return; /* (Android won't start an activity from there: onStart looks again) */
        boolean two = hasSecondDisplay();
        boolean sizeChanged = false;
        if (two && layoutTwo && layoutSecondId >= 0) {
            DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm.getDisplay(layoutSecondId);
            Display chosen = chooseSecondDisplay(false);
            if (d == null || (chosen != null && chosen.getDisplayId() != layoutSecondId)) {
                sizeChanged = true; /* (the one it was using went, or a better one came: issue #124) */
            } else {
                Point size = new Point();
                d.getRealSize(size);
                sizeChanged = !size.equals(layoutSecondSize.x, layoutSecondSize.y);
            }
        }
        if (two == layoutTwo && !sizeChanged) return;
        LauncherActivity.launchLog(this, "displays changed (" + (layoutTwo ? "two" : "one") + " -> " + (two ? "two" : "one")
                + (sizeChanged ? ", the second one's size or identity changed" : "") + "): restarting the game with the new layout");
        relaunching = true;
        nativeRelayout();
        if (currentRom != null) {
            /* read by the native side at the next start (android_relayout_resume) */
            try (FileOutputStream o = new FileOutputStream(new File(getFilesDir(), "relayout.flag"))) {
                o.write('1');
            } catch (IOException e) {
                Log.e(TAG, "relayout.flag: " + e);
            }
        }
        Intent again = new Intent(this, LauncherActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (currentRom != null) again.putExtra("rom", currentRom);
        switchTo = again;
        /* the game saves its resume point and returns from main; SDL then finishes this activity */
        SDLActivity.nativeSendQuit();
    }

    /* Display.getType()'s values (hidden API; read by reflection, issue #124) */
    private static final int DISPLAY_TYPE_INTERNAL = 1, DISPLAY_TYPE_EXTERNAL = 2;

    /** The display's type (1 built-in, 2 external: HDMI / USB-C DisplayPort...), or -1 when Android won't say. */
    private static int displayType(Display d) {
        try {
            Object t = Display.class.getMethod("getType").invoke(d);
            return t instanceof Integer ? (Integer) t : -1;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return -1;
        }
    }

    /**
     * How the display is connected (Android 12+, public): 1 built in, 2 plugged
     * straight in, 3 through something (a dock or hub); 0 unknown or not said.
     */
    private static int displayConnection(Display d) {
        if (Build.VERSION.SDK_INT < 31) return 0;
        try {
            android.hardware.display.DeviceProductInfo info = d.getDeviceProductInfo();
            return info != null ? info.getConnectionToSinkType() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** Plugged in from outside (a USB-C or HDMI screen) rather than built in. */
    private static boolean displayExternal(Display d) {
        int type = displayType(d);
        if (type == DISPLAY_TYPE_EXTERNAL) return true;
        if (type == DISPLAY_TYPE_INTERNAL) return false;
        int c = displayConnection(d);
        return c == 2 || c == 3; /* DeviceProductInfo.CONNECTION_TO_SINK_DIRECT / _TRANSITIVE */
    }

    /**
     * gba-ds.cfg's second_display (issue #124): the display to use for the
     * second screen, by its number (as launch.log lists them) or by a part of
     * its name ("DP Screen"). Empty or "auto": GBA DS chooses.
     */
    private String secondDisplaySetting() {
        File f = new File(LauncherActivity.dataDir(this), "gba-ds.cfg");
        String value = null;
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
            for (String line; (line = r.readLine()) != null; ) {
                String t = line.trim();
                if (t.startsWith("#")) continue;
                int eq = t.indexOf('=');
                if (eq > 0 && t.substring(0, eq).trim().equals("second_display")) value = t.substring(eq + 1).trim();
            }
        } catch (IOException e) {
            return null;
        }
        if (value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) value = value.substring(1, value.length() - 1).trim();
        return value == null || value.isEmpty() || value.equalsIgnoreCase("auto") ? null : value;
    }

    /**
     * The display for the second screen: not this activity's; gba-ds.cfg's
     * second_display if it names one that is there; else, of the others, one
     * plugged in from outside first (the Retroid Dual Screen Add-on on an AYN
     * Odin 2, which also lists a built-in presentation display with no panel
     * behind it: issue #124), then one Android marks for presentations
     * (issue #65), then one that is on, then the first. With log, every
     * display and the choice go to launch.log.
     */
    private Display chooseSecondDisplay(boolean log) {
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        int mine = getWindowManager().getDefaultDisplay().getDisplayId();
        String want = secondDisplaySetting();
        Display best = null, named = null;
        int bestScore = -1;
        for (Display d : dm.getDisplays()) {
            Point size = new Point();
            d.getRealSize(size);
            int flags = d.getFlags();
            int type = displayType(d), conn = displayConnection(d);
            boolean external = displayExternal(d);
            if (log) LauncherActivity.launchLog(this, "display " + d.getDisplayId() + " \"" + d.getName() + "\" " + size.x + "x" + size.y
                    + " rotation " + d.getRotation() + " flags 0x" + Integer.toHexString(flags)
                    + ((flags & Display.FLAG_PRESENTATION) != 0 ? " (presentation)" : "") + " state " + d.getState()
                    + " type " + (type == DISPLAY_TYPE_INTERNAL ? "internal" : type == DISPLAY_TYPE_EXTERNAL ? "external" : type < 0 ? "?" : String.valueOf(type))
                    + " connection " + conn + (external ? " (external)" : "")
                    + (d.getDisplayId() == mine ? " (game activity)" : ""));
            if (d.getDisplayId() == mine) continue;
            if (!LauncherActivity.bigEnough(d)) {
                if (log) LauncherActivity.launchLog(this, "display " + d.getDisplayId() + " is smaller than a GBA screen: not used");
                continue;
            }
            if (want != null && named == null
                    && (want.equals(String.valueOf(d.getDisplayId())) || d.getName().toLowerCase(java.util.Locale.ROOT).contains(want.toLowerCase(java.util.Locale.ROOT))))
                named = d;
            int score = (external ? 4 : 0) + ((flags & Display.FLAG_PRESENTATION) != 0 ? 2 : 0) + (d.getState() == Display.STATE_ON ? 1 : 0);
            if (score > bestScore) {
                bestScore = score;
                best = d;
            }
        }
        if (log && want != null)
            LauncherActivity.launchLog(this, "second_display = " + want + (named != null ? ": display " + named.getDisplayId() : ": no such display, choosing as usual"));
        return named != null ? named : best;
    }

    private void openSecondScreen() {
        Display other = chooseSecondDisplay(true);
        if (other == null) {
            LauncherActivity.launchLog(this, "only one display: no second screen");
            return;
        }
        Point size = new Point();
        other.getRealSize(size);
        SecondScreen.nativeSetDisplay(size.x, size.y);
        /* pixels per inch of each (screen_match = size; some devices report
         * made-up values, which the native side leaves out) */
        DisplayMetrics mineDm = new DisplayMetrics(), otherDm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(mineDm);
        other.getRealMetrics(otherDm);
        Log.i(TAG, "display ppi: " + mineDm.xdpi + " x " + mineDm.ydpi + " (game activity), " + otherDm.xdpi + " x " + otherDm.ydpi + " (second)");
        SecondScreen.nativeSetPpi((mineDm.xdpi + mineDm.ydpi) / 2, (otherDm.xdpi + otherDm.ydpi) / 2);
        Trace.displayFacts(this, other);
        final long tShow = Trace.ms();
        second = new SecondScreen(this, other);
        try {
            second.show();
            Trace.since(this, "second screen: Presentation.show() returned (its surface comes later: see 'second screen surface')", tShow);
            LauncherActivity.launchLog(this, "second screen on display " + other.getDisplayId() + " (" + size.x + "x" + size.y + ")");
        } catch (WindowManager.InvalidDisplayException e) {
            Log.e(TAG, "second screen: " + e);
            SecondScreen.nativeSetDisplay(0, 0);
            second = null;
        }
    }

    /* ------------------------------------------------------------ ROM folder picker */

    private static final int PICK_FOLDER = 4711;

    static native void nativeFolderPicked(String path);

    /* ------------------------------------------------------------ RetroAchievements sign-in */

    /** user/password, or nulls when cancelled. */
    static native void nativeRaCredentials(String user, String password);

    /**
     * Called by the native side (game thread), from the game list's Settings:
     * a dialog for the RetroAchievements account. The password goes to the
     * native side once, which signs in with it and keeps only the token.
     */
    public void raSignInDialog(String user) {
        runOnUiThread(() -> {
            int pad = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 20, getResources().getDisplayMetrics());
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(pad, pad / 2, pad, 0);
            EditText name = new EditText(this);
            name.setHint("Username");
            name.setSingleLine(true);
            name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            name.setImeOptions(EditorInfo.IME_ACTION_NEXT);
            if (user != null) name.setText(user);
            EditText pass = new EditText(this);
            pass.setHint("Password");
            pass.setSingleLine(true);
            pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            pass.setImeOptions(EditorInfo.IME_ACTION_DONE);
            box.addView(name);
            box.addView(pass);
            final boolean[] answered = { false };
            AlertDialog d = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("RetroAchievements")
                    .setMessage("Sign in with your retroachievements.org account. ManandEmu keeps a sign-in token, not your password.")
                    .setView(box)
                    .setPositiveButton("Sign in", (dialog, which) -> {
                        answered[0] = true;
                        nativeRaCredentials(name.getText().toString().trim(), pass.getText().toString());
                    })
                    .setNegativeButton("Cancel", (dialog, which) -> {
                        answered[0] = true;
                        nativeRaCredentials(null, null);
                    })
                    .create();
            d.setOnDismissListener(dialog -> {
                if (!answered[0]) nativeRaCredentials(null, null); /* BACK, or a tap outside */
            });
            d.show();
            (name.getText().length() > 0 ? pass : name).requestFocus();
        });
    }

    /** Called by the native side (game thread): opens Android's folder picker. */
    /** ManandEmu: a DS game from the unified library runs in the melonDS
     * player activity; native waits for nativeNdsFinished. */
    /* 0.6.2: PlayerActivity runs in its own :nds process, so a native
     * melonDS crash cannot take the frontend down with it. It reports
     * back by broadcast; a monitor thread watches the :nds process and
     * releases the native wait (with the crash-log tail) if it dies. */
    public static final String ACTION_NDS_FINISHED = "id.manandemu.app.NDS_FINISHED";
    private BroadcastReceiver ndsReceiver;
    private volatile boolean ndsDone;

    public boolean launchNds(final String path) {
        id.manandemu.app.NdsLog.stage(this, "launchNds: " + path);
        runOnUiThread(() -> {
            try {
                ndsDone = false;
                if (ndsReceiver == null) {
                    ndsReceiver = new BroadcastReceiver() {
                        @Override public void onReceive(Context c, Intent i) {
                            finishNdsWait("broadcast selesai");
                            if (i.getBooleanExtra("quit", false)) {
                                finishAffinity();
                                new Handler(Looper.getMainLooper()).postDelayed(
                                        () -> android.os.Process.killProcess(
                                                android.os.Process.myPid()), 400);
                            }
                        }
                    };
                    IntentFilter f = new IntentFilter(ACTION_NDS_FINISHED);
                    if (Build.VERSION.SDK_INT >= 33)
                        registerReceiver(ndsReceiver, f, Context.RECEIVER_NOT_EXPORTED);
                    else registerReceiver(ndsReceiver, f);
                }
                Intent i = new Intent();
                i.setClassName(getPackageName(), "id.manandemu.app.PlayerActivity");
                i.putExtra("system", "nds");
                i.putExtra("game_path", path);
                startActivity(i);
                id.manandemu.app.NdsLog.stage(this, "launchNds: PlayerActivity started (:nds process)");
                watchNdsProcess();
            } catch (Throwable t) {
                Log.e(TAG, "launchNds failed: " + t);
                id.manandemu.app.NdsLog.stage(this, "launchNds FAILED: " + t);
                android.widget.Toast.makeText(this,
                        "Game NDS gagal dibuka: " + t.getMessage(),
                        android.widget.Toast.LENGTH_LONG).show();
                finishNdsWait("launch gagal");
            }
        });
        return true;
    }

    private synchronized void finishNdsWait(String why) {
        if (ndsDone) return;
        ndsDone = true;
        id.manandemu.app.NdsLog.stage(this, "NDS selesai: " + why);
        try { nativeNdsFinished(); } catch (Throwable ignored) {}
    }

    private void watchNdsProcess() {
        new Thread(() -> {
            // Give the :nds process time to appear, then watch it.
            boolean seen = false;
            for (int i = 0; i < 600 && !ndsDone; i++) {
                boolean alive = false;
                try {
                    android.app.ActivityManager am = (android.app.ActivityManager)
                            getSystemService(Context.ACTIVITY_SERVICE);
                    java.util.List<android.app.ActivityManager.RunningAppProcessInfo> ps =
                            am.getRunningAppProcesses();
                    if (ps != null) for (android.app.ActivityManager.RunningAppProcessInfo pi : ps)
                        if (pi.processName != null && pi.processName.endsWith(":nds")) alive = true;
                } catch (Throwable ignored) {}
                if (alive) seen = true;
                else if (seen) {
                    // :nds died without its finished broadcast: native crash.
                    runOnUiThread(() -> {
                        if (ndsDone) return;
                        String tail = id.manandemu.app.NdsLog.tail(this, 4000);
                        showNdsCrashDialog(tail);
                        finishNdsWait("proses :nds mati (crash)");
                    });
                    return;
                }
                try { Thread.sleep(500); } catch (InterruptedException e) { return; }
            }
            if (!ndsDone && !seen) {
                runOnUiThread(() -> {
                    android.widget.Toast.makeText(this,
                            "Proses NDS tidak muncul; lihat GBA DS/nds_crash.log",
                            android.widget.Toast.LENGTH_LONG).show();
                    finishNdsWait("proses :nds tidak muncul");
                });
            }
        }, "manandemu-nds-watch").start();
    }


    /** 0.6.4: retro crash popup (pixel border, monospace, dark theme)
     * with one-tap Copy Log. */
    private void showNdsCrashDialog(final String tail) {
        float d = getResources().getDisplayMetrics().density;
        java.util.function.IntFunction<Integer> dp = v -> (int) (v * d);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp.apply(14), dp.apply(12), dp.apply(14), dp.apply(12));
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xFF121526);
        bg.setStroke(dp.apply(3), 0xFF4A5282);
        bg.setCornerRadius(0); // firm pixel corners
        box.setBackground(bg);
        android.widget.TextView title = new android.widget.TextView(this);
        title.setText("■ GAME NDS BERHENTI");
        title.setTypeface(android.graphics.Typeface.MONOSPACE,
                android.graphics.Typeface.BOLD);
        title.setTextColor(0xFFFFE28A);
        title.setTextSize(15);
        box.addView(title);
        android.widget.TextView sub = new android.widget.TextView(this);
        sub.setText("Crash terisolasi — ManandEmu tetap jalan.\n"
                + "Tahap terakhir di GBA DS/nds_crash.log:");
        sub.setTypeface(android.graphics.Typeface.MONOSPACE);
        sub.setTextColor(0xFFB8B8CC);
        sub.setTextSize(11);
        sub.setPadding(0, dp.apply(6), 0, dp.apply(8));
        box.addView(sub);
        android.widget.TextView log = new android.widget.TextView(this);
        log.setText(tail);
        log.setTypeface(android.graphics.Typeface.MONOSPACE);
        log.setTextColor(0xFFE8E8F4);
        log.setTextSize(10);
        log.setBackgroundColor(0xFF0D101D);
        log.setPadding(dp.apply(8), dp.apply(8), dp.apply(8), dp.apply(8));
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(log);
        box.addView(scroll, new LinearLayout.LayoutParams(-1, dp.apply(220)));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp.apply(10), 0, 0);
        android.widget.Button copy = new android.widget.Button(this);
        copy.setText("[ COPY LOG ]");
        android.widget.Button back = new android.widget.Button(this);
        back.setText("[ KEMBALI KE LIBRARY ]");
        for (android.widget.Button b : new android.widget.Button[]{copy, back}) {
            b.setTypeface(android.graphics.Typeface.MONOSPACE,
                    android.graphics.Typeface.BOLD);
            b.setTextColor(0xFFE8E8F4);
            b.setTextSize(12);
            android.graphics.drawable.GradientDrawable bd =
                    new android.graphics.drawable.GradientDrawable();
            bd.setColor(0xFF1E2238);
            bd.setStroke(dp.apply(2), 0xFF6C5CE7);
            bd.setCornerRadius(0);
            b.setBackground(bd);
        }
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, -2, 1.4f);
        blp.leftMargin = dp.apply(8);
        row.addView(back, blp);
        box.addView(row);
        AlertDialog dlg = new AlertDialog.Builder(this).setView(box).create();
        copy.setOnClickListener(v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(
                    android.content.ClipData.newPlainText("ManandEmu nds_crash.log", tail));
            android.widget.Toast.makeText(this, "Log tersalin ke clipboard",
                    android.widget.Toast.LENGTH_SHORT).show();
        });
        back.setOnClickListener(v -> dlg.dismiss());
        dlg.show();
        if (dlg.getWindow() != null)
            dlg.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(0xFF0D101D));
    }

    public static native void nativeNdsFinished();

    /** ManandEmu touch buttons: in-game only (never over the frontend). */
    public void setTouchOverlay(final boolean inGame, final String mode) {
        runOnUiThread(() -> FloatingControls.setVisible(this, inGame, mode));
    }

    /* ---- ManandEmu 0.6.0 Learning Screen (Third Screen) ---- */
    private id.manandemu.app.LearningPanel learningPanel;

    private void installLearningPanel() {
        if (learningPanel != null) return;
        learningPanel = new id.manandemu.app.LearningPanel(this, cb -> {
            // 0.6.3: raw core framebuffer (240x160 / 160x144), never
            // PixelCopy of the GL window (that returned black frames).
            int[] px = new int[240 * 160];
            int dim = 0;
            try { dim = nativeCaptureFrame(px); } catch (Throwable t) { dim = 0; }
            if (dim == 0) { cb.onBitmap(null); return; }
            int w = dim >> 16, h = dim & 0xFFFF;
            cb.onBitmap(android.graphics.Bitmap.createBitmap(px, w, h,
                    android.graphics.Bitmap.Config.ARGB_8888));
        });
        addContentView(learningPanel, new android.widget.FrameLayout.LayoutParams(-1, -1));
    }

    /** Called by native (game thread) when the 3-screen state changes. */
    public void setLearningPanel(final boolean show, final String mode) {
        runOnUiThread(() -> {
            installLearningPanel();
            if (show) learningPanel.showPanel(mode);
            else {
                learnComboUsed = true; /* panel closed under a held combo: no release pulse */
                learningPanel.hidePanel();
            }
        });
    }

    /** Settings > Screens > Learning Screen > API key row (native). */
    public void showLearnSetup() {
        runOnUiThread(() -> {
            installLearningPanel();
            learningPanel.showSetup();
        });
    }

    public void pickRomFolder() {
        runOnUiThread(() -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            try {
                startActivityForResult(i, PICK_FOLDER);
            } catch (ActivityNotFoundException e) {
                Log.e(TAG, "no folder picker: " + e);
                nativeFolderPicked("");
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != PICK_FOLDER) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        String path = "";
        if (resultCode == RESULT_OK && data != null && data.getData() != null) {
            path = treeUriToPath(data.getData());
            Log.i(TAG, "folder picked: " + data.getData() + " -> " + path);
        }
        nativeFolderPicked(path);
    }

    /** A picked folder (tree URI) as a plain path (readable with All files access). */
    private static String treeUriToPath(Uri uri) {
        try {
            String path = LauncherActivity.documentIdToPath(DocumentsContract.getTreeDocumentId(uri));
            return path != null ? path : "";
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /* ------------------------------------------------------------ updates */

    private static final String INSTALL_STATUS = "io.github.kyannon.gbads.INSTALL_STATUS";

    /** 1 asking to confirm, 2 installed, -1 failed, -2 cancelled, -3 another key, -4 no room, -5 older build (android.h). */
    static native void nativeInstallResult(int state, String message);

    /**
     * Called by the native side (the update's worker thread): hands a
     * downloaded APK to Android's package installer, which then asks the
     * player to confirm (installStatus). Returns "" once it's handed over,
     * else why it couldn't be.
     */
    public String installApk(String path) {
        PackageInstaller pi = getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(getPackageName());
        int id = -1;
        try {
            id = pi.createSession(params);
            File apk = new File(path);
            try (PackageInstaller.Session s = pi.openSession(id)) {
                try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("gba-ds.apk", 0, apk.length())) {
                    byte[] buf = new byte[1 << 16];
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                    s.fsync(out);
                }
                Intent i = new Intent(INSTALL_STATUS).setPackage(getPackageName());
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                s.commit(PendingIntent.getBroadcast(this, id, i, flags).getIntentSender());
            }
            Log.i(TAG, "update: " + path + " handed to the package installer (session " + id + ")");
            return "";
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "update: installer: " + e);
            if (id >= 0) {
                try {
                    pi.abandonSession(id);
                } catch (RuntimeException ignored) {
                }
            }
            String m = e.getMessage();
            return m != null && !m.isEmpty() ? m : e.getClass().getSimpleName();
        }
    }

    private final BroadcastReceiver installStatus = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int st = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            Log.i(TAG, "update: install status " + st + (msg != null ? " (" + msg + ")" : ""));
            if (st != PackageInstaller.STATUS_SUCCESS && msg != null && msg.contains("DOWNGRADE")) {
                /* the copy installed is a later build (a test APK built after the release) */
                nativeInstallResult(-5, msg);
                return;
            }
            switch (st) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION: {
                @SuppressWarnings("deprecation")
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm == null) {
                    nativeInstallResult(-1, "Android's installer didn't ask to confirm");
                    return;
                }
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    startActivity(confirm);
                    nativeInstallResult(1, null);
                } catch (ActivityNotFoundException | SecurityException e) {
                    nativeInstallResult(-1, "Android's installer couldn't open (" + e.getMessage() + ")");
                }
                return;
            }
            case PackageInstaller.STATUS_SUCCESS:
                nativeInstallResult(2, null);
                return;
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                nativeInstallResult(-2, msg);
                return;
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                nativeInstallResult(-3, msg);
                return;
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                nativeInstallResult(-4, msg);
                return;
            default:
                nativeInstallResult(-1, msg);
            }
        }
    };

    /* ------------------------------------------------------------ in the background (issue #28) */

    /* Android leaves a Presentation up while its activity is in the
     * background: the second display stayed GBA DS's (and awake) until the
     * app closed. So it's hidden while the app can't be seen and shown
     * again when it can. Hiding takes its surface away (the native side lets
     * go of it: nativeSetSurface(null)) and showing brings a new one, which
     * the native side draws on again (ui.c retries a redraw until the window
     * is there). Dialog.hide() keeps the window, so show() can't fail on a
     * display that's still there. */
    private boolean secondHidden;

    @Override
    protected void onStart() {
        super.onStart();
        Trace.log(this, "GbaDsActivity.onStart");
        inBackground = false;
        if (displayListener != null) displayChanged();
        if (second != null && secondHidden) {
            secondHidden = false;
            try {
                second.show();
                Log.i(TAG, "second screen shown again (the app is in the foreground)");
            } catch (RuntimeException e) { /* (its display gone meanwhile: Android cancels it) */
                Log.e(TAG, "second screen: " + e);
            }
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        Trace.log(this, "GbaDsActivity.onStop (finishing " + isFinishing() + ")");
        inBackground = true;
        if (second != null && !secondHidden && !isFinishing()) {
            second.hide();
            secondHidden = true;
            Log.i(TAG, "second screen hidden (the app is in the background)");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Trace.log(this, "GbaDsActivity.onResume");
    }

    @Override
    protected void onPause() {
        super.onPause();
        Trace.log(this, "GbaDsActivity.onPause (finishing " + isFinishing() + ")");
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        Trace.log(this, "GbaDsActivity window focus " + (hasFocus ? "gained" : "lost"));
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        Trace.trim(this, level);
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        Trace.log(this, "onLowMemory: the system is critically short of memory");
    }

    /** Who finishes the activity (SDL when the native main returns, a frontend switch, the system...). */
    @Override
    public void finish() {
        Trace.log(this, "GbaDsActivity.finish() called from " + Trace.caller());
        super.finish();
    }

    @Override
    protected void onDestroy() {
        final long tDestroy = Trace.ms();
        Trace.log(this, "GbaDsActivity.onDestroy begins (finishing " + isFinishing() + ")");
        try {
            unregisterReceiver(installStatus);
        } catch (IllegalArgumentException ignored) {
        }
        displayHandler.removeCallbacks(displayCheck);
        if (displayListener != null) {
            ((DisplayManager) getSystemService(Context.DISPLAY_SERVICE)).unregisterDisplayListener(displayListener);
            displayListener = null;
        }
        if (second != null) {
            second.dismiss();
            second = null;
            Trace.since(this, "GbaDsActivity.onDestroy: second screen dismissed", tDestroy);
        }
        boolean finishing = isFinishing();
        if (running == this) running = null;
        long tSuper = Trace.ms();
        super.onDestroy();
        Trace.since(this, "SDLActivity.onDestroy (tells the native side to quit and waits for its thread)", tSuper);
        /* the native side keeps its state in statics: start fresh next time
         * (with the game a frontend asked for, if that's why we closed) */
        if (finishing) {
            if (switchTo != null) startActivity(switchTo);
            Trace.log(this, "GbaDsActivity.onDestroy: calling System.exit(0) (the process ends; its exit time shows in 'previous exits' at the next start)");
            System.exit(0);
        }
    }
}
