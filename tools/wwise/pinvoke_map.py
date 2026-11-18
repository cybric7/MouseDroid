"""Map the Windows Wwise P/Invoke entry points the game was compiled against to the
Android library's.

SWIG numbers overloads per platform: Windows has wide-string overloads that Android
lacks, so `CSharp_LoadBank__SWIG_3` is LoadBank(uint) on Android and
LoadBank(uint, uint) on Windows. Both generated PINVOKE files (from the Wwise Unity
integration, same version as the game) list the same API in the same order, so they
are aligned by signature, with wide strings counted as narrow strings.

usage: pinvoke_map.py <integration Runtime/Generated dir> <out map>
map lines: <windows entry> <android entry | ->      ('-' = no Android counterpart)
"""
import difflib, re, sys

DECL = re.compile(r'DllImport\("AkUnitySoundEngine", EntryPoint="([^"]+)"\)\]\s*((?:\[[^\]]*\]\s*)*)public static extern ([^;]+);')


def parse(path):
    out = []
    for ep, attr, sig in DECL.findall(open(path, encoding='utf-8', errors='replace').read()):
        sig = re.sub(r'\s+', ' ', (attr + ' ' + sig).replace('global::', '').replace('System.Runtime.InteropServices.', ''))
        sig = sig.replace('UnmanagedType.LPWStr', 'UnmanagedType.LPStr')
        base = re.sub(r'__SWIG_\d+$', '', ep)
        out.append((ep, base + '|' + re.sub(r' CSharp_\w+\(', ' F(', sig)))
    return out


def main(gen, dst):
    w = parse(gen + '/Windows/AkUnitySoundEnginePINVOKE_Windows.cs')
    a = parse(gen + '/Android/AkUnitySoundEnginePINVOKE_Android.cs')
    sm = difflib.SequenceMatcher(None, [k for _, k in w], [k for _, k in a], autojunk=False)
    m = {e: '-' for e, _ in w}
    for i, j, n in sm.get_matching_blocks():
        for k in range(n):
            m[w[i + k][0]] = a[j + k][0]
    # same declaration at a different place in the file (platform-specific struct fields)
    used = set(m.values()); akey = {}
    for e, k in a:
        akey.setdefault(k, []).append(e)
    for e, k in w:
        if m[e] == '-':
            free = [x for x in akey.get(k, []) if x not in used]
            if len(free) == 1:
                m[e] = free[0]; used.add(free[0])
    # On Android SetBasePath names a folder inside the APK/OBB; folders on the file
    # system are AddBasePath's. MouseDroid keeps the banks as loose files.
    m['CSharp_SetBasePath'] = 'CSharp_AddBasePath'
    with open(dst, 'w') as f:
        for e, _ in w:
            f.write(f'{e} {m[e]}\n')
    moved = sum(1 for e, t in m.items() if t not in ('-', e))
    gone = [e for e, t in m.items() if t == '-']
    print(f'{len(w)} windows entries: {moved} renamed, {len(gone)} without an Android counterpart')
    for e in gone:
        print('  -', e)
    used = set(m.values())
    print('android-only:', [e for e, _ in a if e not in used])


if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2])
