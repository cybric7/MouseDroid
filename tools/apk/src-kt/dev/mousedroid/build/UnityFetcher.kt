// Ported from SilksongAndroid (MIT): src/SilksongLauncher.Launcher/app/src/main/kotlin/dev/silksong/launcher/UnityFetcher.kt
//
// UnityFetcher — downloads Unity's redistributables, on the device, from Unity.
//
// None of this ships in the APK. Unity's engine and toolchain are Unity's to
// distribute, so each device fetches them from Unity directly, and what
// arrives is checked against a known digest before anything uses it.
//
// What differs from Silksong's: the pins are for Unity 6000.3.13f1 (MOUSE's
// version), the Android module for this version is 2.1 GB instead of 0.67 GB
// so its download resumes and only the arm64 IL2CPP player is unpacked, and
// the engine is not staged for the game yet -- the game still starts from the
// libraries the PC build put in the APK. The layout under <root> is the one
// the PC build has under .cache/unity-6000.3.13f1 (editor/, android/), so
// tools/build_game.sh reads as a description of what the next stage finds.
//
// The editor archive is streamed and not stored: it is 4.49 GB, of which about
// 100 MB is wanted, and the transfer stops once the wanted folders have gone
// past.

package dev.mousedroid.build

import dev.mousedroid.launcher.LauncherLog

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import org.apache.commons.compress.archivers.cpio.CpioArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.InflaterInputStream
import kotlin.coroutines.coroutineContext

object UnityFetcher {

    const val UNITY_VERSION = "6000.3.13f1"

    // The changeset is part of every download URL. It is the hash the player
    // reports at startup: "Version '6000.3.13f1 (8c4f11e4fb20)'".
    private const val CHANGESET = "8c4f11e4fb20"
    private const val DL = "https://download.unity3d.com/download_unity/$CHANGESET"

    // SHA-256 of the files that get used, taken from the PC build's copy of the
    // same downloads (.cache/unity-6000.3.13f1).
    private const val IL2CPP_DLL_SHA256 =
        "372c5d1a8867507d50cf8ffdcb8d0d4b4b7d22ee55a789482d7bff0181b69d7c"
    private const val IL2CPP_CONFIG_SHA256 =
        "ff94b7cba13508e13654a5f6e5b3df9788ee0969f824c770f5d4267bc9d8fbe7"
    private const val MSCORLIB_SHA256 =
        "318b78ec4dc4f912d0015f91d09159fbbb3b06435a857e04d546a239e9b2990a"
    // MOUSE's assemblies reference netstandard, which lives in the class
    // library's Facades subfolder. Without it il2cpp stops with "netstandard
    // was not resolved", so its presence is checked like the rest.
    private const val NETSTANDARD_SHA256 =
        "6c69dfd6ea1fbcb40490ea04a53291a5d9fce292b12ac306622592a284f8c811"

    /**
     * Roughly how much of the editor archive gets read before everything
     * wanted has gone past. Used only to show a progress bar, so being a
     * little wrong costs nothing: the transfer stops when the archive says to,
     * not when this number is reached. Measured on the Fold (the real count is
     * logged after each fetch).
     */
    private const val EDITOR_APPROX_BYTES = 270L * 1024 * 1024

    // The Android module is offered for Windows as an installer program and for
    // macOS as a .pkg; the .pkg is an archive plain Java can read. Its MD5 is
    // Unity's own (the download's ETag).
    private const val ANDROID_PKG_MD5 = "e8e1c18a4a5ddea1d11f9d4ec4b80d2e"
    private const val ANDROID_PKG_BYTES = 2_097_519_884L
    private const val LIBUNITY_SHA256 =
        "54392cb6796d13d459842da854e9431094d20320c65f24f07e5526fef6c6a379"
    private const val BASELIB_SHA256 =
        "cd8a347cf1c93e35588217a6625ebb39a7e813778cbfae9ac7fe404d9088dc86"

    /** Everything lands under here, and is skipped if already present. */
    fun rootFor(context: android.content.Context): File =
        File(context.getExternalFilesDir(null), "unity")

    /** Editor/Data/il2cpp and Editor/Data/MonoBleedingEdge/lib/mono/unityaot-linux (with Facades). */
    fun editorDir(root: File): File = File(root, "editor")

    /** The il2cpp build tool, run under Mono from its own folder. */
    fun il2cppDll(root: File): File = File(editorDir(root), "Editor/Data/il2cpp/build/deploy/il2cpp.dll")

