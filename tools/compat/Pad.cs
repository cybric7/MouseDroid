// Pad -- the game side of the on-screen controls.
//
// The Android shell (dev.mousedroid.shell.TouchControlsView) draws the controls and
// writes what they are doing into a small block of shared memory (PadState.java has
// the layout). Here that becomes:
//
//   - a virtual gamepad in the InputSystem, so every on-screen button and stick goes
//     through the game's own controller bindings, prompts, dead zones and menus;
//   - touch look: finger travel is added to the view rotation directly, in degrees,
//     through PlayerRotationBehaviour.ApplyGyro (an empty method the patcher points
//     here). A thumb dragged across glass is a position, not a stick deflection, and
//     pushing it through the right stick's response curves makes it feel wrong.
//     Gyro aiming (shell/GyroAim.java) arrives already in degrees and takes the same way.
//
// The shell has to know whether the game is being played or showing a menu: a touch on
// empty screen turns the view in one and belongs to the menu in the other. The cursor
// tells: menus ask for it (Utilities.EnableCursor / DisableCursor), and play locks it.
// Locked alone is not enough -- while a controller is in use the game also locks the
// cursor inside its menus, to hide it. The patcher reports all three calls here.
using System;
using UnityEngine;
using UnityEngine.InputSystem;
using UnityEngine.InputSystem.LowLevel;

namespace MouseDroid
{
    public static unsafe class Pad
    {
        const int LeftTriggerBit = 14, RightTriggerBit = 15;

        static int* _buf;
        static bool _noBuf;
        static Gamepad _pad;
        static GamepadState _sent;
        static int _lookX, _lookY;
        static int _gyroX, _gyroY;     // gyro turn, 1/4096 degree, as last read
        static Vector2 _look;          // degrees waiting for the game to take them
        static int _lookFrame = -100;  // the frame the game last took them
        static bool _locked, _menu;
        static uint _presses, _tapped;  // press flips seen; buttons tapped and let go within a frame
        static int _tapFrame;

        // The memory shared with the shell (PadState.java), fetched on first use: the game
        // asks about the screen (ScreenCompat) before Boot runs. Null if there is no shell.
        internal static int* Buffer()
        {
            if (_buf != null || _noBuf) return _buf;
            try
            {
                using (var c = new AndroidJavaClass("dev.mousedroid.shell.PadState"))
                using (var b = c.CallStatic<AndroidJavaObject>("buffer"))
                    _buf = (int*)AndroidJNI.GetDirectBufferAddress(b.GetRawObject());
            }
            catch (Exception e)
            {
                Debug.LogError("[MouseDroid] pad: no shared state: " + e);
            }
            _noBuf = _buf == null;
            return _buf;
        }

        public static void Boot()
        {
            try
            {
                if (Buffer() == null) throw new Exception("no buffer address");
                _lookX = _buf[5]; _lookY = _buf[6];
                _gyroX = _buf[16]; _gyroY = _buf[17];
                _presses = (uint)_buf[9];
                InputSystem.onBeforeUpdate += Tick;
                Debug.LogWarning("[MouseDroid] pad: on-screen controls connected");
            }
            catch (Exception e)
            {
                Debug.LogError("[MouseDroid] pad: no on-screen controls: " + e);
            }
        }

        // Every game call of `Cursor.lockState = x` comes here (patches.txt).
        public static void SetLockState(CursorLockMode mode)
        {
            Cursor.lockState = mode;
            _locked = mode == CursorLockMode.Locked;
        }

        // Prepended to Utilities.EnableCursor / DisableCursor: a menu opened / closed.
        public static void MenuCursorOn() { _menu = true; }
        public static void MenuCursorOff() { _menu = false; }

        static void Tick()
        {
            TouchUi.Tick();
            _buf[8] = _locked && !_menu ? 1 : 0;
            // The shell redraws the controls at most once per game frame (TouchControlsView).
            _buf[12] = Time.frameCount;

            int lx = _buf[5], ly = _buf[6];
            if (lx != _lookX || ly != _lookY)
            {
                // Travel nobody took (a cutscene, a menu opening mid-swipe) is not kept
                // for later: the view must not jump when control comes back.
                if (Time.frameCount - _lookFrame > 3) _look = Vector2.zero;
                float sens = *(float*)(_buf + 7) / 256f;
                _look.x += unchecked(lx - _lookX) * sens;
                _look.y += unchecked(ly - _lookY) * sens;
                _lookX = lx; _lookY = ly;
            }
            int gx = _buf[16], gy = _buf[17];
            if (gx != _gyroX || gy != _gyroY)
            {
                if (Time.frameCount - _lookFrame > 3) _look = Vector2.zero;
                _look.x += unchecked(gx - _gyroX) / 4096f;
                _look.y += unchecked(gy - _gyroY) / 4096f;
                _gyroX = gx; _gyroY = gy;
            }

            // A button that went down since the last look is held for the rest of this frame
            // even if the finger is already off it, so that no tap is too short to count.
            uint presses = (uint)_buf[9];
            if (Time.frameCount > _tapFrame + 1) _tapped = 0;
            if (presses != _presses)
            {
                _tapped |= presses ^ _presses;
                _presses = presses;
                _tapFrame = Time.frameCount;
            }
            uint bits = (uint)_buf[0] | _tapped;
            var s = new GamepadState
            {
                buttons = bits & 0x3FFF,
                leftStick = new Vector2(*(float*)(_buf + 1), *(float*)(_buf + 2)),
                rightStick = new Vector2(*(float*)(_buf + 3), *(float*)(_buf + 4)),
                leftTrigger = (bits & (1u << LeftTriggerBit)) != 0 ? 1f : 0f,
                rightTrigger = (bits & (1u << RightTriggerBit)) != 0 ? 1f : 0f,
            };
            if (s.buttons == _sent.buttons && s.leftStick == _sent.leftStick && s.rightStick == _sent.rightStick
                && s.leftTrigger == _sent.leftTrigger && s.rightTrigger == _sent.rightTrigger) return;
            // Made on first use, so a player with a real controller and the on-screen
            // controls untouched has only the real one.
            if (_pad == null || !_pad.added)
            {
                _pad = InputSystem.AddDevice<Gamepad>("MouseDroid Touch Controls");
                Debug.LogWarning("[MouseDroid] pad: virtual gamepad added as " + _pad);
            }
            _sent = s;
            InputSystem.QueueStateEvent(_pad, s);
        }

        // PlayerRotationBehaviour.ApplyGyro(ref input) -> here, with the zoom multiplier
        // the game applies to stick and mouse look. input is this frame's rotation in
        // degrees: x yaw, y pitch (down positive).
        public static void ApplyLook(ref Vector2 input, float zoom)
        {
            if (_buf == null) return;
            if (Time.frameCount - _lookFrame > 3) _look = Vector2.zero;
            _lookFrame = Time.frameCount;
            if (_look.x == 0f && _look.y == 0f) return;
            input += _look * zoom;
            _look = Vector2.zero;
        }
    }
}
