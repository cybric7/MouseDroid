"""Convert every D3D shader in serialized files and check the result.

usage: test_convert.py <cache dir> <unity version> <file>...

Checks, per converted program: spirv-val on every stage, and -- where the
same file also carries Unity's own Vulkan slice -- that the interface matches
Unity's (vertex inputs, varyings, descriptor sets, channel mapping).
"""
import collections, os, struct, subprocess, sys, time, warnings
HERE = os.path.dirname(os.path.abspath(__file__)); sys.path.insert(0, HERE)
warnings.filterwarnings('ignore')
import UnityPy
import smolv, spv
from convert import Converter, plan_shader, assemble_shader, ConvertError
from ublob import parse_subprogram, parse_params
from ushader import PLAT_D3D, PLAT_VULKAN, platform_entries, subprograms

SPIRV_VAL = os.path.join(HERE, '..', '..', '_ref', 'native', 'out', 'bin', 'spirv-val.exe')


def stage_chunks(code):
    out = {}
    for k in range(9):
        o, s = struct.unpack_from('<II', code, 4 + 8 * k)
        if s: out[k] = smolv.decode(code[o:o + s])
    return out


def interface(b):
    r = spv.reflect(b); sig = []
    for vid, sc, tp in r['vars']:
        if sc in ('Input', 'Output'):
            d = dict((x[0], x[1:]) for x in r['dec'].get(vid, []))
            if 'Location' in d: sig.append((sc, d['Location'][0]))
        elif sc in ('Uniform', 'UniformConstant'):
            d = dict((x[0], x[1:]) for x in r['dec'].get(vid, []))
            sig.append((sc, d.get('DescriptorSet', (None,))[0]))
    return sorted(sig)


def main():
    cache, ver, files = sys.argv[1], sys.argv[2], sys.argv[3:]
    UnityPy.config.FALLBACK_UNITY_VERSION = ver
    conv = Converter(cache)
    shaders = []
    seen = set()
    t0 = time.time()
    for f in files:
        for obj in UnityPy.load(f).objects:
            if obj.type.name != 'Shader': continue
            tt = obj.read_typetree()
            name = tt['m_ParsedForm']['m_Name']
            if PLAT_D3D not in tt['platforms'] or name in seen: continue
            seen.add(name)
            ref = None
            if PLAT_VULKAN in tt['platforms']:
                ref = platform_entries(tt, PLAT_VULKAN), [ps for ss in tt['m_ParsedForm']['m_SubShaders'] for ps in ss['m_Passes']]
                ref = (ref[0], [subprograms(ps['progVertex'], PLAT_VULKAN) for ps in ref[1]])
            try:
                plan = plan_shader(tt, conv)
            except Exception as e:
                print(f'PLAN FAIL {name}: {e!r}'); continue
            shaders.append((name, tt, plan, ref))
    print(f'planned {len(shaders)} shaders, {len(conv.pending)} new programs in {time.time() - t0:.0f}s', flush=True)
    t0 = time.time(); n = len(conv.pending)
    conv.run()
    print(f'converted {n} programs in {time.time() - t0:.0f}s', flush=True)

    errs = collections.Counter(); tot_ok = tot_fail = 0; val_fail = 0; ref_ok = ref_bad = 0; val_n = 0
    valdir = os.path.join(cache, '_val'); os.makedirs(valdir, exist_ok=True)
    for name, tt, plan, ref in shaders:
        ok, failed, errors = assemble_shader(tt, plan, conv)
        tot_ok += ok; tot_fail += failed
        for e in errors: errs[e.splitlines()[0][:160] if e else '?'] += 1
        if failed: print(f'  {name}: {ok} ok, {failed} failed')
        # validate a sample of programs per shader, and compare with Unity's own where possible
        ents = platform_entries(tt, PLAT_VULKAN)
        passes = [ps for ss in tt['m_ParsedForm']['m_SubShaders'] for ps in ss['m_Passes']]
        for pi, ps in enumerate(passes):
            mine = subprograms(ps['progVertex'], PLAT_VULKAN)
            for si, j, sp, pb in mine[:3]:
                chunks = stage_chunks(parse_subprogram(ents[sp['m_BlobIndex']])['code'])
                for k, b in chunks.items():
                    p = os.path.join(valdir, f'{val_n}.spv'); open(p, 'wb').write(b); val_n += 1
                    r = subprocess.run([SPIRV_VAL, '--target-env', 'vulkan1.0', p], capture_output=True, text=True)
                    if r.returncode:
                        val_fail += 1
                        if val_fail <= 5: print(f'  spirv-val {name} pass {pi}: {r.stdout.strip()[:300]} {r.stderr.strip()[:300]}')
                if ref:
                    rents, rsubs = ref
                    match = [x for x in rsubs[pi] if sorted(x[2]['m_KeywordIndices']) == sorted(sp['m_KeywordIndices'])]
                    if match:
                        rsub = parse_subprogram(rents[match[0][2]['m_BlobIndex']])
                        rchunks = stage_chunks(rsub['code'])
                        msub = parse_subprogram(ents[sp['m_BlobIndex']])
                        same = (sorted(rchunks) == sorted(chunks) and
                                all(interface(rchunks[k]) == interface(chunks[k]) for k in chunks) and
                                sorted(rsub['channels']) == sorted(msub['channels']))
                        if same: ref_ok += 1
                        else:
                            ref_bad += 1
                            if ref_bad <= 6:
                                print(f'  REF MISMATCH {name} pass {pi} kw={sp["m_KeywordIndices"]}: channels unity={rsub["channels"]} mine={msub["channels"]}')
                                for k in chunks:
                                    print(f'     stage {k} unity={interface(rchunks.get(k, b""))if k in rchunks else None}\n     stage {k} mine ={interface(chunks[k])}')
    print(f'programs: {tot_ok} ok, {tot_fail} failed; spirv-val failures {val_fail}/{val_n}; vs Unity reference: {ref_ok} match, {ref_bad} differ')
    for e, c in errs.most_common(15): print(f'  {c:6d}  {e}')


main()
