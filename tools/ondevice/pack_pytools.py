"""Pack the data tools for the phone: assets/ondevice/pytools.zip ("Build on this phone", build/DataBuild.kt).

    tools/shader-port/*.py, tools/data-port/*.py, tools/apk/make_data.py + patch_catalog_inplace.py
        the PC's own tools, as they are (they take the phone's paths from the environment)
    site/    UnityPy and the pure-Python libraries it imports, from this PC's venv, without
             their compiled helpers (UnityPy falls back to Python; the output is the same bytes)
    pyshim/  stand-ins for the compiled modules the phone has no build of (tools/ondevice/pyshim)
    licenses/

The zip is the same bytes for the same files (sorted, fixed dates): the phone names its
converted data after this file's hash, and must not convert again because an APK was rebuilt.

usage: pack_pytools.py <site-packages> <out.zip>
"""
import os, sys, zipfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
SHADER = ['convert.py', 'compute.py', 'dxbc.py', 'glslfix.py', 'smolv.py', 'smolv_ops.py', 'spv.py', 'ublob.py', 'ushader.py',
          'debug_overrides.json']       # the last only while someone is debugging a shader
DATA = ['retarget_data.py', 'retarget_bundles.py', 'unityfs.py']
APK = ['make_data.py', 'patch_catalog_inplace.py']
SITE = ['UnityPy', 'attr', 'attrs', 'fsspec', 'tpk_ar']
LICENSES = {'UnityPy': 'unitypy', 'attrs': 'attrs', 'fsspec': 'fsspec', 'tpk_ar': 'tpk_ar'}
SKIP_EXT = ('.pyc', '.pyd', '.pyi', '.so')


def tree(top, arc):
    for r, dirs, fs in os.walk(top):
        dirs[:] = sorted(d for d in dirs if d != '__pycache__')
        for f in sorted(fs):
            if not f.endswith(SKIP_EXT):
                p = os.path.join(r, f)
                yield arc + '/' + os.path.relpath(p, top).replace(os.sep, '/'), p


def main():
    site, out = sys.argv[1:3]
    files = []
    for sub, names in (('shader-port', SHADER), ('data-port', DATA), ('apk', APK)):
        for n in names:
            p = os.path.join(ROOT, 'tools', sub, n)
            if os.path.exists(p):
                files.append((f'tools/{sub}/{n}', p))
            elif not n.endswith('.json'):
                sys.exit(f'missing {p}')
    files += tree(os.path.join(ROOT, 'tools', 'ondevice', 'pyshim'), 'pyshim')
    for pkg in SITE:
        top = os.path.join(site, pkg)
        if not os.path.isdir(top):
            sys.exit(f'{pkg} is not in {site}: the data tools cannot be packed for the phone')
        files += tree(top, 'site/' + pkg)
    for name, dist in LICENSES.items():
        hits = [d for d in sorted(os.listdir(site)) if d.lower().startswith(dist + '-') and d.endswith('.dist-info')]
        lic = os.path.join(site, hits[0], 'licenses', 'LICENSE') if hits else ''
        if not os.path.isfile(lic):
            sys.exit(f'no licence file for {name} in {site}')
        files.append((f'licenses/{name}-{hits[0][len(dist) + 1:-len(".dist-info")]}.txt', lic))
    files.sort()
    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for arc, p in files:
            info = zipfile.ZipInfo(arc, date_time=(2020, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o644 << 16
            data = open(p, 'rb').read()
            if arc.endswith(('.py', '.json', '.txt')):
                data = data.replace(b'\r\n', b'\n')     # the same file whichever way git checked it out
            z.writestr(info, data)
    print(f'{out}: {len(files)} files, {os.path.getsize(out) / 1e6:.1f} MB')


main()
