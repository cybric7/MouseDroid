"""Retarget MOUSE's Addressables bundles for Android/Vulkan, tree to tree.

Same edits as retarget_data.py, per bundle: every serialized file stamped
Android, every Shader converted to Vulkan, streams and untouched bytes copied
block-for-block. Bundles that are already done (output newer than input) are
skipped, so an interrupted run resumes.

usage: retarget_bundles.py <src aa/StandaloneWindows64> <dst dir> <shader cache>
"""
import os, sys, time, warnings
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE); sys.path.insert(0, os.path.join(HERE, '..', 'shader-port'))
warnings.filterwarnings('ignore')
import UnityPy
from unityfs import Archive, Writer
from convert import Converter, plan_shader, assemble_shader
from ushader import PLAT_D3D
from retarget_data import stamp_android, platform_offset, STREAMS


def is_serialized(name, flags):
    return bool(flags & 4) and not name.endswith(STREAMS)


def main():
    src, dst, cache = sys.argv[1:4]
    UnityPy.config.FALLBACK_UNITY_VERSION = '6000.3.13f1'
    conv = Converter(cache)
    t0 = time.time()
    bundles = sorted(os.path.relpath(os.path.join(r, f), src) for r, _, fs in os.walk(src) for f in fs if f.endswith('.bundle'))
    todo = [b for b in bundles if not (os.path.exists(os.path.join(dst, b)) and
                                      os.path.getmtime(os.path.join(dst, b)) >= os.path.getmtime(os.path.join(src, b)))]
    only_shaders = bool(os.environ.get('ONLY_SHADER_BUNDLES'))
    if only_shaders:
        todo = bundles      # re-examine all, rewrite only those carrying shaders
    print(f'{len(bundles)} bundles, {len(todo)} to examine', flush=True)

    # pass 1: plan every shader so the converter batches them all at once
    plans = {}
    for rel in todo:
        arc = Archive(os.path.join(src, rel))
        for off, sz, fl, name in arc.entries:
            if not is_serialized(name, fl): continue
            data = arc.read(off, off + sz)
            if b'Shader' not in data[:65536] and b'\x30\x00\x00\x00' not in data[:65536]:
                pass
            env = UnityPy.load(data)
            shaders = []
            for obj in env.objects:
                if obj.type.name == 'Shader':
                    tt = obj.read_typetree()
                    if PLAT_D3D in tt['platforms']:
                        shaders.append((obj, tt, plan_shader(tt, conv)))
            if shaders:
                plans[(rel, name)] = (env, shaders)
        arc.f.close()
    print(f'planned in {time.time() - t0:.0f}s: {len(plans)} files with shaders, {len(conv.pending)} programs to convert', flush=True)
    conv.run()
    if only_shaders:
        todo = sorted({rel for rel, _ in plans})
        print(f'rewriting the {len(todo)} bundles that carry shaders', flush=True)
        with open(os.path.join(dst, 'changed.txt'), 'w') as f:
            f.write(chr(10).join(todo) + chr(10))

    dropped = 0
    for i, rel in enumerate(todo):
        arc = Archive(os.path.join(src, rel))
        w = Writer(arc)
        entries = []
        for off, sz, fl, name in arc.entries:
            start = w.pos
            if (rel, name) in plans:
                env, shaders = plans[(rel, name)]
                for obj, tt, plan in shaders:
                    ok, failed, errors = assemble_shader(tt, plan, conv); dropped += failed
                    obj.save_typetree(tt)
                w.new(stamp_android(env.file.save()))
            elif is_serialized(name, fl):
                head = arc.read(off, off + min(sz, 4096))
                p, _ = platform_offset(head)
                w.new(stamp_android(head)[:p + 4]); w.orig(off + p + 4, off + sz)
            else:
                w.orig(off, off + sz)
            entries.append((start, w.pos - start, fl, name))
        out = os.path.join(dst, rel)
        os.makedirs(os.path.dirname(out), exist_ok=True)
        w.write(out + '.part', entries)
        arc.f.close()
        os.replace(out + '.part', out)
        if (i + 1) % 100 == 0:
            print(f'  {i + 1}/{len(todo)}  {time.time() - t0:.0f}s', flush=True)
    print(f'done in {time.time() - t0:.0f}s; {dropped} shader programs dropped')


if __name__ == '__main__':
    main()
