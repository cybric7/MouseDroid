import sys, os, json, warnings, lz4.block
sys.path.insert(0, os.path.dirname(__file__)); warnings.filterwarnings('ignore')
import UnityPy; from ublob import *
path, want, ver = sys.argv[1], sys.argv[2], sys.argv[3]
LIMIT = int(sys.argv[4]) if len(sys.argv) > 4 else 2
UnityPy.config.FALLBACK_UNITY_VERSION = ver
env = UnityPy.load(path)
def plat_raw(tt, pi):
    g = lambda k: (tt[k][pi][0] if isinstance(tt[k][pi], list) else tt[k][pi])
    o, c, d = g('offsets'), g('compressedLengths'), g('decompressedLengths')
    return lz4.block.decompress(bytes(tt['compressedBlob'])[o:o+c], uncompressed_size=d)
for obj in env.objects:
    if obj.type.name != 'Shader': continue
    tt = obj.read_typetree()
    if tt['m_ParsedForm']['m_Name'] != want: continue
    for pi, plat in enumerate(tt['platforms']):
        ents = split_entries(plat_raw(tt, pi))
        print(f'=== platform {plat}: {len(ents)} entries')
        rt_ok = True
        for ss in tt['m_ParsedForm']['m_SubShaders']:
            for ps in ss['m_Passes']:
                for k in ('progVertex', 'progFragment'):
                    pr = ps[k]
                    PLAT = {6: 15, 25: 18, 15: 4, 16: 4, 17: 4, 18: 4, 19: 4, 20: 4, 21: 4, 22: 4}
                    subs = []; pbi = []
                    for slot, pslot in zip(pr['m_PlayerSubPrograms'], pr['m_ParameterBlobIndices'] or [[]]*len(pr['m_PlayerSubPrograms'])):
                        for x, y in zip(slot, pslot if pslot else [None]*len(slot)):
                            if PLAT.get(x['m_GpuProgramType']) == plat: subs.append(x); pbi.append(y)
                    for j, s in enumerate(subs[:LIMIT]):
                        sp = parse_subprogram(ents[s['m_BlobIndex']])
                        rt_ok &= write_subprogram(sp) == ents[s['m_BlobIndex']]
                        print(f"-- {ps.get('m_Name','')} {k} gpu={s['m_GpuProgramType']} blob={s['m_BlobIndex']} kw={s['m_KeywordIndices']} req={s['m_ShaderRequirements']}")
                        print(f"   ver={sp['version']:#x} type={sp['type']} stats={sp['stats']} kws={sp['keywords']} codelen={len(sp['code'])} code[:24]={sp['code'][:24].hex()} srcmap={sp['sourceMap']:#x} ch={sp['channels']} tail={sp['tail'].hex()}")
                        if pbi[j] is not None:
                            pb = ents[pbi[j]]; pp = parse_params(pb)
                            rt_ok &= write_params(pp) == pb
                            print('   params:', json.dumps({k2: v for k2, v in pp.items() if k2 != 'tail'}), 'tail', pp['tail'].hex())
                    print(f"   common: {json.dumps({k3: pr[k3] for k3 in pr if k3.startswith('m_Common')})[:600]}")
        print('roundtrip ok:', rt_ok)
    break
