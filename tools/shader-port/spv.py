"""Minimal SPIR-V reader: enough reflection to compare Unity's Vulkan output with ours."""
import struct
EXEC = {0: 'Vertex', 1: 'TessControl', 2: 'TessEval', 3: 'Geometry', 4: 'Fragment', 5: 'GLCompute'}
SC = {0: 'UniformConstant', 1: 'Input', 2: 'Uniform', 3: 'Output', 4: 'Workgroup', 6: 'Private', 7: 'Function', 9: 'PushConstant', 12: 'StorageBuffer'}
DEC = {0: 'RelaxedPrecision', 1: 'SpecId', 2: 'Block', 3: 'BufferBlock', 11: 'BuiltIn', 30: 'Location', 33: 'Binding', 34: 'DescriptorSet', 35: 'Offset', 6: 'ArrayStride', 7: 'MatrixStride', 5: 'ColMajor', 4: 'RowMajor', 31: 'Component', 14: 'Flat', 24: 'NonWritable', 25: 'NonReadable'}

def instrs(b):
    w = struct.unpack('<%dI' % (len(b) // 4), b)
    p = 5
    while p < len(w):
        ln = w[p] >> 16; yield w[p] & 0xFFFF, w[p + 1:p + ln], p; p += ln

def complete(b):
    """A module ends with the end of a function (OpFunctionEnd); a file that was cut short does not."""
    return len(b) > 20 and len(b) % 4 == 0 and b[-4:] == struct.pack('<I', 1 << 16 | 56)

def _str(ws):
    b = struct.pack('<%dI' % len(ws), *ws); return b[:b.index(0)].decode()

def reflect(b):
    w = struct.unpack('<5I', b[:20])
    r = dict(version=hex(w[1]), generator=hex(w[2]), bound=w[3], entry=[], names={}, dec={}, vars=[], caps=[], ext=[], execmodes=[], types={}, members={}, member_offsets={})
    for op, a, _ in instrs(b):
        if op == 17: r['caps'].append(a[0])
        elif op == 10: r['ext'].append(_str(a))
        elif op == 15: r['entry'].append((EXEC.get(a[0], a[0]), _str(a[2:]), a[1]))
        elif op == 16: r['execmodes'].append(list(a))
        elif op == 5: r['names'][a[0]] = _str(a[1:])
        elif op == 6: r['members'].setdefault(a[0], {})[a[1]] = _str(a[2:])
        elif op == 72 and a[2] == 35: r['member_offsets'][(a[0], a[1])] = a[3]
        elif op == 71: r['dec'].setdefault(a[0], []).append((DEC.get(a[1], a[1]),) + tuple(a[2:]))
        elif op == 59: r['vars'].append((a[1], SC.get(a[2], a[2]), a[0]))
        elif op == 32: r['types'][a[0]] = ('ptr', SC.get(a[1], a[1]), a[2])
        elif op in (19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30): r['types'][a[0]] = (op,) + tuple(a[1:])
    return r

def summary(b):
    r = reflect(b); L = []
    L.append(f"SPIR-V {r['version']} gen={r['generator']} bound={r['bound']} caps={r['caps']} ext={r['ext']}")
    L.append(f"entry={r['entry']} modes={r['execmodes']}")
    for vid, sc, tp in r['vars']:
        if sc == 'Function': continue
        t = r['types'].get(tp); base = t[2] if t else None
        nm = r['names'].get(vid, '') or r['names'].get(base, '')
        L.append(f"  var %{vid} {sc:15s} {nm!r:32s} dec={r['dec'].get(vid, [])} type%{base}={r['names'].get(base,'')} {r['dec'].get(base, [])}")
    return '\n'.join(L)
