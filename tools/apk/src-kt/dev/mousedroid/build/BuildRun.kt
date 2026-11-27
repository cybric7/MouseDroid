// BuildRun — the on-phone build: one stage after another, each skipped when its result is
// already on the phone. BuildActivity is the screen that shows it.
// (SilksongAndroid's SetupActivity is the model; this is the small version of it.)
//
// It belongs to the process, not to the screen: a download of two gigabytes must not start
// again because the player looked at another app and Android recycled the activity.
//
// Two halves. The foundation: a compiler, .NET and Unity's files end up on the phone and are
// each proven to work. Then the game's CODE is built from the player's own game files, the
// way tools/build_game.sh does it on a PC: the Input System and the port's own assembly are
// compiled, the assemblies staged and patched, il2cpp turns them into C++, and that is
// compiled into libil2cpp.so and installed where the game activity looks for it
// (BuildInstallation). Last, the game's DATA: the PC's own Python tools run under a fetched
// Python and turn the player's Windows files into what the Android player reads (DataBuild).

package dev.mousedroid.build

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.mousedroid.launcher.FreeSpace
import dev.mousedroid.launcher.GameFiles
import dev.mousedroid.launcher.LauncherLog
import dev.mousedroid.shell.GameCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

object BuildRun {

    /** What the screen shows. Read and written on the main thread only. */
    val lines = ArrayList<String>()
    var step = ""
        private set
    var detail = ""
        private set
    /** 0..1, or -1 while the size of the current step is not known. */
    var fraction = 0f
        private set
    var running = false
        private set
    /** Called on the main thread whenever any of the above changed. */
    var listener: (() -> Unit)? = null
    /** Set when a build ends well: the build screen then offers to free what the game no longer needs. */
    var offerFreeSpace = false

