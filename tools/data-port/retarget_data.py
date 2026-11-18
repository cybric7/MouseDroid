"""Retarget MOUSE's data.unity3d (Windows, D3D11) for the Android player (Vulkan).

Per serialized file inside the archive:
  - its metadata's target platform becomes 13 (Android); the engine refuses
    a file stamped for another build target;
  - every Shader and ComputeShader becomes Vulkan-only (tools/shader-port);
  - BuildSettings.m_GraphicsAPIs becomes [21] (Vulkan).
Everything else -- scenes' bodies, .resS / .resource streams -- is copied
block-for-block.

usage: retarget_data.py <in data.unity3d> <out data.unity3d> <shader cache>
"""
import os, struct, sys, time, warnings
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE); sys.path.insert(0, os.path.join(HERE, '..', 'shader-port'))
warnings.filterwarnings('ignore')
import UnityPy
from unityfs import Archive, Writer
from convert import Converter, plan_shader, assemble_shader
from compute import convert_compute_shader
from ushader import PLAT_D3D

ANDROID = 13
VULKAN_API = 21
STREAMS = ('.resS', '.resource', '.resource.resS')


def platform_offset(head):
    """Offset of the u32 target platform in a SerializedFile (format >= 22) header."""
    version = struct.unpack_from('>I', head, 8)[0]
    if version < 22:
        raise ValueError(f'serialized file format {version} not handled')
    end = head.index(b'\0', 48)
    return end + 1, head[16] == 0   # (offset, little endian)


def stamp_android(b):
    off, little = platform_offset(b)
    b = bytearray(b)
    struct.pack_into('<I' if little else '>I', b, off, ANDROID)
    return bytes(b)


def main():
    src, dst, cache = sys.argv[1:4]
    UnityPy.config.FALLBACK_UNITY_VERSION = '6000.3.13f1'
    t0 = time.time()
    arc = Archive(src)
    print(f'{len(arc.entries)} files, {len(arc.blocks)} blocks, {arc.stream_size / 1e9:.2f} GB', flush=True)

    conv = Converter(cache)
    edited = {}      # name -> (env, [(obj, tt, plan)], other edits)
    for off, sz, fl, name in arc.entries:
        if name.endswith(STREAMS) or name.startswith('level'):
            continue
        env = UnityPy.load(arc.read(off, off + sz))
        todo = []; extra = []
        for obj in env.objects:
            t = obj.type.name
            if t == 'Shader':
                tt = obj.read_typetree()
                if PLAT_D3D in tt['platforms']:
                    todo.append((obj, tt, plan_shader(tt, conv)))
            elif t == 'ComputeShader':
                tt = obj.read_typetree()
                r = convert_compute_shader(tt, os.path.join(cache, '_compute'))
                if r is not None:
                    print(f'  compute shader {tt["m_Name"]}: {r[0]} kernels' + (f', FAILED {r[1]}' if r[1] else ''), flush=True)
                    extra.append((obj, tt))
            elif t == 'BuildSettings':
                tt = obj.read_typetree()
                print(f'  BuildSettings in {name}: m_GraphicsAPIs {tt["m_GraphicsAPIs"]} -> [{VULKAN_API}], version {tt["m_Version"]}')
                tt['m_GraphicsAPIs'] = [VULKAN_API]
                extra.append((obj, tt))
        if todo or extra:
            edited[name] = (env, todo, extra)
            print(f'  {name}: {len(todo)} shaders', flush=True)
    print(f'planned in {time.time() - t0:.0f}s; {len(conv.pending)} programs to convert', flush=True)
    conv.run()

    new_files = {}
    fails = 0
    for name, (env, todo, extra) in edited.items():
        for obj, tt, plan in todo:
            ok, failed, errors = assemble_shader(tt, plan, conv)
            fails += failed
            if failed: print(f'  {tt["m_ParsedForm"]["m_Name"]}: {failed} programs dropped ({errors[0][:120]})')
            obj.save_typetree(tt)
        for obj, tt in extra:
            obj.save_typetree(tt)
        new_files[name] = stamp_android(env.file.save())
    print(f'shaders done in {time.time() - t0:.0f}s ({fails} programs dropped)', flush=True)

    # Stream layout: every file we only stamp or copy first, in the original
    # order, then the files we rebuilt. With the block table at the end too,
    # a rebuild that changes only shaders or settings leaves every byte before
    # the rebuilt files where it was, and the device copy needs only its tail.
    w = Writer(arc)
    entries = {}
    for off, sz, fl, name in arc.entries:
        if name in new_files:
            continue
        start = w.pos
        if name.endswith(STREAMS):
            w.orig(off, off + sz)
        else:
            head = arc.read(off, off + min(sz, 4096))
            p, _ = platform_offset(head)
            w.new(stamp_android(head)[:p + 4])
            w.orig(off + p + 4, off + sz)
        entries[name] = (start, w.pos - start, fl, name)
    for off, sz, fl, name in arc.entries:
        if name in new_files:
            start = w.pos
            w.new(new_files[name])
            entries[name] = (start, w.pos - start, fl, name)
    total = w.write(dst, [entries[e[3]] for e in arc.entries], info_at_end=True)
    reused = sum(1 for b in w.blocks if isinstance(b[3], tuple))
    print(f'wrote {dst}: {total / 1e9:.3f} GB, {len(w.blocks)} blocks ({reused} copied verbatim) in {time.time() - t0:.0f}s')


if __name__ == '__main__':
    main()
