// UiFit -- the game's UI on a screen narrower than the one it was drawn for.
//
// MOUSE's canvases are laid out for 16:9 and scale with the screen's HEIGHT (its own
// CanvasScalerPerAspectRatioController even switches them to height below 16:9). That
// holds down to about 4:3; on a squarer screen (an unfolded foldable is close to 1:1, a
// tablet 4:3 or 3:2, a phone held upright far past that) the canvas becomes narrower
// than its layout and whatever sits toward the sides -- the gun, which is a canvas
// sprite, the pause notebook, the HUD corners -- is pushed off the screen.
//
// The rule here is the generic one: a canvas must never be smaller than its reference
// size in either direction. On a screen narrower than a canvas' reference shape the
// canvas scales with the WIDTH instead (everything fits, with spare room above and
// below); on a screen as wide or wider the game's own setting stands. It is decided per
// canvas from its own reference resolution, and again whenever the screen changes shape.
//
// Two ways in: the game's own writes of CanvasScaler.matchWidthOrHeight come here
// (patches.txt), and every scaler in the scene, shown or not, is looked at a few times a
// second -- most canvases never write the value, they just carry it from the prefab.
using System.Collections.Generic;
using UnityEngine;
using UnityEngine.UI;

namespace MouseDroid
{
    public static class UiFit
    {
        // What the game wants each scaler to match, by instance id; ours is derived from it.
        static readonly Dictionary<int, float> _wanted = new Dictionary<int, float>();
        static float _next;

        // The game's `scaler.matchWidthOrHeight = value`.
        public static void SetMatch(CanvasScaler scaler, float value)
        {
            if (scaler == null) return;
            _wanted[scaler.GetInstanceID()] = value;
            scaler.matchWidthOrHeight = Fit(scaler, value);
        }

        static float Fit(CanvasScaler scaler, float wanted)
        {
            if (scaler.uiScaleMode != CanvasScaler.ScaleMode.ScaleWithScreenSize
                || scaler.screenMatchMode != CanvasScaler.ScreenMatchMode.MatchWidthOrHeight) return wanted;
            Vector2 reference = scaler.referenceResolution;
            if (reference.x <= 0f || reference.y <= 0f || Screen.height <= 0) return wanted;
            float screen = (float)Screen.width / Screen.height;
            return screen < reference.x / reference.y - 0.01f ? 0f : wanted;
        }

        // The gun's canvas is laid out around the screen's centre, with the arm running off
        // the bottom edge of a 16:9 frame. On a canvas taller than that frame the arm would
        // end in mid-air, so the layer is moved down until the frame's bottom edge is the
        // screen's again.
        static RectTransform _weapon;
        static Vector2 _weaponHome;

        static void Ground(CanvasScaler scaler)
        {
            var canvas = scaler.transform as RectTransform;
            if (canvas == null) return;
            if (_weapon == null)
            {
                _weapon = canvas.Find("Base") as RectTransform;
                if (_weapon == null) return;
                _weaponHome = _weapon.anchoredPosition;
            }
            float spare = Mathf.Max(0f, canvas.rect.height - scaler.referenceResolution.y);
            var at = new Vector2(_weaponHome.x, _weaponHome.y - spare * 0.5f);
            if (_weapon.anchoredPosition != at) _weapon.anchoredPosition = at;
        }

        // Every frame (DiagBehaviour); looks four times a second.
        public static void Check()
        {
            if (Time.unscaledTime < _next) return;
            _next = Time.unscaledTime + 0.25f;
            foreach (var scaler in Object.FindObjectsByType<CanvasScaler>(FindObjectsInactive.Include, FindObjectsSortMode.None))
            {
                int id = scaler.GetInstanceID();
                if (!_wanted.TryGetValue(id, out float wanted))
                {
                    wanted = scaler.matchWidthOrHeight;
                    _wanted[id] = wanted;
                }
                float fit = Fit(scaler, wanted);
                if (scaler.matchWidthOrHeight != fit) scaler.matchWidthOrHeight = fit;
                if (scaler.name == "GUI_WeaponController") Ground(scaler);
            }
            // Scalers come and go with scenes; their ids are never reused, so only size matters.
            if (_wanted.Count > 4096) _wanted.Clear();
        }
    }
}
