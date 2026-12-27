"""Assemble data.apk: MOUSE's player image laid out the way an Android build ships it.

The engine opens assets/bin/Data out of the package code path, which
MouseActivity points at this file. Everything is STORED: the engine
memory-maps what it reads, and data.unity3d is already compressed.

usage: make_data.py <out data.apk>
"""
import hashlib, os, struct, sys, uuid, zipfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
# The places below are this PC's. "Build on this phone" runs this same file and names its own
# (build/DataBuild.kt): the player's game folder, the Unity files it fetched, its build folder.
E = os.environ.get
GAME = E('MOUSE_GAME_DATA') or r'D:\SteamLibrary\steamapps\common\MOUSE\MOUSE_Data'
UNITY = E('MOUSE_UNITY_ANDROID') or os.path.join(ROOT, '.cache', 'unity-6000.3.13f1', 'android')
WORK = E('MOUSE_WORK') or os.path.join(ROOT, 'work')
PKG = os.environ.get('PKG', 'dev.mousedroid')
# The bundles' folder, written into every catalog location. It must fit the
# 56-byte token it replaces; for dev.mousedroid the external path fits exactly,
# so no padding and no symlink (an earlier '/data/user/0/...//////' form failed).
CONTENT_ROOT = f'/storage/emulated/0/Android/data/{PKG}/files/aa'
ORIG_BUNDLES = os.path.join(GAME, 'StreamingAssets', 'aa', 'StandaloneWindows64')
NEW_BUNDLES = E('MOUSE_BUNDLES') or os.path.join(WORK, 'aa', 'StandaloneWindows64')
CRC_CACHE = os.path.join(WORK, 'bundle_crcs.json')
TOKEN = b'{UnityEngine.AddressableAssets.Addressables.RuntimePath}'
SKIP_STREAMING = {'Audio'}          # Wwise banks are loose files in <ext files>/Audio (Wwise reads them itself)
OUR_ASSEMBLIES = ['MouseDroid.Compat.dll']
# loadTypes: 0 AfterSceneLoad, 1 BeforeSceneLoad, 2 AfterAssembliesLoaded
OUR_ENTRY_POINTS = [
    {'assemblyName': 'MouseDroid.Compat', 'nameSpace': 'MouseDroid', 'className': 'Diag',
     'methodName': 'Boot', 'loadTypes': 0, 'isUnityClass': False},
]
PAD_NAME = 'assets/bin/zz_padding'
SLACK = 48 * 1024 * 1024            # room for the changing files to grow before data.unity3d moves
# Pinned once the device holds a copy, so data.unity3d never moves; None = compute.
DATA_AT = int(os.environ['MOUSEDROID_DATA_AT']) if os.environ.get('MOUSEDROID_DATA_AT') else 207618048


def boot_config():
    keep = [l for l in open(os.path.join(GAME, 'boot.config')).read().splitlines()
            if l.split('=')[0] in ('build-guid', 'gc-max-time-slice', 'hdr-display-enabled', 'wait-for-native-debugger')]
    # Windows' "gfx-threading-mode=6" and gfx jobs are desktop settings; take what a Unity 6 Android build writes.
    return '\n'.join(['gfx-threading-mode=4', 'androidStartInFullscreen=1'] + keep) + '\n'


def patch_catalog(data):
    """Repoint the catalog's bundle locations at CONTENT_ROOT, in place.

    MOUSE's binary catalog stores each location as one length-prefixed string,
    `{RuntimePath}\\StandaloneWindows64\\<name>.bundle` -- with Windows
    separators, which Android would read as part of a file name. Each string is
    rewritten at its own length: the token becomes the root padded with '/'
    (collapsed by POSIX), and every backslash becomes '/'. No offset moves."""
    root = CONTENT_ROOT.encode()
    assert len(root) <= len(TOKEN)
    rep = root + b'/' * (len(TOKEN) - len(root))
    out = bytearray(data); n = 0; i = out.find(TOKEN)
    while i >= 0:
        length = struct.unpack_from('<i', out, i - 4)[0]
        assert len(TOKEN) <= length < 4096, f'catalog string at {i} has length {length}'
        s = bytes(out[i:i + length]).replace(TOKEN, rep, 1).replace(b'\\', b'/')
        out[i:i + length] = s; n += 1
        i = out.find(TOKEN, i + length)
    assert n, 'content-root token not found in catalog.bin'
    return bytes(out), n


