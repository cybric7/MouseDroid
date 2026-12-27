// DataBuild — the game's DATA made on the phone, from the player's own game files: what
// tools/data-port/retarget_data.py, retarget_bundles.py and tools/apk/make_data.py do on a PC.
//
//   MOUSE_Data/data.unity3d (Windows, D3D11)   ->  <ext files>/build/image/data.unity3d (Android, Vulkan)
//   StreamingAssets/aa/StandaloneWindows64     ->  <ext files>/aa/StandaloneWindows64   (1,255 bundles)
//   the image + il2cpp metadata + small files  ->  <ext files>/data.apk                 (what the engine opens)
//   StreamingAssets/Audio                      ->  <ext files>/Audio                    (Wwise's banks, copied)
//
// The tools are not reimplemented: they are Python, and the same files run here under the
// Python that ToolchainFetcher brings (assets/ondevice/pytools.zip holds them with UnityPy and
// the stand-ins of tools/ondevice/pyshim for the compiled modules a phone has no build of). The
// shader compiler behind them (HLSLcc + glslang, tools/shader-port/native) is in the APK as
// lib/arm64-v8a/libunityvk.so, and liblz4 as libmouselz4.so. Run on a PC the same way (no
// compiled helper, the lz4 stand-in), the tools write the very bytes the PC pipeline writes.
//
// Each step leaves a note of what it was made from beside its result and is skipped while
// that still holds; a step that was cut off starts again (the bundles carry on where they were).

package dev.mousedroid.build

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

object DataBuild {

    data class Progress(val step: String, val fraction: Float, val detail: String = "")

    private const val TOOLS_ASSET = "ondevice/pytools.zip"
    private const val BUNDLES = "StreamingAssets/aa/StandaloneWindows64"

    // ── where things are ───────────────────────────────────────────────────────────────────

    private fun ext(context: Context): File = context.getExternalFilesDir(null)!!

    /** The Python tools, unpacked from the APK. Internal storage: Python writes its bytecode beside them. */
    fun toolsDir(context: Context): File = File(context.filesDir, "pytools")

    /**
     * Converted shader programs, by content: about 9,300 folders of small files. Internal
     * storage, which is quicker at that than the shared kind, and nothing here is large.
     */
    fun shaderCache(context: Context): File = File(context.filesDir, "shadercache")

    fun image(root: File): File = File(root, "image/data.unity3d")
    fun bundlesDir(context: Context): File = File(ext(context), "aa/StandaloneWindows64")
    fun dataApk(context: Context): File = File(ext(context), "data.apk")
    fun audioDir(context: Context): File = File(ext(context), "Audio")

    private fun note(of: File) = File(of.parentFile, of.name + ".from")
    private fun read(f: File) = runCatching { f.readText() }.getOrNull()

    // ── the tools ──────────────────────────────────────────────────────────────────────────

