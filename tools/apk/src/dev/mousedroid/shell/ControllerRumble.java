package dev.mousedroid.shell;

import android.content.Context;
import android.hardware.input.InputManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import android.view.InputDevice;

// Rumble on the controller, not the phone.
//
// The game sends its rumble through Wwise's Motion device, and adds that output only while
// a gamepad is connected (InputManager.HandleGamepadHaptics). On Android, Wwise's Motion
// plug-in (libAkMotion.so) has a single target: the vibrator it gets once, from native code,
// by calling the activity's getSystemService("vibrator") -- the phone's own. It keeps that
// object for good, so handing it a controller's vibrator would leave it on a controller
// that was disconnected, and on the phone when one is connected later.
//
// So MouseActivity hands native callers a Target instead: a Vibrator of ours that passes
// every call on to whatever is connected at that moment -- a game controller's motors when
// there is one, else the phone's (the on-screen controls are a gamepad to the game too, and
// then the phone in the player's hands is what should rumble). It has to be a real Vibrator:
// Unity's engine asks for the same service from native code (SystemInfo.supportsVibration)
// and calls android.os.Vibrator's own methods on what it gets.
//
// Vibrator's constructor is hidden from the SDK (public in the framework), so this file is
// compiled against a stand-in for that one class (tools/apk/compile-stubs) that never goes
// into the APK.
//
// The built-in sound engine has no Motion device: with it there is no rumble at all yet.
final class ControllerRumble implements InputManager.InputDeviceListener
{
    private static final String TAG = "MouseDroid";
    private static volatile Vibrator pad;
    private static volatile boolean padKnown;

    private final InputManager input;

    ControllerRumble(Context context)
    {
        input = (InputManager) context.getSystemService(Context.INPUT_SERVICE);
    }

    void start()
    {
        // Called on the main thread; events come on it too.
        if (input != null) input.registerInputDeviceListener(this, null);
    }

    void stop()
    {
        if (input != null) input.unregisterInputDeviceListener(this);
    }

    @Override public void onInputDeviceAdded(int id) { padKnown = false; }
    @Override public void onInputDeviceRemoved(int id) { padKnown = false; }
    @Override public void onInputDeviceChanged(int id) { padKnown = false; }

    private static boolean isPad(InputDevice d)
    {
        if (d == null || d.isVirtual()) return false;
        int s = d.getSources();
        return (s & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
            || (s & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    /**
     * The vibrator of a connected game controller: one that has motors if any does. A
     * controller without motors still gets its own (silent) vibrator, so that its rumble
     * does not end up in the phone. Null with no controller connected. Looked up again
     * after any input device comes, goes or changes.
     */
    @SuppressWarnings("deprecation")   // InputDevice.getVibrator: getVibratorManager() is API 31
    static Vibrator padVibrator()
    {
        if (padKnown) return pad;
        Vibrator found = null;
        for (int id : InputDevice.getDeviceIds())
        {
            InputDevice d = InputDevice.getDevice(id);
            if (!isPad(d)) continue;
            Vibrator v = d.getVibrator();
            if (v == null) continue;
            if (v.hasVibrator()) { found = v; break; }
            if (found == null) found = v;
        }
        pad = found;
        padKnown = true;
        return found;
    }

    /** What native code gets for getSystemService("vibrator"), or null if it cannot be made. */
    static Vibrator target(Vibrator phone)
    {
        try
        {
            return new Target(phone);
        }
        catch (Throwable t)
        {
            // The framework refused the constructor: hand over the device as it is now.
            Log.w(TAG, "rumble: no forwarding vibrator (" + t + "); using the current device");
            return null;
        }
    }

    /** A vibrator that is whichever one is connected now (see the top of the file). */
    static final class Target extends Vibrator
    {
        private final Vibrator phone;
        private volatile Vibrator last;

        Target(Vibrator phone)
        {
            super();
            this.phone = phone;
        }

        /** The device to use now; the one used before is stopped when it changes. */
        private Vibrator now()
        {
            Vibrator v = padVibrator();
            if (v == null) v = phone;
            Vibrator was = last;
            if (was != null && was != v)
            {
                try { was.cancel(); } catch (RuntimeException ignored) { }   // may be gone
                Log.i(TAG, "rumble: now on " + (v == phone ? "the phone" : "the controller"));
            }
            last = v;
            return v;
        }

        // Both answered for the device in use at the time, which Wwise asks only once: say
        // yes, and let the device in use deal with amplitudes it cannot do.
        @Override public boolean hasVibrator() { return true; }
        @Override public boolean hasAmplitudeControl() { return true; }

        @Override public void cancel()
        {
            Vibrator v = last;
            if (v != null) try { v.cancel(); } catch (RuntimeException ignored) { }
        }

        @Override public void vibrate(VibrationEffect effect)
        {
            Vibrator v = now();
            if (v != null) v.vibrate(effect);
        }

        @Override public void vibrate(VibrationEffect effect, android.media.AudioAttributes attributes)
        {
            Vibrator v = now();
            if (v != null) v.vibrate(effect, attributes);
        }

        @SuppressWarnings("deprecation")
        @Override public void vibrate(long milliseconds)
        {
            Vibrator v = now();
            if (v != null) v.vibrate(milliseconds);
        }

        @SuppressWarnings("deprecation")
        @Override public void vibrate(long milliseconds, android.media.AudioAttributes attributes)
        {
            Vibrator v = now();
            if (v != null) v.vibrate(milliseconds, attributes);
        }

        @SuppressWarnings("deprecation")
        @Override public void vibrate(long[] pattern, int repeat)
        {
            Vibrator v = now();
            if (v != null) v.vibrate(pattern, repeat);
        }

        @SuppressWarnings("deprecation")
        @Override public void vibrate(long[] pattern, int repeat, android.media.AudioAttributes attributes)
        {
            Vibrator v = now();
            if (v != null) v.vibrate(pattern, repeat, attributes);
        }
    }
}
