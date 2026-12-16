// Diag -- in-game texture dumps, for debugging rendering without a frame debugger.
//
// Write global texture names (one per line or space separated) to
//   /sdcard/Android/data/dev.mousedroid/files/dump_textures
// and within a second each one is blitted to RGBA8 and saved as
//   .../files/dump/<name>.png
// (2D textures only; others are reported in the log). Started by
// RuntimeInitializeOnLoads.json, which make_data.py extends.
using System.IO;
using UnityEngine;

namespace MouseDroid
{
    public static class Diag
    {
        public static void Boot()
        {
            var go = new GameObject("MouseDroidDiag");
            go.hideFlags = HideFlags.HideAndDontSave;
            Object.DontDestroyOnLoad(go);
            go.AddComponent<DiagBehaviour>();
            Debug.Log("[MouseDroid] diag ready: " + Application.persistentDataPath);
            Pad.Boot();
        }
    }

    public class DiagBehaviour : MonoBehaviour
    {
        float _next;
        string _trigger, _outDir;

        void Start()
        {
            _trigger = Path.Combine(Application.persistentDataPath, "dump_textures");
            _outDir = Path.Combine(Application.persistentDataPath, "dump");
        }

        void Update()
        {
            UiFit.Check();
            RenderScale.Tick();
            if (Time.unscaledTime < _next) return;
            _next = Time.unscaledTime + 1f;
            TouchUi.Check();
            TerrainFix.Check();
            var urp = Path.Combine(Application.persistentDataPath, "urp");
            if (File.Exists(urp))
            {
                string answer;
                try { answer = Urp.Run(File.ReadAllText(urp).Split((char[])null, System.StringSplitOptions.RemoveEmptyEntries)); }
                catch (System.Exception e) { answer = e.ToString(); }
                finally { File.Delete(urp); }
                Directory.CreateDirectory(_outDir);
                File.WriteAllText(Path.Combine(_outDir, "urp.txt"), answer);
                Debug.LogWarning("[MouseDroid] urp: " + answer);
            }
            var scene = Path.Combine(Application.persistentDataPath, "scene");
            if (File.Exists(scene))
            {
                string answer;
                try { answer = Scene.Run(File.ReadAllText(scene).Split((char[])null, System.StringSplitOptions.RemoveEmptyEntries)); }
                catch (System.Exception e) { answer = e.ToString(); }
                finally { File.Delete(scene); }
                Directory.CreateDirectory(_outDir);
                File.WriteAllText(Path.Combine(_outDir, "scene.txt"), answer);
            }
            var probe = Path.Combine(Application.persistentDataPath, "probe");
            if (File.Exists(probe))
            {
                string[] frags;
                try { frags = File.ReadAllText(probe).Split((char[])null, System.StringSplitOptions.RemoveEmptyEntries); }
                finally { File.Delete(probe); }
                Directory.CreateDirectory(_outDir);
                try { Probe.Run(frags, _outDir); } catch (System.Exception e) { Debug.Log("[MouseDroid] probe failed: " + e); }
            }
            if (!File.Exists(_trigger)) return;
            string[] names;
            try { names = File.ReadAllText(_trigger).Split(new[] { ' ', '\n', '\r', '\t' }, System.StringSplitOptions.RemoveEmptyEntries); }
            finally { File.Delete(_trigger); }
            Directory.CreateDirectory(_outDir);
            foreach (var n in names)
            {
                var t = Shader.GetGlobalTexture(n);
                if (t == null) { Debug.Log("[MouseDroid] dump " + n + ": not set"); continue; }
                Debug.Log($"[MouseDroid] dump {n}: {t.GetType().Name} {t.width}x{t.height} dim={t.dimension} fmt={(t is RenderTexture r ? r.graphicsFormat.ToString() : (t as Texture2D)?.format.ToString())} filter={t.filterMode} wrap={t.wrapMode}");
                if (t.dimension != UnityEngine.Rendering.TextureDimension.Tex2D) continue;
                Save(t, Path.Combine(_outDir, n + ".png"));
            }
        }

        internal static void Save(Texture t, string path)
        {
            var rt = RenderTexture.GetTemporary(t.width, t.height, 0, RenderTextureFormat.ARGB32);
            Graphics.Blit(t, rt);
            var prev = RenderTexture.active;
            RenderTexture.active = rt;
            var tex = new Texture2D(t.width, t.height, TextureFormat.RGBA32, false);
            tex.ReadPixels(new Rect(0, 0, t.width, t.height), 0, 0);
            tex.Apply();
            RenderTexture.active = prev;
            RenderTexture.ReleaseTemporary(rt);
            File.WriteAllBytes(path, tex.EncodeToPNG());
            Object.Destroy(tex);
        }
    }
}
