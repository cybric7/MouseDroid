// Ported from SilksongAndroid (MIT): src/SilksongLauncher.Launcher/app/src/main/kotlin/dev/silksong/launcher/NativeBuild.kt
//
// NativeBuild — compiling libil2cpp.so on the phone: the generated C++ and the IL2CPP runtime
// source, about 2150 translation units for this game, compiled and linked into the library
// the engine loads.
//
// The compile itself is tools/ondevice/build-il2cpp.sh, run rather than reimplemented. Its
// flags were recovered from Unity's own build graph and are not guessable, and two copies of
// that knowledge (shell for a terminal, Kotlin for the app) is how they drift. The script is
// shipped in the APK from the same file a terminal runs, and this class tells it where the
// pieces are: the toolchain on internal storage, because that is the only kind Android will
// execute from; the generated C++ and Unity's sources on external storage, because a build
// needs gigabytes and internal storage is the scarce kind.

package dev.mousedroid.build

import android.content.Context
import android.content.res.AssetManager
import dev.mousedroid.launcher.LauncherLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

object NativeBuild {

    data class Progress(val step: String, val fraction: Float, val detail: String = "")

    private const val SCRIPT_ASSET = "ondevice/build-il2cpp.sh"

    /** The built library, still on external storage (it cannot be loaded from there). */
    fun output(root: File): File = File(root, "libil2cpp.so")

    /** Which conversion the library on disk was compiled from. */
    private fun stamp(root: File) = File(root, "libil2cpp.so.from")

    /** Whether the library on disk was compiled from the conversion [signature] names. */
    fun isCurrent(root: File, signature: String, assets: AssetManager): Boolean =
        output(root).length() > 0 &&
            runCatching { stamp(root).readText() }.getOrNull() == stampText(signature, assets)

    /**
     * The conversion and the build script together: an app update that changes how the
     * library is compiled or linked must not find the old library "already done".
     */
    private fun stampText(signature: String, assets: AssetManager): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        assets.open(SCRIPT_ASSET).use { md.update(it.readBytes()) }
        return signature + " " + md.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    /** Roughly how many objects there are, until the script's phases report their real totals. */
    private const val EXPECTED_OBJECTS = 2150

    /**
     * How many compiles run at once, where the app knows better than the script.
     *
     * Left alone, the script fits the count to the memory free at that moment, and the moment
     * is a bad one: il2cpp has only just ended and what it held is not all given back yet. On
     * the test phone (12 GB) that halved the compile to 4 of 8 cores, with 5 GB free half a
     * minute later. So a phone in the roomy tier (the one the conversion runs unlimited on,
     * MonoRuntime.budget) uses every core, and smaller phones keep the script's own caution.
     */
    private fun jobs(context: Context): Map<String, String> {
        val budget = MonoRuntime.budget(context)
        return if (budget.heapMb <= 0) mapOf("BUILD_JOBS" to budget.cores.toString()) else emptyMap()
    }

