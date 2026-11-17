// Probe -- draws the game's own (hidden) materials into a small target and reports
// what comes out, to find which shader of a fullscreen chain misbehaves.
//
// Write shader-name fragments (whitespace separated, e.g. "UberPost FinalPost LutBuilder") to
//   /sdcard/Android/data/dev.mousedroid/files/probe
// For every loaded material whose shader name contains a fragment the log gets its
// keywords, known vector/texture properties, and for each pass the colour produced
// by a fullscreen triangle over a magenta clear:
//   magenta = the draw was dropped, anything else = what the shader wrote.
// Each pass runs twice: with the material as the game left it ("live") and with a
// mid-grey input texture and identity blit scale ("grey").
using System.IO;
using System.Text;
using UnityEngine;
using UnityEngine.Rendering;

namespace MouseDroid
{
    public static class Probe
    {
        static readonly string[] Vectors = {
            "_BlitScaleBias", "_BlitTexture_TexelSize", "_RTHandleScale", "_GlobalMipBias", "_Lut_Params", "_UserLut_Params",
            "_Vignette_Params1", "_Vignette_Params2", "_MaskedColorFilterParams", "_MaskedColorFilterParams2",
            "_ScreenParams", "_ScaledScreenParams", "_SourceSize", "_ProjectionParams", "_Grain_Params", "_Grain_TilingParams",
            "_Distortion_Params1", "_Distortion_Params2", "_Chroma_Params", "_Bloom_Params", "_Dithering_Params", "_HDROutputLuminanceParams" };
        static readonly string[] Textures = {
            "_BlitTexture", "_InternalLut", "_UserLut", "_MaskedColorFilterTexture", "_Bloom_Texture", "_LensDirt_Texture",
            "_CameraDepthTexture", "_CameraOpaqueTexture", "_MainTex", "_SourceTex", "_Grain_Texture", "_BlueNoise_Texture" };

        static readonly StringBuilder _log = new StringBuilder();
        static void Out(string s) { _log.AppendLine(s); Debug.LogWarning(s); }

