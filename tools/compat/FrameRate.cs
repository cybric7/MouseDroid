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
//
// That rate then goes to the shell's frame pacer (Apply), which spaces the frames evenly; Unity's
// own cap alone showed them 16-50 ms apart at 40.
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

        static int _applied = int.MinValue;
        static bool _paced;

        static void Apply()
        {
            int refresh = HighestRefreshRate();
            int fps = _vsync > 0 ? Mathf.Max(1, Mathf.RoundToInt((float)refresh / Mathf.Clamp(_vsync, 1, 4)))
                    : _target > 0 ? _target
                    : refresh;
            fps = Mathf.Min(fps, refresh);
            if (fps == _applied) return;
            _applied = fps;
            // Even spacing: the shell's frame pacer (libmousefg.so, see mousefg.cpp "frame pacing")
            // shows a frame every 1/fps s and holds the game to that rhythm. Unity's own cap is a
            // CPU timer that follows a late frame with early ones, so with the pacer on it is lifted
            // to the screen's rate; without the pacer (frame generation on, no presentation timing)
            // it is the cap.
            _paced = SetPacing(1_000_000_000L / fps);
            Application.targetFrameRate = UnityTarget(fps, refresh);
            Debug.LogWarning("MouseDroid: frame rate " + fps + (_paced ? " (paced)" : " (Unity's cap)") + "; game asked vSyncCount "
                + _vsync + ", target " + _target + "; display " + refresh + " Hz");
        }

        // Unity gives each frame round(the screen's rate now / this target) refreshes. With the panel's
        // highest rate as the target that was none while the screen ran below half of it (a 144 Hz
        // panel at 60), and frames could come within one refresh, without any time between them (see
        // Walking.cs). With 0.7 of it a frame gets one refresh at the highest rate and, on panels up to
        // 170 Hz, at 60 too. The target does nothing else: Unity does not time the frames by it.
        static int UnityTarget(int fps, int refresh)
        {
            return Mathf.Min(_paced ? refresh : fps, Mathf.RoundToInt(refresh * 0.7f));
        }

        /// For comparing (tools/urp.sh "pace=0|1"): off leaves the frame rate to Unity's own cap.
        public static string DebugPacing(bool on)
        {
            int fps = _applied;
            if (fps <= 0) return "no frame rate set yet";
            _paced = on && SetPacing(1_000_000_000L / fps);
            if (!on) SetPacing(0);
            Application.targetFrameRate = UnityTarget(fps, HighestRefreshRate());
            return "frame rate " + fps + (_paced ? " paced" : " Unity's cap") + ", Unity target " + Application.targetFrameRate;
        }

        /// For comparing (tools/urp.sh "lead=<ms>"): a fixed lead for the pacer, or -1 to let it learn.
        public static string DebugLead(float ms)
        {
            try { mousefg_set_pacing_lead(ms < 0 ? -1 : (long)(ms * 1e6f)); return "pacing lead " + (ms < 0 ? "learnt" : ms + " ms"); }
            catch (System.Exception e) { return "no frame pacer (" + e.GetType().Name + ")"; }
        }

        [System.Runtime.InteropServices.DllImport("mousefg")]
        static extern int mousefg_set_frame_interval(long ns);

        [System.Runtime.InteropServices.DllImport("mousefg")]
        static extern void mousefg_set_pacing_lead(long ns);

        static bool _noPacer;

        static bool SetPacing(long intervalNs)
        {
            if (_noPacer) return false;
            try { return mousefg_set_frame_interval(intervalNs) != 0; }
            catch (System.Exception e)
            {
                _noPacer = true;
                Debug.LogWarning("MouseDroid: no frame pacer (" + e.GetType().Name + ")");
                return false;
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
