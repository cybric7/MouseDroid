"""Compile MouseDroid.Compat.dll against the Android engine assemblies. usage: build_compat.py <out dll>"""
import os, subprocess, sys
HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.abspath(os.path.join(HERE, '..', '..'))
DOTNET = os.path.join(ROOT, '.cache', 'dotnet')
CSC = os.path.join(DOTNET, 'sdk', '8.0.427', 'Roslyn', 'bincore', 'csc.dll')
U = os.path.join(ROOT, '.cache', 'unity-6000.3.13f1')
BCL = os.path.join(U, 'editor', 'Editor', 'Data', 'MonoBleedingEdge', 'lib', 'mono', 'unityaot-linux')
ENGINE = os.path.join(U, 'android', 'Variations', 'il2cpp', 'Managed')
out = os.path.abspath(sys.argv[1])
refs = [os.path.join(BCL, 'mscorlib.dll'), os.path.join(BCL, 'System.dll'), os.path.join(BCL, 'System.Core.dll'),
        os.path.join(BCL, 'Facades', 'netstandard.dll'), os.path.join(ENGINE, 'UnityEngine.CoreModule.dll'), os.path.join(ENGINE, 'UnityEngine.ImageConversionModule.dll'),
        os.path.join(ENGINE, 'UnityEngine.AndroidJNIModule.dll'), os.path.join(ENGINE, 'UnityEngine.InputModule.dll'),
        os.path.join(ENGINE, 'UnityEngine.UIModule.dll'),
        # the InputSystem rebuilt for Android (tools/packages), for the on-screen controls' gamepad
        os.path.join(ROOT, 'work', 'packages', 'Unity.InputSystem.dll'),
        # the game's own copy (staged by build_game.sh): the UI input module derives from its types
        os.path.join(ROOT, 'work', 'asm', 'UnityEngine.UI.dll')]
cs = [os.path.join(HERE, f) for f in sorted(os.listdir(HERE)) if f.endswith('.cs')]
args = ['-target:library', f'-out:{out}', '-optimize+', '-nostdlib+', '-noconfig', '-langversion:9.0', '-deterministic+', '-unsafe+'] + \
       [f'-reference:{r}' for r in refs] + cs
r = subprocess.run([os.path.join(DOTNET, 'dotnet.exe'), CSC] + args, capture_output=True, text=True, env=dict(os.environ, DOTNET_ROOT=DOTNET))
print(r.stdout[-2000:]); sys.exit(r.returncode)