    private const val MAX_LINES = 400
    private val main = Handler(Looper.getMainLooper())
    // Not Dispatchers.Main: the APK is put together by hand from dex files, without the
    // META-INF/services entries the coroutine library finds its Android main dispatcher by.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    fun start(context: Context) {
        if (running) return
        val app = context.applicationContext
        running = true
        lines.clear()
        show("Starting", "", -1f)
        job = scope.launch {
            val t0 = System.currentTimeMillis()
            val end = try {
                stages(app)
                // The game files are not needed to play from here on (launcher/FreeSpace.java).
                FreeSpace.recordBuilt(app, GameFiles.current(app))
                "Done in ${secs(t0)}. Play now starts the game built on this phone."
            } catch (e: CancellationException) {
                "Stopped. Start again to carry on from here."
            } catch (t: Throwable) {
                LauncherLog.log("Build setup failed", t)
                "Failed: ${LauncherLog.describe(t)}"
            }
            LauncherLog.log("build: $end")
            main.post {
                running = false
                append(end)
                step = end; detail = ""; fraction = if (end.startsWith("Done")) 1f else 0f
                if (end.startsWith("Done")) offerFreeSpace = true
                listener?.invoke()
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    // ── the stages ─────────────────────────────────────────────────────────────────────────

    private suspend fun stages(context: Context) {
        val toolchain = Toolchain.rootFor(context)
        val unity = UnityFetcher.rootFor(context)

        // 1. Before anything is downloaded: will this phone run a program the app wrote itself?
        show("Checking this phone", "can it run a downloaded compiler?", -1f)
        if (!Toolchain.canExecute(toolchain)) {
            throw java.io.IOException(
                "this phone will not run programs the app downloads, so it cannot build the game",
            )
        }
        log("Phone check: it runs programs from the app's own storage")

        // 2. A C++ compiler: Termux's clang and lld, and the Android NDK's headers and libraries.
        if (ToolchainFetcher.isPresent(toolchain)) {
            log("Compiler: already here")
        } else {
            val t0 = System.currentTimeMillis()
            ToolchainFetcher.fetch(toolchain).collect { show(it.step, it.detail, it.fraction) }
            log("Compiler: fetched and tested in ${secs(t0)} (${mb(toolchain)} MB)")
        }
        val clang = Toolchain.exec(
            listOf(ToolchainFetcher.clang(toolchain).absolutePath, "--version"),
            env = Toolchain.environment(toolchain),
        )
        log("  " + clang.output.lineSequence().firstOrNull().orEmpty())
        log("  test library: ${File(toolchain, "verify/libprobe.so").length()} bytes, arm64")

        // 3. .NET: the runtime is in the APK, its class library is unpacked once.
        if (MonoRuntime.isPresent(context)) {
            log(".NET: already unpacked")
        } else {
            val t0 = System.currentTimeMillis()
            MonoRuntime.stage(context).collect { show(it.step, it.detail, it.fraction) }
            log(".NET: class library unpacked in ${secs(t0)} (${mb(MonoRuntime.bclDir(context))} MB)")
        }

        // 4. Unity's own files, from Unity's servers.
        if (UnityFetcher.isPresent(unity)) {
            log("Unity ${UnityFetcher.UNITY_VERSION}: already here")
        } else {
            val t0 = System.currentTimeMillis()
            UnityFetcher.fetch(unity).collect { show(it.step, it.detail, it.fraction) }
            log("Unity ${UnityFetcher.UNITY_VERSION}: fetched in ${secs(t0)}")
        }
        log("  il2cpp + class library ${mb(UnityFetcher.editorDir(unity))} MB, " +
            "Android player ${mb(UnityFetcher.androidDir(unity))} MB, " +
            "Input System ${mb(UnityFetcher.packageDir(unity))} MB")

        // 4b. Only in the APK that carries no engine (NO_GAME=1): Unity's libraries copied to
        //     where Android loads code from, and Unity's Java classes converted to dex. Both
        //     come out of the Unity files above and need nothing of the game, so they are
        //     done before the long part.
        if (!GameCode.engineInApk(context)) {
            if (EngineInstall.isCurrent(context, unity)) {
                log("Unity's engine libraries: already installed")
            } else {
                show("Installing Unity's engine", "libunity.so, libmain.so", -1f)
                EngineInstall.install(context, unity)
                log("Unity's engine libraries: installed (${mb(GameCode.engineDir(context))} MB)")
            }
            if (UnityDex.isBuilt(context, unity)) {
                log("Unity's Java classes: already converted")
            } else {
                show("Converting Unity's Java classes", "classes.jar to dex", -1f)
                val t0 = System.currentTimeMillis()
                UnityDex.build(context, unity)
                log("Unity's Java classes: converted in ${secs(t0)} (${GameCode.unityDex(context).length() / 1024} KB)")
            }
        }

        // 5. Prove .NET by running Unity's il2cpp under it. Asking for its help text loads the
        //    program and a good part of the class library, and its answer comes back down the
        //    same channel a real conversion will use.
        val checked = File(context.filesDir, "mono-il2cpp-checked")
        val il2cpp = UnityFetcher.il2cppDll(unity)
        if (checked.isFile && checked.readText() == stamp(il2cpp)) {
            log(".NET check: il2cpp already ran on this phone")
        } else {
            show("Checking .NET", "running Unity's il2cpp", -1f)
            val t0 = System.currentTimeMillis()
            val out = ArrayList<String>()
            val result = MonoRuntime.exec(context, il2cpp, listOf("--help"), cwd = il2cpp.parentFile) {
                if (out.size < 4 && it.isNotBlank()) out += it
            }
            for (l in out) log("  il2cpp: $l")
            if (!result.ok || !result.output.contains("--convert-to-cpp")) {
                throw java.io.IOException("il2cpp did not run under .NET (exit ${result.code}): " +
                    result.output.trim().lines().lastOrNull().orEmpty())
            }
            checked.writeText(stamp(il2cpp))
            log(".NET check: il2cpp ran (exit 0, ${result.output.lines().size} lines) in ${secs(t0)}")
        }

        gameCode(context, toolchain, unity)
        gameData(context, toolchain, unity)
    }

    /**
     * The game's data, from the player's own game files: data.unity3d and the bundles
     * converted for Android and Vulkan, data.apk put together, the sound banks copied.
     * tools/data-port and tools/apk/make_data.py, on the phone.
     */
    private suspend fun gameData(context: Context, toolchain: File, unity: File) {
        val root = Il2cppConverter.rootFor(context)
        // The code needs only the game's assemblies; this needs the rest of it as well.
        val game = GameFiles.current(context) ?: throw java.io.IOException(
            "the game's code is built, but its data needs the whole game on this phone: finish the " +
                "download on the launcher's first screen (\"Game files\"), or choose the complete folder.",
        )
        if (DataBuild.isCurrent(context, root, game)) {
            log("Game data: already made for these game files")
            return
        }

        // 11. Python, which the data tools are written in.
        if (ToolchainFetcher.pythonPresent(toolchain)) {
            log("Python: already here")
        } else {
            val t0 = System.currentTimeMillis()
            ToolchainFetcher.fetchPython(toolchain).collect { show(it.step, it.detail, it.fraction) }
            log("Python: fetched and tested in ${secs(t0)}")
        }
        log("  " + runCatching { File(toolchain, "python-verified").readLines().first() }.getOrDefault("?"))

        // 12. Shaders, data.unity3d, bundles, data.apk, sound banks.
        val t0 = System.currentTimeMillis()
        DataBuild.build(context, toolchain, unity, root, game) { log(it) }
            .collect { show(it.step, it.detail, it.fraction) }
        log("Game data: ready in ${secs(t0)}")
    }

    /**
     * The game's code, from the player's own game files to an installed libil2cpp.so.
     * tools/build_game.sh, on the phone.
     */
    private suspend fun gameCode(context: Context, toolchain: File, unity: File) {
        val root = Il2cppConverter.rootFor(context).apply { mkdirs() }
        val pkg = BuildInstallation.pkgDir(context)

        // 6. The game's own assemblies. They are the player's, never in the APK.
        val managed = GameFiles.managedDir(context) ?: throw java.io.IOException(
            "the game's files are not on this phone yet. Get them first: \"Game files\" on the " +
                "launcher's first screen (download them from Steam, or choose the folder you copied over).",
        )
        log("Game code: ${managed.listFiles()?.count { it.name.endsWith(".dll") } ?: 0} assemblies in $managed")

        // 7. A C# compiler (Roslyn), then the two assemblies that are compiled here.
        if (PackageCompiler.roslynPresent(root)) {
            log("C# compiler: already here")
        } else {
            val t0 = System.currentTimeMillis()
            show("Fetching the C# compiler", "Roslyn, from nuget.org", 0f)
            PackageCompiler.stageRoslyn(root) { done, total ->
                show("Fetching the C# compiler", "${done / 1024} of ${total / 1024} KB", done.toFloat() / total)
            }
            log("C# compiler: fetched in ${secs(t0)} (${mb(PackageCompiler.roslynDir(root))} MB)")
        }
        if (PackageCompiler.inputSystemPresent(root)) {
            log("Input System: already compiled")
        } else {
            val t0 = System.currentTimeMillis()
            PackageCompiler.compileInputSystem(unity, managed, context, root)
                .collect { show(it.step, it.detail, it.fraction) }
            log("Input System: compiled for Android in ${secs(t0)} " +
                "(${File(PackageCompiler.outputDir(root), PackageCompiler.INPUT_SYSTEM).length()} bytes)")
        }
        if (PackageCompiler.compatPresent(root, context.assets)) {
            log("The port's own code: already compiled")
        } else {
            val t0 = System.currentTimeMillis()
            PackageCompiler.compileCompat(unity, managed, context, root)
                .collect { show(it.step, it.detail, it.fraction) }
            log("The port's own code: compiled in ${secs(t0)} " +
                "(${File(PackageCompiler.outputDir(root), PackageCompiler.COMPAT).length()} bytes)")
        }

        // 8. Stage, patch, convert to C++. Skipped only when a finished conversion was made
        //    from exactly these inputs.
        val signature = Il2cppConverter.inputSignature(unity, managed, root, context.assets)
        if (Il2cppConverter.isCurrent(root, signature)) {
            log("C++ conversion: already done for this code")
        } else {
            val t0 = System.currentTimeMillis()
            Il2cppConverter.convert(unity, managed, context, root, signature)
                .collect { show(it.step, it.detail, it.fraction) }
            log("C++ conversion: ${Il2cppConverter.cppDir(root).list()?.size ?: 0} files, metadata " +
                "${Il2cppConverter.metadata(root).length()} bytes, in ${secs(t0)}")
        }

        // 9. Compile and link.
        var compiled = false
        if (NativeBuild.isCurrent(root, signature, context.assets)) {
            log("Native compile: already done for this code")
        } else {
            val t0 = System.currentTimeMillis()
            NativeBuild.build(unity, toolchain, root, context, signature)
                .collect { show(it.step, it.detail, it.fraction) }
            log("Native compile: libil2cpp.so, ${NativeBuild.output(root).length() / 1024 / 1024} MB, in ${secs(t0)}")
            compiled = true
        }

        // 10. Into app storage, where the game activity finds it (and Android will load it).
        if (!compiled && BuildInstallation.isCurrent(pkg, signature)) {
            log("Installed: already")
        } else {
            show("Installing the built code", "", -1f)
            BuildInstallation.install(pkg, NativeBuild.output(root), Il2cppConverter.dataDir(root), signature)
            log("Installed: ${BuildInstallation.library(pkg)}")
        }
    }

    /** Changes when the file does, so a new il2cpp is checked again. */
    private fun stamp(f: File) = "${f.length()} ${f.lastModified()}"

    private fun secs(since: Long): String {
        val s = (System.currentTimeMillis() - since) / 1000
        return if (s >= 60) "${s / 60} min ${s % 60} s" else "$s s"
    }

    private fun mb(dir: File): Long =
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } / 1024 / 1024

    // ── reporting, from any thread ─────────────────────────────────────────────────────────

    private fun log(line: String) {
        LauncherLog.log("build: $line")
        main.post { append(line); listener?.invoke() }
    }

    private fun append(line: String) {
        lines.add(line)
        while (lines.size > MAX_LINES) lines.removeAt(0)
    }

    private var lastStep = ""

    private fun show(step: String, detail: String, fraction: Float) {
        // Each new step goes in the log once; its progress only moves the bar.
        if (step != lastStep) { lastStep = step; LauncherLog.log("build: $step") }
        main.post {
            if (step != this.step) append(step)
            this.step = step; this.detail = detail; this.fraction = fraction
            listener?.invoke()
        }
    }
}
