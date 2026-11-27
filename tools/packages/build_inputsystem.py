"""Compile Unity.InputSystem for Android from the package source.

MOUSE ships the Windows build of the Input System, where Android device
support (AndroidGamepad, AndroidSupport.Initialize, touch handling) is
compiled out. On the phone that leaves Android's devices unrecognised; the
first symptom was a catch-all '*/<Button>' binding resolving to more than 255
controls. A package is source, so build it the way Unity would for an Android
player: same sources, Android defines, against the Android engine assemblies.
(SilksongAndroid's PackageCompiler does the same on the device.)

usage: build_inputsystem.py <out dll>
"""
import json, os, subprocess, sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
PKG = os.path.join(ROOT, '.cache', 'packages', 'com.unity.inputsystem')
DOTNET = os.path.join(ROOT, '.cache', 'dotnet')
CSC = os.path.join(DOTNET, 'sdk', '8.0.427', 'Roslyn', 'bincore', 'csc.dll')
UNITY = os.path.join(ROOT, '.cache', 'unity-6000.3.13f1')
BCL = os.path.join(UNITY, 'editor', 'Editor', 'Data', 'MonoBleedingEdge', 'lib', 'mono', 'unityaot-linux')
ENGINE = os.path.join(UNITY, 'android', 'Variations', 'il2cpp', 'Managed')
GAME = os.path.join(os.environ.get('MOUSE_GAME_DATA') or r'D:\SteamLibrary\steamapps\common\MOUSE\MOUSE_Data', 'Managed')

# Desktop-only types MOUSE's own code references (Services.dll checks for a
# Switch Pro controller). Compiled with their platform guards forced on so the
# types exist; nothing registers them as device layouts on Android, since the
# registration call in InputSystem.cs keeps its own guard.
FORCE_INCLUDE = ['Plugins/Switch/SwitchProControllerHID.cs']


def defines():
    out = ['UNITY_ANDROID', 'UNITY_ANDROID_API', 'ENABLE_INPUT_SYSTEM', 'ENABLE_IL2CPP',
           'UNITY_INPUT_SYSTEM_ENABLE_UI', 'UNITY_INPUT_SYSTEM_ENABLE_PHYSICS', 'UNITY_INPUT_SYSTEM_ENABLE_PHYSICS2D',
           'UNITY_INPUT_SYSTEM_ENABLE_XR', 'UNITY_INPUT_SYSTEM_ENABLE_ANALYTICS', 'HAS_SET_LOCAL_POSITION_AND_ROTATION',
           'UNITY_INPUT_SYSTEM_PROJECT_WIDE_ACTIONS', 'UNITY_INPUT_SYSTEM_PLATFORM_SCROLL_DELTA',
           'UNITY_INPUT_SYSTEM_INPUT_MODULE_SCROLL_DELTA', 'UNITY_INPUT_SYSTEM_SENDPOINTERHOVERTOPARENT',
           'UNITY_INPUT_SYSTEM_INPUT_MODULE_NAVIGATION_DEVICE_TYPE', 'UNITY_INPUT_SYSTEM_PLATFORM_POLLING_FREQUENCY',
           'ENABLE_VR', 'ENABLE_XR', 'NET_STANDARD_2_1', 'NET_STANDARD']
    for year in range(2017, 2024):
        out += [f'UNITY_{year}_{s}_OR_NEWER' for s in (1, 2, 3)] + [f'UNITY_{year}_OR_NEWER']
    out += [f'UNITY_6000_{m}_OR_NEWER' for m in range(4)] + ['UNITY_6000_OR_NEWER']
    return out


def main():
    out = os.path.abspath(sys.argv[1])
    src = os.path.join(PKG, 'InputSystem')
    nested = [os.path.dirname(os.path.join(r, f)) + os.sep for r, _, fs in os.walk(src) for f in fs
              if f.endswith('.asmdef') and os.path.join(r, f) != os.path.join(src, 'Unity.InputSystem.asmdef')]
    cs = sorted(os.path.join(r, f) for r, _, fs in os.walk(src) for f in fs
                if f.endswith('.cs') and not any(os.path.join(r, f).startswith(n) for n in nested))
    import re, tempfile
    forced = tempfile.mkdtemp(prefix='inputsystem-forced-')
    for rel in FORCE_INCLUDE:
        orig = os.path.normcase(os.path.join(src, rel.replace('/', os.sep)))
        text = open(orig, encoding='utf-8-sig').read()
        text = re.sub(r'^#if UNITY_EDITOR \|\| UNITY_STANDALONE_WIN.*$', '#if true', text, flags=re.M)
        dst = os.path.join(forced, os.path.basename(orig)); open(dst, 'w', encoding='utf-8').write(text)
        cs = [dst if os.path.normcase(f) == orig else f for f in cs]
    refs, seen = [], {'Unity.InputSystem.dll'}
    for d in (BCL, os.path.join(BCL, 'Facades'), ENGINE):
        for f in sorted(os.listdir(d)):
            if f.endswith('.dll') and f not in seen:
                seen.add(f); refs.append(os.path.join(d, f))
    for f in ('UnityEngine.UI.dll',):
        refs.append(os.path.join(GAME, f))
    rsp = out + '.rsp'
    with open(rsp, 'w', encoding='utf-8') as w:
        for line in ['-target:library', f'-out:"{out}"', '-optimize+', '-nostdlib+', '-noconfig', '-unsafe+',
                     '-langversion:9.0', '-deterministic+', '-nowarn:0169,0414,0649,3021,0067,0618',
                     '-define:' + ';'.join(defines())]:
            w.write(line + '\n')
        for r in refs: w.write(f'-reference:"{r}"\n')
        for f in cs: w.write(f'"{f}"\n')
    env = dict(os.environ, DOTNET_ROOT=DOTNET, DOTNET_CLI_TELEMETRY_OPTOUT='1')
    r = subprocess.run([os.path.join(DOTNET, 'dotnet.exe'), CSC, '@' + rsp], capture_output=True, text=True, env=env)
    errs = [l for l in r.stdout.splitlines() if 'error CS' in l]
    print(f'{len(cs)} sources, {len(nested)} nested assemblies excluded; exit {r.returncode}, {len(errs)} errors')
    for e in errs[:15]: print('  ' + e[-300:])
    if r.returncode: sys.exit(1)
    print(f'{out}: {os.path.getsize(out)} bytes')


main()
