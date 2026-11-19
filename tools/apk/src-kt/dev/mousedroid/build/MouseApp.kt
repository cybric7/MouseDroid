// Ported from SilksongAndroid (MIT): src/SilksongLauncher.Launcher/app/src/main/kotlin/dev/silksong/launcher/SilksongApp.kt
//
// MouseApp — the Application class of the NO_GAME=1 APK (tools/apk/build_apk.sh names it in
// that manifest only; the usual APK has no Application class and never loads this).
//
// It runs once in every process, before any activity exists, and that is the only place its
// one job can be done: the NO_GAME APK has none of Unity's Java classes, the game activity's
// base class (shell/PlayerBase) names them, so the dex made on the phone (UnityDex) has to be
// in the class loader before Android makes the activity. Only the game's process needs them
// (its name is the package's); the launcher and the builder processes are left alone.

package dev.mousedroid.build

import android.app.Application
import android.content.Context
import dev.mousedroid.launcher.LauncherLog

class MouseApp : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        if (getProcessName() != base.packageName) return
        // So that what happens here is in launcher.log too: when the game does not start
        // because of this step, nothing later gets the chance to say why.
        runCatching { LauncherLog.init(this) }
        UnityDex.inject(this)
    }
}
