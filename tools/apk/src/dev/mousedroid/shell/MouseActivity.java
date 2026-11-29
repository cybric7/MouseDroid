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
// The game's code (libil2cpp.so) is in the APK, built on a PC, unless "Build on this phone" has
// installed one built here (<files>/pkg, see stageCode): then that one is loaded, with the
// il2cpp metadata that belongs to it. The sound engine's libraries are the player's own
// (launcher/WwiseFiles) and are loaded from <files>/wwise when they are there.
//
// On a foldable held half open the player's view takes the part of the window
// above the fold and the controls move below it (TabletopMode).
//
// PlayerBase is Unity's UnityPlayerActivity under a name of ours in the usual APK, and an
// activity of our own doing the same in the NO_GAME=1 APK, which has no class of Unity's in it
// (tools/apk/base). That APK has no engine or game code either: all of it then comes from app
// storage (GameCode), through the same folder of links described at stageCode.
public class MouseActivity extends PlayerBase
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
    private ControllerRumble rumble;
    // The launcher's "Gyro aiming" (null when off or there is no gyroscope).
    private GyroAim gyro;
    // Half folded upright (see TabletopMode): the orientation the engine asked
    // for is kept here and given back when the device is opened flat.
    private boolean upright;
    private int engineOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;

    @Override protected void onCreate(Bundle savedInstanceState)
    {
        Diag.start(getExternalFilesDir(null));
        stageData();
        stageCode();
        // Lossless Scaling frame generation, when the launcher has it on (before the engine loads).
        FrameGen.start(this);
        // The launcher's render scale, FSR and heat control (PadState, tools/compat/RenderScale.cs).
        HeatControl.start(this);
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
        rumble = new ControllerRumble(this);
        rumble.start();
        gyro = GyroAim.create(this);
    }

    private android.os.Vibrator rumbleTarget;
    private boolean rumbleTried;

    /**
     * The game's rumble goes to whichever vibrator this returns: Wwise's Motion plug-in asks
     * for it from native code. Native callers (that and Unity's engine) get one that follows
     * the controllers (ControllerRumble); Java callers -- Android's own touch feedback among
     * them -- get the phone's, as always.
     */
    @SuppressWarnings("deprecation")   // VIBRATOR_SERVICE: what the plug-in asks for
    @Override public Object getSystemService(String name)
    {
        if (VIBRATOR_SERVICE.equals(name)) logVibratorCaller();
        if (VIBRATOR_SERVICE.equals(name) && calledFromNative())
        {
            synchronized (this)
            {
                if (!rumbleTried)
                {
                    rumbleTried = true;
                    rumbleTarget = ControllerRumble.target((android.os.Vibrator) super.getSystemService(name));
                }
                if (rumbleTarget != null) return rumbleTarget;
            }
            android.os.Vibrator pad = ControllerRumble.padVibrator();
            if (pad != null) return pad;
        }
        return super.getSystemService(name);
    }

    private int vibratorCallsLogged;

    /** Who asks for the vibrator: the first few askers, on the thread they ask from. */
    private void logVibratorCaller()
    {
        if (vibratorCallsLogged >= 8) return;
        vibratorCallsLogged++;
        StackTraceElement[] st = new Throwable().getStackTrace();
        StringBuilder sb = new StringBuilder("rumble: vibrator asked for on ")
            .append(Thread.currentThread().getName()).append(", native caller ").append(calledFromNative(1))
            .append(", stack");
        for (int i = 1; i < Math.min(st.length, 6); i++) sb.append(" | ").append(st[i]);
        Log.i(TAG, sb.toString());
    }

    /** True when the method calling this one was called by native code through JNI. */
    private static boolean calledFromNative() { return calledFromNative(1); }

    /** The same, for the method `depth` frames further up than the caller of this one. */
    private static boolean calledFromNative(int depth)
    {
        StackTraceElement[] st = new Throwable().getStackTrace();
        // [0] here, [1] the overload above or the logger, [depth + 1] getSystemService,
        // [depth + 2] its caller: a native method, or nothing on a thread native code attached.
        int caller = depth + 2;
        return st.length <= caller || st[caller].isNativeMethod();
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
        if (gyro != null) gyro.onResume();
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
        if (gyro != null) gyro.onPause();
        super.onPause();
    }

    @Override protected void onDestroy()
    {
        if (tabletop != null) tabletop.onDestroy();
        if (rumble != null) rumble.stop();
        HeatControl.stop();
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

    // ── code that is not in the APK ─────────────────────────────────────────────────────────

    /**
     * <files>/pkg when "Build on this phone" has installed a whole build there, else null.
     * The marker is written last and removed first by build/BuildInstallation.kt, so a build
     * that stopped half-way is never started.
     */
    private File phoneBuild() { return GameCode.phoneBuild(this); }

    /** The APK's own library folder, as Android set it up (kept: the folder handed out changes). */
    private static String apkNativeDir;
    /** The folder handed out as nativeLibraryDir instead, or null for the APK's own. */
    private String nativeDir;

    /**
     * Points the engine at native code in app storage instead of the copies in the APK: the
     * game code built on this phone, and the player's own Wwise libraries. With neither
     * there, nothing is changed and the APK's libraries load as always.
     *
     * Native libraries are found in three ways here, and all three must give the same file,
     * or two copies of one library end up loaded (seen: the APK's libil2cpp.so initialised by
     * Unity's loader and the phone's then used by the engine):
     *   - Unity's loader (libmain) opens <nativeLibraryDir>/libunity.so and /libil2cpp.so,
     *     and Wwise opens its plug-ins from the same folder;
     *   - the engine asks the class loader, findLibrary("il2cpp");
     *   - the game's code opens the sound engine by bare name.
     * So one folder is made that stands for the APK's (a link to every library in it) with
     * the libraries from app storage in place of their namesakes, and that folder is what
     * nativeLibraryDir and the class loader's list say. The sound engine is also loaded
     * here, by path: a bare name is looked up among loaded libraries first.
     */
    private void stageCode()
    {
        if (apkNativeDir == null) apkNativeDir = getApplicationContext().getApplicationInfo().nativeLibraryDir;
        File build = phoneBuild();
        File wwise = new File(getFilesDir(), "wwise");
        // The sound engine. By default the built-in one (tools/sound/engine); Audiokinetic's Wwise
        // when the player chose it in the launcher and its libraries are there (imported into
        // <files>/wwise, or in a PC-built APK).
        boolean haveWwise = new File(wwise, WWISE[0]).isFile() || new File(apkNativeDir, WWISE[0]).isFile();
        boolean useWwise = haveWwise && GameCode.wantsWwise(this);
        boolean ownWwise = useWwise && new File(wwise, WWISE[0]).isFile();
        // The APK without an engine (NO_GAME=1): libunity.so and libmain.so from app storage.
        File engine = !GameCode.engineInApk(new File(apkNativeDir)) && GameCode.engineStaged(this)
            ? GameCode.engineDir(this) : null;
        // Not Wwise: our own library takes the sound engine's name. The built-in engine, or in an
        // APK without it the do-nothing one (the game then starts and stays silent); without
        // either, the game's code would meet a missing library at every sound call.
        File silent = null;
        if (!useWwise)
        {
            File builtin = new File(apkNativeDir, GameCode.BUILTIN_SOUND), quiet = new File(apkNativeDir, GameCode.SILENT_SOUND);
            silent = builtin.isFile() ? builtin : quiet.isFile() ? quiet : null;
        }
        if (build != null || ownWwise || engine != null || silent != null)
        {
            File view = nativeFolder(build, ownWwise ? wwise : null, engine, silent);
            if (view != null)
            {
                nativeDir = view.getAbsolutePath();
                getApplicationContext().getApplicationInfo().nativeLibraryDir = nativeDir;
                preferNativeDirs(java.util.Collections.singletonList(nativeDir));
                Log.i(TAG, (build != null ? "game code built on this phone" : "game code from the APK")
                    + ": findLibrary(\"il2cpp\") -> " + real(findLibrary("il2cpp")));
            }
        }
        if (silent != null)
        {
            // By path, through the link that carries the sound engine's name, for the same
            // reason as the real one below.
            File so = nativeDir != null ? new File(nativeDir, WWISE[0]) : silent;
            try { System.load(so.getAbsolutePath()); Log.i(TAG, "sound engine: our own (" + real(so.getPath()) + ")"); }
            catch (Throwable t) { Log.e(TAG, "sound engine: could not load our own " + so + ": " + t); }
        }
        if (ownWwise)
        {
            for (String name : WWISE)
            {
                File so = new File(wwise, name);
                if (!so.isFile()) continue;
                try { System.load(so.getAbsolutePath()); Log.i(TAG, "sound engine: loaded " + so); }
                catch (Throwable t) { Log.e(TAG, "sound engine: could not load " + so + ": " + t); }
            }
        }
        stageIl2cppData(build);
    }

    private static final String[] WWISE = { "libAkUnitySoundEngine.so", "libMasteringSuite.so", "libAkMotion.so" };

    /**
     * <files>/nativelibs: a link to every library of the APK, with libil2cpp.so from [build]
     * and the Wwise libraries from [wwise] instead where those are given; Unity's engine from
     * [engine] when the APK has none; [silent] under the sound engine's name when there is no
     * sound engine. Made afresh on every start (the APK's folder moves with each install).
     * Null when it could not be made; the APK's libraries are then used as they are.
     */
    private File nativeFolder(File build, File wwise, File engine, File silent)
    {
        try
        {
            File view = new File(getFilesDir(), "nativelibs");
            view.mkdirs();
            File[] old = view.listFiles();
            if (old != null) for (File f : old) f.delete();
            java.util.Map<String, File> libs = new java.util.TreeMap<>();
            File[] own = new File(apkNativeDir).listFiles();
            if (own == null) throw new java.io.IOException("cannot list " + apkNativeDir);
            for (File f : own) libs.put(f.getName(), f);
            if (build != null) libs.put("libil2cpp.so", new File(build, "lib/arm64/libil2cpp.so"));
            if (engine != null) for (String name : GameCode.ENGINE) libs.put(name, new File(engine, name));
            if (silent != null) libs.put(WWISE[0], silent);
            if (wwise != null)
                for (String name : WWISE)
                    if (new File(wwise, name).isFile()) libs.put(name, new File(wwise, name));
            for (java.util.Map.Entry<String, File> e : libs.entrySet())
                android.system.Os.symlink(e.getValue().getAbsolutePath(), new File(view, e.getKey()).getAbsolutePath());
            return view;
        }
        catch (Exception e)
        {
            Log.e(TAG, "could not make the library folder: " + e);
            return null;
        }
    }

    /** Where a path really leads (through the links of nativeFolder), for the log. */
    private static String real(String path)
    {
        try { return path == null ? "null" : new File(path).getCanonicalPath(); }
        catch (java.io.IOException e) { return path; }
    }

    @Override public ApplicationInfo getApplicationInfo()
    {
        ApplicationInfo info = super.getApplicationInfo();
        if (nativeDir != null) info.nativeLibraryDir = nativeDir;
        return info;
    }

    /**
     * Puts folders at the front of the class loader's list of library folders, which is what
     * findLibrary walks. The platform's addNativePath appends (SilksongAndroid's
     * GameActivity.addNativeLibraryPath); appended is not enough here, where the APK has a
     * libil2cpp.so of its own, so the new entries are then moved to the front.
     */
    private void preferNativeDirs(java.util.List<String> dirs)
    {
        try
        {
            ClassLoader loader = getApplicationContext().getClassLoader();
            java.lang.reflect.Field f = Class.forName("dalvik.system.BaseDexClassLoader").getDeclaredField("pathList");
            f.setAccessible(true);
            Object pathList = f.get(loader);
            java.lang.reflect.Field elements = pathList.getClass().getDeclaredField("nativeLibraryPathElements");
            elements.setAccessible(true);
            Object before = elements.get(pathList);
            int had = java.lang.reflect.Array.getLength(before);

            java.lang.reflect.Method add = pathList.getClass().getDeclaredMethod("addNativePath", java.util.Collection.class);
            add.setAccessible(true);
            add.invoke(pathList, dirs);

            Object after = elements.get(pathList);
            int have = java.lang.reflect.Array.getLength(after);
            if (have == had) return;   // they were there already (the activity was created again)
            Object front = java.lang.reflect.Array.newInstance(after.getClass().getComponentType(), have);
            for (int i = 0; i < have; i++)
                java.lang.reflect.Array.set(front, i, java.lang.reflect.Array.get(after, (i + had) % have));
            elements.set(pathList, front);
        }
        catch (Exception e)
        {
            Log.e(TAG, "could not add " + dirs + " to the library path: " + e);
        }
    }

    /** The question the engine asks, so the log says outright what it will be told. */
    private String findLibrary(String name)
    {
        try
        {
            java.lang.reflect.Method m = ClassLoader.class.getDeclaredMethod("findLibrary", String.class);
            m.setAccessible(true);
            return (String) m.invoke(getApplicationContext().getClassLoader(), name);
        }
        catch (Exception e) { return "<unavailable: " + e + ">"; }
    }

    /**
     * il2cpp's metadata must be the one made together with the library that reads it.
     *
     * The engine reads it from <external files>/il2cpp (Metadata/global-metadata.dat and
     * Resources/), which it fills from data.apk whenever the id in il2cpp/unity.ver is not the
     * one in data.apk (assets/bin/Data/unity_app_guid). data.apk carries the PC build's
     * metadata, 36 MB at the front of a 4 GB file nobody wants to rebuild.
     *
     * So for a library built on this phone, its metadata is put into that folder and
     * unity.ver is set to data.apk's id: the engine finds nothing to unpack and reads ours.
     * ".phone-build" remembers which build the folder holds. Without a phone build, a folder
     * left in that state has its unity.ver removed, and the engine unpacks the PC's again.
     */
    private void stageIl2cppData(File build)
    {
        File ext = getExternalFilesDir(null);
        File dir = new File(ext, "il2cpp");
        File mark = new File(dir, ".phone-build"), ver = new File(dir, "unity.ver");
        try
        {
            if (build == null)
            {
                if (mark.exists())
                {
                    ver.delete();
                    mark.delete();
                    Log.i(TAG, "il2cpp data: back to the copy in data.apk (the engine unpacks it again)");
                }
                return;
            }
            String id = readText(new File(build, ".built"));
            String guid = null;
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(new File(ext, "data.apk")))
            {
                java.util.zip.ZipEntry e = zip.getEntry("assets/bin/Data/unity_app_guid");
                if (e != null)
                    try (java.io.InputStream in = zip.getInputStream(e)) { guid = new String(readAll(in), "UTF-8"); }
            }
            if (guid == null || guid.isEmpty())
            {
                Log.e(TAG, "il2cpp data: data.apk has no unity_app_guid; the phone-built code will not match its metadata");
                return;
            }
            if (id.equals(readText(mark)) && guid.equals(readText(ver)))
            {
                Log.i(TAG, "il2cpp data: already this phone's build");
                return;
            }
            // Unmarked first: if this is interrupted, the engine unpacks the PC's metadata
            // and the next start does this again.
            ver.delete();
            mark.delete();
            long bytes = 0;
            for (String sub : new String[] { "Metadata", "Resources" })
            {
                File to = new File(dir, sub);
                to.mkdirs();
                File[] old = to.listFiles();
                if (old != null) for (File x : old) x.delete();
                File[] from = new File(build, "il2cpp/" + sub).listFiles();
                if (from == null) continue;
                for (File x : from)
                {
                    try (java.io.InputStream in = new java.io.FileInputStream(x);
                         java.io.OutputStream out = new java.io.FileOutputStream(new File(to, x.getName())))
                    {
                        byte[] buffer = new byte[1 << 20];
                        for (int n; (n = in.read(buffer)) > 0; ) { out.write(buffer, 0, n); bytes += n; }
                    }
                }
            }
            writeText(ver, guid);
            writeText(mark, id);
            Log.i(TAG, "il2cpp data: this phone's build put in " + dir + " (" + bytes + " bytes, id " + guid + ")");
        }
        catch (Exception e)
        {
            Log.e(TAG, "il2cpp data: could not stage: " + e);
        }
    }

    private static byte[] readAll(java.io.InputStream in) throws java.io.IOException
    {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
        return out.toByteArray();
    }

    /** The file's text, or "" when it cannot be read. */
    private static String readText(File f)
    {
        try (java.io.InputStream in = new java.io.FileInputStream(f)) { return new String(readAll(in), "UTF-8"); }
        catch (java.io.IOException e) { return ""; }
    }

    private static void writeText(File f, String text) throws java.io.IOException
    {
        try (java.io.OutputStream out = new java.io.FileOutputStream(f)) { out.write(text.getBytes("UTF-8")); }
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
