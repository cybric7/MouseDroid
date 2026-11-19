"""DXBC container handling and RDEF synthesis.

Unity ships D3D11 programs with the RDEF (reflection) chunk stripped, but
HLSLcc needs it to name constant buffers, their members and resources. Every
fact RDEF would carry is still in Unity's parameter blocks, so it is rebuilt
from those.

Constant buffers are rebuilt with explicit padding members so that the GLSL
uniform block HLSLcc declares lands every member at the same offset D3D had.
Unity's parameter block lists only the members a variant uses; without the
padding, std140 would pack them from zero and the layout would differ from
one variant to the next -- which, for UnityPerMaterial, is exactly what makes
the SRP batcher give up on a shader.
"""
import struct

# D3D_SHADER_INPUT_TYPE
SIT_CBUFFER, SIT_TBUFFER, SIT_TEXTURE, SIT_SAMPLER = 0, 1, 2, 3
SIT_UAV_RWTYPED, SIT_STRUCTURED, SIT_UAV_RWSTRUCTURED, SIT_BYTEADDRESS, SIT_UAV_RWBYTEADDRESS = 4, 5, 6, 7, 8
# Unity TextureDimension -> D3D_SRV_DIMENSION
SRV_DIM = {2: 4, 3: 8, 4: 9, 5: 5, 6: 10}
SRV_DIM_MS = {2: 6, 5: 7}
# D3D_SHADER_VARIABLE_CLASS
SVC_SCALAR, SVC_VECTOR, SVC_MATRIX_ROWS, SVC_MATRIX_COLUMNS, SVC_STRUCT = 0, 1, 2, 3, 5
# Unity ShaderParamType (float, int, bool, half, short, uint) -> D3D_SHADER_VARIABLE_TYPE
SVT = {0: 3, 1: 2, 2: 1, 3: 3, 4: 2, 5: 19}
SVT_NAME = {3: 'float', 2: 'int', 1: 'bool', 19: 'uint'}

PAD_PREFIX = 'hlslcc_pad'


def chunks(dxbc):
    assert dxbc[:4] == b'DXBC', 'not DXBC'
    n = struct.unpack_from('<I', dxbc, 28)[0]
    out = []
    for off in struct.unpack_from('<%dI' % n, dxbc, 32):
        size = struct.unpack_from('<I', dxbc, off + 4)[0]
        out.append((dxbc[off:off + 4], dxbc[off + 8:off + 8 + size]))
    return out


def container(chs):
    hdr = 32 + 4 * len(chs)
    offs, body = [], b''
    for tag, data in chs:
        offs.append(hdr + len(body))
        body += tag + struct.pack('<I', len(data)) + data
    # Checksum left zero: HLSLcc does not verify it, and nothing else reads these.
    return b'DXBC' + b'\0' * 16 + struct.pack('<III', 1, hdr + len(body), len(chs)) + struct.pack('<%dI' % len(offs), *offs) + body


def shader_version(dxbc):
    for tag, data in chunks(dxbc):
        if tag in (b'SHDR', b'SHEX'):
            v = struct.unpack_from('<I', data, 0)[0]
            return v >> 16, (v >> 4) & 0xF, v & 0xF   # program type, major, minor
    raise ValueError('no SHDR/SHEX')


