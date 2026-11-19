// ScreenCompat -- the game's Resolution and Window Mode settings, on a phone.
//
// MOUSE drives its display the desktop way: it lists Screen.resolutions plus a table of
// 16:9 desktop sizes, and calls Screen.SetResolution(width, height, window mode). On
// Android that goes wrong twice over:
//
//   - a window mode other than full screen makes Unity bring the status and navigation
//     bars back over the game;
//   - Screen.resolutions is only the size in use, and a 16:9 size on a screen of another
//     shape is simply stretched over it.
//
// So the patcher sends the game's Screen calls here (patches.txt). The game is always
// full screen; the window mode it asks for is remembered and reported back, so that its
// own bookkeeping settles, and changes nothing. The resolution list is the screen's own
// shape at several scales, and a requested size becomes the nearest of those: what the
// setting chooses is how many pixels are rendered, never the shape. The scale is kept
// rather than the size, and applied again when the screen changes (a foldable opening or
// closing).
//
// The screen's real size comes from the shell (PadState.java: the size of the player's
// view), because Unity's own answers follow the rendering resolution once one is set.
using UnityEngine;

namespace MouseDroid
{
    public static unsafe class ScreenCompat
    {
        // Of the screen's width and height. 0.4 of a 2504 x 2256 screen is still 1002 x 902.
        static readonly float[] Scales = { 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 1f };

        static FullScreenMode _mode = FullScreenMode.FullScreenWindow;  // what the game believes
        static float _scale;           // chosen by the game; 0 = nothing chosen yet
        static int _forW, _forH;       // the screen size the resolution in use was made for
        static Resolution[] _list;
        static int _listW, _listH;
        static bool _hooked;

        /// The size of the screen the game is shown on, in pixels.
        internal static void ScreenSize(out int w, out int h)
        {
            int* b = Pad.Buffer();
            w = b != null ? b[10] : 0;
            h = b != null ? b[11] : 0;
            if (w > 0 && h > 0) return;
            // The shell has not laid the view out yet (or is not ours): the engine's idea.
            w = Display.main.systemWidth; h = Display.main.systemHeight;
            if (w <= 0 || h <= 0) { w = Screen.width; h = Screen.height; }
            if ((w > h) != (Screen.width > Screen.height)) { int t = w; w = h; h = t; }
        }

        static void Scaled(float scale, int sw, int sh, out int w, out int h)
        {
            if (scale >= 1f) { w = sw; h = sh; return; }
            w = Mathf.Max(2, Mathf.RoundToInt(sw * scale * 0.5f) * 2);
            h = Mathf.Max(2, Mathf.RoundToInt(sh * scale * 0.5f) * 2);
        }

        // ── Screen.resolutions / currentResolution ──

        public static Resolution[] Resolutions()
        {
            ScreenSize(out int sw, out int sh);
            if (_list != null && sw == _listW && sh == _listH) return _list;
            var rate = Screen.currentResolution.refreshRateRatio;
            var list = new Resolution[Scales.Length];
            for (int i = 0; i < Scales.Length; i++)
            {
                Scaled(Scales[i], sw, sh, out int w, out int h);
                list[i] = new Resolution { width = w, height = h, refreshRateRatio = rate };
            }
            _list = list; _listW = sw; _listH = sh;
            return list;
        }

        // The game reads this as "the monitor": its size must not follow the rendering resolution.
        public static Resolution CurrentResolution()
        {
            var r = Screen.currentResolution;
            ScreenSize(out int sw, out int sh);
            r.width = sw; r.height = sh;
            return r;
        }

        // ── Screen.SetResolution, one per overload the game calls ──

        public static void SetResolution(int width, int height, FullScreenMode mode)
        {
            _mode = mode;
            Choose(width, height);
        }

        public static void SetResolution(int width, int height, FullScreenMode mode, RefreshRate rate)
        {
            SetResolution(width, height, mode);
        }

        public static void SetResolution(int width, int height, bool fullscreen)
        {
            SetResolution(width, height, fullscreen ? FullScreenMode.FullScreenWindow : FullScreenMode.Windowed);
        }

        // ── Screen.fullScreenMode / fullScreen: an answer for the game, nothing more ──

        public static FullScreenMode GetFullScreenMode() { return _mode; }
        public static void SetFullScreenMode(FullScreenMode mode) { _mode = mode; }
        public static bool GetFullScreen() { return _mode != FullScreenMode.Windowed; }

        static void Choose(int width, int height)
        {
            ScreenSize(out int sw, out int sh);
            if (width <= 0 || height <= 0 || sw <= 0 || sh <= 0) return;
            // One of our own sizes maps back to its scale exactly. Any other (a size saved
            // by an earlier build, a 16:9 default) keeps its pixel count: same load on the GPU.
            float want = Mathf.Sqrt((float)width * height / ((float)sw * sh));
            float scale = Scales[0];
            foreach (float s in Scales)
                if (Mathf.Abs(s - want) < Mathf.Abs(scale - want)) scale = s;
            _scale = scale;
            Apply(sw, sh);
            if (!_hooked)
            {
                _hooked = true;
                Application.onBeforeRender += Follow;
            }
        }

        static void Apply(int sw, int sh)
        {
            _forW = sw; _forH = sh;
            Scaled(_scale, sw, sh, out int w, out int h);
            if (w == Screen.width && h == Screen.height && Screen.fullScreenMode == FullScreenMode.FullScreenWindow) return;
            Screen.SetResolution(w, h, FullScreenMode.FullScreenWindow);
            Debug.LogWarning("[MouseDroid] screen: " + w + " x " + h + " (" + Mathf.RoundToInt(_scale * 100f)
                + "% of " + sw + " x " + sh + ")");
        }

        // The screen itself changed (folded, unfolded): same scale, new shape.
        static void Follow()
        {
            if (_scale <= 0f) return;
            ScreenSize(out int sw, out int sh);
            if (sw == _forW && sh == _forH || sw <= 0 || sh <= 0) return;
            Apply(sw, sh);
        }
    }
}
