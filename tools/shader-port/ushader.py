"""Reading a Unity Shader object's programs: platform slices, subprograms, merged parameters."""
import copy
import struct
import lz4.block
from ublob import parse_subprogram, parse_params

PLAT_D3D, PLAT_VULKAN = 4, 18
D3D_TYPES = {15: 'vs', 16: 'vs', 17: 'fs', 18: 'fs', 19: 'gs', 20: 'gs', 21: 'hs', 22: 'ds'}
PLAT_OF_TYPE = {6: 15, 25: PLAT_VULKAN, **{t: PLAT_D3D for t in D3D_TYPES}}
STAGES = ('progVertex', 'progFragment', 'progGeometry', 'progHull', 'progDomain')


def _segs(tt, k, pi):
    v = tt[k][pi]
    return v if isinstance(v, list) else [v]


def platform_segments(tt, plat):
    """A platform's blob is one or more independently LZ4-compressed segments."""
    pi = tt['platforms'].index(plat)
    blob = bytes(tt['compressedBlob'])
    return [lz4.block.decompress(blob[o:o + c], uncompressed_size=d)
            for o, c, d in zip(_segs(tt, 'offsets', pi), _segs(tt, 'compressedLengths', pi), _segs(tt, 'decompressedLengths', pi))]


def platform_entries(tt, plat):
    """Entries by blob index. The entry table lives in segment 0; each entry names its own segment."""
    segs = platform_segments(tt, plat)
    s0 = segs[0]
    n = struct.unpack_from('<i', s0, 0)[0]
    out = []
    for i in range(n):
        off, ln, seg = struct.unpack_from('<iii', s0, 4 + 12 * i)
        out.append(segs[seg][off:off + ln])
    return out


def subprograms(prog, plat):
    """[(slot, index-in-slot, SerializedPlayerSubProgram, param blob index or None)] for one platform."""
    out = []
    pbis = prog['m_ParameterBlobIndices'] or [[]] * len(prog['m_PlayerSubPrograms'])
    for si, (slot, pslot) in enumerate(zip(prog['m_PlayerSubPrograms'], pbis)):
        for j, sp in enumerate(slot):
            if PLAT_OF_TYPE.get(sp['m_GpuProgramType']) == plat:
                out.append((si, j, sp, pslot[j] if pslot else None))
    return out


def _common_to_params(common, names):
    """m_CommonParameters (serialized, name-indexed) -> the blob parameter dict shape."""
    nm = lambda i: names.get(i, '?%d' % i)

    def cbp(c):
        # cbuffers spell these m_VectorParams/m_MatrixParams, structs m_VectorMembers/m_MatrixMembers
        vecs = c.get('m_VectorParams', c.get('m_VectorMembers', []))
        mats = c.get('m_MatrixParams', c.get('m_MatrixMembers', []))
        ps = [dict(name=nm(v['m_NameIndex']), type=v['m_Type'], rows=1, cols=v['m_Dim'], matrix=0, arr=v['m_ArraySize'], index=v['m_Index'])
              for v in vecs]
        ps += [dict(name=nm(m['m_NameIndex']), type=m['m_Type'], rows=m['m_RowCount'], cols=4, matrix=1, arr=m['m_ArraySize'], index=m['m_Index'])
               for m in mats]
        return ps

    d = {'cbuffers': [], 'binds': [], 'partial': set()}
    for c in common['m_ConstantBuffers']:
        structs = []
        for s in c['m_StructParams']:
            structs.append(dict(name=nm(s['m_NameIndex']), index=s['m_Index'], arr=s['m_ArraySize'], size=s['m_StructSize'], params=cbp(s)))
        d['cbuffers'].append(dict(name=nm(c['m_NameIndex']), size=c['m_Size'], params=cbp(c), structs=structs))
        if c['m_IsPartialCB']:
            d['partial'].add(nm(c['m_NameIndex']))
    for t in common['m_TextureParams']:
        d['binds'].append(dict(name=nm(t['m_NameIndex']), kind=0, index=t['m_Index'], sampler=t['m_SamplerIndex'],
                               extra=(t['m_Dim'] << 1) | int(bool(t['m_MultiSampled']))))
    for b in common['m_ConstantBufferBindings']:
        d['binds'].append(dict(name=nm(b['m_NameIndex']), kind=1, index=b['m_Index'], arr=b['m_ArraySize']))
    for b in common['m_BufferParams']:
        d['binds'].append(dict(name=nm(b['m_NameIndex']), kind=2, index=b['m_Index'], arr=b['m_ArraySize']))
    for u in common['m_UAVParams']:
        d['binds'].append(dict(name=nm(u['m_NameIndex']), kind=3, index=u['m_Index'], orig=u['m_OriginalIndex']))
    for s in common['m_Samplers']:
        d['binds'].append(dict(name='', kind=4, bind=s['bindPoint'], sampler=s['sampler']))
    loose = len(common['m_VectorParams']) + len(common['m_MatrixParams'])
    if loose:
        raise NotImplementedError('loose (non-cbuffer) common parameters')
    return d


def merged_params(entries, pblob, prog, names):
    """A subprogram's complete parameters: its own blob plus the program's common set."""
    p = parse_params(entries[pblob]) if pblob is not None else {'version': 202012090, 'cbuffers': [], 'binds': [], 'tail': b''}
    p = copy.deepcopy(p)
    common = _common_to_params(prog['m_CommonParameters'], names)
    by = {c['name']: c for c in p['cbuffers']}
    for c in common['cbuffers']:
        if c['name'] in by:
            mine = by[c['name']]
            have = {x['name'] for x in mine['params']}
            mine['params'] += [x for x in c['params'] if x['name'] not in have]
            mine['structs'] += c['structs']
        else:
            p['cbuffers'].append(c); by[c['name']] = c
    have = {(b['kind'], b['name'], b.get('index', b.get('bind'))) for b in p['binds']}
    for b in common['binds']:
        if (b['kind'], b['name'], b.get('index', b.get('bind'))) not in have:
            p['binds'].append(b)
    return p


def name_table(pass_):
    return {i: n for n, i in pass_['m_NameIndices']}


def dxbc_of(code):
    i = code.find(b'DXBC')
    if i < 0:
        raise ValueError('no DXBC in program')
    return code[:i], code[i:]
