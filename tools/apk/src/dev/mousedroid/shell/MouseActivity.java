package dev.mousedroid.shell;

import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.util.Log;

import java.io.File;

// The game activity: Unity's own UnityPlayerActivity, with the player pointed
// at game data that lives outside the installed APK.
//
// The engine does not read its data through AssetManager. It builds
// "jar:file://<package code path>!/assets" and opens assets/bin/Data out of
// that zip itself. MOUSE's player data is 4 GB -- not something to install --
// so it sits in <external files>/data.apk, a plain stored zip laid out like an
// APK, and the package code path is redirected to it before Unity starts.
// Same approach as SilksongAndroid's GameActivity.
//
// Addressables content is reached through <files>/aa, a link to
// <external files>/aa, because the catalog's content root is a fixed-length
// string that only an internal path fits in.
public class MouseActivity extends com.unity3d.player.UnityPlayerActivity
{
    private static final String TAG = "MouseDroid";

    @Override protected void onCreate(Bundle savedInstanceState)
    {
        Diag.start(getExternalFilesDir(null));
        stageData();
        super.onCreate(savedInstanceState);
    }

    private void stageData()
    {
        File ext = getExternalFilesDir(null);
        File data = new File(ext, "data.apk");
        if (!data.isFile())
        {
            Log.e(TAG, "no game data at " + data + "; the player will find nothing");
            return;
        }
        try
        {
            File pkg = new File(getFilesDir(), "pkg");
            pkg.mkdirs();
            File link = new File(pkg, "base.apk");
            link.delete();
            android.system.Os.symlink(data.getAbsolutePath(), link.getAbsolutePath());

            File aa = new File(getFilesDir(), "aa");
            aa.delete();
            android.system.Os.symlink(new File(ext, "aa").getAbsolutePath(), aa.getAbsolutePath());

            String apk = link.getAbsolutePath();
            for (ApplicationInfo info : new ApplicationInfo[] {
                    getApplicationInfo(), getApplicationContext().getApplicationInfo() })
            {
                info.sourceDir = apk;
                info.publicSourceDir = apk;
            }
            redirectPackageCodePath(apk);
            addAssetPath(data.getAbsolutePath());
            Log.i(TAG, "game data from " + data + " (" + data.length() + " bytes), code path " + getPackageCodePath());
        }
        catch (Exception e)
        {
            Log.e(TAG, "could not stage game data: " + e);
        }
    }

    // Context.getPackageCodePath() is answered by LoadedApk.mAppDir, which
    // ApplicationInfo does not reach.
    private void redirectPackageCodePath(String apk) throws Exception
    {
        android.content.Context base = getApplicationContext();
        while (base instanceof android.content.ContextWrapper
               && ((android.content.ContextWrapper) base).getBaseContext() != null)
        {
            base = ((android.content.ContextWrapper) base).getBaseContext();
        }
        java.lang.reflect.Field pkgField = Class.forName("android.app.ContextImpl").getDeclaredField("mPackageInfo");
        pkgField.setAccessible(true);
        Object loadedApk = pkgField.get(base);
        java.lang.reflect.Field appDir = Class.forName("android.app.LoadedApk").getDeclaredField("mAppDir");
        appDir.setAccessible(true);
        appDir.set(loadedApk, apk);
    }

    private void addAssetPath(String path)
    {
        try
        {
            java.lang.reflect.Method add = android.content.res.AssetManager.class
                .getDeclaredMethod("addAssetPath", String.class);
            add.setAccessible(true);
            add.invoke(getAssets(), path);
            add.invoke(getApplicationContext().getAssets(), path);
        }
        catch (Exception e)
        {
            Log.e(TAG, "addAssetPath failed: " + e);
        }
    }
}
