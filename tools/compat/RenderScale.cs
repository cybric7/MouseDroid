// RenderScale -- the launcher's render scale, FSR 1 upscaling and heat control, applied to the
// game's render pipeline asset.
//
// The shell (shell/HeatControl.java) puts them in the memory shared with it (PadState.java):
//   52  float  render scale from the launcher, 0.5..1; 0 = leave everything to the game
//   56  int    bit 0: FSR 1 upscaling
//   60  float  heat factor, 0.5..1, lowered by HeatControl while the GPU is hot
// The scale the pipeline gets is the game's own renderScale (normally 1; GraphicsStateService.
// UpdateRenderScale sets it from a setting the menus do not show) x launcher x heat. Whatever
// the game sets is noticed (the asset no longer holds what was last applied) and becomes the
// new base, so the two never fight.
//
// URP treats a scale within 0.05 of 1 as 1 (UniversalRenderPipeline.InitializeStackedCameraData),
// so 0.95..1 is applied as 0.9. FSR is selected only while the scale is below 1: with FSR
// selected URP upscales even at 1:1, which costs a pass and gains nothing.
//
// FSR here is the EASU half of FSR 1 (URP's "Edge Adaptive Spatial Upsampling" shader is in the
// game's data). The PC build stripped FinalPost's _RCAS and Scaling Setup's _GAMMA_20 variants,
// so there is no sharpening pass and the upscale runs in linear colour; Unity falls back to the
// nearest variant without those keywords. Reflection only, like Urp.cs: this assembly does not
// reference the pipeline's own.
using System;
using System.Globalization;
using System.Reflection;
using UnityEngine;
using UnityEngine.Rendering;

namespace MouseDroid
{
    public static unsafe class RenderScale
    {
        const BindingFlags All = BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic;

        static object _asset;
        static Func<float> _get;
        static Action<float> _set;
        static PropertyInfo _filter;
        static object _fsr, _gameFilter;
        static bool _fsrOn, _broken;
        static float _applied = -1f, _base = 1f;

        // Every frame, from DiagBehaviour.Update.
        public static void Tick()
        {
            if (_broken) return;
            int* b = Pad.Buffer();
            if (b == null) return;
            float user = *(float*)(b + 13);
            if (!(user > 0f)) return;                   // no launcher setting: the game's own
            float heat = *(float*)(b + 15);
            if (!(heat > 0f)) heat = 1f;
            bool fsr = (b[14] & 1) != 0;
            try
            {
                var asset = GraphicsSettings.currentRenderPipeline;
                if (asset == null) return;
                if (!ReferenceEquals(asset, _asset)) Bind(asset);

                float now = _get();
                if (_applied < 0f || Mathf.Abs(now - _applied) > 1e-4f) _base = now;   // set by the game
                float want = Mathf.Clamp(_base * user * heat, 0.3f, 2f);
                want = Mathf.Round(want * 100f) / 100f;
                if (want >= 0.95f && want < 0.995f) want = 0.9f;
                if (want >= 0.995f && want <= 1.005f) want = 1f;
                bool fsrNow = fsr && want < 1f && _fsr != null;
                if (fsrNow != _fsrOn)
                {
                    _filter.SetValue(asset, fsrNow ? _fsr : _gameFilter);
                    _fsrOn = fsrNow;
                }
                if (Mathf.Abs(now - want) > 1e-4f) _set(want);
                if (Mathf.Abs(want - _applied) > 1e-4f)
                    Debug.LogWarning("[MouseDroid] render scale " + want.ToString("0.00", CultureInfo.InvariantCulture)
                        + " (game " + _base.ToString("0.00", CultureInfo.InvariantCulture)
                        + " x launcher " + user.ToString("0.00", CultureInfo.InvariantCulture)
                        + " x heat " + heat.ToString("0.00", CultureInfo.InvariantCulture) + ")"
                        + (fsrNow ? ", FSR 1" : ", " + _filter.GetValue(asset)));
                _applied = want;
            }
            catch (Exception e)
            {
                _broken = true;
                Debug.LogError("[MouseDroid] render scale: " + e);
            }
        }

        static void Bind(RenderPipelineAsset asset)
        {
            var t = asset.GetType();
            var scale = t.GetProperty("renderScale", All);
            _get = (Func<float>)Delegate.CreateDelegate(typeof(Func<float>), asset, scale.GetGetMethod(true));
            _set = (Action<float>)Delegate.CreateDelegate(typeof(Action<float>), asset, scale.GetSetMethod(true));
            _filter = t.GetProperty("upscalingFilter", All);
            _gameFilter = _filter.GetValue(asset);
            try { _fsr = Enum.Parse(_filter.PropertyType, "FSR"); }
            catch (Exception) { _fsr = null; Debug.LogWarning("[MouseDroid] render scale: this pipeline has no FSR filter"); }
            _asset = asset;
            _applied = -1f;
            _fsrOn = false;
        }
    }
}
