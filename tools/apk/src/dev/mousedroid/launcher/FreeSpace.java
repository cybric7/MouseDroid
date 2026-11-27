package dev.mousedroid.launcher;

import android.content.Context;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * What a built game no longer needs, and freeing it.
 *
 * The game runs from what "Build on this phone" made: data.apk, the bundles, the sound banks and
 * the compiled code (shell/GameCode.missing checks nothing else). The game files it was made
 * from are needed again only to build again, after an update of MOUSE or of this app. So once
 * the game is built these can go:
 *
 *   the Steam download        <ext files>/depot                     (~10 GB)
 *   the converted image       <ext files>/build/image/data.unity3d  (~4 GB; data.apk holds a copy,
 *                             and build/DataBuild.kt does not need it while data.apk is current)
 *
 * A folder the player chose is theirs: this app never deletes it, it only says it is no longer
 * needed to play.
 *
 * The build (build/BuildRun.kt) leaves a note naming the game folder when it ends well. It is a
 * file because the Java side cannot call the Kotlin side here (javac runs before kotlinc).
 */
public final class FreeSpace
{
    private FreeSpace() {}

    private static File ext(Context c) { return c.getExternalFilesDir(null); }

    private static File note(Context c) { return new File(ext(c), "build/built-from"); }

    /** The converted data.unity3d the data build keeps (build/DataBuild.kt, image()). */
    static File image(Context c) { return new File(ext(c), "build/image/data.unity3d"); }

    /** Called by the build when it ended well, with the game folder it was made from. */
    public static void recordBuilt(Context c, File game)
    {
        if (game == null) return;
        try
        {
            File n = note(c);
            n.getParentFile().mkdirs();
            Files.write(n.toPath(), game.getAbsolutePath().getBytes(StandardCharsets.UTF_8));
        }
        catch (Exception e) { LauncherLog.log("could not note what the game was built from", e); }
    }

    /** The game folder the playable game on this phone was built from; null if it is not built. */
    public static File builtFrom(Context c)
    {
        if (dev.mousedroid.shell.GameCode.missing(c) != null || dev.mousedroid.shell.GameCode.missingData(c) != null)
            return null;
        try
        {
            String path = new String(Files.readAllBytes(note(c).toPath()), StandardCharsets.UTF_8).trim();
            return path.isEmpty() ? null : new File(path);
        }
        catch (Exception e) { return null; }
    }

    /** Whether the game is built from [dir], so [dir] is not needed to play. */
    static boolean notNeeded(Context c, File dir)
    {
        File from = builtFrom(c);
        return from != null && dir != null && from.getAbsolutePath().equals(dir.getAbsolutePath());
    }

    /** Cheap: whether [measure] could find anything (no folder is walked). For showing a button. */
    public static boolean mayFree(Context c)
    {
        if (builtFrom(c) == null) return false;
        String[] inside = GameFiles.downloadDir(c).list();
        return (inside != null && inside.length > 0) || image(c).isFile() || notNeeded(c, GameFiles.chosen(c));
    }

    /** What could go. Walks folders (about 11,000 files): not on the main thread. */
    public static final class Offer
    {
        /** The Steam download, or null. */
        public final File download;
        public final long downloadBytes;
        /** The folder the player chose, if the game was built from it, or null. Never deleted here. */
        public final File chosen;
        public final long chosenBytes;
        public final long imageBytes;

        Offer(File download, long downloadBytes, File chosen, long chosenBytes, long imageBytes)
        {
            this.download = download; this.downloadBytes = downloadBytes;
            this.chosen = chosen; this.chosenBytes = chosenBytes; this.imageBytes = imageBytes;
        }

        /** What [free] gives back. */
        public long freeable() { return downloadBytes + imageBytes; }

        /** [freeable] as the player reads it: "14.10 GB". */
        public String amount() { return megabytes(freeable()); }

        public static String megabytes(long bytes) { return SteamDepot.megabytes(bytes); }

        public boolean worthAsking() { return freeable() > (64L << 20) || chosen != null; }

        public String title()
        {
            return freeable() > 0 ? "Free up " + SteamDepot.megabytes(freeable()) + "?" : "The game folder is not needed to play";
        }

        public String message()
        {
            StringBuilder s = new StringBuilder("The game is built, and it plays without the files it was built from.");
            if (freeable() > 0)
            {
                s.append(" These can be deleted:\n");
                if (download != null)
                    s.append("\n• The game files downloaded from Steam (").append(SteamDepot.megabytes(downloadBytes)).append(")");
                if (imageBytes > 0)
                    s.append("\n• The build's working copy of the game's data (").append(SteamDepot.megabytes(imageBytes)).append(")");
                s.append("\n");
            }
            if (chosen != null)
                s.append("\nThe folder you chose (").append(GameFiles.shown(chosen))
                 .append(chosenBytes > 0 ? ", " + SteamDepot.megabytes(chosenBytes) : "")
                 .append(") is yours, so this app does not delete it. Delete it with a file manager"
                     + " if you want the space.\n");
            s.append("\nYou need the game files again only to build again, after an update of MOUSE or of"
                + " this app. Saves are not touched.");
            if (download != null) s.append(" A new download carries on where it stops.");
            return s.toString();
        }
    }

    /** What could go now; null if the game is not built or there is nothing to say. */
    public static Offer measure(Context c)
    {
        File from = builtFrom(c);
        if (from == null) return null;
        File dl = GameFiles.downloadDir(c);
        String[] inside = dl.list();
        boolean haveDownload = inside != null && inside.length > 0;
        File chosen = GameFiles.chosen(c);
        boolean builtFromChosen = chosen != null && chosen.isDirectory() && notNeeded(c, chosen);
        File img = image(c);
        Offer o = new Offer(haveDownload ? dl : null, haveDownload ? GameFiles.sizeOf(dl) : 0,
            builtFromChosen ? chosen : null, builtFromChosen ? GameFiles.sizeOf(chosen) : 0,
            img.isFile() ? img.length() : 0);
        return o.worthAsking() ? o : null;
    }

    /** Deletes the Steam download and the converted image (never a chosen folder). Not on the main thread. */
    public static long free(Context c)
    {
        long freed = 0;
        File dl = GameFiles.downloadDir(c);
        if (dl.exists())
        {
            freed += GameFiles.sizeOf(dl);
            GameFiles.deleteTree(dl);
        }
        File img = image(c);
        if (img.isFile()) { freed += img.length(); img.delete(); }
        new File(img.getParentFile(), img.getName() + ".from").delete();
        LauncherLog.log("Free space: " + SteamDepot.megabytes(freed) + " freed (game files and the build's working copy)");
        return freed;
    }
}
