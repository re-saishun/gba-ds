package id.manandemu.app;

import android.view.Surface;

/** JNI bridge to the minimal libretro host in manandemu_host.c. */
public final class NativeHost {
    static {
        System.loadLibrary("manandemu_host");
    }

    private NativeHost() {}

    // RetroPad button ids (libretro joypad).
    public static final int BTN_B = 0;
    public static final int BTN_Y = 1;
    public static final int BTN_SELECT = 2;
    public static final int BTN_START = 3;
    public static final int BTN_UP = 4;
    public static final int BTN_DOWN = 5;
    public static final int BTN_LEFT = 6;
    public static final int BTN_RIGHT = 7;
    public static final int BTN_A = 8;
    public static final int BTN_X = 9;
    public static final int BTN_L = 10;
    public static final int BTN_R = 11;

    /** dlopen the core and return "name version | ext: ... | need_fullpath: ...". */
    public static native String nativeCoreInfo(String corePath);

    /** Load core + game. Returns "OK ..." or "ERROR ...". */
    public static native String nativeStart(String corePath, String gamePath,
                                            String systemDir, String saveDir,
                                            Surface surface);

    /** Core option override applied at the next nativeStart. */
    public static native void nativeSetCoreOption(String key, String value);
    public static native void nativeRunFrame();
    /** Swap/detach the render surface under the running core (null = detach). */
    public static native void nativeSetSurface(Surface surface);
    public static native void nativeStop();
    public static native void nativeSetInput(int mask);
    /** layout: 0 side (2nd left), 1 stacked, 2 top only, 3 bottom only,
     *  4 side swapped, 5 stacked swapped. */
    public static native void nativeSetViewport(int w, int h, int layout);
    /** ManandEmu visual hacks: scale 1-4, shader 0 none 1 bilinear
     *  2 sharp_bilinear 3 lcd_grid 4 crt 5 color_boost. */
    public static native void nativeSetVisual(int scaleHack, int shaderHack);
    /** Copy last Primary screen ARGB into out; returns w<<16|h or 0. */
    public static native int nativeCaptureTop(int[] out);
    public static native void nativeSetPointer(float x, float y, boolean pressed);
    public static native int nativeReadAudio(short[] out);
    public static native boolean nativeSaveRam(String path);
    public static native boolean nativeLoadRam(String path);
    public static native String nativeStats();
    /** Install native signal handler writing to this log path. */
    public static native void nativeSetCrashLog(String path);
}
