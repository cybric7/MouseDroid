package dev.mousedroid.launcher;

import android.content.Context;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The game's sound engine on Android: three libraries of Audiokinetic's Wwise 2024.1.13 (build
 * 9056), the version MOUSE was made with.
 *
 *     libAkUnitySoundEngine.so   the engine with its Unity interface
 *     libMasteringSuite.so       a plug-in the game's sound banks name
 *     libAkMotion.so             the rumble plug-in
 *
 * The game ships them for Windows only, and the Android ones are Audiokinetic's: this app may not
 * carry them, and Audiokinetic's servers hand them out only to a signed-in Audiokinetic account
 * through its own Launcher (checked 2026-11-19: no public address). So they come from the player:
 * anyone can make a free Audiokinetic account, install Wwise 2024.1.13 with the Android platform
 * and the Unity integration on a PC, and copy the result to the phone. Accepted here, anywhere
 * inside the folder the player points at:
 *
 *   - the loose .so files (a Wwise install's SDK/Android_arm64-v8a, or a Unity project's
 *     Assets/Wwise/API/Runtime/Plugins/Android/arm64-v8a), or
 *   - the archives the Audiokinetic Launcher downloads: Unity.Android.tar.xz (engine + AkMotion)
 *     and ...SDK.Android_arm64-v8a.MasteringSuite.*.tar.xz.
 *
 * Every file is recognised by its SHA-256, so a library of another Wwise version (whose
 * interface would not match the game's) is never taken. They are optional: the built-in sound
 * engine (tools/sound/engine) plays by default, and Wwise only when the player chooses it on the
 * Sound card (GameCode.wantsWwise).
 */
final class WwiseFiles
{
    static final String ENGINE = "libAkUnitySoundEngine.so", MASTERING = "libMasteringSuite.so", MOTION = "libAkMotion.so";
    static final String[] NAMES = { ENGINE, MASTERING, MOTION };
    static final String VERSION = "2024.1.13";

    /** name -> the SHA-256 of every build of it that fits (Profile and Release configurations). */
    private static final Map<String, String[]> KNOWN = new LinkedHashMap<>();
    static
    {
        KNOWN.put(ENGINE, new String[] {
            "21103a9315d8c308289c81cd499cb194c5ca9310190d22b5953d7dfb1704b0e9",   // Profile
            "246f3d02210bc9c725689364be6010c44c5d176fcafc2d9bfc7930910cb67b18" }); // Release
        KNOWN.put(MASTERING, new String[] {
            "25da64b56ce2876c88c79dfad97b8d1ad0a4ba2ffd852870f25c791676149f2f",   // Profile
            "edb7bfeada582e5bfaac8c1505ce7d8833a081f31cf6fc0a40191af045183027" }); // Release
        KNOWN.put(MOTION, new String[] {
            "97305db31ddea28f799b9c8dab27bb51632d89fb7db5cf3bc1d61857fe73c60e" });
    }

    private static final int MAX_DEPTH = 9, MAX_FILES = 60000;
    private static final long MAX_ARCHIVE = 400L << 20;

    private WwiseFiles() {}

    /** Where the three libraries live once imported (the game loads them from here). */
    static File dir(Context c) { return new File(c.getFilesDir(), "wwise"); }

    /** Which of the three are still missing; empty when sound is ready. */
    static List<String> missing(Context c)
    {
        List<String> out = new ArrayList<>();
        for (String n : NAMES)
            if (!new File(dir(c), n).isFile()) out.add(n);
        return out;
    }

    static boolean ready(Context c) { return missing(c).isEmpty(); }

    static void remove(Context c)
    {
        for (String n : NAMES) new File(dir(c), n).delete();
    }

    interface Progress { void status(String text); }

    /** What an import found, for the player. */
    static final class Result
    {
        final List<String> imported = new ArrayList<>();
        /** Files with the right name that are some other version: named so the player knows why. */
        final List<String> wrongVersion = new ArrayList<>();
    }

    /**
     * Looks through [folder] for the libraries (loose, or inside the Launcher's .tar.xz archives)
     * and copies the ones that are the right version into the app.
     */
    static Result importFrom(Context c, File folder, Progress progress) throws IOException
    {
        Result r = new Result();
        File out = dir(c);
        out.mkdirs();
        List<File> loose = new ArrayList<>(), archives = new ArrayList<>();
        int[] seen = { 0 };
        scan(folder, 0, loose, archives, seen);
        for (File f : loose)
        {
            if (new File(out, f.getName()).isFile()) continue;
            progress.status("Checking " + f.getName() + "…");
            try (InputStream in = new FileInputStream(f)) { take(in, f.getName(), out, r, f.getPath()); }
        }
        for (File a : archives)
        {
            if (missing(c).isEmpty()) break;
            progress.status("Looking inside " + a.getName() + "…");
            try (TarArchiveInputStream tar = new TarArchiveInputStream(
                     new XZInputStream(new BufferedInputStream(new FileInputStream(a), 1 << 16))))
            {
                TarArchiveEntry e;
                while ((e = tar.getNextEntry()) != null)
                {
                    if (!e.isFile()) continue;
                    String path = e.getName().replace('\\', '/');
                    String name = path.substring(path.lastIndexOf('/') + 1);
                    if (!KNOWN.containsKey(name) || !path.contains("arm64-v8a")) continue;
                    if (new File(out, name).isFile()) continue;
                    take(tar, name, out, r, a.getName() + ": " + path);
                }
            }
            catch (IOException e)
            {
                LauncherLog.log("Could not read " + a.getName(), e);
            }
        }
        return r;
    }

    private static void scan(File dir, int depth, List<File> loose, List<File> archives, int[] seen)
    {
        File[] inside = dir.listFiles();
        if (inside == null) return;
        for (File f : inside)
        {
            if (++seen[0] > MAX_FILES) return;
            if (f.isDirectory())
            {
                if (depth < MAX_DEPTH) scan(f, depth + 1, loose, archives, seen);
                continue;
            }
            String name = f.getName();
            if (KNOWN.containsKey(name))
            {
                // A Wwise install has the same library for every phone architecture: only arm64 fits.
                String p = f.getPath();
                if (p.contains("armeabi") || p.contains("x86")) continue;
                loose.add(f);
            }
            else if (name.toLowerCase(Locale.ROOT).endsWith(".tar.xz") && name.contains("Android") && f.length() < MAX_ARCHIVE)
                archives.add(f);
        }
    }

    /** Copies one candidate in, keeping it only when its hash is a known one. Does not close [in]. */
    private static void take(InputStream in, String name, File outDir, Result r, String from) throws IOException
    {
        File part = new File(outDir, name + ".part");
        MessageDigest sha;
        try { sha = MessageDigest.getInstance("SHA-256"); }
        catch (Exception e) { throw new IOException(e); }
        try (FileOutputStream out = new FileOutputStream(part))
        {
            byte[] buffer = new byte[1 << 16];
            int n;
            while ((n = in.read(buffer)) > 0)
            {
                sha.update(buffer, 0, n);
                out.write(buffer, 0, n);
            }
            out.getFD().sync();
        }
        String hash = hex(sha.digest());
        boolean known = false;
        for (String k : KNOWN.get(name)) known |= k.equals(hash);
        if (!known)
        {
            part.delete();
            r.wrongVersion.add(from);
            return;
        }
        File target = new File(outDir, name);
        target.delete();
        if (!part.renameTo(target)) { part.delete(); throw new IOException("Could not save " + name); }
        if (!r.imported.contains(name)) r.imported.add(name);
        LauncherLog.log("Wwise: " + name + " taken from " + from);
    }

    private static String hex(byte[] b)
    {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(String.format(Locale.ROOT, "%02x", x));
        return s.toString();
    }
}
