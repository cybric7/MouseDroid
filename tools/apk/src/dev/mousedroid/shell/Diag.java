package dev.mousedroid.shell;

import android.util.Log;

import java.io.File;

// On-demand native backtraces (see tools/apk/diag/mousediag.c).
//
// Trigger from the PC:
//   adb shell "echo 'UnityMain UnityGfxDeviceW' > /sdcard/Android/data/dev.mousedroid/files/diag_stacks"
// The file holds the thread names to dump (empty = every thread); it is
// consumed, and the stacks appear in logcat under MouseDiag.
final class Diag
{
    private static final String TAG = "MouseDiag";

    static native void dumpThreads(String filter);

    static void start(final File dir)
    {
        try { System.loadLibrary("mousediag"); }
        catch (Throwable t) { Log.e(TAG, "no libmousediag: " + t); return; }
        Thread t = new Thread(() -> {
            File trigger = new File(dir, "diag_stacks");
            while (true)
            {
                try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
                if (!trigger.isFile()) continue;
                String filter = "";
                try { filter = new String(java.nio.file.Files.readAllBytes(trigger.toPath())).trim(); }
                catch (Exception ignored) { }
                trigger.delete();
                Log.i(TAG, "dumping threads: '" + filter + "'");
                dumpThreads(filter);
            }
        }, "MouseDiag");
        t.setDaemon(true);
        t.start();
    }
}
