package dev.mousedroid.launcher;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * The launcher's log: logcat (tag MouseLauncher), <ext files>/launcher.log, and the
 * status line on the launcher screen when one is listening.
 */
public final class LauncherLog
{
    public interface Listener { void onLine(String line); }

    private static final String TAG = "MouseLauncher";
    private static final long MAX_BYTES = 512 * 1024;
    private static File file;
    private static Listener listener;
    private static final Handler main = new Handler(Looper.getMainLooper());

    private LauncherLog() {}

    public static synchronized void init(Context context)
    {
        if (file != null) return;
        File dir = context.getExternalFilesDir(null);
        if (dir == null) return;
        file = new File(dir, "launcher.log");
        if (file.length() > MAX_BYTES) file.renameTo(new File(dir, "launcher.old.log"));
    }

    public static void setListener(Listener l) { listener = l; }

    public static void log(String msg) { log(msg, null); }

    public static synchronized void log(String msg, Throwable t)
    {
        if (t == null) Log.i(TAG, msg); else Log.w(TAG, msg, t);
        String line = msg + (t == null ? "" : ": " + describe(t));
        if (file != null)
        {
            try (FileWriter w = new FileWriter(file, true))
            {
                w.write(new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date()) + " " + line + "\n");
            }
            catch (Exception ignored) {}
        }
        final Listener l = listener;
        if (l != null) main.post(() -> l.onLine(line));
    }

    /** The innermost message, which is the one a person can act on. */
    public static String describe(Throwable t)
    {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        String m = c.getMessage();
        return m == null || m.isEmpty() ? c.getClass().getSimpleName() : m;
    }
}
