// Ported from SilksongAndroid (MIT): src/SilksongLauncher.Launcher/app/src/main/kotlin/dev/silksong/launcher/UnityDex.kt
//
// UnityDex — Unity's Java classes turned into dex on the phone and made loadable. Only the
// NO_GAME=1 APK needs it (tools/apk/build_apk.sh): the usual APK has Unity's classes in its
// own dex and this file does nothing there.
//
// The NO_GAME APK is compiled against com.unity3d.player.* and contains none of it. Unity's
// classes.jar arrives with the Android module the build screen downloads from Unity
// (UnityFetcher), as Java bytecode, which Android cannot load. So it is converted here by d8,
// Google's dexer (Apache-2.0), which the APK carries already converted by itself
// (assets/d8.zip): Android runs dex, so d8-as-dex runs on the phone with no Java installed.
//
// The result is added to the app's own class loader when the game's process starts
// (MouseApp), before the game activity is loaded: its base class (shell/PlayerBase) names
// Unity's types, and Android makes activities through the app's loader, which cannot see into
// a loader made beside it.
//
// Not ported: Silksong's `repair` (rebuild when the classes turn out not to load). The build
// screen redoes the conversion whenever the output is missing or older than Unity's jar.

package dev.mousedroid.build

import android.content.Context
import dalvik.system.DexClassLoader
import dev.mousedroid.launcher.LauncherLog
import dev.mousedroid.shell.GameCode
import java.io.File
import java.io.IOException

object UnityDex {

    private const val TAG = "UnityDex"

    /** d8, dexed, as shipped in the NO_GAME APK. */
    private const val D8_ASSET = "d8.zip"

    /** The entry point d8 has for being run from a program. */
    private const val D8_MAIN = "com.android.tools.r8.D8"

    /** A type that can only come from Unity's jar: the proof that the conversion is usable. */
    private const val UNITY_PLAYER_CLASS = "com.unity3d.player.UnityPlayerForActivityOrService"

    /** Unity's classes as they arrive: Java bytecode in the downloaded module. */
    fun sourceJar(unityRoot: File): File =
        File(UnityFetcher.androidDir(unityRoot), "Variations/il2cpp/Release/Classes/classes.jar")

    /** The same classes as dex (a zip with classes.dex inside), where MouseApp looks for them. */
    private fun outputJar(context: Context): File = GameCode.unityDex(context)

    /** True once the dex is there and no older than the jar it was made from. */
    fun isBuilt(context: Context, unityRoot: File): Boolean {
        val out = outputJar(context)
        if (out.length() == 0L) return false
        val src = sourceJar(unityRoot)
        return !src.isFile || out.lastModified() >= src.lastModified()
    }

    /** Converts Unity's classes.jar. About two seconds; skipped when the result is current. */
    fun build(context: Context, unityRoot: File) {
        if (isBuilt(context, unityRoot)) return
        val src = sourceJar(unityRoot)
        if (!src.isFile) throw IOException("no classes.jar in the Unity Android module ($src)")

        val out = outputJar(context).parentFile!!
        out.deleteRecursively()
        out.mkdirs()

        // d8 writes a zip when the output name ends in .zip or .jar, which is what a class
        // loader wants. It checks the name, so the name-while-writing has to end in .jar too.
        val tmp = File(out, "part.jar")
        val started = System.currentTimeMillis()
        runD8(context, listOf(
            "--release",
            "--min-api", "29",   // the APK's own minSdkVersion
            "--output", tmp.absolutePath,
            src.absolutePath,
        ))
        if (tmp.length() == 0L) throw IOException("d8 produced nothing for ${src.name}")
        if (!provides(context, tmp)) throw IOException("the converted ${src.name} does not load")
        if (!tmp.renameTo(outputJar(context))) throw IOException("could not move $tmp into place")

        LauncherLog.log("$TAG: dexed ${src.name} in ${System.currentTimeMillis() - started} ms " +
            "(${outputJar(context).length() / 1024} KB)")
    }

