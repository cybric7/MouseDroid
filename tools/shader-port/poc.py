"""Convert one pass's first VS/FS pair to Vulkan and show it next to Unity's own Vulkan output.

usage: poc.py <serialized file> <shader name> [pass index] [hlslcc flags hex]
"""
import os, sys, struct, subprocess, warnings
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE); warnings.filterwarnings('ignore')
import UnityPy
import smolv, spv, dxbc
from ublob import parse_subprogram, parse_params
from ushader import *

UNITYVK = os.path.join(HERE, 'native', 'unityvk.exe')
# HLSLcc flags as a first guess at what Unity passes for Vulkan
DEFAULT_FLAGS = 0x40000 | 0x1 | 0x8000000 | 0x200000 * 0  # VULKAN_BINDINGS | UBO | FORCE_EXPLICIT_LOCATIONS


def main():
    path, want = sys.argv[1], sys.argv[2]
    pidx = int(sys.argv[3]) if len(sys.argv) > 3 else 0
    flags = int(sys.argv[4], 16) if len(sys.argv) > 4 else DEFAULT_FLAGS
    UnityPy.config.FALLBACK_UNITY_VERSION = '6000.3.13f1'
    work = os.path.join(os.environ.get('TEMP', '.'), 'unityvk-poc'); os.makedirs(work, exist_ok=True)
    for obj in UnityPy.load(path).objects:
        if obj.type.name != 'Shader': continue
        tt = obj.read_typetree()
        if tt['m_ParsedForm']['m_Name'] != want: continue
        ps = [p for ss in tt['m_ParsedForm']['m_SubShaders'] for p in ss['m_Passes']][pidx]
        names = name_table(ps)
        ents = platform_entries(tt, PLAT_D3D)
        stages = []
        for key in ('progVertex', 'progFragment'):
            subs = subprograms(ps[key], PLAT_D3D)
            si, j, sp, pb = subs[0]
            sub = parse_subprogram(ents[sp['m_BlobIndex']])
            prefix, code = dxbc_of(sub['code'])
            params = merged_params(ents, pb, ps[key], names)
            print(f'== D3D {key} kw={sp["m_KeywordIndices"]} prefix={prefix.hex()} chunks={[t for t, _ in dxbc.chunks(code)]} channels={sub["channels"]}')
            for cb in params['cbuffers']:
                print(f'   cb {cb["name"]!r} size={cb["size"]} ' + ', '.join(f'{p["name"]}@{p["index"]}' for p in cb['params']))
            print('   binds', [(b['name'], b['kind'], b.get('index', b.get('bind'))) for b in params['binds']])
            fn = os.path.join(work, f'{key}.dxbc')
            open(fn, 'wb').write(dxbc.with_rdef(code, params))
            stages.append(fn)
        job = os.path.join(work, 'jobs.txt')
        open(job, 'w').write(f'{os.path.join(work, "out")}\t{flags:x}\t{"|".join(stages)}\n')
        r = subprocess.run([UNITYVK, job], capture_output=True, text=True)
        print(r.stdout.strip(), r.stderr.strip())
        err = os.path.join(work, 'out.err')
        if os.path.exists(err): print(open(err).read())
        for i in range(2):
            g = os.path.join(work, f'out.{i}.glsl')
            if os.path.exists(g):
                print(f'---------------- our GLSL stage {i}\n' + open(g).read())
            s = os.path.join(work, f'out.{i}.spv')
            if os.path.exists(s):
                print(spv.summary(open(s, 'rb').read()))
        if PLAT_VULKAN in tt['platforms']:
            vents = platform_entries(tt, PLAT_VULKAN)
            vs = subprograms(ps['progVertex'], PLAT_VULKAN)
            si, j, sp, pb = vs[0]
            sub = parse_subprogram(vents[sp['m_BlobIndex']])
            print(f'================ Unity Vulkan kw={sp["m_KeywordIndices"]} channels={sub["channels"]}')
            code = sub['code']
            tbl = struct.unpack_from('<18I', code, 4)
            for k in range(9):
                off, sz = tbl[2 * k], tbl[2 * k + 1]
                if sz:
                    print(f'-- stage slot {k}'); print(spv.summary(smolv.decode(code[off:off + sz])))
            if pb is not None:
                vp = parse_params(vents[pb])
                print('params', [(c['name'], c['size'], [(p['name'], p['index']) for p in c['params']]) for c in vp['cbuffers']])
                print('binds', [(b['name'], b['kind'], hex(b.get('index', b.get('bind', 0)))) for b in vp['binds']])
        return


main()
