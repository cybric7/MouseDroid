"""The codebook table for Wwise Vorbis, from aoTuV's own sources.

Wwise Vorbis files keep no codebooks: each setup header names codebooks by number in a fixed
list (the "aoTuV 6.03" list). This tool builds that list from the codebooks of the aoTuV encoder
itself (https://github.com/AO-Yumi/vorbis_aotuv, BSD; lib/books/*.h) so the engine needs nothing
extracted from Wwise:

  make_codebooks.py compare <aotuv dir> <vgmstream codebook header>
      packs every aoTuV codebook the way libvorbis does (vorbis_staticbook_pack, ported) and
      every entry of vgmstream's aoTuV 6.03 list (unpacked as the engine unpacks it), and reports
      which entries are bit-identical to which aoTuV codebooks, and in what order.
  make_codebooks.py generate <aotuv dir> <out.h>
      writes the table the engine compiles: per list position, the codebook in standard Vorbis
      bit form, from aoTuV.

The list is aoTuV 6.03's lib/books/floor/floor_books.h, then uncoupled/res_books_uncoupled.h,
then coupled/res_books_stereo.h: every static_codebook in declaration order (the 5.1 books are
not in it). Checked 2026-11-23 with `compare`: all 598 entries bit-identical, position by
position, to the list the open tools (ww2ogg, vgmstream) use.

Standard Vorbis codebook form (Vorbis I spec, 3.2.1): sync 0x564342, dimensions (16 bits),
entries (24), ordered flag, lengths, lookup type (4), and for lookup 1 the minimum, delta,
value bits, sequence flag and the values.
"""
import math, re, sys

# ---------------------------------------------------------------- bits (LSB first, as Vorbis)

