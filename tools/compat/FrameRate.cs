// FrameRate -- the game's VSync + Frame Rate Limit settings, on a phone.
//
// MOUSE limits its frame rate the desktop way (GraphicsStateService: DisplayOutputHandler.
// UpdateFrameTiming):
//   VSync on   QualitySettings.vSyncCount = 1..4 (the limit is refresh / N), targetFrameRate = -1
//   VSync off  vSyncCount = 0, targetFrameRate = the limit, or -1 at the slider's top ("unlimited")
// Unity on Android ignores vSyncCount altogether, and a targetFrameRate of -1 means Android's
// default of 30 frames/s. Measured on the Fold (2026-11-23): every VSync step and "unlimited"
// all ran at 30, only an explicit number with VSync off did anything.
//
// So the patcher sends both setters here (patches.txt) and they are turned into the one thing
// Android obeys, a target frame rate: refresh / vSyncCount while VSync is on, the display's
// highest refresh rate for "unlimited". The vSyncCount itself is still passed on, so the game
// reads back what it set (its settings menu labels the steps from it).
using UnityEngine;

namespace MouseDroid
{
    public static class FrameRate
    {
        static int _vsync;          // what the game asked for
        static int _target = -1;

        public static void SetVSyncCount(int count)
        {
            _vsync = count;
            QualitySettings.vSyncCount = count;
            Apply();
        }

        public static void SetTargetFrameRate(int fps)
        {
            _target = fps;
            Apply();
        }

        static void Apply()
        {
            int refresh = HighestRefreshRate();
            int fps = _vsync > 0 ? Mathf.Max(1, Mathf.RoundToInt((float)refresh / Mathf.Clamp(_vsync, 1, 4)))
                    : _target > 0 ? _target
                    : refresh;
            if (Application.targetFrameRate != fps)
            {
                Application.targetFrameRate = fps;
                Debug.LogWarning("MouseDroid: frame rate " + fps + " (game asked vSyncCount " + _vsync + ", target " + _target + "; display " + refresh + " Hz)");
            }
        }

        /// The same rate the game computes its choices from (DisplayUtility.GetHighestRefreshRate).
        static int HighestRefreshRate()
        {
            double best = Screen.currentResolution.refreshRateRatio.value;
            foreach (var r in Screen.resolutions)
                if (r.refreshRateRatio.value > best) best = r.refreshRateRatio.value;
            return best > 0 ? (int)System.Math.Round(best) : 60;
        }
    }
}
