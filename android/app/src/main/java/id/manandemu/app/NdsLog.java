package id.manandemu.app;

import android.content.Context;
import android.os.Environment;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Stage log for NDS launch: GBA DS/nds_crash.log (next to prefs.cfg's
 * folder). Written at every launch stage so a force close leaves the last
 * stage reached, readable without logcat. Never contains API keys. */
public final class NdsLog {
    private NdsLog() {}

    public static File logFile(Context c) {
        File ext = Environment.getExternalStorageDirectory();
        File dir = new File(ext, "GBA DS");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            File f = c.getExternalFilesDir(null);
            dir = f != null ? f : c.getFilesDir();
        }
        return new File(dir, "nds_crash.log");
    }

    public static synchronized void stage(Context c, String msg) {
        try {
            File f = logFile(c);
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            // Keep the log small: restart it when it grows past ~256 KB.
            boolean append = f.length() < 256 * 1024;
            try (FileWriter w = new FileWriter(f, append)) {
                w.write(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())
                        + " [pid " + android.os.Process.myPid() + "] " + msg + "\n");
            }
        } catch (Exception ignored) {}
        android.util.Log.i("ManandEmuNDS", msg);
    }

    public static void installCrashHandler(final Context c, final String where) {
        final Thread.UncaughtExceptionHandler prev =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            StringWriter sw = new StringWriter();
            e.printStackTrace(new PrintWriter(sw));
            stage(c, "UNCAUGHT in " + where + " thread=" + t.getName() + "\n" + sw);
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    public static String tail(Context c, int maxChars) {
        try {
            File f = logFile(c);
            if (!f.isFile()) return "(nds_crash.log kosong)";
            byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
            String s = new String(b, java.nio.charset.StandardCharsets.UTF_8);
            return s.length() > maxChars ? s.substring(s.length() - maxChars) : s;
        } catch (Exception e) {
            return "(gagal membaca nds_crash.log: " + e.getMessage() + ")";
        }
    }
}
