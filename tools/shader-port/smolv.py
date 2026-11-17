"""Pure-Python SMOL-V encode/decode, a port of aras-p/smol-v (MIT). Output is byte-identical to the C++."""
import struct
from smolv_ops import OPS
SPIRV_MAGIC, SMOL_MAGIC = 0x07230203, 0x534D4F4C
OP_DECORATE, OP_MEMBERDECORATE, OP_VSHUF, OP_VSHUF_COMPACT, OP_LOAD, OP_ACCESSCHAIN = 71, 72, 79, 13, 61, 65
_SWAPS = [(71, 0), (61, 1), (62, 2), (65, 3), (79, 4), (72, 7), (248, 8), (59, 9), (133, 10), (129, 11), (32, 14), (127, 15)]
_REMAP = {}
for a, b in _SWAPS: _REMAP[a] = b; _REMAP[b] = a
_DEBUG = {2, 3, 4, 5, 6, 7, 8, 317, 330}
def remap(op): return _REMAP.get(op, op)
def known(ver): return 331 if ver == 0 else 367
def _d(op, n, i): return OPS[op][i] if 0 <= op < n else 0
def _extra(dec):
    if dec == 0 or 2 <= dec <= 5: return 0
    if 29 <= dec <= 37: return 1
    return -1
def _enclen(op, l):
    l -= 1
    if op in (OP_VSHUF, OP_VSHUF_COMPACT): l -= 4
    if op == OP_DECORATE: l -= 2
    if op in (OP_LOAD, OP_ACCESSCHAIN): l -= 3
    return l
def _declen(op, l):
    l += 1
    if op in (OP_VSHUF, OP_VSHUF_COMPACT): l += 4
    if op == OP_DECORATE: l += 2
    if op in (OP_LOAD, OP_ACCESSCHAIN): l += 3
    return l
def _zig(i): i &= 0xFFFFFFFF; s = i >> 31; return ((i << 1) & 0xFFFFFFFF) ^ (0xFFFFFFFF if s else 0)
def _unzig(u): return ((u >> 1) ^ 0xFFFFFFFF) if (u & 1) else (u >> 1)

class _In:
    def __init__(s, b): s.b = b; s.p = 0
    def var(s):
        v = 0; sh = 0
        while s.p < len(s.b):
            c = s.b[s.p]; s.p += 1; v |= (c & 127) << sh; sh += 7
            if not c & 128: break
        return v & 0xFFFFFFFF
    def u32(s): v = struct.unpack_from('<I', s.b, s.p)[0]; s.p += 4; return v
    def byte(s): v = s.b[s.p]; s.p += 1; return v

def decode(data):
    i = _In(data)
    assert i.u32() == SMOL_MAGIC, 'not SMOL-V'
    v = i.u32(); ver = v >> 24
    out = [SPIRV_MAGIC, v & 0xFFFFFF, i.u32(), i.u32(), i.u32()]
    size = i.u32(); n = known(ver); prev_res = prev_dec = 0
    while i.p < len(data):
        val = i.var()
        ln = ((val >> 20) << 4) | ((val >> 4) & 0xF)
        op = remap(((val >> 4) & 0xFFF0) | (val & 0xF))
        ln = _declen(op, ln)
        sw = op == OP_VSHUF_COMPACT
        if sw: op = OP_VSHUF
        out.append((ln << 16) | op); io = 1
        if _d(op, n, 1): out.append(i.var()); io += 1
        if _d(op, n, 0):
            prev_res = (prev_res + _unzig(i.var())) & 0xFFFFFFFF; out.append(prev_res); io += 1
        if op in (OP_DECORATE, OP_MEMBERDECORATE):
            prev_dec = (prev_dec + _unzig(i.var())) & 0xFFFFFFFF; out.append(prev_dec); io += 1
        if op == OP_MEMBERDECORATE:
            cnt = i.byte(); pidx = poff = 0
            for m in range(cnt):
                pidx = (pidx + i.var()) & 0xFFFFFFFF; dec = i.var(); ex = _extra(dec)
                mlen = i.var() + 4 if ex == -1 else 4 + ex
                if m: out += [(mlen << 16) | op, prev_dec]
                out += [pidx, dec]
                if dec == 35: poff = (poff + i.var()) & 0xFFFFFFFF; out.append(poff)
                else: out += [i.var() for _ in range(4, mlen)]
            continue
        for _ in range(_d(op, n, 2)):
            if io >= ln: break
            out.append((prev_res - _unzig(i.var())) & 0xFFFFFFFF); io += 1
        if sw and ln <= 9:
            s = i.byte()
            for k, sh in ((5, 6), (6, 4), (7, 2), (8, 0)):
                if ln > k: out.append((s >> sh) & 3)
        elif _d(op, n, 3):
            out += [i.var() for _ in range(io, ln)]
        else:
            out += [i.u32() for _ in range(io, ln)]
    b = struct.pack('<%dI' % len(out), *out)
    assert len(b) == size, f'decoded {len(b)} != header {size}'
    return b

