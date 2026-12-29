package id.manandemu.app;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/** The GBA quick menu's look (src/game.c draw_menu, src/ui.c ui_key) for the
 *  NDS player: dimmed game, icon tabs between L1 and R1, raised dark keys,
 *  the selected one purple with a ring. D-pad moves, A picks, B closes. */
final class QuickMenu extends Dialog {
    private static final int TABS = 6;
    private static final int PLAIN = 0, SEL = 1, LIT = 2;

    private final IntConsumer openPage;
    private final LinearLayout list;
    private final ScrollView scroll;
    private final View[] tabs = new View[TABS];
    private final List<TextView> rows = new ArrayList<>();
    private IntConsumer onPick;
    private int page = -1, sel, hatX, hatY;
    private boolean repaged;

    QuickMenu(Activity a, IntConsumer openPage) {
        super(a, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen);
        this.openPage = openPage;

        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setBackgroundColor(0xAA000000);
        root.setPadding(0, dp(10), 0, dp(10));
        root.setOnClickListener(v -> dismiss());

        LinearLayout column = new LinearLayout(a);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setClickable(true);
        int width = Math.min(dp(520), a.getResources().getDisplayMetrics().widthPixels - dp(24));
        root.addView(column, new LinearLayout.LayoutParams(width, -1));

        LinearLayout bar = new LinearLayout(a);
        bar.addView(prompt(a, "L1", -1), new LinearLayout.LayoutParams(dp(36), dp(40)));
        for (int i = 0; i < TABS; i++) {
            final int t = i;
            tabs[i] = new Tab(a, i);
            tabs[i].setOnClickListener(v -> openPage.accept(t));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1);
            lp.leftMargin = dp(6);
            bar.addView(tabs[i], lp);
        }
        LinearLayout.LayoutParams r1 = new LinearLayout.LayoutParams(dp(36), dp(40));
        r1.leftMargin = dp(6);
        bar.addView(prompt(a, "R1", 1), r1);
        column.addView(bar);

