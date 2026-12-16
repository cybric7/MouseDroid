// Urp -- read and change a few settings of the game's render pipeline asset at run time.
//
// Write tokens to /sdcard/Android/data/dev.mousedroid/files/urp (chmod 666), e.g.
//   info            report the current values
//   vol=1 | vol=0   volumetric lighting on / off   (SetVolumetricLightingEnabled)
//   scale=0.7       render scale                   (SetRenderScale)
//   fps=30          Application.targetFrameRate    (-1 = platform default)
//   vsync=2         QualitySettings.vSyncCount
//   pace=0 | pace=1 frame pacing off / on at the game's current limit (FrameRate.cs, mousefg.cpp)
//   lead=8          the pacer's lead in ms, fixed (-1: learnt again)
//   terrain         report the active terrains (instanced drawing, heightmap format, material)
//   terrain.instanced=0 | 1   Terrain.drawInstanced off / on for every active terrain
//   <property>=<v>  any other bool / int / float / enum property of the asset
// The answer goes to files/dump/urp.txt and to the log. Reflection only: this assembly
// does not reference the pipeline's own assembly.
using System.Globalization;
using System.Reflection;
using System.Text;
using UnityEngine;
using UnityEngine.Rendering;

namespace MouseDroid
{
    public static class Urp
    {
        const BindingFlags All = BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic;

        public static string Run(string[] tokens)
        {
            var sb = new StringBuilder();
            var asset = GraphicsSettings.currentRenderPipeline;
            if (asset == null) return "no render pipeline asset";
            var t = asset.GetType();
            foreach (var tok in tokens)
            {
                try
                {
                    if (tok.StartsWith("fps="))
                        Application.targetFrameRate = int.Parse(tok.Substring(4));
                    else if (tok.StartsWith("vsync="))
                        QualitySettings.vSyncCount = int.Parse(tok.Substring(6));
                    else if (tok.StartsWith("lead="))
                        sb.AppendLine(FrameRate.DebugLead(float.Parse(tok.Substring(5), CultureInfo.InvariantCulture)));
                    else if (tok.StartsWith("pace="))
                        sb.AppendLine(FrameRate.DebugPacing(tok.Substring(5) == "1"));
                    else if (tok.StartsWith("vol="))
                        t.GetMethod("SetVolumetricLightingEnabled", All).Invoke(asset, new object[] { tok.Substring(4) == "1" });
                    else if (tok.StartsWith("scale="))
                        t.GetMethod("SetRenderScale", All).Invoke(asset, new object[] { float.Parse(tok.Substring(6), CultureInfo.InvariantCulture) });
                    else if (tok == "terrain")
                        Terrains(sb, null);
                    else if (tok.StartsWith("terrain.instanced="))
                        Terrains(sb, tok.Substring(18) == "1");
                    else if (tok.IndexOf('=') > 0)
                    {
                        // any other property of the asset, by name: bool, int, float or enum
                        var name = tok.Substring(0, tok.IndexOf('=')); var val = tok.Substring(tok.IndexOf('=') + 1);
                        var pi = t.GetProperty(name, All);
                        if (pi == null) { sb.AppendLine(name + ": no such property"); continue; }
                        object v = pi.PropertyType == typeof(bool) ? (object)(val == "1" || val == "true")
                                 : pi.PropertyType == typeof(float) ? float.Parse(val, CultureInfo.InvariantCulture)
                                 : pi.PropertyType.IsEnum ? System.Enum.Parse(pi.PropertyType, val)
                                 : (object)int.Parse(val);
                        pi.SetValue(asset, v);
                        sb.AppendLine(name + " = " + pi.GetValue(asset));
                    }
                }
                catch (System.Exception e) { sb.AppendLine(tok + ": " + e.Message); }
            }
            sb.AppendLine("asset " + asset.name + " (" + t.Name + "), quality level " + QualitySettings.GetQualityLevel() + " '" + QualitySettings.names[QualitySettings.GetQualityLevel()] + "'");
            foreach (var p in new[] { "volumetricLightingEnabled", "volumetricLightingQualityMode", "volumetricFogEnabled", "volumetricAdditionalLightsEnabled", "debugTiledVolumetricLighting", "renderScale", "upscalingFilter", "fsrOverrideSharpness", "fsrSharpness", "msaaSampleCount", "supportsHDR", "shadowDistance", "maxAdditionalLightsCount" })
            {
                var pi = t.GetProperty(p, All);
                if (pi != null) sb.AppendLine("  " + p + " = " + pi.GetValue(asset));
            }
            // how many volumes the tiled volumetric pass saw last frame: (main light, fog boxes, lights, total)
            try
            {
                var renderer = t.GetProperty("scriptableRenderer", All).GetValue(asset);
                var vdl = renderer.GetType().GetField("m_VolumetricDeferredLighting", All).GetValue(renderer);
                foreach (var f in new[] { "m_VolumesCount", "m_TilesX", "m_TilesY", "m_RenderWidth", "m_RenderHeight" })
                    sb.AppendLine("  volumetric " + f + " = " + vdl.GetType().GetField(f, All).GetValue(vdl));
            }
            catch (System.Exception e) { sb.AppendLine("  volumetric state: " + e.Message); }
            sb.AppendLine("  screen " + Screen.width + "x" + Screen.height + " fps target " + Application.targetFrameRate + " vsync " + QualitySettings.vSyncCount);
            var rates = new StringBuilder();
            foreach (var r in Screen.resolutions) rates.Append(' ').Append(r.refreshRateRatio.value.ToString("0.##", CultureInfo.InvariantCulture));
            sb.AppendLine("  refresh current " + Screen.currentResolution.refreshRateRatio.value.ToString("0.##", CultureInfo.InvariantCulture) + ", list" + rates
                + "; last frame " + (Time.unscaledDeltaTime * 1000f).ToString("0.0", CultureInfo.InvariantCulture) + " ms");
            return sb.ToString();
        }

