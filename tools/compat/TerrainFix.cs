// TerrainFix -- terrains drawn without instancing where the heightmap is not R16.
//
// Instanced terrain reads its heights on the GPU from Terrain.heightmapTexture. The game's
// shaders are D3D11 programs, where R16 is guaranteed, so the converted vertex shader takes
// the height from the texel's red channel alone. Some Vulkan drivers (Adreno 740) get an
// R8G8_UNorm heightmap from Unity instead, the 16-bit height split over two bytes: red alone
// is its low byte, and the terrain turns into spikes and holes that flicker as its patches
// change (issue #1). Drawn without instancing, the terrain is a mesh built on the CPU from
// the heights and needs no heightmap on the GPU.
//
// Checked once a second from DiagBehaviour, for the terrains each scene brings. Reflection
// only: this assembly does not reference UnityEngine.TerrainModule.
using System.Reflection;
using UnityEngine;
using UnityEngine.Experimental.Rendering;

namespace MouseDroid
{
    public static class TerrainFix
    {
        const BindingFlags All = BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic;

        static bool _resolved;
        static PropertyInfo _active, _drawInstanced, _terrainData, _heightmap;

        public static void Check()
        {
            if (!Resolve()) return;
            foreach (Object terrain in (System.Array)_active.GetValue(null))
            {
                if (!(bool)_drawInstanced.GetValue(terrain)) continue;
                var data = _terrainData.GetValue(terrain);
                var heightmap = data == null ? null : _heightmap.GetValue(data) as Texture;
                if (heightmap == null || heightmap.graphicsFormat == GraphicsFormat.R16_UNorm) continue;
                _drawInstanced.SetValue(terrain, false);
                Debug.Log("[MouseDroid] terrain '" + terrain.name + "': heightmap " + heightmap.graphicsFormat
                    + ", not R16; drawn without instancing");
            }
        }

        static bool Resolve()
        {
            if (_resolved) return _active != null;
            _resolved = true;
            var terrainType = System.Type.GetType("UnityEngine.Terrain, UnityEngine.TerrainModule");
            var dataType = System.Type.GetType("UnityEngine.TerrainData, UnityEngine.TerrainModule");
            if (terrainType == null || dataType == null) { Debug.Log("[MouseDroid] terrain fix: TerrainModule not found"); return false; }
            _drawInstanced = terrainType.GetProperty("drawInstanced", All);
            _terrainData = terrainType.GetProperty("terrainData", All);
            _heightmap = dataType.GetProperty("heightmapTexture", All);
            _active = terrainType.GetProperty("activeTerrains", BindingFlags.Static | BindingFlags.Public);
            return _active != null;
        }
    }
}
