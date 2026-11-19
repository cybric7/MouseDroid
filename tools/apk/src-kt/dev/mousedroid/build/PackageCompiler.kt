// Ported from SilksongAndroid (MIT): src/SilksongLauncher.Launcher/app/src/main/kotlin/dev/silksong/launcher/PackageCompiler.kt
//
// PackageCompiler — the C# compiles of the build, on the phone:
//
//   Unity.InputSystem.dll    Unity's Input System 1.19.0, rebuilt for Android. The game ships the
//                            Windows build, where Android's devices are compiled out
//                            (tools/packages/build_inputsystem.py is the PC twin of [compileInputSystem]
//                            and says what goes wrong without it).
//   MouseDroid.Compat.dll    this port's own code: stand-ins for desktop-only APIs, the on-screen
//                            gamepad, the UI fixes (tools/compat/*.cs, shipped in the APK as
//                            assets/ondevice/compat; PC twin: tools/compat/build_compat.py).
//
// Both are compiled exactly as the PC does it: same sources, same defines, same references in
// the same order. Anything that differs here shows up later as a game that behaves differently
// from the one the PC builds, which is the hardest kind of bug to trace back.
//
// The compiler is Roslyn, from NuGet rather than from Unity's editor archive: Microsoft
// publishes it as an ordinary package, and the five files a C# compile needs come to 9.6 MB.
// It is IL, and runs under the .NET that MonoRuntime hosts.

package dev.mousedroid.build

import android.content.Context
import android.content.res.AssetManager
import dev.mousedroid.launcher.LauncherLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipInputStream

object PackageCompiler {

    data class Progress(val step: String, val fraction: Float, val detail: String = "")

    const val INPUT_SYSTEM = "Unity.InputSystem.dll"
    const val COMPAT = "MouseDroid.Compat.dll"

    /** The compiled assemblies, which replace (Input System) or join (Compat) the game's own. */
    fun outputDir(root: File): File = File(root, "packages")

    // ── Roslyn ─────────────────────────────────────────────────────────────

    private const val ROSLYN_VERSION = "4.12.0"
    private const val ROSLYN_URL =
        "https://api.nuget.org/v3-flatcontainer/microsoft.net.compilers.toolset/" +
            "$ROSLYN_VERSION/microsoft.net.compilers.toolset.$ROSLYN_VERSION.nupkg"

    /**
     * What a working csc needs, out of the 21.7 MB package. The rest is Visual Basic, the
     * MSBuild tasks, a .NET Framework copy of everything and a dozen languages of messages.
     * Each file is pinned: a compiler is the last thing to take on trust from a download.
     */
    private val ROSLYN_FILES = mapOf(
        "csc.dll" to "dd75244d70bbb69991d93841d06d1648170e325bd0dacbda7420340981e33dfb",
        "csc.deps.json" to "48a41d6407b8f595ceedb51d2a7122e661320370ac62615185f06bed0d485131",
        "csc.runtimeconfig.json" to "47f4a2d498df04f7ffcbd7452d6a065cc6f379e8ec4a20ffffed2da79568b0b9",
        "Microsoft.CodeAnalysis.dll" to "0a7fb1d94e0e7f46798b138caa67e5d5fb8fb98fd31b5294c917def057ab3d80",
        "Microsoft.CodeAnalysis.CSharp.dll" to "cfb5f2785c30485eda803d58fb8330d737cb07d469cd3d7bc1113d58e8d8e4bb",
    )
    private const val ROSLYN_PREFIX = "tasks/netcore/bincore/"
    private const val ROSLYN_KEPT_BYTES = 9_617_787L

    fun roslynDir(root: File) = File(root, "roslyn")

    fun roslynPresent(root: File) = ROSLYN_FILES.keys.all { File(roslynDir(root), it).length() > 0 }

    /**
     * Fetches Roslyn if it is not already here; returns csc.dll.
     *
     * The package is a zip, read as a stream rather than seeked: at 21.7 MB the whole of it
     * costs less than the ranged requests that finding its directory would take.
     */
    suspend fun stageRoslyn(root: File, onProgress: (Long, Long) -> Unit = { _, _ -> }): File {
        val dir = roslynDir(root)
        val csc = File(dir, "csc.dll")
        if (roslynPresent(root)) return csc

        dir.mkdirs()
        var seen = 0L
        ToolchainFetcher.open(ROSLYN_URL).use { raw ->
            ZipInputStream(BufferedInputStream(raw, 1 shl 16)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    if (!name.startsWith(ROSLYN_PREFIX)) continue
                    val leaf = name.removePrefix(ROSLYN_PREFIX)
                    if (leaf !in ROSLYN_FILES) continue
                    File(dir, "$leaf.part").outputStream().use { out -> zip.copyTo(out, 1 shl 16) }
                    seen += File(dir, "$leaf.part").length()
                    onProgress(seen, ROSLYN_KEPT_BYTES)
                }
            }
        }
        for ((leaf, want) in ROSLYN_FILES) {
            val part = File(dir, "$leaf.part")
            if (part.length() <= 0) throw IOException("Roslyn is incomplete: $leaf is missing from the package")
            val got = sha256(part.readBytes())
            if (got != want) {
                part.delete()
                throw IOException("Roslyn's $leaf is not the expected file (sha256 $got)")
            }
        }
        for (leaf in ROSLYN_FILES.keys) {
            val f = File(dir, leaf)
            f.delete()
            if (!File(dir, "$leaf.part").renameTo(f)) throw IOException("could not save Roslyn's $leaf")
        }
        return csc
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // ── shared ─────────────────────────────────────────────────────────────

