import sys, os, warnings, lz4.block, struct
sys.path.insert(0, os.path.dirname(__file__)); warnings.filterwarnings('ignore')
import UnityPy; from ublob import *
path, want, ver, gpu, outdir = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4]), sys.argv[5]
UnityPy.config.FALLBACK_UNITY_VERSION = ver
os.makedirs(outdir, exist_ok=True)
for obj in UnityPy.load(path).objects:
    if obj.type.name != 'Shader': continue
    tt = obj.read_typetree()
    if tt['m_ParsedForm']['m_Name'] != want: continue
    for pi, plat in enumerate(tt['platforms']):
        g = lambda k: (tt[k][pi][0] if isinstance(tt[k][pi], list) else tt[k][pi])
        raw = lz4.block.decompress(bytes(tt['compressedBlob'])[g('offsets'):g('offsets')+g('compressedLengths')], uncompressed_size=g('decompressedLengths'))
        ents = split_entries(raw)
        for i, e in enumerate(ents):
            try: sp = parse_subprogram(e)
            except Exception: continue
            if sp['type'] == gpu and sp['version'] == 0xc0a75ba:
                open(os.path.join(outdir, f'p{plat}_e{i}.bin'), 'wb').write(sp['code'])
                print(plat, i, len(sp['code']))
