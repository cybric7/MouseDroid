package dev.mousedroid.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.File;

/**
 * Where the player's own copy of MOUSE: P.I. For Hire is on this phone. Nothing of the game is in
 * the APK: the files come from the player, either downloaded from their Steam library by the
 * launcher (SteamDepot) or copied over from a PC and pointed at with "Choose folder", as in
 * D:\Games\SilksongAndroid (DepotFetcher / DepotLocation there).
 *
 * It is the game's Windows build, the only one there is (Steam app 2416450, depot 2416451):
 *
 *     MOUSE/                    <- the folder to choose
 *       MOUSE.exe
 *       UnityPlayer.dll
 *       MOUSE_Data/
 *         data.unity3d, Managed/, StreamingAssets/, ...
 *
 * A chosen folder is used where it is and never written to. A download goes to
 * <external files>/depot and can be deleted from the launcher.
 */
public final class GameFiles
{
    static final int APP = 2416450, DEPOT = 2416451;
    static final String DATA_DIR = "MOUSE_Data";
    /** The depot, roughly, for the text before Steam has said the real figure. */
    static final long ABOUT_BYTES = 10L << 30;
    private static final long MIN_DATA_BYTES = 1L << 30;

    private static final String PREFS = "launcher", KEY_CHOSEN = "game_dir";
    private static final String COMPLETE = ".download-complete";

    private GameFiles() {}

    /** Where a Steam download goes. */
    static File downloadDir(Context c) { return new File(c.getExternalFilesDir(null), "depot"); }

    /** A download ran to its end (the marker is written only then). */
    static boolean downloaded(Context c)
    {
        File d = downloadDir(c);
        return new File(d, COMPLETE).isFile() && problemWith(d) == null;
    }

    /** A download was started and did not finish: "Download" resumes it. */
    static boolean downloadStarted(Context c)
    {
        File d = downloadDir(c);
        String[] inside = d.list();
        return inside != null && inside.length > 0 && !new File(d, COMPLETE).isFile();
    }

    static void markDownloaded(Context c) throws java.io.IOException
    {
        new File(downloadDir(c), COMPLETE).createNewFile();
    }

    static void unmarkDownloaded(Context c) { new File(downloadDir(c), COMPLETE).delete(); }

    /** The folder the player chose, or null. */
    static File chosen(Context c)
    {
        String path = prefs(c).getString(KEY_CHOSEN, null);
        return path == null ? null : new File(path);
    }

    static void setChosen(Context c, File dir)
    {
        SharedPreferences.Editor e = prefs(c).edit();
        if (dir == null) e.remove(KEY_CHOSEN); else e.putString(KEY_CHOSEN, dir.getAbsolutePath());
        e.apply();
    }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    /** The game's folder to use: the chosen one when it is (still) a game, else a finished download. Null: none. */
    public static File current(Context c)
    {
        File chosen = chosen(c);
        if (chosen != null && problemWith(chosen) == null) return chosen;
        return downloaded(c) ? downloadDir(c) : null;
    }

    /**
     * The game's compiled code, MOUSE_Data/Managed (28 MB of .dll files): all that building the
     * game's code on the phone reads (build/BuildRun.kt). Asked for separately from [current]
     * because that stage can start before the rest of the game has arrived: a folder that has
     * Managed and not yet the 4 GB data file is enough for it. Null: no game code on this phone.
     */
    public static File managedDir(Context c)
    {
        for (File dir : new File[] { current(c), chosen(c), downloadDir(c) })
        {
            if (dir == null) continue;
            File managed = new File(dir, DATA_DIR + "/Managed");
            if (new File(managed, "Assembly-CSharp.dll").isFile()) return managed;
        }
        return null;
    }

    /**
     * What is wrong with [dir] as the game's folder, in words for the player; null when it is one.
     * Looks only at what tells the builds apart and at the pieces the port is made from.
     */
    static String problemWith(File dir)
    {
        if (dir == null || !dir.isDirectory()) return "That folder cannot be read.";
        File data = new File(dir, DATA_DIR);
        if (!data.isDirectory())
        {
            // One level off is the usual mistake: the parent of the game's folder, or MOUSE_Data itself.
            if (new File(dir, "data.unity3d").isFile() && DATA_DIR.equals(dir.getName()))
                return "That is the " + DATA_DIR + " folder. Choose the folder that contains it (the one with MOUSE.exe).";
            if (new File(new File(dir, "MOUSE"), DATA_DIR).isDirectory())
                return "The game is in the MOUSE folder inside that one: choose that.";
            if (dir.list() == null)
                return "This app is not allowed to read that folder.";
            return "There is no " + DATA_DIR + " folder in it. Choose the game's own folder, the one with MOUSE.exe.";
        }
        String[] needed = {
            "UnityPlayer.dll",
            DATA_DIR + "/data.unity3d",
            DATA_DIR + "/Managed/Assembly-CSharp.dll",
            DATA_DIR + "/StreamingAssets/aa",
        };
        for (String n : needed)
            if (!new File(dir, n).exists())
                return "The game's files are incomplete: " + n + " is missing. Copy the whole folder again"
                    + " (or verify the game's files in Steam first).";
        // Nearly all of the game is in this one file (4 GB): a copy that broke off shows here.
        if (new File(dir, DATA_DIR + "/data.unity3d").length() < MIN_DATA_BYTES)
            return "The game's files are incomplete: " + DATA_DIR + "/data.unity3d is too small. Copy the whole"
                + " folder again.";
        return null;
    }

    /**
     * The file path behind what the folder picker returned. The picker is only a way to point at
     * a folder: the game is read as plain files (several GB, by native code too), which needs the
     * storage permission. Null for a place that has no path (a cloud drive, say).
     */
    static File pathOf(Uri tree)
    {
        try
        {
            if (!"com.android.externalstorage.documents".equals(tree.getAuthority())) return null;
            String id = DocumentsContract.getTreeDocumentId(tree); // "primary:Games/MOUSE", "1A2B-3C4D:MOUSE"
            int colon = id.indexOf(':');
            if (colon < 0) return null;
            String volume = id.substring(0, colon), rest = id.substring(colon + 1);
            File root = "primary".equalsIgnoreCase(volume)
                ? android.os.Environment.getExternalStorageDirectory() : new File("/storage/" + volume);
            return rest.isEmpty() ? root : new File(root, rest);
        }
        catch (Exception e) { return null; }
    }

    /** A folder as the player knows it: "Internal storage/…" rather than /storage/emulated/0/…. */
    static String shown(File f)
    {
        String p = f.getAbsolutePath(), root = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
        return p.startsWith(root) ? "Internal storage" + p.substring(root.length()) : p;
    }

    static long sizeOf(File f)
    {
        if (f.isFile()) return f.length();
        long n = 0;
        File[] inside = f.listFiles();
        if (inside != null) for (File x : inside) n += sizeOf(x);
        return n;
    }

    static void deleteTree(File f)
    {
        File[] inside = f.listFiles();
        if (inside != null) for (File x : inside) deleteTree(x);
        f.delete();
    }
}