def _wvar(o, v):
    v &= 0xFFFFFFFF
    while v > 127: o.append((v & 127) | 128); v >>= 7
    o.append(v)

def encode(spirv, strip_debug=False):
    w = struct.unpack('<%dI' % (len(spirv) // 4), spirv)
    assert w[0] == SPIRV_MAGIC
    o = bytearray(struct.pack('<6I', SMOL_MAGIC, (w[1] & 0xFFFFFF) + (1 << 24), w[2], w[3], w[4], len(spirv)))
    n = known(1); prev_res = prev_dec = 0; p = 5; words = len(w); stripped = words
    while p < words:
        ln = w[p] >> 16; op = w[p] & 0xFFFF
        if strip_debug and op in _DEBUG: stripped -= ln; p += ln; continue
        swz = 0
        if op == OP_VSHUF and ln <= 9:
            s = [w[p + k] if ln > k else 0 for k in (5, 6, 7, 8)]
            if all(x < 4 for x in s): op = OP_VSHUF_COMPACT; swz = (s[0] << 6) | (s[1] << 4) | (s[2] << 2) | s[3]
        el = _enclen(op, ln); assert 0 <= el <= 0xFFFF
        ro = remap(op)
        _wvar(o, ((el >> 4) << 20) | ((ro >> 4) << 8) | ((el & 0xF) << 4) | (ro & 0xF))
        io = 1
        if _d(op, n, 1): _wvar(o, w[p + io]); io += 1
        if _d(op, n, 0): v = w[p + io]; _wvar(o, _zig(v - prev_res)); prev_res = v; io += 1
        if op in (OP_DECORATE, OP_MEMBERDECORATE): v = w[p + io]; _wvar(o, _zig(v - prev_dec)); prev_dec = v; io += 1
        if op == OP_MEMBERDECORATE:
            dtype = w[p + io - 1]; q = p; pidx = poff = 0; cl = len(o); o.append(0); cnt = 0
            while q < words and cnt < 255:
                ml = w[q] >> 16
                if (w[q] & 0xFFFF) != OP_MEMBERDECORATE or w[q + 1] != dtype: break
                _wvar(o, w[q + 2] - pidx); pidx = w[q + 2]
                dec = w[q + 3]; _wvar(o, dec)
                if _extra(dec) == -1: _wvar(o, ml - 4)
                if dec == 35: _wvar(o, w[q + 4] - poff); poff = w[q + 4]
                else:
                    for k in range(4, ml): _wvar(o, w[q + k])
                q += ml; cnt += 1
            o[cl] = cnt; p = q; continue
        for _ in range(_d(op, n, 2)):
            if io >= ln: break
            _wvar(o, _zig(prev_res - w[p + io])); io += 1
        if op == OP_VSHUF_COMPACT: o.append(swz)
        elif _d(op, n, 3):
            for k in range(io, ln): _wvar(o, w[p + k])
        else:
            for k in range(io, ln): o += struct.pack('<I', w[p + k])
        p += ln
    if stripped != words: struct.pack_into('<I', o, 20, stripped * 4)
    return bytes(o)
