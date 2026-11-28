package dev.mousedroid.shell;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The launcher's render scale, FSR upscaling and automatic heat control, for the game.
 *
 * The settings are the launcher's ("launcher" preferences, read when the game starts):
 * render_scale 50-100 (%), render_fsr, heat_control. They go to the game through PadState
 * (offsets 52-63), where tools/compat/RenderScale.cs applies them to the render pipeline.
 *
 * Heat control: MOUSE is a PC game, and on a tablet at a high resolution the GPU runs flat out
 * and reaches 105 C, where Android reports it as severe and the chip slows itself down (seen on
 * a OnePlus Pad 3, 2026-11-28: 103-105 C and 31 fps; at render scale 0.7, ~80 C and 40 fps).
 * A thread here reads the GPU's own temperature sensors every 2 s and lowers a factor the
 * render scale is multiplied by, one step at a time, while the GPU is above 95 C, and raises it
 * again once it has stayed below 85 C. Where the sensors cannot be read it follows Android's
 * thermal headroom instead (PowerManager.getThermalHeadroom, 1.0 = severe).
 *
 * Why not lower: on the Pad 3 the GPU also settles at 86-91 C at full scale and at 0.55 once the
 * tablet is warm through (the chip limits itself there). A 90/80 band slid to the floor and never
 * came back, for a temperature that is safe; the band is for keeping clear of 105 C.
 */
public final class HeatControl
{
    private static final String TAG = "MouseHeat";

    public static final String KEY_SCALE = "render_scale", KEY_FSR = "render_fsr", KEY_HEAT = "heat_control";
    public static final int DEFAULT_SCALE = 100, MIN_SCALE = 50;
    public static final boolean DEFAULT_FSR = false, DEFAULT_HEAT = true;

    /** GPU temperature, C: step down at or above HOT, quickly at or above SEVERE, back up at or below COOL. */
    public static final float HOT = 95f, SEVERE = 100f, COOL = 85f;
    /** The same with Android's thermal headroom, where there are no GPU sensors to read. */
    private static final float HOT_HEADROOM = 0.9f, SEVERE_HEADROOM = 1.0f, COOL_HEADROOM = 0.75f;

    private static final long TICK_MS = 2000, DOWN_EVERY_MS = 4000, UP_AFTER_MS = 15000;
    private static final float STEP = 0.05f;
    /** The render scale heat control never goes below. */
    private static final float FLOOR = MIN_SCALE / 100f;

    private static volatile Thread thread;

    private HeatControl() {}

    /** Render scale the launcher stores (50-100, %), clamped. */
    public static int scalePercent(SharedPreferences prefs)
    {
        return Math.max(MIN_SCALE, Math.min(100, prefs.getInt(KEY_SCALE, DEFAULT_SCALE)));
    }