class BitW:
    def __init__(self): self.bits = []
    def put(self, n, v):
        for i in range(n): self.bits.append((v >> i) & 1)
    def tobytes(self):
        out = bytearray((len(self.bits) + 7) // 8)
        for i, b in enumerate(self.bits):
            if b: out[i >> 3] |= 1 << (i & 7)
        return bytes(out), len(self.bits)


class BitR:
    def __init__(self, data): self.d = data; self.p = 0
    def get(self, n):
        v = 0
        for i in range(n):
            byte = self.d[self.p >> 3] if (self.p >> 3) < len(self.d) else 0
            v |= ((byte >> (self.p & 7)) & 1) << i
            self.p += 1
        return v


def ilog(v):
    n = 0
    while v: n += 1; v >>= 1
    return n


def quantvals(entries, dim):
    vals = int(math.floor(entries ** (1.0 / dim))) or 1
    while True:
        acc = acc1 = 1
        for _ in range(dim):
            acc *= vals; acc1 *= vals + 1
        if acc <= entries < acc1: return vals
        vals = vals + 1 if acc <= entries else vals - 1

# ---------------------------------------------------------------- aoTuV codebooks

def c_arrays(text):
    """name -> list of numbers, for every 'static const <type> name[] = { ... };'"""
    out = {}
    for m in re.finditer(r'static\s+const\s+\w+\s+(\w+)\s*\[\]\s*=\s*\{([^}]*)\}', text):
        out[m.group(1)] = [int(x) for x in re.findall(r'-?\d+', m.group(2))]
    return out


def aotuv_books(root):
    files = ['lib/books/floor/floor_books.h', 'lib/books/uncoupled/res_books_uncoupled.h',
             'lib/books/coupled/res_books_stereo.h', 'lib/books/coupled/res_books_51.h']
    books = {}          # name -> dict, in declaration order
    for f in files:
        text = open(f'{root}/{f}', encoding='latin-1').read()
        text = re.sub(r'/\*.*?\*/', '', text, flags=re.S)
        arrays = c_arrays(text)
        for m in re.finditer(r'static\s+const\s+static_codebook\s+(\w+)\s*=\s*\{([^}]*)\}', text):
            fields = [x.strip() for x in m.group(2).split(',') if x.strip()]
            ref = lambda s: None if s in ('NULL', '0') else re.sub(r'\(.*?\)', '', s).strip()
            ll = ref(fields[2]); ql = ref(fields[8])
            books.setdefault(m.group(1), dict(
                file=f, dim=int(fields[0]), entries=int(fields[1]), lengths=arrays[ll],
                maptype=int(fields[3]), q_min=int(fields[4]), q_delta=int(fields[5]),
                q_quant=int(fields[6]), q_seq=int(fields[7]), quant=arrays[ql] if ql else None))
    return books


def pack_static(b):
    """libvorbis's vorbis_staticbook_pack, ported."""
    w = BitW()
    L, n = b['lengths'], b['entries']
    w.put(24, 0x564342); w.put(16, b['dim']); w.put(24, n)
    i = 1
    while i < n and not (L[i - 1] == 0 or L[i] < L[i - 1]): i += 1
    if i == n:                                   # ordered
        w.put(1, 1); w.put(5, L[0] - 1)
        count = 0
        for i in range(1, n):
            if L[i] > L[i - 1]:
                for _ in range(L[i - 1], L[i]):
                    w.put(ilog(n - count), i - count); count = i
        w.put(ilog(n - count), n - count)
    else:
        w.put(1, 0)
        if 0 not in L[:n]:
            w.put(1, 0)
            for x in L[:n]: w.put(5, x - 1)
        else:
            w.put(1, 1)
            for x in L[:n]:
                if x == 0: w.put(1, 0)
                else: w.put(1, 1); w.put(5, x - 1)
    w.put(4, b['maptype'])
    if b['maptype'] in (1, 2):
        w.put(32, b['q_min'] & 0xffffffff); w.put(32, b['q_delta'] & 0xffffffff)
        w.put(4, b['q_quant'] - 1); w.put(1, b['q_seq'])
        q = quantvals(n, b['dim']) if b['maptype'] == 1 else n * b['dim']
        for v in b['quant'][:q]: w.put(b['q_quant'], abs(v))
    return w.tobytes()

# ---------------------------------------------------------------- vgmstream's list (Wwise's packed form)

def vgm_list(path):
    text = open(path, encoding='utf-8').read()
    arrays = {m.group(1): bytes(int(x, 16) for x in re.findall(r'0x([0-9a-fA-F]{2})', m.group(2)))
              for m in re.finditer(r'static const uint8_t (\w+)\[\]\s*=\s*\{([^}]*)\}', text)}
    lst = re.search(r'vcb_list_aotuv603\[\]\s*=\s*\{(.*?)\};', text, re.S).group(1)
    return [(int(m.group(1), 16), arrays[m.group(3)]) for m in re.finditer(r'\{0x([0-9a-f]+),0x([0-9a-f]+),(\w+)\}', lst)]


def unpack_wwise(data):
    """The engine's rebuild_codebook: Wwise's packed codebook -> standard form."""
    r, w = BitR(data), BitW()
    w.put(24, 0x564342)
    dims = r.get(4); w.put(16, dims)
    entries = r.get(14); w.put(24, entries)
    ordered = r.get(1); w.put(1, ordered)
    if ordered:
        w.put(5, r.get(5))
        cur = 0
        while cur < entries:
            nb = ilog(entries - cur); num = r.get(nb); w.put(nb, num); cur += num
    else:
        lb = r.get(3); sparse = r.get(1); w.put(1, sparse)
        for _ in range(entries):
            present = 1
            if sparse: present = r.get(1); w.put(1, present)
            if present: w.put(5, r.get(lb))
    lookup = r.get(1); w.put(4, lookup)
    if lookup == 1:
        w.put(32, r.get(32)); w.put(32, r.get(32))
        vlen = r.get(4); w.put(4, vlen); w.put(1, r.get(1))
        for _ in range(quantvals(entries, dims)): w.put(vlen + 1, r.get(vlen + 1))
    return w.tobytes()

# ---------------------------------------------------------------- commands

LIST_FILES = ('lib/books/floor/floor_books.h', 'lib/books/uncoupled/res_books_uncoupled.h',
              'lib/books/coupled/res_books_stereo.h')


def wwise_list(books):
    """The list's aoTuV codebook names, in list order."""
    return [n for f in LIST_FILES for n, b in books.items() if b['file'] == f]


def compare(root, vgm):
    books = aotuv_books(root)
    names = wwise_list(books)
    lst = vgm_list(vgm)
    print(f'aoTuV: {len(books)} codebooks, {len(names)} in the list rule; the open tools\' list: {len(lst)} entries')
    same = sum(1 for i, (idx, data) in enumerate(lst)
               if idx == i and i < len(names) and unpack_wwise(data) == pack_static(books[names[i]]))
    print(f'{same} of {len(lst)} positions bit-identical' + (' (all)' if same == len(lst) == len(names) else ''))
    return same == len(lst) == len(names)


def generate(root, out):
    books = aotuv_books(root)
    names = wwise_list(books)
    with open(out, 'w', encoding='utf-8', newline='\n') as f:
        f.write('// generated by tools/sound/engine/make_codebooks.py from aoTuV 6.03\'s codebooks\n'
                '// (lib/books/*.h, BSD licence; see the licences folder): the Wwise Vorbis codebook\n'
                '// list, each entry in standard Vorbis codebook form (bit length, bytes).\n'
                '#pragma once\n#include <stdint.h>\n')
        f.write('struct mse_book { uint32_t bits; const uint8_t* data; };\n')
        packed = [pack_static(books[n]) for n in names]
        for i, (n, (data, nbits)) in enumerate(zip(names, packed)):
            f.write(f'static const uint8_t mse_book_{i}[] = {{{",".join(str(x) for x in data)}}};   // {n}\n')
        f.write(f'static const int mse_book_count = {len(names)};\n')
        f.write('static const mse_book mse_books[] = {\n')
        for i, (data, nbits) in enumerate(packed):
            f.write(f'    {{{nbits}, mse_book_{i}}},\n')
        f.write('};\n')
    print(f'{out}: {len(names)} codebooks')


if __name__ == '__main__':
    if sys.argv[1] == 'compare':
        sys.exit(0 if compare(sys.argv[2], sys.argv[3]) else 1)
    elif sys.argv[1] == 'generate':
        generate(sys.argv[2], sys.argv[3])