def fix_crcs(cat):
    """Bundles whose bytes we changed get their new CRC in the catalog (see patch_catalog_inplace)."""
    import json
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    import patch_catalog_inplace as pci
    if os.path.exists(CRC_CACHE):
        try:
            pci._CRC_CACHE.update({tuple(json.loads(k)): v for k, v in json.load(open(CRC_CACHE)).items()})
        except ValueError:
            pass            # cut off while it was written: the sums are made again
    out = pci.edit_crc(cat, ORIG_BUNDLES, NEW_BUNDLES)
    with open(CRC_CACHE + '.part', 'w') as f:
        json.dump({json.dumps(list(k)): v for k, v in pci._CRC_CACHE.items()}, f)
    os.replace(CRC_CACHE + '.part', CRC_CACHE)
    return out


def main():
    out = sys.argv[1]
    meta = os.path.join(WORK, 'data', 'Metadata', 'global-metadata.dat')
    files = []   # (arcname, path or bytes)
    D = 'assets/bin/Data/'
    files.append((D + 'data.unity3d', os.path.join(WORK, 'image', 'data.unity3d')))
    files.append((D + 'Managed/Metadata/global-metadata.dat', meta))
    res = os.path.join(WORK, 'data', 'Resources')
    for f in sorted(os.listdir(res)) if os.path.isdir(res) else []:
        files.append((D + 'Managed/Resources/' + f, os.path.join(res, f)))
    files.append((D + 'Resources/unity default resources', os.path.join(UNITY, 'Data', 'Resources', 'unity default resources')))
    # Our own assembly must be listed to be loaded at all, and its entry points
    # registered to be called: in a player it is the Editor's build that writes
    # these files, and there is no Editor here (same as SilksongAndroid).
    import json
    sa = json.load(open(os.path.join(GAME, 'ScriptingAssemblies.json')))
    for name in OUR_ASSEMBLIES:
        if name not in sa['names']:
            sa['names'].append(name); sa['types'].append(16)
    files.append((D + 'ScriptingAssemblies.json', json.dumps(sa, separators=(',', ':')).encode()))
    ri = json.load(open(os.path.join(GAME, 'RuntimeInitializeOnLoads.json')))
    for e in OUR_ENTRY_POINTS:
        if e not in ri['root']:
            ri['root'].append(e)
    files.append((D + 'RuntimeInitializeOnLoads.json', json.dumps(ri, separators=(',', ':')).encode()))
    for f in os.listdir(GAME):
        if f.endswith('.resource'):
            files.append((D + f, os.path.join(GAME, f)))
    files.append((D + 'boot.config', boot_config().encode()))
    h = hashlib.sha256(open(meta, 'rb').read()).digest()
    files.append((D + 'unity_app_guid', str(uuid.UUID(bytes=h[:16])).encode()))

    sa = os.path.join(GAME, 'StreamingAssets')
    for r, dirs, fs in os.walk(sa):
        rel = os.path.relpath(r, sa).replace('\\', '/')
        if rel.split('/')[0] in SKIP_STREAMING: dirs[:] = []; continue
        if rel.startswith('aa/StandaloneWindows64'): dirs[:] = []; continue   # bundles live on storage
        for f in fs:
            arc = 'assets/' + (f if rel == '.' else rel + '/' + f)
            p = os.path.join(r, f)
            if arc == 'assets/aa/catalog.bin':
                data, n = patch_catalog(open(p, 'rb').read())
                print(f'catalog: {n} content-root reference(s) -> {CONTENT_ROOT}')
                data = fix_crcs(data)
                files.append((arc, data))
            else:
                files.append((arc, p))

    # Layout, chosen for two constraints:
    #  - Unity's zip reader takes entry offsets as signed 32-bit: an entry that
    #    STARTS past 2 GiB is unreadable ("Not enough storage space to install
    #    required resources"). Reading inside an entry past 2 GiB is fine. So
    #    every small file goes before data.unity3d, which goes last.
    #  - push_delta.py sends only changed 4 MiB chunks. Static files come first,
    #    then the ones every build changes (metadata, catalog, boot files), then
    #    padding, so data.unity3d always starts at DATA_AT and its unchanged
    #    blocks never move.
    changing = ('Managed/Metadata/', 'boot.config', 'unity_app_guid', '.json', 'assets/aa/')
    def rank(item):
        arc = item[0]
        if arc.endswith('data.unity3d'): return (2, arc)
        return (1 if any(c in arc for c in changing) else 0, arc)
    files.sort(key=rank)
    tmp = out + '.part'
    with zipfile.ZipFile(tmp, 'w', zipfile.ZIP_STORED, allowZip64=True) as z:
        for arc, src in files:
            if arc.endswith('data.unity3d'):
                at = z.fp.tell()
                hdr = 30 + len(arc)
                data_at = (at + SLACK + 0xFFFFF) & ~0xFFFFF if DATA_AT is None else DATA_AT
                pad = data_at - at - hdr - 30 - len(PAD_NAME)
                assert pad >= 0, f'small files overran the reserved space (at {at}, data at {data_at})'
                z.writestr(zipfile.ZipInfo(PAD_NAME), b'\0' * pad)
                print(f'data.unity3d at {data_at} ({pad / 1e6:.1f} MB padding)')
            if isinstance(src, bytes): z.writestr(zipfile.ZipInfo(arc), src)
            else: z.write(src, arc)
    drop_zip64_end(tmp)
    os.replace(tmp, out)
    size = os.path.getsize(out)
    print(f'{out}: {len(files)} files, {size / 1e9:.3f} GB{" (OVER the 4 GiB zip32 limit!)" if size >= 2 ** 32 else ""}')


