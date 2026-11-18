// Wwise on Android: what the integration's own Android build does before Init.
using System;
using System.Runtime.InteropServices;
using UnityEngine;

namespace MouseDroid
{
    public static class Audio
    {
        [DllImport("AkUnitySoundEngine")]
        static extern void CSharp_SetAndroidActivity(IntPtr activity);

        // Called at the top of AkUnitySoundEngineInitialization.InitializeSoundEngine (patches.txt).
        // The library's I/O hook and audio sink need the activity.
        public static void PreInit()
        {
            try
            {
                using (var player = new AndroidJavaClass("com.unity3d.player.UnityPlayer"))
                {
                    var activity = player.GetStatic<AndroidJavaObject>("currentActivity");
                    CSharp_SetAndroidActivity(activity.GetRawObject());
                }
                Debug.LogWarning("[MouseDroid] Wwise: activity passed to the sound engine");
            }
            catch (Exception e)
            {
                Debug.LogError("[MouseDroid] Wwise: could not pass the activity: " + e);
            }
        }
    }
}
