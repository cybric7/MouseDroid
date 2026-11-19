// Scene -- lists what is being drawn near the camera: renderer, mesh, material, shader,
// keywords and every material property, so a wrong-looking object can be traced to its shader.
//
// Write "<radius in metres> [name fragment]" to
//   /sdcard/Android/data/dev.mousedroid/files/scene
// and the answer appears in .../files/dump/scene.txt (tools/scene.sh does both).
// With "ui" as the first word the active UI graphics are listed instead.
using System.Collections.Generic;
using System.Text;
using UnityEngine;
using UnityEngine.Rendering;

namespace MouseDroid
{
    public static class Scene
    {
        public static string Run(string[] args)
        {
            var sb = new StringBuilder();
            if (args.Length > 0 && args[0] == "ui") { Ui(sb, args.Length > 1 ? args[1] : null); return sb.ToString(); }
            float radius = args.Length > 0 ? float.Parse(args[0], System.Globalization.CultureInfo.InvariantCulture) : 3f;
            string frag = args.Length > 1 ? args[1] : null;
            foreach (var c in Camera.allCameras)
                sb.AppendLine($"camera '{Path(c.transform)}' depth={c.depth} mask=0x{c.cullingMask:X} pos={c.transform.position} near={c.nearClipPlane} far={c.farClipPlane} fov={c.fieldOfView} target={(c.targetTexture ? c.targetTexture.name : "screen")}");
            var cam = Camera.main;
            if (cam == null) { sb.AppendLine("no main camera"); return sb.ToString(); }
            var pos = cam.transform.position;
            var seen = new HashSet<int>();
            int n = 0;
            foreach (var r in Object.FindObjectsByType<Renderer>(FindObjectsSortMode.None))
            {
                if (!r.enabled || !r.gameObject.activeInHierarchy) continue;
                string path = Path(r.transform);
                if (frag != null ? path.IndexOf(frag, System.StringComparison.OrdinalIgnoreCase) < 0
                                 : r.bounds.SqrDistance(pos) > radius * radius) continue;
                if (++n > 150) { sb.AppendLine("... more"); break; }
                sb.AppendLine($"\n{r.GetType().Name} '{path}' layer={r.gameObject.layer} visible={r.isVisible} bounds={r.bounds.center}/{r.bounds.size} sort={r.sortingLayerName}:{r.sortingOrder}");
                Mesh mesh = null;
                if (r is SkinnedMeshRenderer smr) { mesh = smr.sharedMesh; sb.AppendLine($"  bones={smr.bones.Length} blendShapes={(mesh ? mesh.blendShapeCount : 0)}"); }
                else { var mf = r.GetComponent<MeshFilter>(); if (mf) mesh = mf.sharedMesh; }
                if (mesh)
                {
                    var at = new StringBuilder();
                    foreach (var a in mesh.GetVertexAttributes()) at.Append($" {a.attribute}:{a.format}x{a.dimension}@{a.stream}");
                    sb.AppendLine($"  mesh '{mesh.name}' verts={mesh.vertexCount} sub={mesh.subMeshCount} readable={mesh.isReadable} attrs:{at}");
                }
                if (r is SpriteRenderer sr && sr.sprite) sb.AppendLine($"  sprite '{sr.sprite.name}' tex={Tex(sr.sprite.texture)} color={sr.color}");
                var mpb = new MaterialPropertyBlock();
                r.GetPropertyBlock(mpb);
                sb.AppendLine($"  propertyBlock empty={mpb.isEmpty}");
                foreach (var m in r.sharedMaterials) Mat(sb, m, seen, mpb);
                foreach (var comp in r.GetComponents<MonoBehaviour>()) if (comp) sb.AppendLine($"  script {comp.GetType().FullName} enabled={comp.enabled}");
            }
            sb.AppendLine($"\n{n} renderers");
            return sb.ToString();
        }

