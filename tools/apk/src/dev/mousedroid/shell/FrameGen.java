package dev.mousedroid.shell;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

import java.io.File;
import java.io.RandomAccessFile;

/**
 * Lossless Scaling frame generation: shows 2-4 frames for every frame the game renders.
 *
 * The work is native (tools/framegen: libmousefg.so gets between Unity and Vulkan,
 * libbloodframe.so is the engine, the one D:\Games\Bloodborne-Android uses). The engine runs
 * Lossless Scaling's own shaders, which it reads from the player's Lossless.dll. That file is
 * never part of the APK: the player picks their own copy in the launcher, which keeps it in the
 * app's private storage (dll()).
 *
 * The settings are the launcher's (its "launcher" preferences, read here when the game starts):
 * fg_multiplier 0 (off) or 2-4, fg_flow 25-100 (%), fg_performance, fg_fp16.
 */
public final class FrameGen
{
    private static final String TAG = "MouseFG";

    public static final String KEY_MULTIPLIER = "fg_multiplier", KEY_FLOW = "fg_flow",
        KEY_PERFORMANCE = "fg_performance", KEY_FP16 = "fg_fp16";
    /** Lossless.dll is about 7 MB; anything far beyond that is not it. */
    public static final long MAX_DLL_BYTES = 64L << 20;

    private FrameGen() {}

    private static native boolean install(String dll, String statusFile, int multiplier, float flow,
                                          boolean performance, boolean fp16);
    private static native boolean installPacing();
    private static native boolean preloadEngine(String libunity);

    /** libmousefg.so, and Unity's engine loaded early from wherever this start takes it (MouseActivity.stageCode). */
    private static void loadNative(Activity a)
    {
        System.loadLibrary("mousefg");
        preloadEngine(new File(a.getApplicationContext().getApplicationInfo().nativeLibraryDir, "libunity.so").getAbsolutePath());
    }

    /**
     * Frame generation off: the same library still gets between Unity and Vulkan, to show the
     * game's frames evenly spaced at its frame-rate limit (mousefg.cpp, "frame pacing"; the game
     * tells it the limit through tools/compat/FrameRate.cs). Without it the game's own cap runs.
     */
    private static void startPacing(Activity a)
    {
        try
        {
            loadNative(a);
            installPacing();
        }
        catch (Throwable t)
        {
            Log.e(TAG, "frame pacing not started: " + t);
        }
    }

    private static File dir(Context c)
    {
        File d = new File(c.getFilesDir(), "framegen");
        d.mkdirs();
        return d;
    }

    /** The player's Lossless.dll, where the launcher's file picker copies it. */
    public static File dll(Context c) { return new File(dir(c), "Lossless.dll"); }

    /** One line about the last run ("on: ...", "off: reason"), written by the native side. */
    public static File statusFile(Context c) { return new File(dir(c), "status"); }

    public static boolean hasDll(Context c)
    {
        File f = dll(c);
        return f.isFile() && f.length() > 0;
    }

    /** "MZ" at 0 and "PE\0\0" where the DOS header's e_lfanew (offset 0x3c) points. */
    public static boolean isPeFile(File file)
    {
        try (RandomAccessFile f = new RandomAccessFile(file, "r"))
        {
            if (f.length() < 0x40) return false;
            byte[] mz = new byte[2];
            f.readFully(mz);
            if (mz[0] != 'M' || mz[1] != 'Z') return false;
            f.seek(0x3c);
            int offset = Integer.reverseBytes(f.readInt());
            if (offset < 0x40 || offset > f.length() - 4) return false;
            f.seek(offset);
            byte[] pe = new byte[4];
            f.readFully(pe);
            return pe[0] == 'P' && pe[1] == 'E' && pe[2] == 0 && pe[3] == 0;
        }
        catch (Exception e) { return false; }
    }

    /**
     * Called by the game activity before the engine starts (the Vulkan loader of libunity.so is
     * redirected, which has to happen before Unity looks for Vulkan). Does nothing unless frame
     * generation is turned on and a Lossless.dll is there.
     */
    static void start(Activity a)
    {
        SharedPreferences p = a.getSharedPreferences("launcher", Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
        int multiplier = p.getInt(KEY_MULTIPLIER, 0);
        File status = statusFile(a);
        if (multiplier < 2)
        {
            status.delete();
            startPacing(a);
            return;
        }
        if (!hasDll(a))
        {
            Log.w(TAG, "frame generation is on but there is no Lossless.dll: choose it in the launcher");
            status.delete();
            startPacing(a);
            return;
        }
        try
        {
            loadNative(a);
            boolean ok = install(dll(a).getAbsolutePath(), status.getAbsolutePath(), Math.min(multiplier, 4),
                p.getInt(KEY_FLOW, 75) / 100f, p.getBoolean(KEY_PERFORMANCE, true), p.getBoolean(KEY_FP16, true));
            if (ok) fastestRefresh(a);
        }
        catch (Throwable t)
        {
            Log.e(TAG, "frame generation not started: " + t);
        }
    }

    // The extra frames need a screen that refreshes often enough to show them: the fastest
    // mode of the current size (a 120 Hz panel may otherwise sit at 60 for a "game").
    private static void fastestRefresh(Activity a)
    {
        Display d = a.getWindowManager().getDefaultDisplay();
        Display.Mode now = d.getMode(), best = now;
        for (Display.Mode m : d.getSupportedModes())
            if (m.getPhysicalWidth() == now.getPhysicalWidth() && m.getPhysicalHeight() == now.getPhysicalHeight()
                && m.getRefreshRate() > best.getRefreshRate()) best = m;
        WindowManager.LayoutParams lp = a.getWindow().getAttributes();
        lp.preferredDisplayModeId = best.getModeId();
        a.getWindow().setAttributes(lp);
        Log.i(TAG, "display mode " + best.getRefreshRate() + " Hz");
    }
}
