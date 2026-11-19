package dev.mousedroid.shell;

// What MouseActivity extends in the usual APK, the one that carries the engine: Unity's own
// UnityPlayerActivity, compiled in from the Unity module's Source folder as it always was.
//
// It has a name of ours only so that MouseActivity is one source file for both kinds of APK.
// The NO_GAME=1 APK must contain no class of Unity's, so there the other PlayerBase
// (tools/apk/base/phone-engine) is compiled instead: an activity of our own written against
// Unity's classes, which that APK gets from the phone. build_apk.sh picks the folder.
public class PlayerBase extends com.unity3d.player.UnityPlayerActivity
{
}