    /** Hands the launcher's settings to the game and starts heat control when it is on. */
    public static void start(Context c)
    {
        // The launcher is another process: read afresh.
        SharedPreferences prefs = c.getSharedPreferences("launcher", Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
        float scale = scalePercent(prefs) / 100f;
        boolean fsr = prefs.getBoolean(KEY_FSR, DEFAULT_FSR), heat = prefs.getBoolean(KEY_HEAT, DEFAULT_HEAT);
        PadState.render(scale, fsr);
        Log.i(TAG, String.format(Locale.ROOT, "render scale %.2f, FSR %s, heat control %s",
            scale, fsr ? "on" : "off", heat ? "on" : "off"));
        if (!heat || thread != null) return;
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        Thread t = new Thread(() -> run(scale, pm), "MouseHeat");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        thread = t;
        t.start();
    }

    public static void stop()
    {
        Thread t = thread;
        thread = null;
        if (t != null) t.interrupt();
    }

    private static void run(float scale, PowerManager pm)
    {
        List<File> gpu = gpuSensors();
        boolean useSensors = !gpu.isEmpty() && gpuTemperature(gpu) > 0;
        boolean useHeadroom = !useSensors && Build.VERSION.SDK_INT >= 30 && pm != null;
        if (useSensors) Log.i(TAG, "following the GPU temperature (" + gpu.size() + " sensors)");
        else if (useHeadroom) Log.i(TAG, "no GPU temperature to read: following Android's thermal headroom");
        else { Log.w(TAG, "no GPU temperature and no thermal headroom on this device: heat control is off"); return; }

        float hot = useSensors ? HOT : HOT_HEADROOM, severe = useSensors ? SEVERE : SEVERE_HEADROOM,
            cool = useSensors ? COOL : COOL_HEADROOM;
        // The heat factor may not take the render scale below FLOOR.
        float lowest = Math.min(1f, FLOOR / scale);
        float factor = 1f;
        long lastChange = 0, coolSince = -1;
        while (thread == Thread.currentThread())
        {
            try { Thread.sleep(TICK_MS); }
            catch (InterruptedException e) { return; }
            float v = useSensors ? gpuTemperature(gpu) : headroom(pm);
            if (Float.isNaN(v) || v <= 0 && useSensors) continue;
            long now = System.currentTimeMillis();
            float next = factor;
            if (v >= severe || v >= hot && now - lastChange >= DOWN_EVERY_MS)
            {
                coolSince = -1;
                next = Math.max(lowest, factor - (v >= severe ? 2 * STEP : STEP));
            }
            else if (v <= cool)
            {
                if (coolSince < 0) coolSince = now;
                if (now - coolSince >= UP_AFTER_MS && now - lastChange >= UP_AFTER_MS)
                    next = Math.min(1f, factor + STEP);
            }
            else coolSince = -1;
            // The render pipeline draws anything within 5 % of full size at full size: skip that band.
            float s = scale * next;
            if (s > 0.945f && s < 0.995f) next = next < factor ? (0.9f / scale) : 1f;
            if (Math.abs(next - factor) < 1e-4f) continue;
            factor = next;
            lastChange = now;
            PadState.heat(factor);
            Log.i(TAG, String.format(Locale.ROOT, "%s -> render scale %.2f (heat factor %.2f)",
                useSensors ? String.format(Locale.ROOT, "GPU %.0f C", v) : String.format(Locale.ROOT, "headroom %.2f", v),
                scale * factor, factor));
        }
    }

    /** The thermal zones whose type names the GPU (Qualcomm: gpuss-0 ... gpuss-7). */
    private static List<File> gpuSensors()
    {
        List<File> out = new ArrayList<>();
        File[] zones = new File("/sys/class/thermal").listFiles();
        if (zones == null) return out;
        for (File z : zones)
        {
            if (!z.getName().startsWith("thermal_zone")) continue;
            String type = read(new File(z, "type"));
            if (type != null && type.trim().toLowerCase(Locale.ROOT).startsWith("gpu")) out.add(new File(z, "temp"));
        }
        return out;
    }

    /** The hottest GPU sensor, C; 0 when none could be read. */
    private static float gpuTemperature(List<File> sensors)
    {
        float max = 0;
        for (File f : sensors)
        {
            String s = read(f);
            if (s == null) continue;
            try
            {
                float v = Float.parseFloat(s.trim());
                if (v > 1000) v /= 1000f;   // millidegrees, as most kernels report them
                if (v > max && v < 200) max = v;
            }
            catch (NumberFormatException ignored) {}
        }
        return max;
    }

    private static float headroom(PowerManager pm)
    {
        try { return pm.getThermalHeadroom(10); }
        catch (Throwable t) { return Float.NaN; }
    }

    private static String read(File f)
    {
        try (FileInputStream in = new FileInputStream(f))
        {
            byte[] b = new byte[64];
            int n = in.read(b);
            return n > 0 ? new String(b, 0, n, StandardCharsets.US_ASCII) : null;
        }
        catch (IOException | SecurityException e) { return null; }
    }
}