def drop_zip64_end(path):
    """Drop the zip64 end record when the 32-bit one holds every value.

    Python writes a zip64 end record (and its locator, 76 bytes) as soon as the central
    directory starts past 2 GiB, while the real values still fit the 32-bit end record below
    4 GiB. Android's java.util.zip.ZipFile (OpenJDK 8's zip_util.c) reads the zip64 record only
    when a 32-bit field is 0xFFFFFFFF / 0xFFFF; otherwise it takes the central directory to end
    where the zip64 record starts in its place, 76 bytes too far: "invalid CEN header (bad
    signature)", and MouseActivity cannot read unity_app_guid to stage the metadata of a
    rebuilt game code. Setting the 32-bit offset to 0xFFFFFFFF instead fixes Java and breaks
    Unity's own reader ("Not enough storage space to install required resources"); with the
    32-bit record alone both read the archive. Entries keep their zip64 extra fields.
    """
    with open(path, 'r+b') as f:
        f.seek(-22, os.SEEK_END)            # no archive comment: the end record is last
        end = f.tell()
        eocd = f.read(22)
        assert eocd[:4] == b'PK\x05\x06', f'{path}: no end of central directory record'
        f.seek(end - 20)
        locator = f.read(20)
        if locator[:4] != b'PK\x06\x07':
            return                          # no zip64 end record
        end64, = struct.unpack_from('<Q', locator, 8)
        f.seek(end64)
        rec = f.read(56)
        assert rec[:4] == b'PK\x06\x06' and end64 + 56 == end - 20, f'{path}: unexpected zip64 end record'
        total, cd_size, cd_offset = struct.unpack_from('<QQQ', rec, 32)
        if total >= 0xFFFF or cd_size >= 0xFFFFFFFF or cd_offset >= 0xFFFFFFFF:
            return                          # needs zip64: past what the 32-bit record can say
        f.seek(end64)
        f.write(eocd)
        f.truncate()


if __name__ == '__main__':
    main()
