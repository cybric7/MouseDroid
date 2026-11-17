"""UnityFS (data.unity3d / .bundle) reading and block-reusing rewriting.

A UnityFS archive is a list of independently compressed blocks over one
uncompressed stream, plus a directory of (offset, size, name) entries in
that stream. Blocks do not care where in the stream they sit, so a rewrite
that keeps most files byte-identical can copy their compressed blocks
verbatim and only re-encode the bytes that changed -- which for MOUSE's 4 GB
player image is the difference between recompressing 11 GB and a few hundred MB.
"""
import io, struct
import lz4.block

BLOCK = 128 * 1024
F_COMB = 0x40           # blocks info and directory combined
F_AT_END = 0x80         # blocks info at end of file
F_PAD = 0x200           # pad to 16 before the blocks info / data


def _cstr(f):
    b = bytearray()
    while (c := f.read(1)) != b'\0': b += c
    return b.decode()


class Archive:
    def __init__(self, path):
        self.path = path
        self.f = f = open(path, 'rb')
        self.sig = _cstr(f)
        self.ver = struct.unpack('>I', f.read(4))[0]
        self.player_ver = _cstr(f); self.engine_ver = _cstr(f)
        self.size, csz, usz, self.flags = struct.unpack('>qIII', f.read(20))
        if self.ver >= 7: f.seek((f.tell() + 15) // 16 * 16)
        if self.flags & F_AT_END:
            here = f.tell(); f.seek(self.size - csz); info = f.read(csz); f.seek(here)
        else:
            info = f.read(csz)
        if self.flags & 0x3f in (2, 3):
            info = lz4.block.decompress(info, uncompressed_size=usz)
        self.data_start = f.tell()
        if self.flags & F_PAD: self.data_start = (self.data_start + 15) // 16 * 16
        o = 16
        n = struct.unpack_from('>i', info, o)[0]; o += 4
        self.blocks = []        # (usize, csize, flags, file offset, stream offset)
        fo, so = self.data_start, 0
        for _ in range(n):
            u, c, fl = struct.unpack_from('>IIH', info, o); o += 10
            self.blocks.append((u, c, fl, fo, so)); fo += c; so += u
        nd = struct.unpack_from('>i', info, o)[0]; o += 4
        self.entries = []       # (offset, size, flags, name)
        for _ in range(nd):
            off, sz, fl = struct.unpack_from('>qqI', info, o); o += 20
            e = info.index(b'\0', o); name = info[o:e].decode(); o = e + 1
            self.entries.append((off, sz, fl, name))
        self.stream_size = so

    def raw_block(self, i):
        u, c, fl, fo, so = self.blocks[i]
        self.f.seek(fo); return self.f.read(c)

    def block(self, i):
        u, c, fl, fo, so = self.blocks[i]
        d = self.raw_block(i)
        k = fl & 0x3f
        if k == 0: return d
        if k in (2, 3): return lz4.block.decompress(d, uncompressed_size=u)
        raise NotImplementedError(f'block compression {k}')

    def block_at(self, pos):
        """Index of the block containing stream offset pos (binary search)."""
        lo, hi = 0, len(self.blocks) - 1
        while lo < hi:
            mid = (lo + hi + 1) // 2
            if self.blocks[mid][4] <= pos: lo = mid
            else: hi = mid - 1
        return lo

    def read(self, start, end):
        out = bytearray(); pos = start
        while pos < end:
            i = self.block_at(pos); u, c, fl, fo, so = self.blocks[i]
            d = self.block(i)
            out += d[pos - so:min(end, so + u) - so]; pos = so + u
        return bytes(out)

    def file(self, name):
        for off, sz, fl, n in self.entries:
            if n == name: return self.read(off, off + sz)
        raise KeyError(name)


class Writer:
    """Builds a new archive from pieces: ('orig', start, end) of the old stream, or ('new', bytes)."""

    def __init__(self, src, hc=True):
        self.src = src; self.hc = hc
        self.blocks = []        # (usize, csize, flags, payload or (block index,))
        self.pending = bytearray()
        self.pos = 0

    def _flush(self, final=False):
        while len(self.pending) >= BLOCK or (final and self.pending):
            chunk = bytes(self.pending[:BLOCK]); del self.pending[:BLOCK]
            comp = lz4.block.compress(chunk, store_size=False, mode='high_compression' if self.hc else 'default')
            self.blocks.append((len(chunk), len(comp), 3 if self.hc else 2, comp))

    def new(self, data):
        self.pending += data; self.pos += len(data); self._flush()

    def orig(self, start, end):
        s = self.src; pos = start
        while pos < end:
            i = s.block_at(pos); u, c, fl, fo, so = s.blocks[i]
            if pos == so and so + u <= end:
                self._flush(final=True)                     # keep block order
                self.blocks.append((u, c, fl, (i,)))
                self.pos += u; pos = so + u
            else:
                stop = min(end, so + u)
                self.new(s.block(i)[pos - so:stop - so]); pos = stop

    def write(self, out_path, entries, info_at_end=False):
        """entries: [(offset, size, flags, name)] in the new stream.

        info_at_end puts the block table and directory after the data
        (UnityFS flag 0x80). The header then has a fixed size, so data that
        did not change stays at the same file offset from one build to the
        next -- what makes a delta push of a 4 GB archive possible."""
        self._flush(final=True)
        info = io.BytesIO()
        info.write(b'\0' * 16); info.write(struct.pack('>i', len(self.blocks)))
        for u, c, fl, _ in self.blocks: info.write(struct.pack('>IIH', u, c, fl))
        info.write(struct.pack('>i', len(entries)))
        for off, sz, fl, name in entries:
            info.write(struct.pack('>qqI', off, sz, fl)); info.write(name.encode() + b'\0')
        raw = info.getvalue()
        cinfo = lz4.block.compress(raw, store_size=False, mode='high_compression')
        src = self.src
        flags = (src.flags & ~0x3f & ~F_AT_END) | 3 | F_COMB | (F_AT_END if info_at_end else 0)
        hdr = io.BytesIO()
        hdr.write(src.sig.encode() + b'\0'); hdr.write(struct.pack('>I', src.ver))
        hdr.write(src.player_ver.encode() + b'\0'); hdr.write(src.engine_ver.encode() + b'\0')
        size_at = hdr.tell(); hdr.write(struct.pack('>qIII', 0, len(cinfo), len(raw), flags))
        if src.ver >= 7: hdr.write(b'\0' * ((16 - hdr.tell() % 16) % 16))
        if not info_at_end: hdr.write(cinfo)
        if flags & F_PAD: hdr.write(b'\0' * ((16 - hdr.tell() % 16) % 16))
        head = bytearray(hdr.getvalue())
        total = len(head) + sum(c for _, c, _, _ in self.blocks) + (len(cinfo) if info_at_end else 0)
        struct.pack_into('>q', head, size_at, total)
        with open(out_path, 'wb') as f:
            f.write(head)
            for u, c, fl, payload in self.blocks:
                f.write(src.raw_block(payload[0]) if isinstance(payload, tuple) else payload)
            if info_at_end: f.write(cinfo)
        return total
