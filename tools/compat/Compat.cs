// MouseDroid.Compat -- Android stand-ins for desktop-only engine APIs the game calls.
//
// tools/patcher redirects the game's calls here (see patches.txt). Kept free
// of game types so it compiles against the engine alone.
using UnityEngine;

namespace MouseDroid
{
    public static class Compat
    {
        // Screen.mainWindowDisplayInfo throws NotSupportedException outside
        // desktop standalone. The game uses it to size windows and detect
        // ultrawide monitors; on a phone the "display" is the screen itself.
        public static DisplayInfo MainWindowDisplayInfo()
        {
            var r = Screen.currentResolution;
            ScreenCompat.ScreenSize(out int w, out int h);
            var d = new DisplayInfo();
            d.width = w;
            d.height = h;
            d.refreshRate = r.refreshRateRatio;
            d.workArea = new RectInt(0, 0, w, h);
            d.name = "Android";
            return d;
        }
    }
}