def declarations(dxbc):
    """Facts only the bytecode's resource declarations carry:
    {('srv' | 'uav', register): dict(stride=bytes of a structured element, counter=bool, ret=return type)}."""
    out = {}; counters = set()
    for tag, data in chunks(dxbc):
        if tag not in (b'SHDR', b'SHEX'):
            continue
        w = struct.unpack_from('<%dI' % (len(data) // 4), data)
        p = 2
        while p < len(w):
            op = w[p] & 0x7FF
            ln = w[p + 1] if op == 0x35 else (w[p] >> 24) & 0x7F     # 0x35: custom data, length in the next token
            if ln == 0:
                break
            if op in (0xA2, 0x9E):      # dcl_resource_structured / dcl_unordered_access_view_structured
                out[('srv' if op == 0xA2 else 'uav', w[p + 2])] = dict(stride=w[p + ln - 1], counter=bool(w[p] & 0x00800000))
            elif op in (0x58, 0x9C):    # dcl_resource / dcl_unordered_access_view_typed
                out[('srv' if op == 0x58 else 'uav', w[p + 2])] = dict(ret=w[p + ln - 1] & 0xF)
            elif op in (0xB2, 0xB3):    # imm_atomic_alloc / imm_atomic_consume: an append/consume buffer,
                counters.add(w[p + ln - 1])   # whose declaration does not carry the counter flag
            p += ln
    for r in counters:
        out.setdefault(('uav', r), {})['counter'] = True
    return out


def structured_strides(dxbc):
    return {k: v['stride'] for k, v in declarations(dxbc).items() if 'stride' in v}


def member_size(p):
    """Bytes one cbuffer member occupies under D3D packing (arrays: up to the end of the last element)."""
    elems = max(p['arr'], 1)
    if p['matrix']:
        per, stride = 16 * (p['cols'] - 1) + 4 * p['rows'], 16 * p['cols']
    else:
        per, stride = 4 * p['cols'] * p['rows'], 16
    return (elems - 1) * stride + per if elems > 1 else per


def struct_size(st):
    elems = max(st['arr'], 1)
    stride = (st['size'] + 15) & ~15
    return (elems - 1) * stride + st['size']


def padded_members(cb):
    """Members in offset order with float/vec4 padding filling every gap, up to the buffer's size.

    Each item: ('var', param) | ('struct', struct) | ('pad', offset, cols)."""
    items = [(p['index'], member_size(p), ('var', p)) for p in cb['params']]
    items += [(s['index'], struct_size(s), ('struct', s)) for s in cb['structs']]
    items.sort(key=lambda x: x[0])
    out, cur = [], 0

    def pad(upto):
        nonlocal cur
        while cur < upto:
            if cur % 16 == 0 and upto - cur >= 16:
                out.append(('pad', cur, 4)); cur += 16
            else:
                out.append(('pad', cur, 1)); cur += 4

    for off, size, item in items:
        if off < cur:
            continue   # overlapping duplicate; keep the first
        pad(off)
        out.append(item)
        cur = off + size
    pad((cb['size'] + 3) & ~3)
    return out


class _Pool:
    """RDEF is one blob with offsets relative to its start; strings and types are pooled after the tables."""
    def __init__(self, base):
        self.base = base; self.data = bytearray(); self.strings = {}

    def string(self, s):
        if s not in self.strings:
            self.strings[s] = self.base + len(self.data)
            self.data += s.encode() + b'\0'
            self._align()
        return self.strings[s]

    def raw(self, b):
        off = self.base + len(self.data); self.data += b; self._align()
        return off

    def reserve(self, n):
        off = self.base + len(self.data); self.data += b'\0' * n
        return off

    def put(self, off, b):
        self.data[off - self.base:off - self.base + len(b)] = b

    def _align(self):
        while len(self.data) % 4: self.data += b'\0'


def build_rdef(params, prog_type, major, minor):
    """params: a merged parameter dict (see ublob.parse_params / ushader.merged_params)."""
    is5 = major >= 5
    cbs = [cb for cb in params['cbuffers'] if cb['name']]
    binds = params['binds']

    resources = []   # (name, type, return_type, dim, samples, bindpoint, count, flags)
    for b in binds:
        k = b['kind']
        if k == 1:
            resources.append((b['name'], SIT_CBUFFER, 0, 0, 0, b['index'], 1, 0))
        elif k == 0:
            dim, ms = b['extra'] >> 1, b['extra'] & 1
            resources.append((b['name'], SIT_TEXTURE, b.get('ret', 5), (SRV_DIM_MS if ms else SRV_DIM).get(dim, 4),
                              0 if ms else 0xFFFFFFFF, b['index'], 1, 0x0C))
        elif k == 2:
            resources.append((b['name'], SIT_STRUCTURED, 6, 1, 0, b['index'], 1, 0))
        elif k == 3:
            # 11 = RW structured with counter (append/consume buffers too): HLSLcc declares the counter for it
            resources.append((b['name'], 11 if b.get('counter') else SIT_UAV_RWSTRUCTURED, 6, 1, 0, b['index'], 1, 0))
        elif k == 5:    # RWTexture (compute shaders)
            resources.append((b['name'], SIT_UAV_RWTYPED, b.get('ret', 5), SRV_DIM.get(b['dim'], 4), 0xFFFFFFFF, b['index'], 1, 0x0C))
    # Samplers are not named in Unity's D3D parameters. A texture's own sampler slot is named
    # after the texture, Unity's sampler<Tex> convention; inline samplers by their slot.
    def has_sampler(slot): return any(r[1] == SIT_SAMPLER and r[5] == slot for r in resources)
    for b in binds:
        if b['kind'] == 0 and b['sampler'] >= 0 and not has_sampler(b['sampler']):
            resources.append(('sampler' + b['name'], SIT_SAMPLER, 0, 0, 0, b['sampler'], 1, 0))
    for b in binds:
        if b['kind'] == 4 and not has_sampler(b['bind']):
            resources.append(('hlslcc_inline_sampler%d' % b['bind'], SIT_SAMPLER, 0, 0, 0, b['bind'], 1, 0))

    # A structured buffer's element size is not in its declaration as far as HLSLcc is concerned:
    # it looks for a buffer record named like the resource and takes that record's size.
    strides = [(b['name'], b['stride']) for b in binds if b['kind'] in (2, 3) and b.get('stride')]

    hdr_size = 60 if is5 else 28
    res_off = hdr_size
    cb_off = res_off + 32 * len(resources)
    pool = _Pool(cb_off + 24 * (len(cbs) + len(strides)))
    var_size = 40 if is5 else 24

    def type_desc(cls, typ, rows, cols, elems, members=None):
        """members: [(name, type_offset, offset)] for structs."""
        moff = 0
        if members:
            tbl = b''.join(struct.pack('<III', pool.string(n), t, o) for n, t, o in members)
            moff = pool.raw(tbl)
        b = struct.pack('<6HI', cls, typ, rows, cols, elems, len(members or []), moff)
        if is5:
            b += struct.pack('<4II', 0, 0, 0, 0, 0)
        off = pool.raw(b)
        if is5 and cls != SVC_STRUCT:
            pool.put(off + 32, struct.pack('<I', pool.string(SVT_NAME.get(typ, 'float'))))
        return off

    def var_type(p):
        typ = SVT.get(p['type'], 3)
        if p['matrix']:
            return type_desc(SVC_MATRIX_COLUMNS, typ, p['rows'], p['cols'], p['arr'])
        cls = SVC_VECTOR if p['cols'] > 1 else SVC_SCALAR
        return type_desc(cls, typ, p['rows'], p['cols'], p['arr'])

    def struct_type(st):
        mem = []
        for p in sorted(st['params'], key=lambda p: p['index']):
            nm = p['name'].split('.')[-1]
            mem.append((nm, var_type(p), p['index']))
        return type_desc(SVC_STRUCT, 0, 1, sum(member_size(p) for p in st['params']) // 4 or 1, st['arr'], mem)

    cb_records = []
    for ci, cb in enumerate(cbs):
        items = padded_members(cb)
        tbl_off = pool.reserve(len(items) * var_size)
        for i, it in enumerate(items):
            if it[0] == 'var':
                p = it[1]; name, off, size, t = p['name'], p['index'], member_size(p), var_type(p)
            elif it[0] == 'struct':
                st = it[1]; name, off, size, t = st['name'], st['index'], struct_size(st), struct_type(st)
            else:
                _, off, cols = it
                name, size = '%s_%d_%d' % (PAD_PREFIX, ci, off), 4 * cols
                t = type_desc(SVC_VECTOR if cols > 1 else SVC_SCALAR, 3, 1, cols, 0)
            rec = struct.pack('<6I', pool.string(name), off, size, 2, t, 0)
            if is5:
                rec += struct.pack('<4I', 0xFFFFFFFF, 0, 0xFFFFFFFF, 0)
            pool.put(tbl_off + i * var_size, rec)
        cb_records.append((pool.string(cb['name']), len(items), tbl_off, cb['size']))
    for name, stride in strides:
        cb_records.append((pool.string(name), 0, 0, stride))

    target = ({0: 0xFFFF, 1: 0xFFFE, 2: 0x4753, 3: 0x4853, 4: 0x4453, 5: 0x4353}[prog_type] << 16) | (major << 8) | minor
    out = bytearray(struct.pack('<7I', len(cb_records), cb_off, len(resources), res_off, target, 0, pool.string('unityvk')))
    if is5:
        out += b'RD11' + struct.pack('<7I', 60, 24, 32, 40, 36, 12, 0)
    for (name, t, rt, dim, samples, bp, cnt, flags) in resources:
        out += struct.pack('<8I', pool.string(name), t, rt, dim, samples, bp, cnt, flags)
    for name_off, nvars, var_off, size in cb_records:
        out += struct.pack('<6I', name_off, nvars, var_off, size, 0, 0)
    assert len(out) == pool.base, (len(out), pool.base)
    return bytes(out + pool.data)


def with_rdef(dxbc, params):
    ptype, major, minor = shader_version(dxbc)
    # Unity's parameters do not carry a structured buffer's element size (or an append buffer's
    # counter); only the bytecode does. Without it HLSLcc invents an element type of the wrong
    # size and every read past element 0 lands outside the buffer.
    decl = declarations(dxbc)
    binds = []
    for b in params['binds']:
        if b['kind'] in (2, 3):
            d = decl.get(('srv' if b['kind'] == 2 else 'uav', b['index']), {})
            b = dict(b, stride=b.get('stride') or d.get('stride'), counter=b.get('counter') or d.get('counter'))
        binds.append(b)
    params = dict(params, binds=binds)
    rdef = build_rdef(params, ptype, major, minor)
    chs = [(t, d) for t, d in chunks(dxbc) if t != b'RDEF']
    return container([(b'RDEF', rdef)] + chs)