    /** The class library il2cpp converts against (--dotnetprofile=unityaot-linux). */
    fun classLibrary(root: File): File =
        File(editorDir(root), "Editor/Data/MonoBleedingEdge/lib/mono/unityaot-linux")

    /** The arm64 IL2CPP player: Variations/il2cpp/{Managed, Release/{Libs,StaticLibs,Classes}}, Source. */
    fun androidDir(root: File): File = File(root, "android")

    fun engineLibs(root: File): File = File(androidDir(root), "Variations/il2cpp/Release/Libs/arm64-v8a")

    fun packageDir(root: File): File = File(root, "packages/com.unity.inputsystem")

    data class Progress(
        val step: String,
        /** 0f..1f within the current step, or -1f when the size is unknown. */
        val fraction: Float,
        val detail: String = "",
    )

    private fun editorPresent(root: File) =
        il2cppDll(root).isFile && File(classLibrary(root), "Facades/netstandard.dll").isFile

    private fun packagePresent(root: File) =
        File(packageDir(root), "InputSystem/Unity.InputSystem.asmdef").isFile

    private fun androidPresent(root: File) =
        ANDROID_REQUIRED.all { File(androidDir(root), it).isFile }

    /** True once all three pieces are on disk. */
    fun isPresent(root: File): Boolean = editorPresent(root) && packagePresent(root) && androidPresent(root)

    /**
     * Fetches whatever is missing. Safe to re-run: each piece is skipped when
     * already extracted, so an interrupted first run is resumed by running it
     * again rather than starting over.
     */
    fun fetch(root: File): Flow<Progress> = channelFlow {
        root.mkdirs()

        // Progress arrives on whatever thread is reading the socket, which is
        // not the one collecting this flow. trySend is the thread-safe way to
        // publish from there; it drops an update rather than blocking a
        // download, and the next one is along in a few megabytes.
        val report: (String, Long, Long) -> Unit = { step, done, total ->
            trySend(Progress(step, (done.toFloat() / total).coerceAtMost(1f), mb(done, total)))
        }

        if (!editorPresent(root)) {
            send(Progress("Unity IL2CPP toolchain", 0f, "connecting"))
            val t0 = System.currentTimeMillis()
            val read = fetchEditor(editorDir(root)) { done, total -> report("Unity IL2CPP toolchain", done, total) }
            LauncherLog.log(
                "Unity il2cpp + class library: read ${read / 1024 / 1024} MB of the editor archive, " +
                    "kept ${sizeOf(editorDir(root)) / 1024 / 1024} MB, ${secs(t0)}",
            )
        }

        if (!packagePresent(root)) {
            send(Progress("Unity Input System", 0f, "connecting"))
            val t0 = System.currentTimeMillis()
            fetchInputSystem(root) { done, total -> report("Unity Input System", done, total) }
            LauncherLog.log("Unity Input System $INPUTSYSTEM_VERSION: ${sizeOf(packageDir(root)) / 1024 / 1024} MB, ${secs(t0)}")
        }

        if (!androidPresent(root)) {
            send(Progress("Unity Android engine", 0f, "connecting"))
            val t0 = System.currentTimeMillis()
            fetchAndroidModule(androidDir(root)) { step, done, total -> report(step, done, total) }
            LauncherLog.log("Unity Android player: kept ${sizeOf(androidDir(root)) / 1024 / 1024} MB, ${secs(t0)}")
        }

        send(Progress("Unity", 1f, "ready"))
    }.flowOn(Dispatchers.IO)

    private fun mb(done: Long, total: Long) =
        "${done / 1024 / 1024} of ${total / 1024 / 1024} MB"

    private fun secs(since: Long) = "${(System.currentTimeMillis() - since) / 1000} s"

