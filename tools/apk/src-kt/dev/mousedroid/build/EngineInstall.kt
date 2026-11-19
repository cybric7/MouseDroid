// EngineInstall — Unity's engine libraries put where Android will load them. Only the
// NO_GAME=1 APK needs it (tools/apk/build_apk.sh): the usual APK carries libunity.so and
// libmain.so itself.
// (SilksongAndroid does the same inside its SetupActivity / GameActivity.stageLibraries.)
//
//   <ext files>/unity/android/Variations/il2cpp/Release/Libs/arm64-v8a   where UnityFetcher
//       unpacks them: external storage, which has the room and from which Android maps no code
//   <files>/engine/libunity.so, libmain.so   the copies the game activity links into its
//       library folder (shell/MouseActivity.nativeFolder)
//   <files>/engine/.staged                   written last: which files these are copies of

package dev.mousedroid.build

import android.content.Context
import dev.mousedroid.launcher.LauncherLog
import dev.mousedroid.shell.GameCode
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object EngineInstall {

    private fun marker(context: Context) = File(GameCode.engineDir(context), ".staged")

    /** Sizes and dates of the downloaded libraries: a re-fetched Unity is copied again. */
    private fun stamp(unityRoot: File): String =
        GameCode.ENGINE.joinToString(" ") { name ->
            val f = File(UnityFetcher.engineLibs(unityRoot), name)
            "$name:${f.length()}:${f.lastModified()}"
        }

    fun isCurrent(context: Context, unityRoot: File): Boolean =
        GameCode.engineStaged(context) &&
            runCatching { marker(context).readText() }.getOrNull() == stamp(unityRoot)

    /** Copies the two libraries (28 MB). Under a temporary name first: a cut-off copy must not look whole. */
    fun install(context: Context, unityRoot: File) {
        val dir = GameCode.engineDir(context).apply { mkdirs() }
        val mark = marker(context)
        if (mark.exists() && !mark.delete()) throw IOException("could not invalidate the installed engine")
        for (name in GameCode.ENGINE) {
            val from = File(UnityFetcher.engineLibs(unityRoot), name)
            if (from.length() == 0L) throw IOException("Unity's $name is not on this phone ($from)")
            val tmp = File(dir, "$name.part")
            from.inputStream().use { i -> FileOutputStream(tmp).use { o -> i.copyTo(o, 1 shl 20); o.fd.sync() } }
            Files.move(tmp.toPath(), File(dir, name).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        BuildInstallation.writeAtomic(mark, stamp(unityRoot))
        LauncherLog.log("installed Unity's engine libraries to $dir")
    }
}
