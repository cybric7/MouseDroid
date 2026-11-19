package dev.mousedroid.shell;

import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;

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
//
// Over the player's view sit the on-screen controls (TouchControlsView) and
// their editor, as in SilksongAndroid's PlayerActivity. A real controller needs
// nothing from here: the engine reads it itself. Using one puts the on-screen
// controls away until the screen is touched again.
//
// On a foldable held half open the player's view takes the part of the window
// above the fold and the controls move below it (TabletopMode).
public class MouseActivity extends com.unity3d.player.UnityPlayerActivity
{
    private static final String TAG = "MouseDroid";

    private FrameLayout overlay;
    private TouchControlsView controls;
    private InGameControlsEditor editor;
    private boolean controlsHiddenForPad;
    // The engine paused by us for the controls editor, not by the lifecycle.
    private boolean pausedForEdit;
    private boolean resumed;
    private TabletopMode tabletop;
    // Half folded upright (see TabletopMode): the orientation the engine asked
    // for is kept here and given back when the device is opened flat.
    private boolean upright;
    private int engineOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;

    @Override protected void onCreate(Bundle savedInstanceState)
    {
        Diag.start(getExternalFilesDir(null));
        stageData();
        // Lossless Scaling frame generation, when the launcher has it on (before the engine loads).
        FrameGen.start(this);
        super.onCreate(savedInstanceState);
        fullScreen();
        // Unity's player shows the status bar again by itself (it hides only the navigation
        // bar when the game goes full screen). Whenever the bar turns up for good, put it
        // away again; a bar the player swiped in is transient and is not reported here.
        if (Build.VERSION.SDK_INT >= 30)
        {
            getWindow().getDecorView().setOnApplyWindowInsetsListener((v, insets) ->
            {
                if (insets.isVisible(WindowInsets.Type.statusBars())
                    || insets.isVisible(WindowInsets.Type.navigationBars())) v.post(this::fullScreen);
                return v.onApplyWindowInsets(insets);
            });
        }
        // The game is told the real size of its screen (PadState, ScreenCompat.cs).
        mUnityPlayer.getFrameLayout().addOnLayoutChangeListener(
            (v, l, t, r, b, ol, ot, or, ob) -> PadState.view(r - l, b - t));
        // <external files>/controls/off: no on-screen controls at all.
        if (!new File(ControlsLayout.dir(this), "off").exists()) addControls();
        // The launcher's "Half-folded mode" box; it is another process, so read afresh.
        if (getSharedPreferences("launcher", MODE_PRIVATE | MODE_MULTI_PROCESS).getBoolean("tabletop", true))
            addTabletop();
    }

    private void addTabletop()
    {
        View root = findViewById(android.R.id.content);
        // What shows under the fold, around the controls.
        root.setBackgroundColor(Color.BLACK);
        tabletop = new TabletopMode(this, root, mUnityPlayer.getFrameLayout(), new TabletopMode.Host()
        {
            @Override public void onTabletopChanged(boolean active) { loadControls(); }

            @Override public void setUprightAllowed(boolean allowed) { setUpright(allowed); }
        });
    }

    /**
     * Unity may set the orientation itself, from native code through this
     * method. While half folded upright that request is remembered rather
     * than applied, and applied once the device is flat again.
     */
    @Override public void setRequestedOrientation(int requestedOrientation)
    {
        engineOrientation = requestedOrientation;
        if (!upright) super.setRequestedOrientation(requestedOrientation);
    }

    private void setUpright(boolean allowed)
    {
        if (upright == allowed) return;
        if (allowed) engineOrientation = getRequestedOrientation();
        upright = allowed;
        super.setRequestedOrientation(allowed
            ? ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR : engineOrientation);
    }

