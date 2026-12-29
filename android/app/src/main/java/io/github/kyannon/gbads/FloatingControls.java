package io.github.kyannon.gbads;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.input.InputManager;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import org.libsdl.app.SDLActivity;

import java.lang.ref.WeakReference;

/**
 * ManandEmu floating touch controls over the GBA DS SDL surface:
 * D-pad bottom-left, ABXY diamond bottom-right, L/R top corners,
 * SELECT/START bottom-center. Translucent, multi-touch.
 * Buttons send Android keycodes through SDL's native key path, the same
 * path a physical gamepad takes.
 *
 * Layout (0.6.6): one uniform square size for D-pad/ABXY on a strict
 * grid (spacing == size, so cells touch but never overlap), L/R pills
 * top corners, SEL/START pills in a centered row (symmetric by
 * construction). Visibility re-evaluates on gamepad connect/disconnect.
 */
final class FloatingControls {
    private FloatingControls() {}

    private static android.view.View overlayView;
    private static WeakReference<Activity> lastActivity;
    private static boolean lastInGame;
    private static String lastMode = "auto";
    private static InputManager inputManager;
    private static InputManager.InputDeviceListener deviceListener;

    static boolean hasGamepad() {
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

    /** In-game only: hidden in the frontend, hidden in "off" mode, and in
     * "auto" hidden while a physical gamepad is connected. */
    static void setVisible(Activity activity, boolean inGame, String mode) {
        lastActivity = new WeakReference<>(activity);
        lastInGame = inGame;
        lastMode = mode == null ? "auto" : mode;
        if (overlayView == null) return;
        boolean show = inGame && !"off".equals(lastMode);
        if (show && !"on".equals(lastMode) && hasGamepad()) show = false; /* auto */
        overlayView.setVisibility(show ? android.view.View.VISIBLE : android.view.View.GONE);
    }

    private static void reevaluate() {
        Activity a = lastActivity == null ? null : lastActivity.get();
        if (a != null) a.runOnUiThread(() -> setVisible(a, lastInGame, lastMode));
    }

    static void install(Activity activity) {
        FrameLayout overlay = new FrameLayout(activity);
        overlay.setAlpha(0.85f);
        overlay.setVisibility(android.view.View.GONE); /* frontend first: no buttons */
        overlayView = overlay;
        lastActivity = new WeakReference<>(activity);

        final int S = 56;      /* D-pad / ABXY cell, dp; grid spacing == S */
        final int M = 12;      /* edge margin, dp */
        // D-pad cross (bottom-left): cells on the S grid
        add(activity, overlay, "▲", KeyEvent.KEYCODE_DPAD_UP,    Gravity.BOTTOM | Gravity.START, M + S,     M + 2 * S, S, S);
        add(activity, overlay, "▼", KeyEvent.KEYCODE_DPAD_DOWN,  Gravity.BOTTOM | Gravity.START, M + S,     M,         S, S);
        add(activity, overlay, "◀", KeyEvent.KEYCODE_DPAD_LEFT,  Gravity.BOTTOM | Gravity.START, M,         M + S,     S, S);
        add(activity, overlay, "▶", KeyEvent.KEYCODE_DPAD_RIGHT, Gravity.BOTTOM | Gravity.START, M + 2 * S, M + S,     S, S);
        // ABXY diamond (bottom-right), same grid mirrored
        add(activity, overlay, "X", KeyEvent.KEYCODE_BUTTON_X, Gravity.BOTTOM | Gravity.END, M + S,     M + 2 * S, S, S);
        add(activity, overlay, "B", KeyEvent.KEYCODE_BUTTON_B, Gravity.BOTTOM | Gravity.END, M + S,     M,         S, S);
        add(activity, overlay, "Y", KeyEvent.KEYCODE_BUTTON_Y, Gravity.BOTTOM | Gravity.END, M + 2 * S, M + S,     S, S);
        add(activity, overlay, "A", KeyEvent.KEYCODE_BUTTON_A, Gravity.BOTTOM | Gravity.END, M,         M + S,     S, S);
        // Shoulders (top corners), pills
        add(activity, overlay, "L", KeyEvent.KEYCODE_BUTTON_L1, Gravity.TOP | Gravity.START, M, M, 72, 44);
        add(activity, overlay, "R", KeyEvent.KEYCODE_BUTTON_R1, Gravity.TOP | Gravity.END,   M, M, 72, 44);
        // Select / Start: centered row, symmetric pills, no overlap
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        float density = activity.getResources().getDisplayMetrics().density;
        row.addView(makeButton(activity, "SEL", KeyEvent.KEYCODE_BUTTON_SELECT),
                new LinearLayout.LayoutParams((int) (72 * density), (int) (40 * density)));
        row.addView(new android.view.View(activity),
                new LinearLayout.LayoutParams((int) (16 * density), 1));
        row.addView(makeButton(activity, "START", KeyEvent.KEYCODE_BUTTON_START),
                new LinearLayout.LayoutParams((int) (72 * density), (int) (40 * density)));
        FrameLayout.LayoutParams rowLp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        rowLp.bottomMargin = (int) (14 * density);
        overlay.addView(row, rowLp);

        activity.addContentView(overlay, new FrameLayout.LayoutParams(-1, -1));

        // Auto-hide follows gamepad connect/disconnect live.
        try {
            InputManager im = (InputManager) activity.getSystemService(Context.INPUT_SERVICE);
            if (im != null) {
                if (inputManager != null && deviceListener != null) {
                    inputManager.unregisterInputDeviceListener(deviceListener);
                }
                inputManager = im;
                deviceListener = new InputManager.InputDeviceListener() {
                    @Override public void onInputDeviceAdded(int deviceId) { reevaluate(); }
                    @Override public void onInputDeviceRemoved(int deviceId) { reevaluate(); }
                    @Override public void onInputDeviceChanged(int deviceId) { reevaluate(); }
                };
                im.registerInputDeviceListener(deviceListener, null);
            }
        } catch (Exception ignored) {}
    }

    private static Button makeButton(Activity a, String label, int keyCode) {
        float density = a.getResources().getDisplayMetrics().density;
        Button b = new Button(a);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x66333344);
        bg.setCornerRadius(14 * density);
        bg.setStroke((int) density, 0x88FFFFFF);
        b.setBackground(bg);
        b.setPadding(0, 0, 0, 0);
        b.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_POINTER_DOWN:
                    SDLActivity.onNativeKeyDown(keyCode);
                    v.setAlpha(0.6f);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_POINTER_UP:
                case MotionEvent.ACTION_CANCEL:
                    SDLActivity.onNativeKeyUp(keyCode);
                    v.setAlpha(1f);
                    return true;
                default:
                    return true;
            }
        });
        return b;
    }

    private static void add(Activity a, FrameLayout parent, String label, int keyCode,
                            int gravity, int marginX, int marginY, int widthDp, int heightDp) {
        float density = a.getResources().getDisplayMetrics().density;
        Button b = makeButton(a, label, keyCode);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                (int) (widthDp * density), (int) (heightDp * density), gravity);
        if ((gravity & Gravity.START) != 0) lp.leftMargin = (int) (marginX * density);
        else if ((gravity & Gravity.END) != 0) lp.rightMargin = (int) (marginX * density);
        if ((gravity & Gravity.TOP) != 0) lp.topMargin = (int) (marginY * density);
        else lp.bottomMargin = (int) (marginY * density);
        parent.addView(b, lp);
    }
}