    /**
     * Runs d8 in this process. It gets a class loader of its own (its classes have nothing to
     * do with the app's); its command-line entry point is used because the arguments stay the
     * same between versions and its programming interface does not.
     */
    private fun runD8(context: Context, args: List<String>) {
        val loader = DexClassLoader(
            stagedD8(context).absolutePath,
            File(context.cacheDir, "d8-opt").apply { mkdirs() }.absolutePath,
            null,
            UnityDex::class.java.classLoader,
        )
        val main = loader.loadClass(D8_MAIN)
        // D8.main ends the process when it fails; `run` throws instead, so it is preferred.
        val run = runCatching { main.getMethod("run", Array<String>::class.java) }.getOrNull()
            ?: main.getMethod("main", Array<String>::class.java)
        try {
            run.invoke(null, args.toTypedArray())
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw IOException("d8 failed: ${e.cause?.message ?: e.message}", e.cause)
        }
    }

    /**
     * d8 as a file. A class loader needs a path it can open and an asset inside the APK is
     * not one, so it is copied out once per installed APK (the APK's date is the version).
     */
    private fun stagedD8(context: Context): File {
        val dst = File(context.filesDir, "tools/$D8_ASSET")
        val apkStamp = File(context.applicationInfo.sourceDir).lastModified()
        if (dst.length() > 0 && dst.lastModified() >= apkStamp) return dst
        dst.parentFile?.mkdirs()
        val part = File(dst.parentFile, "$D8_ASSET.part")
        val input = try { context.assets.open(D8_ASSET) } catch (e: IOException) {
            throw IOException("this app has no d8 to convert Unity's classes with (assets/$D8_ASSET)")
        }
        input.use { i -> part.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
        if (!part.renameTo(dst)) throw IOException("could not stage $D8_ASSET")
        return dst
    }

    /** Whether [jar] supplies Unity's types, asked through a loader made only to ask. */
    private fun provides(context: Context, jar: File): Boolean =
        runCatching {
            val probe = DexClassLoader(
                jar.absolutePath,
                File(context.cacheDir, "unity-dex-probe").apply { mkdirs() }.absolutePath,
                null,
                UnityDex::class.java.classLoader,
            )
            Class.forName(UNITY_PLAYER_CLASS, false, probe)
        }.isSuccess

    /**
     * Adds the dexed classes to the app's own class loader.
     *
     * Android's loader keeps its dex files in a private array (BaseDexClassLoader.pathList
     * .dexElements). Adding to that array is what MultiDex did for years: make a loader over
     * the new dex, take the elements it made, and append them. It has to be the app's loader
     * and it has to happen before the game activity is loaded, hence
     * Application.attachBaseContext.
     *
     * Never throws: a start without Unity's classes fails a moment later, loudly, with the
     * name of the class that was not found, and every step that can go wrong says so here.
     */
    fun inject(context: Context) {
        val jar = outputJar(context)
        if (!jar.isFile) {
            LauncherLog.log("$TAG: Unity's classes are not prepared ($jar is missing): the game cannot start")
            return
        }
        val appLoader = context.classLoader ?: return failed("no class loader to add them to")
        try {
            val pathList = field(appLoader.javaClass, "pathList")?.get(appLoader)
                ?: return failed("the class loader has no pathList")
            val elementsField = field(pathList.javaClass, "dexElements")
                ?: return failed("DexPathList has no dexElements field")

            val donor = DexClassLoader(
                jar.absolutePath,
                File(context.cacheDir, "unity-dex-opt").apply { mkdirs() }.absolutePath,
                null,
                appLoader,
            )
            val donorList = field(donor.javaClass, "pathList")?.get(donor)
                ?: return failed("the donor loader has no pathList")
            val donorElements = elementsField.get(donorList) as? Array<*>
                ?: return failed("the donor loader made no dex elements")
            val current = elementsField.get(pathList) as? Array<*>
                ?: return failed("the app loader's dexElements is not an array")

            val merged = java.lang.reflect.Array.newInstance(
                current.javaClass.componentType!!, current.size + donorElements.size)
            System.arraycopy(current, 0, merged, 0, current.size)
            System.arraycopy(donorElements, 0, merged, current.size, donorElements.size)
            elementsField.set(pathList, merged)
            LauncherLog.log("$TAG: Unity's classes added to the app class loader (${jar.length() / 1024} KB)")
        } catch (t: Throwable) {
            LauncherLog.log("$TAG: could not add Unity's classes", t)
        }
    }

    /** Each of these means "this Android version moved a private field": name the step. */
    private fun failed(why: String) {
        LauncherLog.log("$TAG: could not add Unity's classes: $why")
    }

    /** Walks up the hierarchy: the field is declared on a base class. */
    private fun field(start: Class<*>, name: String): java.lang.reflect.Field? {
        var c: Class<*>? = start
        while (c != null) {
            try {
                return c.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        return null
    }
}
