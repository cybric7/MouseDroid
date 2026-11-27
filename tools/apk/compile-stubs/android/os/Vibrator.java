package android.os;

// Compile-time stand-in for android.os.Vibrator, used ONLY by javac in build_apk.sh (ahead
// of android.jar on the class path) and never packaged: the device's own class is the one
// that runs. The SDK's android.jar makes Vibrator's constructor package-private to stop apps
// subclassing it; in the framework it is public (hidden API, "unsupported" list), which is
// what dev.mousedroid.shell.ControllerRumble.Target needs. Only the members the shell uses
// are declared here, with the framework's signatures.
public abstract class Vibrator
{
    public Vibrator() { }

    public abstract boolean hasVibrator();
    public abstract boolean hasAmplitudeControl();
    public abstract void cancel();

    public void vibrate(VibrationEffect vibe) { }
    public void vibrate(VibrationEffect vibe, android.media.AudioAttributes attributes) { }
    @Deprecated public void vibrate(long milliseconds) { }
    @Deprecated public void vibrate(long milliseconds, android.media.AudioAttributes attributes) { }
    @Deprecated public void vibrate(long[] pattern, int repeat) { }
    @Deprecated public void vibrate(long[] pattern, int repeat, android.media.AudioAttributes attributes) { }
}