    private fun bcl(unity: File) = UnityFetcher.classLibrary(unity)
    private fun engine(unity: File) = File(UnityFetcher.androidDir(unity), "Variations/il2cpp/Managed")

    /** Every .dll of [dir], by name: the order the PC's `sorted(os.listdir())` gives. */
    private fun dlls(dir: File): List<File> =
        dir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".dll") }.sortedBy { it.name }

    /**
     * One csc run from a response file. The argument list is thousands of paths long for the
     * Input System, which is what response files are for.
     *
     * Everything the compiler says goes to [log]; a compiler that fails with nothing on the
     * screen is the case that costs the most time, so the file is always there to read.
     */
    private suspend fun csc(
        context: Context, csc: File, root: File, name: String, out: File,
        options: List<String>, refs: List<File>, sources: List<String>,
    ) {
        out.parentFile?.mkdirs()
        // Compiled under its real file name, in a folder of its own: the compiler names the
        // assembly after the file, and the engine grants its internals to "Unity.InputSystem"
        // by that name (a "Unity.InputSystem.dll.new" is refused them, 20 errors' worth).
        val tmp = File(root, "$name.out/${out.name}")
        tmp.parentFile?.mkdirs()
        tmp.delete()
        val rsp = File(root, "$name.rsp")
        rsp.printWriter().use { w ->
            w.println("-target:library")
            w.println("-out:\"${tmp.absolutePath}\"")
            for (o in options) w.println(o)
            for (r in refs) w.println("-reference:\"${r.absolutePath}\"")
            for (f in sources) w.println("\"$f\"")
        }
        val log = File(root, "$name.log")
        val result = log.bufferedWriter().use { sink ->
            MonoRuntime.exec(context, csc, listOf("@${rsp.absolutePath}"), cwd = root) { line ->
                sink.write(line); sink.write("\n")
            }
        }
        if (!result.ok || tmp.length() <= 0) {
            tmp.delete()
            val errors = result.output.lineSequence().filter { it.contains("error CS") }.toList()
            // Not every failure is a CS diagnostic (a bad response file, a reference that is
            // not there), so without one the last thing the compiler said is quoted instead.
            val detail = errors.firstOrNull()
                ?: result.output.trim().lines().takeLast(3).joinToString(" | ").ifBlank { "exit ${result.code}" }
            throw IOException("${out.name} did not compile (${errors.size} errors): ${detail.trim().takeLast(400)}")
        }
        // Swapped in only when whole: a compile that broke off must not leave half an assembly
        // where the next stage looks for one.
        out.delete()
        if (!tmp.renameTo(out)) throw IOException("could not save ${out.name}")
    }

    // ── Unity.InputSystem ──────────────────────────────────────────────────

    /**
     * Desktop-only types MOUSE's own code references (Services.dll checks for a Switch Pro
     * controller). Compiled with their platform guard forced on so the types exist; nothing
     * registers them as device layouts on Android, since the registration call in
     * InputSystem.cs keeps its own guard.
     */
    private val FORCE_INCLUDE = listOf("Plugins/Switch/SwitchProControllerHID.cs")
    private val FORCE_GUARD = Regex("^#if UNITY_EDITOR \\|\\| UNITY_STANDALONE_WIN.*$", RegexOption.MULTILINE)

    /**
     * The defines Unity would use for an Android player build of this package: the version
     * ladder every compile gets, and the UNITY_INPUT_SYSTEM_* set from the versionDefines of
     * Unity.InputSystem.asmdef. UNITY_EDITOR is absent, which is what makes it a player build.
     * Kept identical to defines() in tools/packages/build_inputsystem.py.
     */
    private fun inputSystemDefines(): List<String> {
        val out = mutableListOf(
            "UNITY_ANDROID", "UNITY_ANDROID_API", "ENABLE_INPUT_SYSTEM", "ENABLE_IL2CPP",
            "UNITY_INPUT_SYSTEM_ENABLE_UI", "UNITY_INPUT_SYSTEM_ENABLE_PHYSICS", "UNITY_INPUT_SYSTEM_ENABLE_PHYSICS2D",
            "UNITY_INPUT_SYSTEM_ENABLE_XR", "UNITY_INPUT_SYSTEM_ENABLE_ANALYTICS", "HAS_SET_LOCAL_POSITION_AND_ROTATION",
            "UNITY_INPUT_SYSTEM_PROJECT_WIDE_ACTIONS", "UNITY_INPUT_SYSTEM_PLATFORM_SCROLL_DELTA",
            "UNITY_INPUT_SYSTEM_INPUT_MODULE_SCROLL_DELTA", "UNITY_INPUT_SYSTEM_SENDPOINTERHOVERTOPARENT",
            "UNITY_INPUT_SYSTEM_INPUT_MODULE_NAVIGATION_DEVICE_TYPE", "UNITY_INPUT_SYSTEM_PLATFORM_POLLING_FREQUENCY",
            "ENABLE_VR", "ENABLE_XR", "NET_STANDARD_2_1", "NET_STANDARD",
        )
        for (year in 2017..2023) {
            for (stream in 1..3) out += "UNITY_${year}_${stream}_OR_NEWER"
            out += "UNITY_${year}_OR_NEWER"
        }
        for (minor in 0..3) out += "UNITY_6000_${minor}_OR_NEWER"
        out += "UNITY_6000_OR_NEWER"
        return out
    }

    /** Bumped when the recipe below changes, so an assembly built the old way is rebuilt. */
    private const val INPUT_SYSTEM_RECIPE = "1"

    private fun inputSystemStamp(root: File) = File(outputDir(root), "$INPUT_SYSTEM.stamp")

    fun inputSystemPresent(root: File): Boolean =
        File(outputDir(root), INPUT_SYSTEM).length() > 0 &&
            runCatching { inputSystemStamp(root).readText() }.getOrNull() == INPUT_SYSTEM_RECIPE

    /**
     * Compiles Unity.InputSystem for Android from the package source.
     *
     * [managed] is the game's own Managed folder; one file is taken from it, UnityEngine.UI.dll
     * ("Unity.ugui" in the package's asmdef), which the engine does not carry. Handing over
     * the whole folder would put the game's assemblies in scope of a package that does not
     * depend on the game.
     */
    fun compileInputSystem(unity: File, managed: File, context: Context, root: File): Flow<Progress> = channelFlow {
        val sources = File(UnityFetcher.packageDir(unity), "InputSystem")
        if (!sources.isDirectory) throw IOException("the Input System source is missing: $sources")
        send(Progress("Compiling the Input System", -1f, "reading the sources"))
        val csc = stageRoslyn(root)

        // An .asmdef marks an assembly boundary: sources beneath a nested one belong to that
        // assembly (Plugins/InputForUI is Unity.InputSystem.ForUI, which the game ships
        // separately). Everything else is taken, Editor/ included: those files are part of
        // this assembly and guard their own editor-only content with #if UNITY_EDITOR.
        val own = File(sources, "Unity.InputSystem.asmdef")
        val nested = sources.walkTopDown()
            .filter { it.isFile && it.extension == "asmdef" && it != own }
            .map { it.parentFile!!.absolutePath + File.separator }
            .toList()
        var cs = sources.walkTopDown()
            .filter { it.isFile && it.extension == "cs" }
            .map { it.absolutePath }
            .filterNot { f -> nested.any { f.startsWith(it) } }
            .sorted()
            .toList()
        if (cs.isEmpty()) throw IOException("no sources under $sources")

        val forced = File(root, "inputsystem-forced").apply { deleteRecursively(); mkdirs() }
        for (rel in FORCE_INCLUDE) {
            val orig = File(sources, rel)
            if (!orig.isFile) throw IOException("the Input System has no $rel")
            val text = orig.readText().removePrefix("﻿")
            if (!FORCE_GUARD.containsMatchIn(text)) {
                throw IOException("$rel no longer has the platform guard this build switches on")
            }
            val copy = File(forced, orig.name)
            copy.writeText(FORCE_GUARD.replace(text, "#if true"))
            cs = cs.map { if (it == orig.absolutePath) copy.absolutePath else it }
        }

        // The class library (unityaot, the profile the player runs with), its Facades
        // (netstandard: the engine's signatures are typed through it), then the Android
        // engine. First wins. The assembly being built is not a reference to itself.
        val refs = ArrayList<File>()
        val seen = hashSetOf(INPUT_SYSTEM)
        for (dir in listOf(bcl(unity), File(bcl(unity), "Facades"), engine(unity))) {
            for (f in dlls(dir)) if (seen.add(f.name)) refs += f
        }
        refs += File(managed, "UnityEngine.UI.dll").also {
            if (!it.isFile) throw IOException("the game's files have no UnityEngine.UI.dll")
        }

        send(Progress("Compiling the Input System", -1f, "${cs.size} sources"))
        val out = File(outputDir(root), INPUT_SYSTEM)
        inputSystemStamp(root).delete()
        csc(
            context, csc, root, "inputsystem", out,
            listOf(
                "-optimize+", "-nostdlib+", "-noconfig",
                // The package sets allowUnsafeCode in its asmdef; its state buffers need it.
                "-unsafe+",
                "-langversion:9.0", "-deterministic+",
                // Somebody else's source, compiled as shipped: its warnings are not ours to read.
                "-nowarn:0169,0414,0649,3021,0067,0618",
                "-define:${inputSystemDefines().joinToString(";")}",
            ),
            refs, cs,
        )
        inputSystemStamp(root).writeText(INPUT_SYSTEM_RECIPE)
        LauncherLog.log("$INPUT_SYSTEM: ${out.length()} bytes from ${cs.size} sources, " +
            "${nested.size} nested assemblies excluded, ${refs.size} references")
        send(Progress("Input System ready", 1f, "${out.length() / 1024} KB"))
    }.flowOn(Dispatchers.IO)

    // ── MouseDroid.Compat ──────────────────────────────────────────────────

    private const val COMPAT_ASSETS = "ondevice/compat"

    private fun compatStamp(root: File) = File(outputDir(root), "$COMPAT.stamp")

    /**
     * What the Compat assembly on disk was built from: the sources in this APK and the Input
     * System it references. Updating the app changes the first, and then it is rebuilt.
     */
    private fun compatSignature(root: File, assets: AssetManager): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (name in assets.list(COMPAT_ASSETS).orEmpty().sorted()) {
            md.update(name.toByteArray())
            assets.open("$COMPAT_ASSETS/$name").use { md.update(it.readBytes()) }
        }
        val input = File(outputDir(root), INPUT_SYSTEM)
        md.update("${input.length()}:${input.lastModified()}".toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun compatPresent(root: File, assets: AssetManager): Boolean =
        File(outputDir(root), COMPAT).length() > 0 &&
            runCatching { compatStamp(root).readText() }.getOrNull() == compatSignature(root, assets)

    /**
     * Compiles MouseDroid.Compat.dll from the sources in the APK.
     *
     * The references are the short list tools/compat/build_compat.py names, not everything:
     * this assembly is referenced BY the game's patched code, so it must not reference the
     * game. UnityEngine.UI.dll is the game's own copy (the engine has none), which the UI
     * input module's types come from.
     */
    fun compileCompat(unity: File, managed: File, context: Context, root: File): Flow<Progress> = channelFlow {
        send(Progress("Compiling the port's own code", -1f, COMPAT))
        val csc = stageRoslyn(root)
        val assets = context.assets
        val src = File(root, "compat").apply { deleteRecursively(); mkdirs() }
        val cs = ArrayList<String>()
        for (name in assets.list(COMPAT_ASSETS).orEmpty().sorted()) {
            if (!name.endsWith(".cs")) continue
            val f = File(src, name)
            assets.open("$COMPAT_ASSETS/$name").use { input -> f.outputStream().use { input.copyTo(it) } }
            cs += f.absolutePath
        }
        if (cs.isEmpty()) throw IOException("this APK carries no Compat sources (assets/$COMPAT_ASSETS)")

        val input = File(outputDir(root), INPUT_SYSTEM)
        if (input.length() <= 0) throw IOException("the Input System has to be compiled first")
        val refs = listOf(
            File(bcl(unity), "mscorlib.dll"), File(bcl(unity), "System.dll"), File(bcl(unity), "System.Core.dll"),
            File(bcl(unity), "Facades/netstandard.dll"),
            File(engine(unity), "UnityEngine.CoreModule.dll"), File(engine(unity), "UnityEngine.ImageConversionModule.dll"),
            File(engine(unity), "UnityEngine.AndroidJNIModule.dll"), File(engine(unity), "UnityEngine.InputModule.dll"),
            File(engine(unity), "UnityEngine.UIModule.dll"),
            input,
            File(managed, "UnityEngine.UI.dll"),
        )
        refs.firstOrNull { !it.isFile }?.let { throw IOException("a reference of $COMPAT is missing: $it") }

        val out = File(outputDir(root), COMPAT)
        compatStamp(root).delete()
        csc(
            context, csc, root, "compat", out,
            listOf("-optimize+", "-nostdlib+", "-noconfig", "-langversion:9.0", "-deterministic+", "-unsafe+"),
            refs, cs,
        )
        compatStamp(root).writeText(compatSignature(root, assets))
        LauncherLog.log("$COMPAT: ${out.length()} bytes from ${cs.size} sources")
        send(Progress("The port's own code is ready", 1f, "${out.length() / 1024} KB"))
    }.flowOn(Dispatchers.IO)
}