    private fun sizeOf(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    // ── the editor archive ─────────────────────────────────────────────────

    /** Returns how many bytes of the archive were read before it had given everything wanted. */
    private suspend fun fetchEditor(dest: File, onProgress: (Long, Long) -> Unit): Long {
        val tmp = File(dest.parentFile, "editor.part")
        tmp.deleteRecursively()

        var read = 0L
        open("$DL/LinuxEditorInstaller/Unity-$UNITY_VERSION.tar.xz").use { raw ->
            val counted = CountingInputStream(raw, EDITOR_APPROX_BYTES, onProgress)
            // Stopping early means closing the stream part-way through, so the
            // decoders are cut off mid-archive and say so. That is the
            // intended end of this operation, not a failure.
            runCatching {
                TarArchiveInputStream(XZCompressorInputStream(BufferedInputStream(counted, 1 shl 16)))
                    .use { tar -> extractTar(tar, tmp, EDITOR_WANTED) }
            }.exceptionOrNull()?.let { if (it is Enough) Unit else throw it }
            read = counted.seen
        }

        for ((path, want) in EDITOR_REQUIRED) {
            val f = File(tmp, path)
            if (!f.isFile) {
                tmp.deleteRecursively()
                throw IOException("$path is missing from the editor archive")
            }
            val got = sha256(f)
            if (got != want) {
                tmp.deleteRecursively()
                throw IOException("$path: expected sha256 $want but got $got")
            }
        }

        dest.deleteRecursively()
        if (!tmp.renameTo(dest)) throw IOException("could not move $tmp to $dest")
        return read
    }

    /** Raised once every wanted tree has been passed. Not an error. */
    private class Enough : IOException("done reading")

    private fun digestOf(f: File, algorithm: String, onProgress: (Long) -> Unit = {}): String {
        val digest = MessageDigest.getInstance(algorithm)
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 20)
            var done = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
                done += n
                onProgress(done)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256(f: File) = digestOf(f, "SHA-256")

    /**
     * Nothing here says how big the download is, or where in the archive the
     * wanted files sit. tar is sequential and Unity packs it by walking a
     * directory tree, so each directory's entries are contiguous: once a tree
     * has been entered and then left, it is complete. When every wanted tree
     * has been left, there is nothing further to read and the transfer stops.
     *
     * The alternative -- a byte offset measured once and pinned -- is the kind
     * of constant that keeps working until Unity repacks the archive and then
     * fails in a way that looks like corruption. This asks the archive instead
     * of assuming.
     *
     * The second prefix takes the Facades subfolder with it, which MOUSE needs
     * (see NETSTANDARD_SHA256).
     */
    private val EDITOR_WANTED = listOf(
        "Editor/Data/il2cpp/",
        "Editor/Data/MonoBleedingEdge/lib/mono/unityaot-linux/",
    )

    /**
     * What must exist afterwards, and what it must be.
     *
     * Pinning the files that get used is both stronger and more durable than
     * pinning the bytes they arrived in: it survives Unity repacking the
     * archive, and it checks the thing that actually runs. Unity publishes a
     * digest only for the archive as a whole, which is of no use when most of
     * it is never fetched.
     */
    private val EDITOR_REQUIRED = mapOf(
        "Editor/Data/il2cpp/build/deploy/il2cpp.dll" to IL2CPP_DLL_SHA256,
        "Editor/Data/il2cpp/libil2cpp/il2cpp-config.h" to IL2CPP_CONFIG_SHA256,
        "Editor/Data/MonoBleedingEdge/lib/mono/unityaot-linux/mscorlib.dll" to MSCORLIB_SHA256,
        "Editor/Data/MonoBleedingEdge/lib/mono/unityaot-linux/Facades/netstandard.dll" to NETSTANDARD_SHA256,
    )

    // ── Unity packages ─────────────────────────────────────────────────────

    /**
     * com.unity.inputsystem, from Unity's package registry.
     *
     * Packages ship as SOURCE and are compiled per target by whoever builds
     * the player, which is why there is nothing to download prebuilt. The
     * game's own copy is the Windows build, with Android's devices compiled
     * out (tools/packages/build_inputsystem.py says what goes wrong with it).
     *
     * The licence is the Unity Companion License, which states that use is
     * acceptance, so there is nothing to click.
     *
     * The version is the one the GAME was built against (the AssemblyVersion
     * of MOUSE_Data/Managed/Unity.InputSystem.dll), the same one the PC build
     * compiles; the digest is of the tarball the PC build downloaded.
     */
    private const val INPUTSYSTEM_VERSION = "1.19.0"
    private const val INPUTSYSTEM_SHA256 =
        "4a08d3d4ad260da37a0dd76c4575bb860a1d85fe305cf76b7c1a0de70496389c"
    private const val INPUTSYSTEM_BYTES = 16_115_857L

    private suspend fun fetchInputSystem(root: File, onProgress: (Long, Long) -> Unit) {
        val dest = packageDir(root)
        val url = "https://packages.unity.com/com.unity.inputsystem/-/" +
            "com.unity.inputsystem-$INPUTSYSTEM_VERSION.tgz"
        val tmp = File(root, "inputsystem.tgz")
        open(url).use { raw ->
            val counted = CountingInputStream(raw, INPUTSYSTEM_BYTES, onProgress)
            tmp.outputStream().use { out -> counted.copyTo(out, 1 shl 16) }
        }
        val got = sha256(tmp)
        if (got != INPUTSYSTEM_SHA256) {
            tmp.delete()
            throw IOException("com.unity.inputsystem: expected sha256 $INPUTSYSTEM_SHA256 but got $got")
        }
        dest.deleteRecursively()
        dest.mkdirs()
        tmp.inputStream().use { raw ->
            TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(raw, 1 shl 16))).use { tar ->
                while (true) {
                    coroutineContext.ensureActive()
                    val entry = tar.nextEntry ?: break
                    // npm-style tarballs wrap everything in package/.
                    val name = entry.name.removePrefix("./").removePrefix("package/")
                    if (entry.isDirectory || name.isEmpty()) continue
                    write(File(dest, name), tar)
                }
            }
        }
        tmp.delete()
    }

    // ── the Android module ─────────────────────────────────────────────────
    //
    // A macOS .pkg is a xar archive wrapping a gzipped cpio payload. Neither
    // layer needs a native tool: the xar header is fixed-size and its table of
    // contents is deflate-compressed XML, and commons-compress reads the rest.
    //
    // The payload is one gzip stream, so nothing in it can be reached without
    // reading everything before it, and the files wanted here end 1.5 GB into
    // its 2.1 GB. The whole file is therefore downloaded (which is also what
    // lets it be checked against Unity's MD5 and lets a dropped connection
    // carry on where it stopped) and deleted once unpacked.

    /**
     * What is unpacked: the arm64 IL2CPP release player and what a build links
     * and compiles against. About 150 MB of the module's 4 GB; the rest is
     * other CPU types, the Mono player, debug symbols, Gradle and the SDK tools.
     */
    private val ANDROID_WANTED = listOf(
        "Variations/il2cpp/Release/Libs/arm64-v8a/",        // libunity.so, libmain.so
        "Variations/il2cpp/Release/StaticLibs/arm64-v8a/",  // baselib.a, linked into libil2cpp.so
        "Variations/il2cpp/Release/Classes/",               // classes.jar: Unity's Java half
        "Variations/il2cpp/Managed/",                       // UnityEngine.*.dll for Android
        "Source/",                                          // UnityPlayerActivity.java
        "Data/Resources/",                                  // "unity default resources": goes into data.apk
    )

    private val ANDROID_REQUIRED = listOf(
        "Variations/il2cpp/Release/Libs/arm64-v8a/libunity.so",
        "Variations/il2cpp/Release/Libs/arm64-v8a/libmain.so",
        "Variations/il2cpp/Release/StaticLibs/arm64-v8a/baselib.a",
        "Variations/il2cpp/Release/Classes/classes.jar",
        "Variations/il2cpp/Managed/UnityEngine.CoreModule.dll",
        "Source/com/unity3d/player/UnityPlayerActivity.java",
        "Data/Resources/unity default resources",
    )

    private suspend fun fetchAndroidModule(dest: File, onProgress: (String, Long, Long) -> Unit) {
        val pkg = File(dest.parentFile, "android-support.pkg")
        if (pkg.length() != ANDROID_PKG_BYTES) {
            val part = File(dest.parentFile, "android-support.part")
            download(
                "$DL/MacEditorTargetInstaller/UnitySetup-Android-Support-for-Editor-$UNITY_VERSION.pkg",
                part, ANDROID_PKG_BYTES,
            ) { done, total -> onProgress("Unity Android engine", done, total) }
            val got = digestOf(part, "MD5") { done ->
                if (done % (64L shl 20) == 0L) onProgress("Checking the download", done, ANDROID_PKG_BYTES)
            }
            if (got != ANDROID_PKG_MD5) {
                part.delete()
                throw IOException("Android module: expected md5 $ANDROID_PKG_MD5 but got $got")
            }
            if (!part.renameTo(pkg)) throw IOException("could not move $part to $pkg")
        }

        val tmp = File(dest.parentFile, "android.part")
        tmp.deleteRecursively()
        payloadOf(pkg).use { payload ->
            // Counted on the compressed side, where the total is known.
            val counted = CountingInputStream(payload.stream, payload.length) { done, total ->
                onProgress("Unpacking the engine", done, total)
            }
            CpioArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(counted, 1 shl 16)))
                .use { cpio -> extractCpio(cpio, tmp, ANDROID_WANTED) }
        }
        val missing = ANDROID_REQUIRED.firstOrNull { !File(tmp, it).isFile }
        if (missing != null) {
            tmp.deleteRecursively()
            throw IOException("the Android module unpacked without $missing")
        }
        for ((path, want) in listOf(
            ANDROID_REQUIRED[0] to LIBUNITY_SHA256,
            ANDROID_REQUIRED[2] to BASELIB_SHA256,
        )) {
            val got = sha256(File(tmp, path))
            if (got != want) {
                tmp.deleteRecursively()
                throw IOException("$path: expected sha256 $want but got $got")
            }
        }
        dest.deleteRecursively()
        if (!tmp.renameTo(dest)) throw IOException("could not move $tmp to $dest")
        // 2.1 GB, and nothing needs it once it is unpacked. Kept until the
        // unpack has been checked, so a bug here does not cost the download.
        pkg.delete()
    }

    /**
     * Downloads [url] into [part], carrying on from whatever is already there.
     *
     * Two gigabytes over a phone's Wi-Fi does not always arrive in one go. A
     * connection that drops is reopened at the byte it stopped on; it only
     * counts as a failure after several attempts in a row that brought nothing.
     */
    private suspend fun download(url: String, part: File, total: Long, onProgress: (Long, Long) -> Unit) {
        part.parentFile?.mkdirs()
        if (part.length() > total) part.delete()
        var barren = 0
        while (part.length() < total) {
            coroutineContext.ensureActive()
            val have = part.length()
            try {
                open(url, from = have).use { raw ->
                    FileOutputStream(part, true).use { out ->
                        val buf = ByteArray(1 shl 20)
                        var done = have
                        var reported = have
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = raw.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (done - reported >= 4L shl 20) { reported = done; onProgress(done, total) }
                        }
                    }
                }
            } catch (e: IOException) {
                LauncherLog.log("download interrupted at ${mb(part.length(), total)}: ${e.message}")
            }
            if (part.length() > have) barren = 0
            else if (++barren >= 5) throw IOException("the download of ${url.substringAfterLast('/')} keeps failing")
            if (part.length() < total) delay(2_000)
        }
    }

    private class Payload(val stream: InputStream, val length: Long) : java.io.Closeable {
        override fun close() = stream.close()
    }

    /**
     * Opens the .pkg's Payload as a stream.
     *
     * xar's header is 28 bytes: magic, header size, version, then the
     * compressed and uncompressed lengths of the table of contents. The TOC is
     * deflate-compressed XML listing every file with its offset and length
     * within the heap that follows. Only one entry is wanted.
     */
    private fun payloadOf(pkg: File): Payload {
        val raf = java.io.RandomAccessFile(pkg, "r")
        try {
            val header = ByteArray(28)
            raf.readFully(header)
            val buf = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.BIG_ENDIAN)
            require(buf.int == 0x78617221) { "not a xar archive (bad magic)" }
            val headerSize = buf.short.toInt() and 0xffff
            buf.short // version
            val tocCompressed = buf.long

            raf.seek(headerSize.toLong())
            val tocBytes = ByteArray(tocCompressed.toInt())
            raf.readFully(tocBytes)
            val toc = InflaterInputStream(tocBytes.inputStream())
                .readBytes().toString(Charsets.UTF_8)

            val heap = headerSize + tocCompressed
            val (offset, length) = payloadExtent(toc)
            raf.seek(heap + offset)
            return Payload(BoundedStream(raf, length), length)
        } catch (t: Throwable) {
            raf.close()
            throw t
        }
    }

    /**
     * Finds the payload's offset and length in the xar table of contents.
     *
     * The TOC is XML and each <file> holds its <data> block *before* its
     * <name>, so searching forward from the name lands on the next file's
     * data. Each file element is therefore taken whole, and its own data read
     * from within it.
     *
     * A .pkg can hold several component packages, each with a Payload; the
     * largest is the one carrying the engine.
     */
    private fun payloadExtent(toc: String): Pair<Long, Long> {
        var best: Pair<Long, Long>? = null
        for (chunk in toc.split("<file ").drop(1)) {
            if (!chunk.contains("<name>Payload</name>")) continue
            val start = chunk.indexOf("<data>")
            val end = chunk.indexOf("</data>", start + 1)
            if (start < 0 || end < 0) continue
            val data = chunk.substring(start, end)
            val offset = tag(data, "offset") ?: continue
            val length = tag(data, "length") ?: continue
            if (best == null || length > best!!.second) best = offset to length
        }
        return best ?: throw IOException("no Payload in the .pkg table of contents")
    }

    private fun tag(xml: String, name: String): Long? {
        val open = "<$name>"
        val i = xml.indexOf(open)
        if (i < 0) return null
        val j = xml.indexOf("</$name>", i)
        if (j < 0) return null
        return xml.substring(i + open.length, j).trim().toLongOrNull()
    }

    // ── extraction ─────────────────────────────────────────────────────────

    private suspend fun extractTar(tar: TarArchiveInputStream, dest: File, wanted: List<String>) {
        // Per wanted tree: has it been entered, and has it been left again.
        // Entered-then-left means complete, because tar written from a
        // directory walk keeps each directory's entries together.
        val entered = BooleanArray(wanted.size)
        val left = BooleanArray(wanted.size)

        while (true) {
            coroutineContext.ensureActive()
            val entry = tar.nextEntry ?: break
            val name = entry.name.removePrefix("./")

            var inside = -1
            for (i in wanted.indices) {
                if (name.startsWith(wanted[i])) { inside = i; break }
            }
            for (i in wanted.indices) {
                if (entered[i] && i != inside) left[i] = true
            }
            if (inside >= 0) {
                entered[inside] = true
                if (!entry.isDirectory) write(File(dest, name), tar)
            }

            // Everything wanted has been seen and passed; the rest of the
            // archive is of no interest, so stop rather than stream gigabytes
            // to nowhere.
            if (wanted.indices.all { entered[it] && left[it] }) throw Enough()
        }
    }

    /**
     * Unpacks the entries under [wanted] and reads past the rest.
     *
     * Not stopped early the way the tar is: the file is already on the phone,
     * so reading to the end costs seconds, and this archive's order (a
     * directory's own files, then its subfolders, in no sorted order) is not
     * one to make assumptions about.
     */
    private suspend fun extractCpio(cpio: CpioArchiveInputStream, dest: File, wanted: List<String>) {
        while (true) {
            coroutineContext.ensureActive()
            val entry = cpio.nextEntry ?: break
            if (!entry.isRegularFile) continue
            val name = entry.name.removePrefix("./")
            if (wanted.none { name.startsWith(it) }) continue
            write(File(dest, name), cpio)
        }
    }

    private fun write(out: File, from: InputStream) {
        out.parentFile?.mkdirs()
        out.outputStream().use { o -> from.copyTo(o, 1 shl 16) }
    }

    // ── plumbing ───────────────────────────────────────────────────────────

    private fun open(url: String, from: Long = 0): InputStream {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 30_000
        c.readTimeout = 60_000
        c.instanceFollowRedirects = true
        if (from > 0) {
            // A range is counted in the bytes as stored, so the transfer must
            // not be compressed on the way (see ToolchainFetcher.openRange).
            c.setRequestProperty("Accept-Encoding", "identity")
            c.setRequestProperty("Range", "bytes=$from-")
        }
        val code = c.responseCode
        if (code !in 200..299 || (from > 0 && code != 206)) {
            c.disconnect()
            throw IOException("HTTP $code for $url")
        }
        return c.inputStream
    }

    /** Reports progress as bytes go past, without buffering any of them. */
    private class CountingInputStream(
        input: InputStream,
        private val total: Long,
        private val onProgress: (Long, Long) -> Unit,
    ) : FilterInputStream(input) {
        @Volatile var seen = 0L
            private set
        private var lastReport = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) advance(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) advance(n.toLong())
            return n
        }

        private fun advance(n: Long) {
            seen += n
            // A repaint per 4 MB rather than per read: the UI cannot show more
            // than that and the callback is not free.
            if (seen - lastReport < 4L * 1024 * 1024) return
            lastReport = seen
            onProgress(seen, total)
        }
    }

    /** A slice of a file, for reading one member out of an archive. */
    private class BoundedStream(
        private val raf: java.io.RandomAccessFile,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = raf.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = raf.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun close() = raf.close()
    }
}