        static void Ui(StringBuilder sb, string frag)
        {
            var seen = new HashSet<int>();
            int n = 0;
            foreach (var c in Object.FindObjectsByType<Canvas>(FindObjectsSortMode.None))
                if (c.isActiveAndEnabled) sb.AppendLine($"canvas '{Path(c.transform)}' mode={c.renderMode} order={c.sortingOrder} cam={(c.worldCamera ? c.worldCamera.name : "-")} scale={c.scaleFactor} root={c.isRootCanvas}");
            foreach (var g in Object.FindObjectsByType<UnityEngine.UI.Graphic>(FindObjectsSortMode.None))
            {
                if (!g.isActiveAndEnabled) continue;
                string path = Path(g.transform);
                if (frag != null && path.IndexOf(frag, System.StringComparison.OrdinalIgnoreCase) < 0) continue;
                if (++n > 300) { sb.AppendLine("... more"); break; }
                var rt = g.rectTransform;
                sb.AppendLine($"\n{g.GetType().Name} '{path}' color={g.color} rect={rt.rect} alpha={g.canvasRenderer.GetAlpha()} cull={g.canvasRenderer.cull} tex={Tex(g.mainTexture)}");
                Mat(sb, g.materialForRendering, seen, null);
            }
            sb.AppendLine($"\n{n} graphics");
        }

        static void Mat(StringBuilder sb, Material m, HashSet<int> seen, MaterialPropertyBlock mpb)
        {
            if (m == null) { sb.AppendLine("  material <null>"); return; }
            var sh = m.shader;
            sb.AppendLine($"  material '{m.name}' shader '{sh.name}' supported={sh.isSupported} queue={m.renderQueue} passes={m.passCount} kw=[{string.Join(" ", m.shaderKeywords)}]");
            if (!seen.Add(m.GetInstanceID()) && (mpb == null || mpb.isEmpty)) return;
            for (int i = 0; i < sh.GetPropertyCount(); i++)
            {
                string name = sh.GetPropertyName(i);
                int id = Shader.PropertyToID(name);
                switch (sh.GetPropertyType(i))
                {
                    case ShaderPropertyType.Texture:
                        var t = m.GetTexture(id);
                        var o = mpb != null && !mpb.isEmpty ? mpb.GetTexture(id) : null;
                        if (t != null || o != null) sb.AppendLine($"    {name} = {Tex(t)} st={m.GetTextureScale(id)},{m.GetTextureOffset(id)}{(o ? " BLOCK " + Tex(o) : "")}");
                        break;
                    case ShaderPropertyType.Color:
                    case ShaderPropertyType.Vector:
                        sb.AppendLine($"    {name} = {m.GetVector(id)}{(mpb != null && mpb.HasVector(id) ? " BLOCK " + mpb.GetVector(id) : "")}");
                        break;
                    case ShaderPropertyType.Int:
                        sb.AppendLine($"    {name} = {m.GetInteger(id)}{(mpb != null && mpb.HasInteger(id) ? " BLOCK " + mpb.GetInteger(id) : "")}");
                        break;
                    default:
                        sb.AppendLine($"    {name} = {m.GetFloat(id)}{(mpb != null && mpb.HasFloat(id) ? " BLOCK " + mpb.GetFloat(id) : "")}");
                        break;
                }
            }
        }

        static string Tex(Texture t)
        {
            if (t == null) return "<none>";
            string extra = t is Texture2D t2 ? $" {t2.format}" : t is Texture2DArray ta ? $" {ta.format} slices={ta.depth}" : t is Texture3D t3 ? $" {t3.format} depth={t3.depth}" : "";
            return $"{t.GetType().Name} '{t.name}' {t.width}x{t.height} {t.graphicsFormat}{extra} mips={t.mipmapCount} {t.filterMode}/{t.wrapMode}";
        }

        static string Path(Transform t)
        {
            var s = t.name;
            for (int i = 0; i < 12 && t.parent != null; i++) { t = t.parent; s = t.name + "/" + s; }
            return s;
        }
    }
}