    private void addControls()
    {
        overlay = new FrameLayout(this);
        // Keep clear of the camera cut-out, where a button could not be touched.
        overlay.setFitsSystemWindows(true);
        controls = new TouchControlsView(this);
        controls.setKeySink(this::injectKey);
        overlay.addView(controls, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        editor = new InGameControlsEditor(this, overlay, controls, new InGameControlsEditor.Host()
        {
            @Override public void onEditingChanged(boolean editing)
            {
                // Nothing can hurt Jack while the controls are being moved.
                if (mUnityPlayer == null) return;
                if (editing && !pausedForEdit)
                {
                    pausedForEdit = true;
                    mUnityPlayer.onPause();
                }
                else if (!editing && pausedForEdit)
                {
                    pausedForEdit = false;
                    if (resumed) mUnityPlayer.onResume();
                }
            }

            @Override public void reload() { loadControls(); }
        });
        // Over the player's view. A touch nothing here takes goes on down to it.
        addContentView(overlay, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        loadControls();
    }

    // The whole screen, cut-out included, with no status or navigation bar. A swipe from
    // the edge shows the bars for a moment, over the game; they leave by themselves.
    // Asked for again whenever the window is back in front: a dialog, the notification
    // shade or another app in between can leave the bars showing.
    private void fullScreen()
    {
        Window w = getWindow();
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
            ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        w.setAttributes(lp);
        if (Build.VERSION.SDK_INT >= 30)
        {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = w.getInsetsController();
            if (c != null)
            {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(WindowInsets.Type.systemBars());
            }
        }
        else
        {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @Override public void onWindowFocusChanged(boolean hasFocus)
    {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) fullScreen();
    }

    /** The saved layout for the current posture, re-read. */
    private void loadControls()
    {
        if (controls == null) return;
        // Mid-edit (the phone was folded or opened, say): keep what was moved so far.
        if (editor != null && editor.isEditing() && controls.getLayout() != null)
            controls.getLayout().save(this);
        TabletopGeometry geo = tabletop != null ? tabletop.geometry() : null;
        if (geo == null)
        {
            controls.setFold(-1, -1);
            controls.setLayout(ControlsLayout.load(this));
            return;
        }
        // The controls' own view can be a little smaller than the window (it
        // keeps clear of the camera cut-out); positions are fractions of it.
        int[] at = new int[2];
        controls.getLocationInWindow(at);
        int h = controls.getHeight();
        float areaTop = h > 0 ? (geo.areaTop - at[1]) / (float) h : geo.areaTop / (float) geo.windowH;
        controls.setFold(geo.gameBottom, geo.areaTop);
        controls.setLayout(ControlsLayout.load(this, ControlsLayout.PROFILE_TABLETOP, areaTop));
    }

    // A button that is a keyboard key rather than a gamepad button.
    private void injectKey(int keyCode, boolean down)
    {
        if (mUnityPlayer == null) return;
        long now = SystemClock.uptimeMillis();
        mUnityPlayer.injectEvent(new KeyEvent(now, now, down ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP,
            keyCode, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
            KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE, InputDevice.SOURCE_KEYBOARD));
    }

    // A physical controller in use: get the touch controls out of the way
    // until the screen is touched again.
    private void noticePad(android.view.InputEvent event)
    {
        if (controls == null || controlsHiddenForPad) return;
        if (editor.isEditing()) return;
        int source = event.getSource();
        if ((source & InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD
            && (source & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) return;
        // A stick at rest still reports; only a deliberate push counts.
        if (event instanceof MotionEvent)
        {
            MotionEvent m = (MotionEvent) event;
            float most = 0f;
            for (int axis : new int[] { MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z,
                    MotionEvent.AXIS_RZ, MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y,
                    MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER,
                    MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_GAS })
                most = Math.max(most, Math.abs(m.getAxisValue(axis)));
            if (most < 0.4f) return;
        }
        controlsHiddenForPad = true;
        controls.releaseAll();
        controls.setVisibility(View.GONE);
        editor.setButtonVisible(false);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event)
    {
        // Back while editing the controls is "Done", not a key for the game.
        if (editor != null && editor.isEditing() && event.getKeyCode() == KeyEvent.KEYCODE_BACK)
        {
            if (event.getAction() == KeyEvent.ACTION_UP) editor.finish(true);
            return true;
        }
        noticePad(event);
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event)
    {
        noticePad(event);
        return super.dispatchGenericMotionEvent(event);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event)
    {
        if (controlsHiddenForPad && event.getActionMasked() == MotionEvent.ACTION_DOWN)
        {
            controlsHiddenForPad = false;
            controls.setVisibility(View.VISIBLE);
            editor.setButtonVisible(true);
        }
        return super.dispatchTouchEvent(event);
    }

    @Override protected void onResume()
    {
        resumed = true;
        super.onResume();
        fullScreen();
        if (tabletop != null) tabletop.onResume();
    }

    @Override protected void onPause()
    {
        // Leaving mid-edit keeps the edits. The editor had the engine paused;
        // finishing resumes it, so that Unity's own onPause below is the one
        // pause it sees.
        if (editor != null) editor.finish(true);
        resumed = false;
        if (controls != null) controls.releaseAll();
        if (tabletop != null) tabletop.onPause();
        super.onPause();
    }

    @Override protected void onDestroy()
    {
        if (tabletop != null) tabletop.onDestroy();
        super.onDestroy();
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
