package dev.mousedroid.shell;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

// What the on-screen controls are doing, shared with the game.
//
// The game side (tools/compat/Pad.cs) owns a virtual gamepad inside Unity's
// InputSystem and feeds it from this block of memory once a frame; no JNI call
// is made per frame, it simply reads the buffer's address. Layout, native
// byte order:
//
//    0  int    buttons, one bit each, numbered as InputSystem's GamepadButton
//              (plus LT and RT, which the game side turns into trigger values)
//    4  float  left stick x, y     (up is positive)
//   12  float  right stick x, y
//   20  int    look x, y: total finger travel in 1/256 pixel, ever increasing
//              (wraps; the reader takes differences)
//   28  float  look sensitivity, degrees per pixel
//   32  int    written by the game: bit 0 = the cursor is locked (gameplay),
//              clear in menus
//   36  int    one bit per button, flipped each time the button goes down. A
//              tap can begin and end between two frames of the game; the
//              flipped bit is how the game still sees it.
//   40  int    width, height of the player's view in pixels: the screen the game
//              is shown on, whatever resolution it renders at (ScreenCompat.cs)
//   48  int    written by the game: its frame number (Time.frameCount), so the
//              controls redraw no faster than the game does (TouchControlsView);
//              0 until the game's first frame
//   52  float  render scale chosen in the launcher, 0.5..1 (HeatControl); 0 = leave
//              the game's own (tools/compat/RenderScale.cs)
//   56  int    bit 0: FSR 1 upscaling while the render scale is below 1
//   60  float  heat factor, 0.5..1: HeatControl lowers it while the GPU is hot, and
//              the render scale is multiplied by it (1 = no heat control)
//   64  int    gyro look yaw, pitch: total view turn from the gyroscope in 1/4096
//              degree, already scaled by its sensitivity, yaw right-positive, pitch
//              down-positive; ever increasing (wraps; the reader takes differences)
//              (GyroAim)
//
// Written from the UI thread only, read from Unity's.
public final class PadState
{
    public static final int DPAD_UP = 0, DPAD_DOWN = 1, DPAD_LEFT = 2, DPAD_RIGHT = 3,
        NORTH = 4, EAST = 5, SOUTH = 6, WEST = 7, LEFT_STICK = 8, RIGHT_STICK = 9,
        LEFT_SHOULDER = 10, RIGHT_SHOULDER = 11, START = 12, SELECT = 13,
        LEFT_TRIGGER = 14, RIGHT_TRIGGER = 15;

    private static final ByteBuffer buf = ByteBuffer.allocateDirect(128).order(ByteOrder.nativeOrder());
    // Two controls can share a button: it stays down until both are let go.
    private static final int[] held = new int[16];
    private static double lookX, lookY, gyroX, gyroY;

    private PadState() { }

    /** Called by the game (MouseDroid.Pad) once, for the buffer's address. */
    public static ByteBuffer buffer() { return buf; }

    static void button(int bit, boolean down)
    {
        if (bit < 0 || bit >= held.length) return;
        boolean was = held[bit] > 0;
        held[bit] = Math.max(0, held[bit] + (down ? 1 : -1));
        if (down && !was) buf.putInt(36, buf.getInt(36) ^ (1 << bit));
        int mask = buf.getInt(0);
        mask = held[bit] > 0 ? mask | (1 << bit) : mask & ~(1 << bit);
        buf.putInt(0, mask);
    }

    /** @param which 0 left, 1 right; y is up-positive. */
    static void stick(int which, float x, float y)
    {
        int at = which == 1 ? 12 : 4;
        buf.putFloat(at, x);
        buf.putFloat(at + 4, y);
    }

    /** Finger travel that turns the view, in pixels (y down). */
    static void look(float dx, float dy)
    {
        lookX += dx * 256.0;
        lookY += dy * 256.0;
        buf.putInt(20, (int) (long) lookX);
        buf.putInt(24, (int) (long) lookY);
    }

    /** View turn from the gyroscope, in degrees (yaw right, pitch down). */
    static void gyro(float yaw, float pitch)
    {
        gyroX += yaw * 4096.0;
        gyroY += pitch * 4096.0;
        buf.putInt(64, (int) (long) gyroX);
        buf.putInt(68, (int) (long) gyroY);
    }

    /** The game's frame number; 0 before its first frame (or with a game build that does not write it). */
    static int gameFrame() { return buf.getInt(48); }

    /** The size of the player's view, in pixels. */
    static void view(int width, int height)
    {
        buf.putInt(40, width);
        buf.putInt(44, height);
    }

    /** The launcher's render settings (HeatControl.start); scale 0 leaves the game's own. */
    static void render(float scale, boolean fsr)
    {
        buf.putFloat(52, scale);
        buf.putInt(56, fsr ? 1 : 0);
        buf.putFloat(60, 1f);
    }

    /** Written by HeatControl's thread: the render scale is multiplied by this. */
    static void heat(float factor) { buf.putFloat(60, factor); }

    static void sensitivity(float degreesPerPixel) { buf.putFloat(28, degreesPerPixel); }

    /** True while the game has the cursor locked: playing, not in a menu. */
    static boolean gameplay() { return (buf.getInt(32) & 1) != 0; }

    static void releaseAll()
    {
        java.util.Arrays.fill(held, 0);
        buf.putInt(0, 0);
        stick(0, 0f, 0f);
        stick(1, 0f, 0f);
    }
}
