// Ported from SilksongAndroid (MIT): src/SilksongLauncher.Launcher/app/src/main/kotlin/dev/silksong/launcher/Il2cppConverter.kt
//
// Il2cppConverter — the game's code from IL to C++, on the phone. The middle of
// tools/build_game.sh ("staging assemblies", "patching game code", "IL2CPP"), step for step:
//
//   1. stage the assembly set: Unity's unityaot class library, its Facades, the Android
//      player's engine assemblies, then the game's own Managed folder, each only for the names
//      the ones before it did not provide; then the assemblies rebuilt here (PackageCompiler)
//      over whatever the game shipped under the same name;
//   2. run the IL patcher (tools/patcher, Mono.Cecil) over the staged set with patches.txt;
//   3. run Unity's il2cpp --convert-to-cpp with the PC's arguments.
//
// il2cpp ships as a self-contained .NET program for Linux x64, but il2cpp.dll beside the
// launcher is portable IL: without the bundled runtime it runs under the .NET MonoRuntime hosts.
//
// The assembly set is the part that fails obscurely when wrong. The game's Managed folder
// cannot be handed to il2cpp wholesale: it holds the Mono flavour of the class library and
// the Windows player's engine assemblies, and il2cpp then dies deep inside the conversion
// with a message about a type, not about profiles.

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
import java.security.MessageDigest

object Il2cppConverter {

    data class Progress(val step: String, val fraction: Float, val detail: String = "")

    /**
     * Everything the build makes, on external storage: about 2 GB of sources and objects that
     * nothing has to execute, and internal storage is the scarce kind.
     */
    fun rootFor(context: Context): File = File(context.getExternalFilesDir(null), "build")

    fun cppDir(root: File): File = File(root, "cpp")
    fun dataDir(root: File): File = File(root, "data")
    fun asmDir(root: File): File = File(root, "asm")

    /** global-metadata.dat: the half of the conversion that is not code. The library and it are a pair. */
    fun metadata(root: File): File = File(dataDir(root), "Metadata/global-metadata.dat")

    /** How often the output directory is counted while il2cpp works. */
    private const val PROGRESS_POLL_MS = 2_000L

    /** What the last conversion produced: the next one's progress bar is measured against it. */
    private fun sourceCount(root: File) = File(root, "cpp.count")

    private fun expectedSources(root: File): Int =
        sourceCount(root).takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
            ?.takeIf { it > 0 } ?: DEFAULT_SOURCES

    /** The PC's count for this game (work/cpp), used until the phone has one of its own. */
    private const val DEFAULT_SOURCES = 1745

    // ── finished, and from what ────────────────────────────────────────────

    /**
     * Proof that a conversion ran all the way to the end, and of what it was made from.
     *
     * Without it an interrupted run is inherited by the next build as finished work: the
     * metadata lands before the last sources do, the compile takes the partial tree, and the
     * result is a library that fails when the game starts, a quarter of an hour after the
     * thing that went wrong. Written last and deleted first, so it never outlives the output
     * it describes.
     */
    private fun doneMarker(root: File) = File(root, "cpp.done")

    /** The source count and the metadata's size: also notices a tree pruned or replaced since. */
    private fun completionSignature(root: File): String =
        "${cppDir(root).list()?.size ?: 0}:${metadata(root).length()}"

