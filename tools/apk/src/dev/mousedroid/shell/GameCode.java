package dev.mousedroid.shell;

import android.content.Context;

import java.io.File;

/**
 * Where the code the game runs on is kept when it is not in the APK, and whether it is all there.
 *
 * There are two kinds of APK (tools/apk/build_apk.sh). The usual one carries the engine
 * (libunity.so, libmain.so, Unity's Java classes), a libil2cpp.so built on a PC and the sound
 * engine. The NO_GAME=1 one carries none of them: everything comes from "Build on this phone",
 * which leaves it in app storage (the only place Android loads code from):
 *
 *   <files>/pkg/lib/arm64/libil2cpp.so + <files>/pkg/.built   the game's code (build/BuildInstallation.kt)
 *   <files>/engine/libunity.so, libmain.so                    Unity's engine (build/EngineInstall.kt)
 *   <files>/unity-dex/classes.jar                             Unity's Java classes as dex (build/UnityDex.kt)
 *   <files>/wwise/*.so                                        the player's sound engine (launcher/WwiseFiles)
 *
 * The game's data is in neither kind of APK: <external files>/data.apk, aa/ and Audio/, made on
 * the phone by build/DataBuild.kt or pushed from a PC (tools/deploy.sh).
 *
 * Read by the launcher (may Play start?), the build screen (what is still to do) and the game
 * activity (which files to load). Plain Java with no Unity type in it, so it loads in any process.
 */
public final class GameCode
{
    private GameCode() {}

    public static final String[] ENGINE = { "libunity.so", "libmain.so" };
    /** A do-nothing sound engine of our own (tools/stubs/gen_silent_wwise.py), only in the NO_GAME APK. */
    public static final String SILENT_SOUND = "libmousesilent.so";
    /** The built-in sound engine (tools/sound/engine), in both kinds of APK. */
    public static final String BUILTIN_SOUND = "libmousesound.so";

    /**
     * Which sound engine the player chose in the launcher: false (the default) for the built-in
     * one, true for Audiokinetic's Wwise, used when its libraries are there. Kept in a file,
     * <files>/sound_engine ("builtin" or "wwise"), which the launcher and the game's process
     * both read.
     */
    public static boolean wantsWwise(Context context)
    {
        File f = soundChoiceFile(context);
        try { return f.isFile() && new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8").trim().equals("wwise"); }
        catch (java.io.IOException e) { return false; }
    }

    public static void setWantsWwise(Context context, boolean wwise)
    {
        try { java.nio.file.Files.write(soundChoiceFile(context).toPath(), (wwise ? "wwise\n" : "builtin\n").getBytes("UTF-8")); }
        catch (java.io.IOException e) { android.util.Log.e("MouseDroid", "cannot save the sound engine choice: " + e); }
    }

    private static File soundChoiceFile(Context context) { return new File(context.getFilesDir(), "sound_engine"); }

    /** Whether the APK brought the engine itself. [apkLibDir] is the APK's own library folder. */
    public static boolean engineInApk(File apkLibDir)
    {
        return new File(apkLibDir, "libunity.so").isFile();
    }

    /**
     * The same question for a process that never changed its nativeLibraryDir (the launcher,
     * the build screen). The game activity must not ask this way: it points nativeLibraryDir
     * at a folder of its own (MouseActivity.stageCode).
     */
    public static boolean engineInApk(Context context)
    {
        return engineInApk(new File(context.getApplicationInfo().nativeLibraryDir));
    }

    public static File engineDir(Context context) { return new File(context.getFilesDir(), "engine"); }

    /** The marker is written last (build/EngineInstall.kt), so a copy that stopped half-way does not count. */
    public static boolean engineStaged(Context context)
    {
        File dir = engineDir(context);
        if (!new File(dir, ".staged").isFile()) return false;
        for (String name : ENGINE) if (new File(dir, name).length() == 0) return false;
        return true;
    }

    public static File unityDex(Context context) { return new File(context.getFilesDir(), "unity-dex/classes.jar"); }

    /**
     * <files>/pkg when "Build on this phone" has installed a whole build there, else null.
     * The marker is written last and removed first by build/BuildInstallation.kt, so a build
     * that stopped half-way is never started.
     */
    public static File phoneBuild(Context context)
    {
        File pkg = new File(context.getFilesDir(), "pkg");
        if (!new File(pkg, ".built").isFile()) return null;
        if (!new File(pkg, "lib/arm64/libil2cpp.so").isFile()) return null;
        if (!new File(pkg, "il2cpp/Metadata/global-metadata.dat").isFile()) return null;
        return pkg;
    }

    /**
     * What Play still lacks, in words for the player, or null when the game can be started.
     * Always null for an APK that carries the engine: that one starts as it always did.
     */
    public static String missing(Context context)
    {
        if (engineInApk(context)) return null;
        if (phoneBuild(context) == null) return "the game's code has not been built on this phone yet";
        if (!engineStaged(context)) return "Unity's engine is not installed on this phone yet";
        if (unityDex(context).length() == 0) return "Unity's Java classes are not prepared on this phone yet";
        return missingData(context);
    }

    /**
     * The same for the game's data, which is never in an APK: data.apk and the bundles beside
     * it in the app's external folder (build/DataBuild.kt makes them; tools/deploy.sh pushes a
     * PC's). Only that they are there, not whose they are.
     */
    public static String missingData(Context context)
    {
        File ext = context.getExternalFilesDir(null);
        if (new File(ext, "data.apk").length() == 0 || !new File(ext, "aa/StandaloneWindows64").isDirectory())
            return "the game's data has not been made on this phone yet";
        return null;
    }
}
