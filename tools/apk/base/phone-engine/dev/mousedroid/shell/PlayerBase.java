// Ported from SilksongAndroid (MIT): tools/depot-to-apk/shell/PlayerActivity.java
// (the part that hosts the player; the controls and the half-folded mode it also holds are
// MouseActivity's here).
package dev.mousedroid.shell;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Window;

import com.unity3d.player.IUnityPermissionRequestSupport;
import com.unity3d.player.IUnityPlayerLifecycleEvents;
import com.unity3d.player.IUnityPlayerSupport;
import com.unity3d.player.PermissionRequest;
import com.unity3d.player.UnityPlayerForActivityOrService;

// What MouseActivity extends in the NO_GAME=1 APK: an activity of our own that hosts Unity's
// player.
//
// Unity ships an activity that does this as a .java file in its Android module, and the usual
// APK compiles it in (tools/apk/base/apk-engine). That puts a class of Unity's in the APK,
// which the NO_GAME APK must not have: it carries nothing of Unity's and nothing of the
// game's. So this one is written against the player's public interface instead: make the
// player with a context and a callback, show its view, and pass the activity's life on to it.
//
// Two things are not free choices:
//   - The field must be called mUnityPlayer: the engine's native code looks it up on the
//     activity by that name.
//   - No com.unity3d class is in this APK. They are compiled against here (classes.jar is on
//     the compiler's class path only) and come at run time from the dex the phone makes of the
//     Unity module it downloaded (build/UnityDex.kt, grafted in by build/MouseApp.kt before
//     this class is loaded).
//
// The three interfaces are the ones Unity 6000.3's own activity carries; the player's Java
// side asks the activity for them (permission dialogs, finding the player from the activity).
public class PlayerBase extends Activity
    implements IUnityPlayerLifecycleEvents, IUnityPermissionRequestSupport, IUnityPlayerSupport
{
    // Name fixed by the engine's native code. Do not rename.
    protected UnityPlayerForActivityOrService mUnityPlayer;

    @Override protected void onCreate(Bundle savedInstanceState)
    {
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        super.onCreate(savedInstanceState);
        // Making the player is what starts the engine: it loads the native libraries and
        // brings up the surface. MouseActivity has put everything in place before it calls
        // up into here.
        mUnityPlayer = new UnityPlayerForActivityOrService(this, this);
        setContentView(mUnityPlayer.getFrameLayout());
        mUnityPlayer.getFrameLayout().requestFocus();
    }

    @Override public UnityPlayerForActivityOrService getUnityPlayerConnection() { return mUnityPlayer; }

    // The engine unloaded itself but the process stays: go to the background instead of
    // leaving an empty window in front of the player.
    @Override public void onUnityPlayerUnloaded() { moveTaskToBack(true); }

    // The engine has shut down and the process is on its way out. Nothing to add.
    @Override public void onUnityPlayerQuitted() {}

    @Override protected void onNewIntent(Intent intent)
    {
        // The player reads the launch intent back off the activity, so this has to be the
        // current one before it is told.
        setIntent(intent);
        mUnityPlayer.newIntent(intent);
    }

    @Override protected void onDestroy()
    {
        // Before super: the player takes the native side down while the activity is whole.
        mUnityPlayer.destroy();
        super.onDestroy();
    }

    @Override protected void onStart() { super.onStart(); mUnityPlayer.onStart(); }
    @Override protected void onStop() { super.onStop(); mUnityPlayer.onStop(); }
    @Override protected void onResume() { super.onResume(); mUnityPlayer.onResume(); }
    @Override protected void onPause() { super.onPause(); mUnityPlayer.onPause(); }

    @Override public void onLowMemory()
    {
        super.onLowMemory();
        mUnityPlayer.onTrimMemory(UnityPlayerForActivityOrService.MemoryUsage.Critical);
    }

    @Override public void onTrimMemory(int level)
    {
        super.onTrimMemory(level);
        if (level == TRIM_MEMORY_RUNNING_MODERATE)
            mUnityPlayer.onTrimMemory(UnityPlayerForActivityOrService.MemoryUsage.Medium);
        else if (level == TRIM_MEMORY_RUNNING_LOW)
            mUnityPlayer.onTrimMemory(UnityPlayerForActivityOrService.MemoryUsage.High);
        else if (level == TRIM_MEMORY_RUNNING_CRITICAL)
            mUnityPlayer.onTrimMemory(UnityPlayerForActivityOrService.MemoryUsage.Critical);
    }

    @Override public void onConfigurationChanged(Configuration newConfig)
    {
        super.onConfigurationChanged(newConfig);
        mUnityPlayer.configurationChanged(newConfig);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus)
    {
        super.onWindowFocusChanged(hasFocus);
        mUnityPlayer.windowFocusChanged(hasFocus);
    }

    // A key event that stands for several (typed text): the native input path does not take
    // those, so it is handed to the player here.
    @Override public boolean dispatchKeyEvent(KeyEvent event)
    {
        if (event.getAction() == KeyEvent.ACTION_MULTIPLE) return mUnityPlayer.injectEvent(event);
        return super.dispatchKeyEvent(event);
    }

    @Override public void requestPermissions(PermissionRequest request)
    {
        mUnityPlayer.addPermissionRequest(request);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults)
    {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        mUnityPlayer.permissionResponse(this, requestCode, permissions, grantResults);
    }

    // Events no view took go to the player's view: controller buttons and sticks above all,
    // which is the difference between a controller working and seeming dead.
    @Override public boolean onKeyUp(int keyCode, KeyEvent event) { return mUnityPlayer.getFrameLayout().onKeyUp(keyCode, event); }
    @Override public boolean onKeyDown(int keyCode, KeyEvent event) { return mUnityPlayer.getFrameLayout().onKeyDown(keyCode, event); }
    @Override public boolean onTouchEvent(MotionEvent event) { return mUnityPlayer.getFrameLayout().onTouchEvent(event); }
    @Override public boolean onGenericMotionEvent(MotionEvent event) { return mUnityPlayer.getFrameLayout().onGenericMotionEvent(event); }
}
