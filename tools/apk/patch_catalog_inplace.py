"""Rewrite assets/aa/catalog.bin inside a stored data.apk, in place, and emit dd patches.

catalog.bin is STORED and every edit here keeps its length, so the new bytes
occupy exactly the old ones. Only the entry's data and its two CRC fields
change; the rest of a 4 GB file stays put, which means the device copy can be
fixed with a few dd writes instead of a fresh push.

Edits:
  root <path>               repoint every bundle location at <path>
  crc <orig dir> <new dir>  bundles whose bytes changed get their new CRC
                            (Unity's bundle CRC is CRC32 over the uncompressed
                            stream; the catalog carries it per bundle and the
                            loader refuses a mismatch)

usage: patch_catalog_inplace.py <data.apk> <patch dir> root <path>
       patch_catalog_inplace.py <data.apk> <patch dir> crc <orig bundles> <new bundles>
"""
import os, struct, sys, zipfile, zlib

TOKEN = b'{UnityEngine.AddressableAssets.Addressables.RuntimePath}'
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'data-port'))


def edit_root(cat, root):
    root = root.encode()
    i = cat.find(b'/StandaloneWindows64/')
    j = i
    while cat[j - 1:j] == b'/': j -= 1
    start = cat.rfind(b'\x00', 0, j) + 1
    assert i - start == len(TOKEN), (i - start, cat[start - 4:i + 30])
    cur = cat[start:i]
    assert len(root) <= len(TOKEN)
    new = cat.replace(cur, root + b'/' * (len(TOKEN) - len(root)))
    print(f'{cat.count(cur)} location(s): {cur.rstrip(b"/").decode()} -> {root.decode()}')
    return new


_CRC_CACHE = {}


def bundle_crc(path):
    st = os.stat(path); key = (os.path.abspath(path), st.st_size, int(st.st_mtime))
    if key in _CRC_CACHE: return _CRC_CACHE[key]
    from unityfs import Archive
    a = Archive(path); c = 0
    for i in range(len(a.blocks)): c = zlib.crc32(a.block(i), c)
    a.f.close()
    _CRC_CACHE[key] = c
    return c


def edit_crc(cat, orig_dir, new_dir):
    out = bytearray(cat); changed = missing = ambiguous = 0
    for r, _, fs in os.walk(new_dir):
        for f in fs:
            if not f.endswith('.bundle'): continue
            rel = os.path.relpath(os.path.join(r, f), new_dir)
            old = bundle_crc(os.path.join(orig_dir, rel))
            new = bundle_crc(os.path.join(r, f))
            if old == new: continue
            ob = struct.pack('<I', old)
            n = out.count(ob)
            if n == 0: missing += 1; continue            # bundle loaded without a CRC check
            if n > 1: ambiguous += 1; print(f'  {rel}: CRC {old:08x} occurs {n} times, left alone'); continue
            i = out.find(ob); out[i:i + 4] = struct.pack('<I', new); changed += 1
    print(f'CRCs: {changed} updated, {missing} bundles have no CRC in the catalog, {ambiguous} ambiguous')
    return bytes(out)


def main():
    apk, out = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    with zipfile.ZipFile(apk) as z:
        info = z.getinfo('assets/aa/catalog.bin')
        assert info.compress_type == zipfile.ZIP_STORED
        old = z.read(info)
    if sys.argv[3] == 'root': new = edit_root(old, sys.argv[4])
    elif sys.argv[3] == 'crc': new = edit_crc(old, sys.argv[4], sys.argv[5])
    else: sys.exit('unknown edit ' + sys.argv[3])
    assert len(new) == len(old)

    f = open(apk, 'r+b')
    f.seek(info.header_offset); lh = f.read(30)
    assert lh[:4] == b'PK\x03\x04'
    nlen, xlen = struct.unpack_from('<HH', lh, 26)
    data_off = info.header_offset + 30 + nlen + xlen
    crc = zlib.crc32(new) & 0xFFFFFFFF
    patches = [(data_off, new), (info.header_offset + 14, struct.pack('<I', crc))]
    f.seek(0, 2); size = f.tell()
    f.seek(max(0, size - 65557)); tail = f.read()
    e = tail.rfind(b'PK\x05\x06')
    cd_off = struct.unpack_from('<I', tail, e + 16)[0]
    if cd_off == 0xFFFFFFFF:
        z64 = tail.rfind(b'PK\x06\x06'); cd_off = struct.unpack_from('<Q', tail, z64 + 48)[0]
    f.seek(cd_off); cd = f.read(size - cd_off)
    k = 0
    while True:
        k = cd.find(b'PK\x01\x02', k)
        assert k >= 0, 'central record not found'
        nl = struct.unpack_from('<H', cd, k + 28)[0]
        if cd[k + 46:k + 46 + nl] == b'assets/aa/catalog.bin':
            patches.append((cd_off + k + 16, struct.pack('<I', crc))); break
        k += 4
    for off, b in patches:
        f.seek(off); f.write(b)
        open(os.path.join(out, f'{off}.bin'), 'wb').write(b)
    f.close()
    for off, b in patches:
        print(f'patch {off}: {len(b)} bytes')


if __name__ == '__main__':
    main()
