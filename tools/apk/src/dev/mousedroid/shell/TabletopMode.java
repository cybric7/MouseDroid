package dev.mousedroid.shell;

import android.app.Activity;
import android.content.Context;
import android.graphics.Rect;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.widget.FrameLayout;

// A foldable held half open like a laptop: the game above the fold, the
// on-screen controls below it. Ported from SilksongAndroid's TabletopMode,
// without its second display: MOUSE has no dual-screen menu to put under the
// fold, so that half is simply the controller (buttons, the move stick, and
// everything else a surface to turn the view on).
//
// Where the fold is and whether it is half open come from the device itself,
// through the window extensions library (FoldInfo), in the window's own
// coordinates. That is what makes every shape of foldable work:
//
//   - A Fold with a portrait inner screen runs the game a quarter turn round,
//     so the fold already runs across the landscape window. Half open, the
//     game moves up.
//   - A passport-shaped Fold (Fold 8, Pixel Fold) or a Flip runs the game with
//     the fold DOWN the landscape window. Half open, that is either a book
//     held sideways (nothing to do) or a laptop the player is about to stand
//     up. So while half open the window is allowed to turn upright (the Host
//     lifts the landscape lock); if the player stands the device up, the
//     system rotates the window, the fold now runs across it, and the game
//     takes the upper half in landscape -- the game itself never sees a
//     portrait surface. Opened flat, the landscape lock comes back.
//
// A device without the library falls back to the hinge-angle sensor, and to
// the one shape that can be inferred without it: a near-square inner screen
// turned a quarter turn (the older Folds).
final class TabletopMode implements SensorEventListener, FoldInfo.Listener
{
    interface Host
    {
        /** Half-folded mode began, ended, or the split moved. */
        void onTabletopChanged(boolean active);

        /**
         * True: let the window turn upright (any orientation the sensor
         * picks). False: give the engine's own orientation back.
         */
        void setUprightAllowed(boolean allowed);
    }

    private static final String TAG = "MouseTabletop";
    /** Hinge sensor fallback: half open, with hysteresis so a wobble does not flap. */
    private static final float ENTER_MIN = 50f, ENTER_MAX = 150f;
    private static final float EXIT_MIN = 35f, EXIT_MAX = 165f;
    private static final long SETTLE_MS = 350;
    /** The fold report is debounced by the system already. */
    private static final long FOLD_SETTLE_MS = 150;
    /** Turned upright but the fold still not across: give up after this long. */
    private static final long UPRIGHT_GIVE_UP_MS = 2000;
    /** The landscape lock comes back this long after the mode ends. */
    private static final long RELEASE_UPRIGHT_MS = 300;
    /** A near-square inner screen: the fallback's only safe guess. */
    private static final float BOOK_MAX_ASPECT = 1.4f;

    private final Activity activity;
    private final View root;
    private final View game;
    private final Host host;
    private final Handler handler = new Handler(Looper.getMainLooper());

    // One of these two sources.
    private final FoldInfo foldInfo;
    private FoldInfo.Fold fold;
    private final SensorManager sensors;
    private final Sensor hinge;
    private boolean listening, sensorSaysHalf;

    private boolean active;
    private TabletopGeometry geometry;

    // Upright: the landscape lock is lifted. uprightRefused: it was, the window
    // turned, and the fold still did not run across it; not again until the
    // posture changes.
    private boolean upright, uprightRefused;
    private boolean restorePending;
    private int restoreTries;

    private final Runnable apply = this::apply;
    private final Runnable restoreGame = this::restoreGameLayout;
    private final Runnable releaseUpright = this::releaseUprightNow;
    private final Runnable giveUpUpright = this::giveUpUprightNow;

    private void releaseUprightNow()
    {
        if (!upright) host.setUprightAllowed(false);
    }

    private void giveUpUprightNow()
    {
        if (!upright || active || root.getHeight() <= root.getWidth()) return;
        Log.i(TAG, "Upright, but the fold does not run across the window; back to landscape");
        uprightRefused = true;
        setUpright(false);
    }

    // A knob for testing without folding anything, read once a second:
    //
    //     F=/sdcard/Android/data/dev.mousedroid/files/tabletop_force
    //     adb shell "echo 1 > $F"     # behave as if half open
    //     adb shell "echo 0 > $F"     # behave as if flat
    //     adb shell "rm $F"           # back to the device's own posture
    //
    // Forced half open, the device's fold is used when it runs across the
    // window, and the window's middle otherwise.
    private int forced = -1;
    private final Runnable pollKnob = new Runnable()
    {
        @Override public void run()
        {
            int next = readKnob();
            if (next != forced)
            {
                forced = next;
                Log.i(TAG, "tabletop_force=" + forced);
                handler.removeCallbacks(apply);
                handler.post(apply);
            }
            handler.postDelayed(this, 1000);
        }
    };

