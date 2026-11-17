"""Unity 6 shader blob (de)serialisation: subprogram entries and parameter entries."""
import struct, io

class R:
    def __init__(s, b): s.b = b; s.p = 0
    def i32(s): v = struct.unpack_from('<i', s.b, s.p)[0]; s.p += 4; return v
    def u32(s): v = struct.unpack_from('<I', s.b, s.p)[0]; s.p += 4; return v
    def raw(s, n): v = s.b[s.p:s.p+n]; s.p += n; return v
    def align(s): s.p = (s.p + 3) & ~3
    def str(s): n = s.i32(); v = s.raw(n).decode('utf-8'); s.align(); return v

class W:
    def __init__(s): s.o = io.BytesIO()
    def i32(s, v): s.o.write(struct.pack('<i', v))
    def u32(s, v): s.o.write(struct.pack('<I', v))
    def raw(s, b): s.o.write(b)
    def align(s):
        n = (-s.o.tell()) % 4
        s.o.write(b'\0' * n)
    def str(s, v): b = v.encode(); s.i32(len(b)); s.raw(b); s.align()
    def bytes(s): return s.o.getvalue()

def split_entries(raw):
    r = R(raw); n = r.i32()
    return [raw[o:o+l] for o, l, seg in (struct.unpack_from('<iii', raw, 4 + 12*i) for i in range(n))]

def join_entries(entries):
    hdr = 4 + 12 * len(entries)
    w = W(); w.i32(len(entries)); off = hdr
    for e in entries: w.i32(off); w.i32(len(e)); w.i32(0); off += len(e)
    for e in entries: w.raw(e)
    return w.bytes()

def parse_subprogram(b):
    r = R(b); d = {}
    d['version'] = r.i32(); d['type'] = r.i32()
    d['stats'] = [r.i32() for _ in range(4)]
    d['keywords'] = [r.str() for _ in range(r.i32())]
    n = r.i32(); d['code'] = r.raw(n); r.align()
    d['sourceMap'] = r.i32()
    d['channels'] = [(r.i32(), r.i32()) for _ in range(r.i32())]
    d['tail'] = b[r.p:]
    return d

def write_subprogram(d):
    w = W(); w.i32(d['version']); w.i32(d['type'])
    for v in d['stats']: w.i32(v)
    w.i32(len(d['keywords']))
    for k in d['keywords']: w.str(k)
    w.i32(len(d['code'])); w.raw(d['code']); w.align()
    w.i32(d['sourceMap']); w.i32(len(d['channels']))
    for a, c in d['channels']: w.i32(a); w.i32(c)
    w.raw(d['tail'])
    return w.bytes()

def _cbparam(r):
    return dict(name=r.str(), type=r.i32(), rows=r.i32(), cols=r.i32(), matrix=r.i32(), arr=r.i32(), index=r.i32())

def _wcbparam(w, p):
    w.str(p['name']); [w.i32(p[k]) for k in ('type','rows','cols','matrix','arr','index')]

def parse_params(b):
    r = R(b); d = {'version': r.i32(), 'cbuffers': [], 'binds': []}
    for _ in range(r.i32()):
        cb = dict(name=r.str(), size=r.i32())
        cb['params'] = [_cbparam(r) for _ in range(r.i32())]
        cb['structs'] = []
        for _ in range(r.i32()):
            st = dict(name=r.str(), index=r.i32(), arr=r.i32(), size=r.i32())
            st['params'] = [_cbparam(r) for _ in range(r.i32())]
            cb['structs'].append(st)
        d['cbuffers'].append(cb)
    for _ in range(r.i32()):
        name = r.str(); t = r.i32()
        if t == 0: v = dict(index=r.i32(), sampler=r.i32(), extra=r.u32())
        elif t in (1, 2): v = dict(index=r.i32(), arr=r.i32())
        elif t == 3: v = dict(index=r.i32(), orig=r.i32())
        elif t == 4: v = dict(bind=r.i32(), sampler=r.u32())
        else: raise ValueError(f'param type {t}')
        d['binds'].append(dict(name=name, kind=t, **v))
    d['tail'] = b[r.p:]
    return d

def write_params(d):
    w = W(); w.i32(d['version']); w.i32(len(d['cbuffers']))
    for cb in d['cbuffers']:
        w.str(cb['name']); w.i32(cb['size']); w.i32(len(cb['params']))
        for p in cb['params']: _wcbparam(w, p)
        w.i32(len(cb['structs']))
        for st in cb['structs']:
            w.str(st['name']); w.i32(st['index']); w.i32(st['arr']); w.i32(st['size']); w.i32(len(st['params']))
            for p in st['params']: _wcbparam(w, p)
    w.i32(len(d['binds']))
    for p in d['binds']:
        w.str(p['name']); w.i32(p['kind']); k = p['kind']
        if k == 0: w.i32(p['index']); w.i32(p['sampler']); w.u32(p['extra'])
        elif k in (1, 2): w.i32(p['index']); w.i32(p['arr'])
        elif k == 3: w.i32(p['index']); w.i32(p['orig'])
        elif k == 4: w.i32(p['bind']); w.u32(p['sampler'])
    w.raw(d['tail'])
    return w.bytes()
