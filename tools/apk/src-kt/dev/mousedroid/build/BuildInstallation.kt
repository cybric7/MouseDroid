// Ported from SilksongAndroid (MIT): src/SilksongLauncher.Launcher/app/src/main/kotlin/dev/silksong/launcher/BuildInstallation.kt
//
// BuildInstallation — the game code this phone built, put where the game can start from it.
//
//   <files>/pkg/lib/arm64/libil2cpp.so      the library (it is compiled on external storage,
//                                           where there is room, and cannot be loaded from
//                                           there: Android maps code only from app storage)
//   <files>/pkg/il2cpp/Metadata, Resources  il2cpp's data for exactly that library
//   <files>/pkg/.built                      written last: "this is a whole build"
//
// The game activity (shell/MouseActivity.java, Java, another process) reads the same three and
// uses them only when the marker is there; without it Play starts the code in the APK, as it
// always did. So the marker is deleted before anything here is touched and written after
// everything is in place: a build that stopped half-way is never started.

package dev.mousedroid.build

import android.content.Context
import dev.mousedroid.launcher.LauncherLog
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object BuildInstallation {

    fun pkgDir(context: Context): File = File(context.filesDir, "pkg")
    fun library(pkg: File): File = File(pkg, "lib/arm64/libil2cpp.so")
    fun dataDir(pkg: File): File = File(pkg, "il2cpp")
    private fun marker(pkg: File) = File(pkg, ".built")

    private fun haveOutputs(pkg: File): Boolean =
        library(pkg).length() > 0 && File(dataDir(pkg), "Metadata/global-metadata.dat").length() > 0

    /** What is installed, as the marker says it: null when there is no whole build. */
    fun installed(pkg: File): String? {
        if (!haveOutputs(pkg)) return null
        return runCatching { marker(pkg).readText() }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /** Whether the installed build is the one made from the conversion [signature] names. */
    fun isCurrent(pkg: File, signature: String): Boolean =
        installed(pkg)?.substringBefore(' ') == signature

    /** Back to the code in the APK: Play behaves as if nothing was ever built here. */
    fun remove(pkg: File) {
        marker(pkg).delete()
        library(pkg).delete()
        dataDir(pkg).deleteRecursively()
    }

    /**
     * Installs a finished build: [lib] and il2cpp's [data] folder (Metadata, Resources).
     *
     * Each file goes in under a temporary name and is renamed, because this is 400 MB onto a
     * phone: an interrupted copy that kept the final name would be a truncated library the
     * engine would try to load.
     */
    fun install(pkg: File, lib: File, data: File, signature: String) {
        val mark = marker(pkg)
        if (mark.exists() && !mark.delete()) throw IOException("could not invalidate the installed build")

        copyAtomic(lib, library(pkg))
        val dst = dataDir(pkg)
        dst.deleteRecursively()
        for (sub in listOf("Metadata", "Resources")) {
            val from = File(data, sub)
            for (f in from.listFiles().orEmpty()) if (f.isFile) copyAtomic(f, File(dst, "$sub/${f.name}"))
        }
        if (!haveOutputs(pkg)) throw IOException("the built library or its metadata did not arrive in $pkg")
        // The time makes every install a new one for the game activity, which copies the
        // metadata to where the engine reads it whenever this text changes.
        writeAtomic(mark, "$signature ${lib.length()} ${System.currentTimeMillis()}")
        LauncherLog.log("installed libil2cpp.so (${lib.length()} bytes) and its metadata to $pkg")
    }

    private fun copyAtomic(from: File, to: File) {
        to.parentFile?.mkdirs()
        val tmp = File(to.parentFile, "${to.name}.part")
        from.inputStream().use { i -> FileOutputStream(tmp).use { o -> i.copyTo(o, 1 shl 20); o.fd.sync() } }
        Files.move(tmp.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    internal fun writeAtomic(file: File, text: String) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw IOException("could not create $parent")
        }
        val tmp = File(parent, "${file.name}.part")
        FileOutputStream(tmp).use { output ->
            output.write(text.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