    private int readKnob()
    {
        java.io.File dir = activity.getExternalFilesDir(null);
        java.io.File f = dir != null ? new java.io.File(dir, "tabletop_force") : null;
        if (f == null || !f.isFile()) return -1;
        try { return ControlsLayout.readText(f).trim().startsWith("1") ? 1 : 0; }
        catch (java.io.IOException e) { return -1; }
    }

    /**
     * @param root the whole window's content; the fold is placed in it
     * @param game the player's view, a child of a FrameLayout
     */
    TabletopMode(Activity activity, View root, View game, Host host)
    {
        this.activity = activity;
        this.root = root;
        this.game = game;
        this.host = host;
        if (FoldInfo.available())
        {
            foldInfo = new FoldInfo(activity, this);
            sensors = null;
            hinge = null;
            Log.i(TAG, "Following the fold reported by the window extensions");
        }
        else
        {
            foldInfo = null;
            sensors = (SensorManager) activity.getSystemService(Context.SENSOR_SERVICE);
            hinge = sensors != null ? sensors.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) : null;
            Log.i(TAG, hinge != null ? "No window extensions; hinge sensor: " + hinge.getName()
                : "No window extensions and no hinge sensor; tabletop mode only by tabletop_force");
        }
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) handler.post(apply);
        });
    }

    boolean isActive() { return active; }

    /** The current split while active, else null. */
    TabletopGeometry geometry() { return active ? geometry : null; }

    void onResume()
    {
        handler.removeCallbacks(pollKnob);
        handler.post(pollKnob);
        if (foldInfo != null)
        {
            // Reports the current state straight away.
            foldInfo.start();
            return;
        }
        if (hinge == null || listening) return;
        listening = sensors.registerListener(this, hinge, SensorManager.SENSOR_DELAY_UI);
    }

    void onPause()
    {
        handler.removeCallbacks(pollKnob);
        if (foldInfo != null) foldInfo.stop();
        if (!listening) return;
        sensors.unregisterListener(this);
        listening = false;
    }

    void onDestroy()
    {
        onPause();
        handler.removeCallbacksAndMessages(null);
        active = false;
    }

    // -- posture -------------------------------------------------------------

    @Override public void onFoldChanged(FoldInfo.Fold next)
    {
        boolean wasHalf = fold != null && fold.halfOpen, half = next != null && next.halfOpen;
        if (wasHalf != half || (fold == null) != (next == null))
            Log.i(TAG, next != null ? "Fold: " + next : "No fold across the window");
        fold = next;
        handler.removeCallbacks(apply);
        handler.postDelayed(apply, FOLD_SETTLE_MS);
    }

    @Override public void onSensorChanged(SensorEvent event)
    {
        float angle = event.values[0];
        boolean half = sensorSaysHalf
            ? angle >= EXIT_MIN && angle <= EXIT_MAX
            : angle >= ENTER_MIN && angle <= ENTER_MAX;
        if (half == sensorSaysHalf) return;
        sensorSaysHalf = half;
        Log.i(TAG, "Hinge at " + Math.round(angle) + " degrees: " + (half ? "half open" : "not half open"));
        handler.removeCallbacks(apply);
        handler.postDelayed(apply, SETTLE_MS);
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    private boolean postureHalfOpen()
    {
        if (forced >= 0) return forced == 1;
        return foldInfo != null ? fold != null && fold.halfOpen : sensorSaysHalf;
    }

    /** The reported fold in the root's coordinates, or null. */
    private Rect foldInRoot()
    {
        if (fold == null) return null;
        Rect b = new Rect(fold.bounds);
        int[] at = new int[2];
        root.getLocationInWindow(at);
        b.offset(-at[0], -at[1]);
        return b;
    }

    /**
     * The fold when it runs right across the window, else null. The whole
     * width is required: just after the window turns, the last report is in
     * the old window's coordinates and must not be mistaken for a new one.
     */
    private Rect foldAcross(int w, int h)
    {
        if (foldInfo != null)
        {
            Rect b = foldInRoot();
            if (b != null && b.width() > b.height() && b.left <= 1 && b.right >= w - 1
                && b.top > 0 && b.bottom < h)
                return b;
        }
        else if (legacyHingeAcross(w, h)) return new Rect(0, h / 2, w, h / 2);
        return forced == 1 ? new Rect(0, h / 2, w, h / 2) : null;
    }

    /** Half open with the fold down a landscape window: standing up would put it across. */
    private boolean couldStandUpright(int w, int h)
    {
        if (foldInfo == null || uprightRefused || w <= h) return false;
        if (activity.isInMultiWindowMode()) return false;
        Rect b = foldInRoot();
        return b != null && b.height() > b.width() && b.top <= 1 && b.bottom >= h - 1;
    }

    /**
     * Without the window extensions: the hinge of a book-style foldable runs
     * top to bottom in its inner screen's natural orientation, so across a
     * landscape window only when the display is turned a quarter turn. That
     * holds for near-square inner screens only; a tall one is a clamshell,
     * whose fold runs the other way, and is left alone.
     */
    private boolean legacyHingeAcross(int w, int h)
    {
        int rotation = activity.getWindowManager().getDefaultDisplay().getRotation();
        boolean quarterTurn = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
        Rect b = activity.getWindowManager().getMaximumWindowMetrics().getBounds();
        float aspect = Math.max(b.width(), b.height()) / (float) Math.max(1, Math.min(b.width(), b.height()));
        return quarterTurn && w > h && aspect <= BOOK_MAX_ASPECT;
    }

    private void apply()
    {
        int w = root.getWidth(), h = root.getHeight();
        if (w <= 0 || h <= 0) { leave(); return; }

        if (!postureHalfOpen())
        {
            uprightRefused = false;
            leave();
            setUpright(false);
            return;
        }

        Rect across = foldAcross(w, h);
        if (across != null)
        {
            handler.removeCallbacks(giveUpUpright);
            enter(new TabletopGeometry(w, h, across.top, across.bottom));
            return;
        }

        leave();
        if (couldStandUpright(w, h)) setUpright(true);
        else if (upright && h > w)
        {
            // Turned upright, and the fold not (yet) across: the report may
            // still be on its way. Give it a moment before giving up.
            handler.removeCallbacks(giveUpUpright);
            handler.postDelayed(giveUpUpright, UPRIGHT_GIVE_UP_MS);
        }
    }

    // -- the game's view -----------------------------------------------------

    /**
     * The game's view is pinned to an explicit size whenever the window is
     * about to turn (the window turning then changes nothing for it, and the
     * engine never gets a portrait surface), and put back to the whole window
     * once the window is landscape again.
     */
    private void setUpright(boolean allowed)
    {
        if (upright == allowed) return;
        upright = allowed;
        handler.removeCallbacks(releaseUpright);
        if (allowed)
        {
            if (!active) pinGame(root.getWidth(), root.getHeight());
            Log.i(TAG, "Half open with the fold down the window: may turn upright");
            host.setUprightAllowed(true);
        }
        else
        {
            handler.removeCallbacks(giveUpUpright);
            handler.postDelayed(releaseUpright, RELEASE_UPRIGHT_MS);
            if (!active && !restorePending)
            {
                restorePending = true;
                handler.postDelayed(restoreGame, RELEASE_UPRIGHT_MS * 2);
            }
        }
    }

    private void pinGame(int w, int h)
    {
        if (w <= 0 || h <= 0) return;
        android.view.ViewGroup.LayoutParams lp = game.getLayoutParams();
        if (lp instanceof FrameLayout.LayoutParams && lp.width == w && lp.height == h
            && ((FrameLayout.LayoutParams) lp).gravity == (Gravity.TOP | Gravity.LEFT)) return;
        game.setLayoutParams(new FrameLayout.LayoutParams(w, h, Gravity.TOP | Gravity.LEFT));
    }

    private void restoreGameLayout()
    {
        restorePending = false;
        if (active) return;
        android.view.ViewGroup.LayoutParams lp = game.getLayoutParams();
        if (!upright && lp != null && lp.width == FrameLayout.LayoutParams.MATCH_PARENT
            && lp.height == FrameLayout.LayoutParams.MATCH_PARENT)
        {
            // Already the whole window; nothing to wait for.
            restoreTries = 0;
            return;
        }
        int w = root.getWidth(), h = root.getHeight();
        if (h > w && restoreTries++ < 10)
        {
            // Still upright: wait for the window to turn back first.
            restorePending = true;
            handler.postDelayed(restoreGame, 300);
            return;
        }
        restoreTries = 0;
        if (upright)
        {
            // Book posture on a device that may still be stood up: keep the
            // game pinned, at the window's size.
            if (w > h) pinGame(w, h);
            return;
        }
        game.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private void enter(TabletopGeometry geo)
    {
        handler.removeCallbacks(restoreGame);
        restorePending = false;
        restoreTries = 0;
        boolean moved = !geo.same(geometry);
        geometry = geo;
        pinGame(geo.windowW, geo.gameBottom);
        if (!active || moved)
        {
            active = true;
            Log.i(TAG, "Tabletop: " + geo);
            host.onTabletopChanged(true);
        }
    }

    private void leave()
    {
        if (active)
        {
            active = false;
            Log.i(TAG, "Tabletop off");
            host.onTabletopChanged(false);
        }
        if (!restorePending) restoreGameLayout();
    }
}