    /**
     * Compiles and links libil2cpp.so. [root] is where the conversion left cpp/ and where
     * obj/ and the output go. [signature] names that conversion (Il2cppConverter).
     */
    fun build(unity: File, toolchain: File, root: File, context: Context, signature: String): Flow<Progress> =
        channelFlow {
            // Not merely that cpp/ exists: a conversion killed part-way leaves a directory of
            // perfectly good sources that are not all of them.
            if (!Il2cppConverter.isCurrent(root, signature)) {
                throw IOException("the conversion did not finish, so there is no complete set of sources to compile")
            }
            stamp(root).delete()

            send(Progress("Preparing the compile", -1f, "locating the sources"))
            val (script, pieces) = stage(unity, toolchain, root, context.assets)

            val objDir = File(root, "obj")
            // What the current phase is, and how to count its objects. The script announces
            // each with a ### line carrying the real translation-unit count, and names its
            // objects with a per-phase prefix. Atomics because the exec callback writes them
            // and the ticker below reads them on its own schedule.
            val phase = java.util.concurrent.atomic.AtomicReference("Compiling")
            val total = java.util.concurrent.atomic.AtomicInteger(EXPECTED_OBJECTS)
            val prefix = java.util.concurrent.atomic.AtomicReference<String?>(null)

            // Progress comes from counting finished objects on a timer, not from the compiler,
            // which says nothing for minutes on end.
            val ticker = launch(Dispatchers.IO) {
                var last = -1
                while (isActive) {
                    val p = prefix.get()
                    val n = if (p == null) 0
                    else objDir.list()?.count { it.startsWith(p) && it.endsWith(".o") } ?: 0
                    if (n != last) {
                        last = n
                        val t = total.get()
                        val f = if (t > 0) (n.toFloat() / t).coerceIn(0f, 1f) else -1f
                        trySend(Progress(phase.get(), f, "$n of $t"))
                    }
                    delay(1000)
                }
            }

            val started = System.currentTimeMillis()
            val log = File(root, "compile.log")
            val sink = log.bufferedWriter()
            val result = try {
                Toolchain.exec(
                    listOf("/system/bin/sh", script.absolutePath),
                    cwd = root,
                    env = Toolchain.environment(toolchain) + mapOf("ROOT" to root.absolutePath) + pieces + jobs(context),
                ) { line ->
                    // Flushed per line: the script says little, and a build that is killed
                    // still leaves behind everything it had said.
                    sink.write(line); sink.write("\n"); sink.flush()
                    if (line.startsWith("###")) {
                        val text = line.removePrefix("###").trim()
                        LauncherLog.log("build: compile: $text")
                        // The object-name prefixes are the script's: g generated C++, c_
                        // generated C, r_ the runtime's C++, rc_ the runtime's C.
                        val named = when {
                            text.startsWith("PHASE A") -> "Compiling the game (C++)" to "g_"
                            text.startsWith("PHASE B") -> "Compiling the game (C)" to "c_"
                            text.startsWith("PHASE C:") -> "Compiling the engine runtime" to "r_"
                            text.startsWith("PHASE C") -> "Compiling support libraries" to null
                            text.startsWith("PHASE D") -> "Linking" to null
                            else -> null
                        } ?: return@exec
                        Regex("\\((\\d+) TUs\\)").find(text)?.groupValues?.get(1)?.toIntOrNull()
                            ?.let { total.set(it) }
                        phase.set(named.first)
                        prefix.set(named.second)
                        if (named.second == null) trySend(Progress(named.first, -1f, ""))
                    }
                }
            } finally {
                ticker.cancel()
                sink.flush(); sink.close()
            }
            val seconds = (System.currentTimeMillis() - started) / 1000

            val out = output(root)
            if (!result.ok || out.length() <= 0) {
                val why = result.output.lineSequence().firstOrNull { it.contains("error:") }
                    ?: result.output.trim().lines().lastOrNull()
                    ?: "exit ${result.code}"
                throw IOException("the compile failed after ${seconds}s: ${why.trim().take(300)}")
            }
            stamp(root).writeText(stampText(signature, context.assets))
            LauncherLog.log("libil2cpp.so: ${out.length()} bytes in ${seconds}s")
            send(Progress("Compiled", 1f, "${out.length() / 1024 / 1024} MB in ${seconds}s"))
        }.flowOn(Dispatchers.IO)

    /**
     * Points the script at the pieces, wherever they are, by name. (Linking them into one
     * folder is nicer to poke at by hand and does not work: [root] is on external storage,
     * and that refuses symlinks on most phones.)
     */
    private fun stage(
        unity: File, toolchain: File, root: File, assets: AssetManager,
    ): Pair<File, Map<String, String>> {
        root.mkdirs()
        val il2cppSrc = File(UnityFetcher.editorDir(unity), "Editor/Data/il2cpp")
        val pieces = mapOf(
            "USR" to File(toolchain, "usr"),
            "SYSROOT" to File(toolchain, "sysroot"),
            "LIBIL2CPP" to File(il2cppSrc, "libil2cpp"),
            "EXTERNAL" to File(il2cppSrc, "external"),
            "BASELIB" to File(
                UnityFetcher.androidDir(unity),
                "Variations/il2cpp/Release/StaticLibs/arm64-v8a/baselib.a",
            ),
            "CPPDIR" to Il2cppConverter.cppDir(root),
        )
        for ((name, target) in pieces) {
            if (!target.exists()) throw IOException("the build needs $name, which is not at $target")
        }

        // Copied out of the APK on every run, so that updating the app updates the build.
        val script = File(root, "build-il2cpp.sh")
        assets.open(SCRIPT_ASSET).use { input ->
            script.outputStream().use { out -> input.copyTo(out) }
        }
        return script to pieces.mapValues { it.value.absolutePath }
    }
}