    /**
     * Names the tools this APK carries: the Python files and the two native programs. Part of
     * every step's note, so an app update that changes how data is converted converts again.
     */
    fun toolsSignature(context: Context): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        context.assets.open(TOOLS_ASSET).use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        val lib = File(context.applicationInfo.nativeLibraryDir)
        for (name in listOf("libunityvk.so", "libmouselz4.so")) {
            val f = File(lib, name)
            if (!f.isFile) throw IOException("this app was built without $name, so it cannot convert the game's data")
            md.update("$name ${f.length()}".toByteArray())
        }
        return md.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    /** Unpacks the tools when the APK's are not the ones on disk. */
    private fun stageTools(context: Context, signature: String): File {
        val dir = toolsDir(context)
        val mark = File(dir, ".from")
        if (read(mark) == signature) return dir
        dir.deleteRecursively()
        dir.mkdirs()
        ZipInputStream(context.assets.open(TOOLS_ASSET).buffered()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                val out = File(dir, e.name)
                if (!out.canonicalPath.startsWith(dir.canonicalPath + File.separator)) throw IOException("bad entry ${e.name}")
                if (e.isDirectory) { out.mkdirs(); continue }
                out.parentFile?.mkdirs()
                out.outputStream().use { zip.copyTo(it) }
            }
        }
        mark.writeText(signature)
        return dir
    }

    private fun environment(context: Context, toolchain: File, tools: File): Map<String, String> {
        val lib = context.applicationInfo.nativeLibraryDir
        return ToolchainFetcher.pythonEnvironment(toolchain) + mapOf(
            // The stand-ins first: they answer for lz4, brotli and PIL.
            "PYTHONPATH" to "${File(tools, "pyshim").absolutePath}:${File(tools, "site").absolutePath}",
            "MOUSE_LZ4" to "$lib/libmouselz4.so",
            "MOUSE_UNITYVK" to "$lib/libunityvk.so",
            // Keep the finished programs only, not the DXBC / GLSL / SPIR-V on the way (1.7 GB of 1.8).
            "MOUSE_SLIM_CACHE" to "1",
            "PKG" to context.packageName,
        )
    }

    // ── what is still to do ────────────────────────────────────────────────────────────────

    private fun stampOf(f: File) = "${f.length()}.${f.lastModified()}"

    private fun imageStamp(tools: String, source: File) = "$tools data ${stampOf(source)}"

    private fun bundlesStamp(tools: String, source: File): String {
        var n = 0; var bytes = 0L
        source.listFiles()?.forEach { if (it.name.endsWith(".bundle")) { n++; bytes += it.length() } }
        // The catalog beside them has every bundle's checksum, so an update that leaves their
        // number and size as they were shows there.
        val catalog = File(source.parentFile, "catalog.bin")
        val sum = if (catalog.isFile) ToolchainFetcher.sha256(catalog).take(16) else "-"
        return "$tools bundles $n $bytes $sum"
    }

    /** The package's note also names the package itself: one pushed from a PC over it is not ours. */
    private fun apkStamp(image: String, bundles: String, apk: File) = "$image | $bundles | ${stampOf(apk)}"

    /** Whether everything is made from [game] with this APK's tools: nothing to do. */
    fun isCurrent(context: Context, root: File, game: File): Boolean {
        val tools = runCatching { toolsSignature(context) }.getOrNull() ?: return false
        val data = File(game, "MOUSE_Data")
        val i = imageStamp(tools, File(data, "data.unity3d"))
        val b = bundlesStamp(tools, File(data, BUNDLES))
        val apk = dataApk(context)
        // Not the converted image: data.apk's note names the image it was packed from, and the
        // image itself may have been deleted to free space (launcher/FreeSpace.java).
        return read(File(bundlesDir(context), ".from")) == b &&
            apk.isFile && read(note(apk)) == apkStamp(i, b, apk) &&
            audioCurrent(File(data, "StreamingAssets/Audio"), audioDir(context))
    }

    private fun audioCurrent(from: File, to: File): Boolean = staleAudio(from, to).isEmpty()

    /** The sound files that are not in [to], or were copied there from another version of the game. */
    private fun staleAudio(from: File, to: File): List<File> {
        if (!from.isDirectory) return emptyList()
        val made = audioNote(to)
        return from.walkTopDown().filter { it.isFile }.filter {
            val path = it.relativeTo(from).path
            File(to, path).length() != it.length() || made[path] != stampOf(it)
        }.toList()
    }

    /** What each sound file was copied from. Its length alone does not say: an update can keep it. */
    private fun audioNote(to: File): Map<String, String> = read(note(to)).orEmpty().lineSequence()
        .filter { '\t' in it }.associate { it.substringBefore('\t') to it.substringAfter('\t') }

    /** Copies what is stale and notes it, also when it is stopped half way: the rest is for the next time. */
    private suspend fun copyAudio(from: File, to: File, onProgress: (Long, Long) -> Unit): Int {
        val files = staleAudio(from, to)
        val total = files.sumOf { it.length() }.coerceAtLeast(1)
        val made = audioNote(to).toMutableMap()
        var copied = 0L
        to.mkdirs()
        try {
            for (f in files) {
                coroutineContext.ensureActive()
                val path = f.relativeTo(from).path
                val out = File(to, path)
                out.parentFile?.mkdirs()
                val part = File(out.parentFile, out.name + ".part")
                val stamp = stampOf(f)
                f.inputStream().use { input -> part.outputStream().use { input.copyTo(it, 1 shl 20) } }
                if (!part.renameTo(out)) throw IOException("could not move $part to $out")
                made[path] = stamp
                copied += f.length()
                onProgress(copied, total)
            }
        } finally {
            note(to).writeText(made.entries.joinToString("") { "${it.key}\t${it.value}\n" })
        }
        return files.size
    }

    // ── the build ──────────────────────────────────────────────────────────────────────────

    /**
     * Makes whatever of the data is missing or stale. [game] is the game's folder (the one with
     * MOUSE.exe), [root] the build folder the code half left its il2cpp metadata in, [unity]
     * the fetched Unity files. [log] gets the lines worth keeping.
     */
    fun build(
        context: Context, toolchain: File, unity: File, root: File, game: File, log: (String) -> Unit,
    ): Flow<Progress> = channelFlow {
        val data = File(game, "MOUSE_Data")
        val sourceImage = File(data, "data.unity3d")
        val sourceBundles = File(data, BUNDLES)
        val resources = File(UnityFetcher.androidDir(unity), "Data/Resources/unity default resources")
        val metadata = File(Il2cppConverter.dataDir(root), "Metadata/global-metadata.dat")
        for ((what, f) in listOf(
            "the game's data.unity3d" to sourceImage, "the game's bundles" to sourceBundles,
            "Unity's default resources" to resources, "the built code's metadata" to metadata,
        )) if (!f.exists()) throw IOException("the data build needs $what, which is not at $f")

        send(Progress("Preparing the data tools", -1f, ""))
        val sig = toolsSignature(context)
        val tools = stageTools(context, sig)
        val env = environment(context, toolchain, tools)
        val python = ToolchainFetcher.python(toolchain).absolutePath
        val cache = shaderCache(context).apply { mkdirs() }
        val logFile = File(root, "data.log")
        logFile.writeText("")

        /** Runs one of the tools; every line goes to data.log, and to [onLine]. */
        suspend fun run(script: String, args: List<String>, extra: Map<String, String>, onLine: (String) -> Unit) {
            val t0 = System.currentTimeMillis()
            logFile.appendText("### $script ${args.joinToString(" ")}\n")
            val result = Toolchain.exec(
                listOf(python, File(tools, script).absolutePath) + args, cwd = root, env = env + extra,
            ) { line ->
                logFile.appendText(line + "\n")
                onLine(line)
            }
            logFile.appendText("### exit ${result.code} after ${(System.currentTimeMillis() - t0) / 1000} s\n")
            if (!result.ok) {
                val lines = result.output.trim().lines()
                val why = lines.lastOrNull { it.isNotBlank() } ?: "exit ${result.code}"
                throw IOException("$script failed (exit ${result.code}): ${why.trim().take(300)}  [${File(root, "data.log")}]")
            }
        }

        // 1. data.unity3d: every file stamped Android, every shader converted to Vulkan.
        val img = image(root)
        val imgStamp = imageStamp(sig, sourceImage)
        // Packed already, with bundles that are still current: data.apk holds the image, so one
        // deleted to free space (launcher/FreeSpace.java) need not be converted again.
        val packed = dataApk(context).let { it.isFile && read(note(it)) == apkStamp(imgStamp, bundlesStamp(sig, sourceBundles), it) } &&
            read(File(bundlesDir(context), ".from")) == bundlesStamp(sig, sourceBundles)
        if (img.isFile && read(note(img)) == imgStamp) {
            log("Game data: data.unity3d already converted")
        } else if (packed) {
            log("Game data: data.unity3d already converted and packed into data.apk")
        } else {
            val t0 = System.currentTimeMillis()
            needSpace(img.parentFile ?: root, sourceImage.length() + (256L shl 20), "the converted data.unity3d")
            note(img).delete()
            img.parentFile?.mkdirs()
            val part = File(img.parentFile, "data.unity3d.part")
            val step = "Converting the game's data"
            send(Progress(step, -1f, "reading data.unity3d (${sourceImage.length() shr 20} MB)"))
            run("tools/data-port/retarget_data.py", listOf(sourceImage.absolutePath, part.absolutePath, cache.absolutePath), emptyMap()) { line ->
                val text = line.trim()
                when {
                    text.startsWith("planned in") || text.startsWith("shaders done") || text.startsWith("wrote ") ||
                        text.contains("programs:") || text.contains("FAILED") || text.contains("dropped") -> log("  $text")
                }
                trySend(Progress(step, -1f, text.take(90)))
            }
            if (!part.renameTo(img)) throw IOException("could not move $part to $img")
            note(img).writeText(imgStamp)
            log("Game data: data.unity3d converted in ${secs(t0)} (${img.length() shr 20} MB)")
        }

        // 2. The Addressables bundles, to where the catalog will say they are.
        val out = bundlesDir(context)
        val done = File(out, ".from")
        val started = File(out, ".building")
        val bStamp = bundlesStamp(sig, sourceBundles)
        if (read(done) == bStamp) {
            log("Game data: bundles already converted")
        } else {
            val t0 = System.currentTimeMillis()
            // Bundles from another run of the tools (or from a PC) are not carried on from.
            if (read(started) != bStamp) out.deleteRecursively()
            needSpace(out.parentFile ?: out, sizeOf(sourceBundles) - sizeOf(out) + (256L shl 20), "the converted bundles")
            out.mkdirs()
            done.delete()
            started.writeText(bStamp)
            val step = "Converting the game's bundles"
            send(Progress(step, -1f, ""))
            val count = Regex("^(\\d+)/(\\d+) ")
            run("tools/data-port/retarget_bundles.py", listOf(sourceBundles.absolutePath, out.absolutePath, cache.absolutePath), emptyMap()) { line ->
                val text = line.trim()
                val m = count.find(text)
                if (m != null) {
                    trySend(Progress(step, m.groupValues[1].toFloat() / m.groupValues[2].toFloat(), "${m.groupValues[1]} of ${m.groupValues[2]}"))
                } else {
                    if (text.startsWith("planned in") || text.startsWith("done in") || text.contains("programs:") ||
                        text.contains("bundles,")) log("  $text")
                    trySend(Progress(step, -1f, text.take(90)))
                }
            }
            done.writeText(bStamp)
            started.delete()
            log("Game data: ${out.list()?.count { it.endsWith(".bundle") } ?: 0} bundles converted in ${secs(t0)} (${sizeOf(out) shr 20} MB)")
        }

        // 3. data.apk: the image, the metadata of the code built here, the catalog pointed at
        //    the bundles (with their new checksums), boot files. Stored, not compressed.
        val apk = dataApk(context)
        if (apk.isFile && read(note(apk)) == apkStamp(imgStamp, bStamp, apk)) {
            log("Game data: data.apk already made")
        } else {
            val t0 = System.currentTimeMillis()
            needSpace(apk.parentFile ?: root, img.length() + (300L shl 20) - apk.length(), "data.apk")
            note(apk).delete()
            val step = "Packing the game's data"
            send(Progress(step, -1f, "checksums of the bundles, then data.apk"))
            run("tools/apk/make_data.py", listOf(apk.absolutePath), mapOf(
                "MOUSE_GAME_DATA" to data.absolutePath,
                "MOUSE_UNITY_ANDROID" to UnityFetcher.androidDir(unity).absolutePath,
                "MOUSE_WORK" to root.absolutePath,
                "MOUSE_BUNDLES" to out.absolutePath,
            )) { line ->
                val text = line.trim()
                if (text.startsWith("catalog:") || text.startsWith("CRCs:") || text.contains("data.apk:") ||
                    text.contains("occurs")) log("  $text")
                trySend(Progress(step, -1f, text.take(90)))
            }
            if (!apk.isFile) throw IOException("make_data.py ended without writing $apk")
            note(apk).writeText(apkStamp(imgStamp, bStamp, apk))
            log("Game data: data.apk made in ${secs(t0)} (${apk.length() shr 20} MB)")
        }

        // 4. The sound banks: Wwise reads them as plain files, from a folder of the app's.
        val audioFrom = File(data, "StreamingAssets/Audio")
        val audioTo = audioDir(context)
        if (!audioFrom.isDirectory) {
            log("Sound banks: none in the game's folder (${audioFrom.name} is missing); the game will be silent")
        } else if (audioCurrent(audioFrom, audioTo)) {
            log("Sound banks: already copied")
        } else {
            val t0 = System.currentTimeMillis()
            // A changed file is written beside the old one before it takes its place.
            needSpace(audioTo.parentFile ?: audioTo, sizeOf(audioFrom) - sizeOf(audioTo) + (128L shl 20), "the sound banks")
            val step = "Copying the sound banks"
            var bytes = 0L
            val files = copyAudio(audioFrom, audioTo) { copied, total ->
                bytes = total
                trySend(Progress(step, copied.toFloat() / total, "${copied shr 20} of ${total shr 20} MB"))
            }
            log("Sound banks: $files files copied in ${secs(t0)} (${bytes shr 20} MB)")
        }
        send(Progress("Game data ready", 1f, ""))
    }.flowOn(Dispatchers.IO)

    private fun needSpace(where: File, bytes: Long, what: String) {
        where.mkdirs()
        val free = where.usableSpace
        if (bytes > 0 && free < bytes) {
            throw IOException("not enough free space for $what: ${bytes shr 20} MB needed, ${free shr 20} MB free")
        }
    }

    private fun sizeOf(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun secs(since: Long): String {
        val s = (System.currentTimeMillis() - since) / 1000
        return if (s >= 60) "${s / 60} min ${s % 60} s" else "$s s"
    }
}