        // The active terrains, and optionally their instanced drawing switched. By reflection: the
        // on-phone compile of this assembly does not reference UnityEngine.TerrainModule.
        static void Terrains(StringBuilder sb, bool? instanced)
        {
            var terrainType = System.Type.GetType("UnityEngine.Terrain, UnityEngine.TerrainModule");
            if (terrainType == null) { sb.AppendLine("terrain: UnityEngine.Terrain not found"); return; }
            var BS = BindingFlags.Static | BindingFlags.Public;
            var terrains = (System.Array)terrainType.GetProperty("activeTerrains", BS).GetValue(null);
            sb.AppendLine("terrain: " + terrains.Length + " active; R16 render texture supported " + SystemInfo.SupportsRenderTextureFormat(RenderTextureFormat.R16)
                + ", instancing supported " + SystemInfo.supportsInstancing);
            var drawInstanced = terrainType.GetProperty("drawInstanced", All);
            var material = terrainType.GetProperty("materialTemplate", All);
            var data = terrainType.GetProperty("terrainData", All);
            foreach (Object terrain in terrains)
            {
                if (instanced.HasValue) drawInstanced.SetValue(terrain, instanced.Value);
                var mat = material.GetValue(terrain) as Material;
                var td = data.GetValue(terrain);
                var heightmap = td == null ? null : td.GetType().GetProperty("heightmapTexture", All).GetValue(td) as Texture;
                sb.AppendLine("  '" + terrain.name + "' drawInstanced=" + drawInstanced.GetValue(terrain)
                    + " material " + (mat == null ? "none" : "'" + mat.name + "' shader '" + mat.shader.name + "'")
                    + " heightmap " + (heightmap == null ? "none" : heightmap.width + "x" + heightmap.height + " " + heightmap.graphicsFormat));
            }
        }
    }
}