    /**
     * Everything a conversion is made from, as one string: the game's assemblies (names and
     * sizes; they are tens of megabytes and do not change under the same name), the
     * assemblies compiled here (by content: two builds of the port's code differ in what they
     * do far more often than in how big they are), and the patcher with its rules.
     *
     * A changed patch or Compat source otherwise compiles happily and is then skipped by a
     * conversion that thinks it has nothing to do, so the phone keeps running the previous
     * version while every log line says the build succeeded.
     */
    fun inputSignature(unity: File, managed: File, root: File, assets: AssetManager): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("recipe 1\n".toByteArray())
        for (f in managed.listFiles().orEmpty().filter { it.name.endsWith(".dll") }.sortedBy { it.name }) {
            // By content: an assembly's length is rounded up to its file alignment, so a small
            // update of the game can leave every length as it was.
            md.update(f.name.toByteArray()); md.update(f.readBytes())
        }
        for (f in PackageCompiler.outputDir(root).listFiles().orEmpty()
            .filter { it.name.endsWith(".dll") }.sortedBy { it.name }) {
            md.update(f.name.toByteArray()); md.update(f.readBytes())
        }
        for (name in assets.list(PATCHER_ASSETS).orEmpty().sorted()) {
            md.update(name.toByteArray())
            assets.open("$PATCHER_ASSETS/$name").use { md.update(it.readBytes()) }
        }
        val il2cpp = UnityFetcher.il2cppDll(unity)
        md.update("${il2cpp.length()}".toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }.take(32)
    }

    /** Whether the conversion on disk finished and was made from [signature]. */
    fun isCurrent(root: File, signature: String): Boolean =
        runCatching { doneMarker(root).readText().trim() }.getOrNull() ==
            "$signature ${completionSignature(root)}" &&
            metadata(root).length() > 0

    /** What the finished conversion on disk was made from, or null when there is none. */
    fun finishedSignature(root: File): String? {
        val text = runCatching { doneMarker(root).readText().trim() }.getOrNull() ?: return null
        val parts = text.split(' ')
        return if (parts.size == 2 && parts[1] == completionSignature(root)) parts[0] else null
    }

    // ── the patcher ────────────────────────────────────────────────────────

    /**
     * MousePatcher.dll with Mono.Cecil, patches.txt, and the Wwise entry-point map
     * (ak_pinvoke_map.txt: a table of function names made at APK build time from Audiokinetic's
     * C# sources, which themselves stay on the PC). See tools/patcher/Program.cs for the rules.
     */
    private const val PATCHER_ASSETS = "ondevice/patcher"
    private const val PINVOKE_MAP = "ak_pinvoke_map.txt"

    private suspend fun patch(context: Context, root: File, onLine: (String) -> Unit) {
        val assets = context.assets
        val dir = File(root, "patcher").apply { deleteRecursively(); mkdirs() }
        val names = assets.list(PATCHER_ASSETS).orEmpty()
        for (name in names) {
            assets.open("$PATCHER_ASSETS/$name").use { input ->
                File(dir, name).outputStream().use { input.copyTo(it) }
            }
        }
        val patcher = File(dir, "MousePatcher.dll")
        val rules = File(dir, "patches.txt")
        if (!patcher.isFile || !rules.isFile) throw IOException("this APK carries no IL patcher (assets/$PATCHER_ASSETS)")

        // The `pinvoke` rule names its map by a path relative to the PC's tree
        // (../../work/ak_pinvoke_map.txt). Here the map sits beside the rules.
        val map = File(dir, PINVOKE_MAP)
        var mapped = false
        rules.writeText(
            rules.readLines().joinToString("\n") { line ->
                val t = line.trim().split(Regex("\\s+"))
                if (t.size >= 4 && t[0] == "*" && t[1] == "pinvoke") {
                    mapped = true
                    "*  pinvoke  ${t[2]}  ${map.absolutePath}"
                } else line
            } + "\n",
        )
        if (mapped && map.length() <= 0) {
            throw IOException(
                "this APK was built without the Wwise entry-point map ($PINVOKE_MAP), " +
                    "so the game's sound code cannot be patched",
            )
        }

        val log = File(root, "patch.log")
        val result = log.bufferedWriter().use { sink ->
            MonoRuntime.exec(
                context, patcher, listOf(asmDir(root).absolutePath, rules.absolutePath), cwd = dir,
            ) { line ->
                sink.write(line); sink.write("\n")
                onLine(line)
            }
        }
        val applied = result.output.lineSequence().count { it.trimStart().startsWith("+ ") }
        if (!result.ok) {
            // The patcher marks every rule that did not apply with "x"; a patch that silently
            // stopped applying is worse than none, so one is enough to stop the build.
            val why = result.output.lineSequence().firstOrNull { it.trimStart().startsWith("x ") }
                ?: result.output.trim().lines().lastOrNull() ?: "exit ${result.code}"
            throw IOException("patching the game's code failed: ${why.trim().take(300)}")
        }
        LauncherLog.log("patcher: $applied changes applied")
    }

    // ── the run ────────────────────────────────────────────────────────────

    /**
     * Stages, patches and converts. [signature] is [inputSignature] of what is on disk now,
     * recorded when (and only when) everything succeeded.
     */
    fun convert(unity: File, managed: File, context: Context, root: File, signature: String): Flow<Progress> =
        channelFlow {
            val bcl = UnityFetcher.classLibrary(unity)
            val engine = File(UnityFetcher.androidDir(unity), "Variations/il2cpp/Managed")
            val il2cpp = UnityFetcher.il2cppDll(unity)
            val deploy = il2cpp.parentFile!!
            if (!File(managed, "Assembly-CSharp.dll").isFile) {
                throw IOException("no Assembly-CSharp.dll in $managed")
            }
            if (!bcl.isDirectory) throw IOException("the unityaot class library is missing: $bcl")
            if (!engine.isDirectory) throw IOException("the Android player's Managed folder is missing: $engine")
            if (!il2cpp.isFile) throw IOException("il2cpp.dll is missing: $deploy")

            if (doneMarker(root).exists() && !doneMarker(root).delete()) {
                throw IOException("could not invalidate the previous conversion")
            }

            send(Progress("Preparing the game's code", -1f, "assemblies"))
            val staged = stageAssemblies(
                listOf(bcl, File(bcl, "Facades"), engine, managed), PackageCompiler.outputDir(root), asmDir(root),
            )

            send(Progress("Patching the game's code", -1f, ""))
            patch(context, root) { line ->
                if (line.trimStart().startsWith("+ ")) trySend(Progress("Patching the game's code", -1f, line.trim().take(80)))
            }

            prepareTool(deploy)

            // The PC's il2cpp.rsp, as an argument array: handed to the runtime as an array, the
            // few hundred --assembly entries meet no command line limit.
            val assemblies = asmDir(root).listFiles().orEmpty()
                .filter { it.name.endsWith(".dll") }.sortedBy { it.name }
            val argv = ArrayList<String>()
            argv += "--convert-to-cpp"
            for (a in assemblies) argv += "--assembly=${a.absolutePath}"
            argv += "--generatedcppdir=${cppDir(root).absolutePath}"
            argv += "--data-folder=${dataDir(root).absolutePath}"
            // Must match the class library staged above.
            argv += "--dotnetprofile=unityaot-linux"
            argv += "--emit-null-checks"
            argv += "--enable-array-bounds-check"
            argv += "--static-lib-il2-cpp"
            LauncherLog.log("il2cpp input: ${assemblies.size} assemblies ($staged)")

            val expected = expectedSources(root)
            val log = File(root, "convert.log")
            val started = System.currentTimeMillis()

            // One attempt. A function because a conversion can be reclaimed for memory and
            // tried again smaller, and then everything here is done afresh.
            suspend fun attempt(budget: MonoRuntime.Budget): Toolchain.Result {
                // il2cpp is not asked to reconcile a half-written tree, and a stale .cpp left
                // by an interrupted run would be compiled into the result.
                doneMarker(root).delete()
                cppDir(root).deleteRecursively()
                dataDir(root).deleteRecursively()
                cppDir(root).mkdirs()
                dataDir(root).mkdirs()

                LauncherLog.log("il2cpp: starting with $budget; ${MonoRuntime.memory(context)}")
                send(Progress("Converting to C++", 0f, "0 of $expected files"))
                val sink = log.bufferedWriter()
                // il2cpp says nothing while it works, and minutes of a full stop look exactly
                // like a hang. The files it writes are the honest signal: they land steadily.
                val ticker = launch(Dispatchers.IO) {
                    while (isActive) {
                        delay(PROGRESS_POLL_MS)
                        val n = cppDir(root).list()?.size ?: 0
                        // Never quite full: the step is over when il2cpp says so.
                        trySend(
                            Progress(
                                "Converting to C++",
                                (n.toFloat() / expected).coerceIn(0f, 0.99f),
                                "$n of $expected files",
                            ),
                        )
                    }
                }
                return try {
                    MonoRuntime.exec(
                        context, il2cpp, argv,
                        // il2cpp resolves parts of its own installation relative to the
                        // working directory.
                        cwd = deploy,
                        env = budget.toEnv(),
                    ) { line ->
                        sink.write(line); sink.write("\n")
                    }
                } finally {
                    ticker.cancel()
                    sink.flush(); sink.close()
                }
            }

            var budget = MonoRuntime.budget(context)
            var result = attempt(budget)
            // Reclaimed rather than failed: the same work is offered a smaller share of the
            // phone. Only for that one cause; a conversion that threw will throw again.
            while (result.outOfMemory) {
                val next = budget.tighter() ?: break
                budget = next
                LauncherLog.log("il2cpp: reclaimed for memory; retrying with $budget")
                send(Progress("Converting to C++", 0f, "retrying with less memory"))
                result = attempt(budget)
            }
            val seconds = (System.currentTimeMillis() - started) / 1000

            if (!result.ok) {
                if (result.outOfMemory) {
                    throw IOException(
                        "il2cpp ran out of memory after ${seconds}s, at the smallest settings there " +
                            "are ($budget). Close other apps, or restart the phone, and try again " +
                            "(${MonoRuntime.memory(context)}).",
                    )
                }
                val why = result.output.lineSequence()
                    .firstOrNull { it.contains("rror", true) || it.contains("xception", true) }
                    ?.trim()?.take(300)
                    ?: lastWords(log)
                throw IOException("il2cpp failed after ${seconds}s, exit ${result.code}: $why")
            }
            if (metadata(root).length() <= 0) throw IOException("il2cpp produced no global-metadata.dat")

            val cpp = cppDir(root).listFiles()?.count { it.name.endsWith(".cpp") } ?: 0
            val c = cppDir(root).listFiles()?.count { it.name.endsWith(".c") } ?: 0
            cppDir(root).list()?.size?.takeIf { it > 0 }?.let {
                runCatching { sourceCount(root).writeText(it.toString()) }
            }
            // Only now: this is what the next build reads as permission to skip the conversion.
            BuildInstallation.writeAtomic(doneMarker(root), "$signature ${completionSignature(root)}")
            LauncherLog.log("il2cpp: ${seconds}s, $cpp cpp + $c c, metadata ${metadata(root).length()} bytes")
            send(Progress("Converted", 1f, "$cpp C++ files in ${seconds}s"))
        }.flowOn(Dispatchers.IO)

    /**
     * The last thing il2cpp said, for a failure that said nothing error-shaped. il2cpp does not
     * always announce itself: fed two class libraries at once it dies part-way through a
     * sentence about a type. The end of the log is where a program that stopped says why.
     */
    private fun lastWords(log: File): String {
        val lines = runCatching {
            java.io.RandomAccessFile(log, "r").use { raf ->
                val from = (raf.length() - TAIL_BYTES).coerceAtLeast(0L)
                raf.seek(from)
                val buf = ByteArray((raf.length() - from).toInt())
                raf.readFully(buf)
                String(buf, Charsets.UTF_8).lines().let { if (from > 0) it.drop(1) else it }
            }
        }.getOrDefault(emptyList())
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) return "it printed nothing at all, so ${log.name} is empty too"
        return lines.takeLast(TAIL_LINES).joinToString(" | ").takeLast(300)
    }

    private const val TAIL_BYTES = 8L * 1024L
    private const val TAIL_LINES = 3

    /**
     * Composes the assembly set as tools/build_game.sh does ("staging assemblies").
     *
     * [sources] in order, and later ones do not overwrite earlier ones: the class library and
     * the Android engine win over the game's copies of the same names, which is the point.
     * [packages] is different: those were compiled here for Android and replace the game's
     * desktop build of the same name (the Input System), or are new (the port's own assembly).
     */
    private fun stageAssemblies(sources: List<File>, packages: File, out: File): String {
        out.deleteRecursively()
        out.mkdirs()
        val counts = IntArray(sources.size)
        for ((i, source) in sources.withIndex()) {
            for (dll in source.listFiles().orEmpty()) {
                if (!dll.isFile || !dll.name.endsWith(".dll")) continue
                val dst = File(out, dll.name)
                if (dst.exists()) continue
                dll.copyTo(dst)
                counts[i]++
            }
        }
        var replaced = 0
        var added = 0
        for (dll in packages.listFiles().orEmpty()) {
            if (!dll.isFile || !dll.name.endsWith(".dll")) continue
            val dst = File(out, dll.name)
            if (dst.exists()) replaced++ else added++
            dll.copyTo(dst, overwrite = true)
        }
        if (out.list().isNullOrEmpty()) throw IOException("no assemblies were staged into $out")
        return "${counts[0]} class library, ${counts[1]} facades, ${counts[2]} engine, " +
            "${counts[3]} from the game, $replaced rebuilt for Android, $added ours"
    }

    /**
     * Makes Unity's il2cpp runnable by the .NET in this app.
     *
     * It ships self-contained: a private CoreCLR, native hosts, and a deps.json pinning both to
     * linux-x64. None of that is needed, il2cpp.dll is portable IL, and the private
     * System.Private.CoreLib has to go: it is version-locked to the runtime it shipped with,
     * and left in place a runtime can pick it up instead of its own.
     *
     * Done in place, once, marked so a re-run is free.
     */
    private fun prepareTool(deploy: File) {
        val marker = File(deploy, ".mousedroid-prepared")
        if (marker.isFile) return

        val doomed = listOf(
            "System.Private.CoreLib.dll", "libcoreclr.so", "libclrjit.so", "libclrgc.so",
            "libhostfxr.so", "libhostpolicy.so", "libmscordaccore.so", "libmscordbi.so",
            "libcoreclrtraceptprovider.so", "createdump", "il2cpp", "il2cpp-compile",
        )
        for (name in doomed) File(deploy, name).delete()
        for (f in deploy.listFiles().orEmpty()) {
            val n = f.name
            if (n.endsWith(".deps.json") || n.endsWith(".pdb") ||
                (n.startsWith("libSystem.") && n.endsWith(".so"))
            ) f.delete()
        }
        marker.writeText("")
    }
}
