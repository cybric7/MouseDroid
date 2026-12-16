package dev.mousedroid.shell;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

/**
 * Gyro aiming: turning the device turns the view.
 *
 * The launcher's "Gyro aiming" box (preferences gyro_aim, gyro_sens) is read when the game
 * starts. The gyroscope's rate of turn is integrated here into degrees of yaw and pitch and
 * handed to the game through PadState (offsets 64-71); tools/compat/Pad.cs adds them to the
 * view rotation the same way as touch look, so the game's zoom multiplier applies and nothing
 * moves while a menu or a cutscene has the view.
 *
 * "Local space" gyro: the screen's own up axis is yaw and its right axis is pitch, whichever
 * way up the device is held (the display rotation is followed: the game is landscape either way
 * round). Turning the device like a window onto the game turns the view the same way, at the
 * sensitivity's multiple of the real turn.
 */
public final class GyroAim implements SensorEventListener
{
    private static final String TAG = "MouseGyro";

    public static final String KEY_ON = "gyro_aim", KEY_SENS = "gyro_sens";
    public static final boolean DEFAULT_ON = false;
    /** Sensitivity, view degrees per degree the device turns, in tenths (launcher slider). */
    public static final int DEFAULT_SENS = 15, MIN_SENS = 5, MAX_SENS = 40;

    /** Below this rate of turn (deg/s) the turn is scaled down towards zero: hands shake and
     *  the sensor drifts a little, and the view should hold still when the device does. */
    private static final float TIGHTEN = 1.2f;
    /** Gaps longer than this between two readings (s) are not integrated: the game was paused. */
    private static final float MAX_DT = 0.1f;
    private static final int RATE_US = 5000;   // 200 Hz
    private static final long ROTATION_EVERY_MS = 500;

    private final Activity activity;
    private final SensorManager sensors;
    private final Sensor gyro;
    private final float sens;
    private long lastNs;
    private int rotation;
    private long rotationAt;
    private boolean listening;

    private GyroAim(Activity activity, SensorManager sensors, Sensor gyro, float sens)
    {
        this.activity = activity;
        this.sensors = sensors;
        this.gyro = gyro;
        this.sens = sens;
    }

    public static int sensTenths(SharedPreferences prefs)
    {
        return Math.max(MIN_SENS, Math.min(MAX_SENS, prefs.getInt(KEY_SENS, DEFAULT_SENS)));
    }

    /** Null when the launcher has gyro aiming off or the device has no gyroscope. */
    static GyroAim create(Activity a)
    {
        SharedPreferences prefs = a.getSharedPreferences("launcher", Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
        if (!prefs.getBoolean(KEY_ON, DEFAULT_ON)) return null;
        SensorManager sm = (SensorManager) a.getSystemService(Context.SENSOR_SERVICE);
        Sensor g = sm != null ? sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) : null;
        if (g == null)
        {
            Log.w(TAG, "no gyroscope; gyro aiming off");
            return null;
        }
        float sens = sensTenths(prefs) / 10f;
        Log.i(TAG, "gyro aiming on, x" + sens + " (" + g.getName() + ")");
        return new GyroAim(a, sm, g, sens);
    }

    void onResume()
    {
        if (listening) return;
        lastNs = 0;
        rotationAt = 0;
        listening = sensors.registerListener(this, gyro, RATE_US);
    }

    void onPause()
    {
        if (!listening) return;
        sensors.unregisterListener(this);
        listening = false;
    }

    @SuppressWarnings("deprecation")   // getDefaultDisplay: still the activity's display below API 30
    private int rotation()
    {
        long now = SystemClock.uptimeMillis();
        if (now - rotationAt >= ROTATION_EVERY_MS)
        {
            rotationAt = now;
            Display d = android.os.Build.VERSION.SDK_INT >= 30 ? activity.getDisplay()
                : activity.getWindowManager().getDefaultDisplay();
            if (d != null) rotation = d.getRotation();
        }
        return rotation;
    }

    @Override public void onSensorChanged(SensorEvent e)
    {
        long ns = e.timestamp;
        long prev = lastNs;
        lastNs = ns;
        if (prev == 0) return;
        float dt = (ns - prev) * 1e-9f;
        if (dt <= 0f || dt > MAX_DT) return;

        // Rate of turn (rad/s) about the device's natural axes -> about the screen's
        // (x right, y up, z out of the glass towards the player).
        float dx = e.values[0], dy = e.values[1];
        float sx, sy;
        switch (rotation())
        {
            case Surface.ROTATION_90:  sx = -dy; sy = dx;  break;
            case Surface.ROTATION_180: sx = -dx; sy = -dy; break;
            case Surface.ROTATION_270: sx = dy;  sy = -dx; break;
            default:                   sx = dx;  sy = dy;  break;
        }
        // About the screen's up axis, positive turns the view left; about its right axis,
        // positive tips the top edge towards the player: the view looks up. The game wants
        // yaw right-positive and pitch down-positive.
        float yaw = (float) Math.toDegrees(-sy);
        float pitch = (float) Math.toDegrees(-sx);

        float speed = (float) Math.sqrt(yaw * yaw + pitch * pitch);
        if (speed < TIGHTEN)
        {
            float k = speed / TIGHTEN;
            yaw *= k;
            pitch *= k;
        }
        PadState.gyro(yaw * dt * sens, pitch * dt * sens);
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
}