        list = new LinearLayout(a);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(4), dp(4), dp(4), dp(4));
        scroll = new ScrollView(a);
        scroll.addView(list);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, 0, 1);
        sp.topMargin = dp(10);
        column.addView(scroll, sp);
        setContentView(root);

        setOnKeyListener((d, code, e) -> key(code, e));
    }

    /** Shows a page's buttons; the same page again keeps the selection. */
    void page(int p, String[] items, IntConsumer pick) {
        if (p != page) sel = 0;
        page = p;
        onPick = pick;
        repaged = true;
        for (View t : tabs) t.invalidate();
        list.removeAllViews();
        rows.clear();
        for (int i = 0; i < items.length; i++) {
            final int n = i;
            TextView b = new TextView(getContext());
            b.setText(items[i]);
            b.setTextColor(0xFFECECF4);
            b.setTextSize(14);
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setGravity(Gravity.CENTER);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setFocusable(false);
            b.setOnClickListener(v -> { sel = n; pick(n); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(40));
            lp.bottomMargin = dp(8);
            list.addView(b, lp);
            rows.add(b);
        }
        highlight();
    }

    private void pick(int n) {
        repaged = false;
        IntConsumer f = onPick;
        if (f != null) f.accept(n);
        if (!repaged) dismiss(); /* an action, not a setting */
    }

    private void highlight() {
        if (rows.isEmpty()) return;
        sel = Math.floorMod(sel, rows.size());
        for (int i = 0; i < rows.size(); i++) {
            TextView b = rows.get(i);
            b.setBackground(new Key(i == sel ? SEL : PLAIN));
            b.setPadding(dp(12), 0, dp(12), dp(3));
        }
        final View v = rows.get(sel);
        scroll.post(() -> scroll.requestChildRectangleOnScreen(v,
                new android.graphics.Rect(0, 0, v.getWidth(), v.getHeight()), true));
    }

    private void move(int d) { sel += d; highlight(); }

    private void turn(int d) { openPage.accept(Math.floorMod(page + d, TABS)); }

    private boolean key(int code, KeyEvent e) {
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        boolean first = down && e.getRepeatCount() == 0;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: if (down) move(-1); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: if (down) move(1); return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_BUTTON_L1: if (first) turn(-1); return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_BUTTON_R1: if (first) turn(1); return true;
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                /* on release, so the game never sees half a press */
                if (e.getAction() == KeyEvent.ACTION_UP) pick(sel);
                return true;
            case KeyEvent.KEYCODE_BUTTON_B:
            case KeyEvent.KEYCODE_BACK:
                if (e.getAction() == KeyEvent.ACTION_UP) dismiss();
                return true;
            default: return false;
        }
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK)
            return super.dispatchGenericMotionEvent(e);
        int x = Math.round(e.getAxisValue(MotionEvent.AXIS_HAT_X));
        int y = Math.round(e.getAxisValue(MotionEvent.AXIS_HAT_Y));
        if (x == 0) x = Math.round(e.getAxisValue(MotionEvent.AXIS_X) * 0.6f);
        if (y == 0) y = Math.round(e.getAxisValue(MotionEvent.AXIS_Y) * 0.6f);
        if (y != hatY && y != 0) move(y);
        if (x != hatX && x != 0) turn(x);
        hatX = x;
        hatY = y;
        return true;
    }

    @Override
    public void show() {
        Window w = getWindow();
        /* keep the game's immersive full screen */
        w.setFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        super.show();
        w.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
    }

    private TextView prompt(Activity a, String label, int dir) {
        TextView t = new TextView(a);
        t.setText(label);
        t.setTextColor(0xFF9698A8);
        t.setTextSize(12);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setOnClickListener(v -> turn(dir));
        return t;
    }

    private int dp(float v) {
        return Math.round(v * getContext().getResources().getDisplayMetrics().density);
    }

    /** ui_key: edge under the key, border, rim, body, ring when selected. */
    private final class Key extends Drawable {
        private final int state;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Key(int state) { this.state = state; }

        private void fill(Canvas c, float l, float t, float r, float b, float rad, int color) {
            p.setColor(color);
            c.drawRoundRect(l, t, r, b, rad, rad, p);
        }

        @Override public void draw(Canvas c) {
            float e = dp(2), lift = dp(3), rad = dp(8);
            float l = getBounds().left + e, t = getBounds().top + e;
            float r = getBounds().right - e, b = getBounds().bottom - e - lift;
            int border = 0xFF0C0C10, rim = 0xFF5E5F6B, body = 0xFF2F3038, edge = 0xFF050508;
            if (state == SEL) {
                border = rim = 0xFF140028; body = 0xFF663799; edge = 0xFF2C1650;
                fill(c, l - e, t - e, r + e, b + e + lift, rad + e, 0xFFA98BE0);
            } else if (state == LIT) {
                border = rim = 0xFF3C286E; body = 0xFFA891E3; edge = 0xFF4B3A82;
            }
            fill(c, l, t + lift, r, b + lift, rad, edge);
            fill(c, l, t, r, b, rad, border);
            fill(c, l + 1, t + 1, r - 1, b - 1, rad - 1, rim);
            fill(c, l + 3, t + 3, r - 3, b - 3, rad - 3, body);
        }
        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(android.graphics.ColorFilter f) { }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    /** draw_tab_icon's shapes, on its 24 x 24 grid. */
    private final class Tab extends View {
        private final int kind;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Canvas c;
        private float s, ox, oy;

        Tab(Activity a, int kind) {
            super(a);
            this.kind = kind;
            setLayerType(LAYER_TYPE_SOFTWARE, null);
        }

        private void f(float x, float y, float w, float h, float rad, int color) {
            p.setColor(color);
            c.drawRoundRect(new RectF(ox + x * s, oy + y * s, ox + (x + w) * s, oy + (y + h) * s),
                    rad * s, rad * s, p);
        }

        private void tri(float x, float y, float w, float h, int color) {
            Path path = new Path();
            path.moveTo(ox + x * s, oy + y * s);
            path.lineTo(ox + (x + w) * s, oy + (y + h / 2) * s);
            path.lineTo(ox + x * s, oy + (y + h) * s);
            path.close();
            p.setColor(color);
            c.drawPath(path, p);
        }

        @Override protected void onDraw(Canvas canvas) {
            boolean on = kind == page;
            Key key = new Key(on ? LIT : PLAIN);
            key.setBounds(0, 0, getWidth(), getHeight());
            key.draw(canvas);
            c = canvas;
            float size = Math.min(getHeight() * 0.68f, getWidth() * 0.8f);
            s = size / 24f;
            ox = (getWidth() - size) / 2;
            oy = (getHeight() - size) / 2 - dp(1.5f);
            int fg = on ? 0xFF141024 : 0xFF9698A8, bg = on ? 0xFFA891E3 : 0xFF353640;
            switch (kind) {
                case 0: /* game: a handheld */
                    f(5, 2, 14, 20, 3, fg); f(7, 4, 10, 8, 1, bg);
                    f(7.5f, 16.8f, 4, 1.4f, .5f, bg); f(8.8f, 15.5f, 1.4f, 4, .5f, bg);
                    f(14, 15.2f, 2.4f, 2.4f, 1.2f, bg); f(16.4f, 17.4f, 2.4f, 2.4f, 1.2f, bg);
                    break;
                case 1: /* display: a monitor */
                    f(2, 3.5f, 20, 14, 2, fg); f(4, 5.5f, 16, 10, 1, bg);
                    f(10, 17.5f, 4, 3, 0, fg); f(7, 20, 10, 2, 1, fg);
                    break;
                case 2: /* screens */
                    f(4, 1.5f, 16, 9.5f, 1.5f, fg); f(6, 3.5f, 12, 5.5f, .5f, bg);
                    f(4, 13, 16, 9.5f, 1.5f, fg); f(6, 15, 12, 5.5f, .5f, bg);
                    break;
                case 3: /* controls: a gamepad */
                    f(1, 6.5f, 22, 12, 6, fg);
                    f(4.5f, 11.6f, 6, 1.8f, .5f, bg); f(6.6f, 9.5f, 1.8f, 6, .5f, bg);
                    f(14.2f, 9.2f, 3.2f, 3.2f, 1.6f, bg); f(17.4f, 12.2f, 3.2f, 3.2f, 1.6f, bg);
                    break;
                case 4: /* speed: fast forward */
                    tri(2.5f, 5, 9.5f, 14, fg); tri(12, 5, 9.5f, 14, fg);
                    break;
                default: /* core: a chip */
                    f(6, 6, 12, 12, 1.5f, fg); f(9.5f, 9.5f, 5, 5, 1, bg);
                    for (int i = 0; i < 3; i++) {
                        f(7.5f + i * 3.5f, 2.5f, 1.6f, 3.5f, .5f, fg);
                        f(7.5f + i * 3.5f, 18, 1.6f, 3.5f, .5f, fg);
                        f(2.5f, 7.5f + i * 3.5f, 3.5f, 1.6f, .5f, fg);
                        f(18, 7.5f + i * 3.5f, 3.5f, 1.6f, .5f, fg);
                    }
            }
        }
    }
}