        public static void Run(string[] fragments, string outDir)
        {
            var grey = new Texture2D(4, 4, TextureFormat.RGBA32, false, true);
            var px = new Color32[16];
            for (int i = 0; i < 16; i++) px[i] = new Color32(128, 128, 128, 255);
            grey.SetPixels32(px); grey.Apply();

            foreach (var n in Vectors)
                Out($"[MouseDroid] probe global {n} = {Shader.GetGlobalVector(n)}");
            var gk = new StringBuilder("[MouseDroid] probe enabled global keywords:");
            foreach (var k in Shader.enabledGlobalKeywords) gk.Append(" " + k.name);
            Out(gk.ToString());
            Out($"[MouseDroid] probe graphics: {SystemInfo.graphicsDeviceType} tier={Graphics.activeTier} colorSpace={QualitySettings.activeColorSpace} srgbBlit={Display.main.requiresSrgbBlitToBackbuffer} blitToRT={Display.main.requiresBlitToBackbuffer}");
            foreach (var mat in Resources.FindObjectsOfTypeAll<Material>())
            {
                var sh = mat.shader;
                if (sh == null) continue;
                bool hit = false;
                foreach (var f in fragments) hit |= f.IndexOf('=') < 0 && sh.name.Contains(f);
                if (!hit) continue;
                var sb = new StringBuilder();
                sb.Append($"[MouseDroid] probe material '{mat.name}' shader '{sh.name}' supported={sh.isSupported} passes={mat.passCount} kw=[{string.Join(" ", mat.shaderKeywords)}]");
                foreach (var n in Vectors)
                    if (mat.HasProperty(n)) sb.Append($"\n    {n} = {mat.GetVector(n)}");
                foreach (var n in Textures)
                {
                    if (!mat.HasProperty(n)) continue;
                    if (!mat.HasTexture(n)) { sb.Append($"\n    {n}: HasProperty but not a texture property"); continue; }
                    var t = mat.GetTexture(n);
                    sb.Append($"\n    {n} = {Describe(t)}");
                    if (t != null && t.dimension == TextureDimension.Tex2D)
                        try { DiagBehaviour.Save(t, Path.Combine(outDir, Safe(sh.name) + "." + n + ".png")); } catch (System.Exception e) { sb.Append(" (save failed: " + e.Message + ")"); }
                }
                sb.Append("\n    keyword space:");
                foreach (var kw in sh.keywordSpace.keywords)
                    sb.Append($" {kw.name}[{kw.type}{(kw.isOverridable ? ",ovr" : "")}{(mat.IsKeywordEnabled(kw) ? ",MAT" : "")}{(Shader.IsKeywordEnabled(kw.name) ? ",GLOBAL" : "")}]");
                Out(sb.ToString());
                for (int p = 0; p < mat.passCount; p++)
                {
                    Color live, g;
                    try {
                    live = Draw(mat, p, false, null);
                    var copy = new Material(mat);
                    foreach (var n in Textures) copy.SetTexture(n, grey);
                    copy.SetVector("_BlitScaleBias", new Vector4(1, 1, 0, 0));
                    g = Draw(copy, p, true, grey);
                    Object.Destroy(copy);
                    } catch (System.Exception e) { Out($"[MouseDroid] probe   pass {p} failed: {e.Message}"); continue; }
                    Out($"[MouseDroid] probe   pass {p} '{mat.GetPassName(p)}': live={Fmt(live)} grey={Fmt(g)}");
                    // "name=v1,v2,..." fragments: redo the grey draw with vector <name> = (v, 0.3, 0.6, 0),
                    // the selector of a debug output compiled into the shader (debug_overrides.json).
                    foreach (var f in fragments)
                    {
                        int eq = f.IndexOf('=');
                        if (eq < 0) continue;
                        var sel = f.Substring(0, eq);
                        foreach (var v in f.Substring(eq + 1).Split(','))
                        {
                            var c2 = new Material(mat);
                            foreach (var n in Textures) c2.SetTexture(n, grey);
                            foreach (var n in Vectors) if (mat.HasProperty(n)) c2.SetVector(n, mat.GetVector(n));
                            c2.SetVector("_BlitScaleBias", new Vector4(1, 1, 0, 0));
                            c2.SetVector(sel, new Vector4(float.Parse(v, System.Globalization.CultureInfo.InvariantCulture), 0.3f, 0.6f, 0f));
                            Out($"[MouseDroid] probe     {sel}={v}: {Fmt(Draw(c2, p, true, grey))}");
                            Object.Destroy(c2);
                        }
                    }
                }
            }
            Object.Destroy(grey);
            Out("[MouseDroid] probe done");
            File.WriteAllText(Path.Combine(outDir, "probe.txt"), _log.ToString());
            _log.Length = 0;
        }

        static Color Draw(Material mat, int pass, bool setGlobals, Texture grey)
        {
            var rt = RenderTexture.GetTemporary(64, 64, 0, RenderTextureFormat.ARGBFloat, RenderTextureReadWrite.Linear);
            var cmd = new CommandBuffer { name = "MouseDroidProbe" };
            cmd.SetRenderTarget(rt);
            cmd.ClearRenderTarget(false, true, Color.magenta);
            if (setGlobals)
            {
                cmd.SetGlobalVector("_BlitScaleBias", new Vector4(1, 1, 0, 0));
                cmd.SetGlobalTexture("_BlitTexture", grey);
            }
            cmd.DrawProcedural(Matrix4x4.identity, mat, pass, MeshTopology.Triangles, 3, 1);
            Graphics.ExecuteCommandBuffer(cmd);
            cmd.Release();
            var prev = RenderTexture.active;
            RenderTexture.active = rt;
            var tex = new Texture2D(64, 64, TextureFormat.RGBAFloat, false, true);
            tex.ReadPixels(new Rect(0, 0, 64, 64), 0, 0);
            tex.Apply();
            RenderTexture.active = prev;
            RenderTexture.ReleaseTemporary(rt);
            var c = tex.GetPixel(20, 40);
            Object.Destroy(tex);
            return c;
        }

        static string Fmt(Color c)
        {
            if (c.r == 1f && c.g == 0f && c.b == 1f) return "DROPPED";
            return $"({c.r:0.###}, {c.g:0.###}, {c.b:0.###}, {c.a:0.###})";
        }

        static string Describe(Texture t)
        {
            if (t == null) return "null";
            return $"'{t.name}' {t.GetType().Name} {t.width}x{t.height} dim={t.dimension} fmt={t.graphicsFormat} filter={t.filterMode}";
        }

        static string Safe(string s) => s.Replace('/', '_').Replace(' ', '_');
    }
}
