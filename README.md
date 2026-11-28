# MouseDroid

**MOUSE: P.I. For Hire** Android port with on-screen shooter controls, foldable support,
frame generation and optional Steam integration for game files and cloud saves.

<p align="center">
  <img src="tools/apk/icon/logo.png" alt="MouseDroid logo" width="180" />
</p>

<p align="center">
  <a href="https://donatello.to/Cybric"><img src="https://img.shields.io/badge/Donatello-Support%20Cybric-F5A623?style=for-the-badge" alt="Support Cybric on Donatello" /></a>
</p>

> **Work in progress.** The game plays on the test devices (Samsung Galaxy Z Fold, Snapdragon 8
> Elite Gen 5, Android 17; OnePlus Pad 3, Android 16): menus, gameplay, saves, sound and music
> all work. The whole setup on a clean phone, from the Steam download to the finished build,
> works too. Some visuals have not been compared with the PC version yet. See
> [Known issues](#known-issues).

## Gameplay

Half-folded on a Samsung Galaxy Z Fold: the game on the top half, the on-screen controls on the
bottom half.

https://github.com/user-attachments/assets/1e349dbc-7f2a-48dc-a7a0-735ed31933a8

## Features

- **Runs the PC game on Android**: MOUSE only ships for Windows with Direct3D 11 shaders. The
  port converts every shader to Vulkan, retargets the game's data for Android and compiles the
  game's code to native arm64 through IL2CPP.
- **Built-in sound engine**: MOUSE uses Wwise, and Audiokinetic's Android libraries can't be
  distributed. The port has its own sound engine that plays the game's sound banks: effects,
  dialogue, interactive music, reverb and audio effects. You can switch to the original Wwise on the
  launcher's Sound card if you have the libraries yourself.
- **On-screen controls for a shooter**: a virtual gamepad with drag-to-look anywhere on the
  screen. Fire and aim with one thumb, use a long press for the weapon wheel, and tap menus
  directly. Layouts can be edited in game.
- **Controllers**: the game's own gamepad support, prompts and menus, with rumble on the
  controller.
- **Foldables (half-folded)**: hold the phone half open like a laptop. The game moves to the
  top half and the controls to the bottom half. Open it flat and the game gets the whole screen.
- **Frame generation (optional)**: Lossless Scaling frame generation (2x, 3x, 4x) through
  [Bloodframe](#credits), using the `Lossless.dll` from your own copy of Lossless Scaling.
- **Fits the phone**: full screen with no system bars, a Resolution setting in the phone's own
  aspect ratio (40–100 %), and a working Frame Rate Limit with frame pacing.
- **Steam integration (optional)**: sign in to download your game files and to sync your
  Steam Cloud saves. PC saves load unchanged.
- **Compilation on device**: the APK holds no game, no engine and no Wwise. Supply the game
  files, and the phone builds the game itself (about 45 minutes the first time on a Snapdragon
  8 Elite Gen 5, see [Build times](#build-times)).
- **Fully open source and legal**: you supply your own game files, through Steam sign-in or by
  copying them over.

## Setup

1. Download the latest APK from
   [Releases](https://github.com/cybric7/MouseDroid/releases/latest) and install it.
2. Supply your own game files: let the app download them by signing in to Steam
   (**Game files → Download from Steam**, about 10 GB), or copy them across yourself and press
   **Choose folder…**.
3. Press **Build on this phone**. The app fetches what it needs (compiler, .NET, Python and
   Unity's Android player), then builds the game's code and converts its data. This takes
   about 45 minutes the first time on a Snapdragon 8 Elite Gen 5. Keep the build screen open.
4. Play!

The build needs about 20 GB of free space on top of the game files' 10 GB. That covers the
converted data (about 14 GB with the build's working copy), about 3 GB of code working files,
and the compiler and Unity's files. After the build you can free about 14 GB of that again (see
below). Saves live in the app's folder, `Android/data/dev.mousedroid/files/Save`.

### Build times

Measured on 2026-11-27 on a clean phone: a Samsung Galaxy Z Fold with a Snapdragon 8 Elite Gen 5,
on Wi-Fi.

| Step | Time |
| --- | --- |
| Download the game files from Steam (about 10 GB, at 7–8 MB/s) | about 25 min |
| Fetch the compiler, .NET and Python (first build only) | under 1 min |
| Fetch Unity's files (a 2.4 GB download, first build only) | about 3 min |
| Game's code: patch it and convert it to C++ | about 5 min |
| Game's code: native compile (`libil2cpp.so`) | about 21 min |
| Game's data: convert `data.unity3d` (5,743 shader programs) | about 6 min |
| Game's data: convert the 1,255 bundles | about 7.5 min |
| Game's data: pack `data.apk`, copy the sound banks | about 1.5 min |
| **Build in total** (after the download, tools already fetched) | **41.5 min** |

The download depends on your connection, and the build on your phone's chip. Steps that are
already done are skipped, so a build that was stopped carries on from where it was.

### Supplying the game files yourself

If you'd rather not sign in on the phone, download the game's **Windows** depot on a PC with
[DepotDownloader](https://github.com/SteamRE/DepotDownloader), or copy your Steam install
(`steamapps/common/MOUSE`):

```sh
DepotDownloader -app 2416450 -depot 2416451 -username <your account> -password <your password> -dir MOUSE
```

Copy the whole folder onto the phone's own storage, then press **Choose folder…** in the app and
pick it:

```
MOUSE/                        <-- pick THIS one
├── MOUSE.exe
├── UnityPlayer.dll
└── MOUSE_Data/
    ├── Managed/
    ├── StreamingAssets/
    │   ├── aa/
    │   └── Audio/
    ├── boot.config
    ├── data.unity3d
    └── ...
```

**The folder is only needed for building.** The build makes the game's own Android copies (its
code, `data.apk`, the bundles and the sound banks), and the game plays from those. Once the
build is done, the app offers to free the space. It deletes the Steam download and the
build's working copy of the data (about 14 GB together), but it never deletes a folder you
chose: delete that one yourself. The launcher's **Game files** card says the same if you keep
the files to try the game first. You need the game files again only to build again, after an
update of MOUSE or of this app.

### Optional: Wwise and frame generation

- **Wwise**: the built-in sound engine is the default. To use Audiokinetic's engine instead,
  import the Wwise 2024.1.13 Android libraries from your own Audiokinetic Launcher install on
  the launcher's **Sound** card.
- **Frame generation**: on the **Frame generation** card, use **Get from Steam** (Lossless
  Scaling, app 993090, needs a copy you own) or **Choose file…** to pick your `Lossless.dll`.
  Then pick 2x, 3x or 4x.

## Steam Cloud Saves

Sign in to Steam in the launcher to sync your saves. They are downloaded before you play and
uploaded when you quit. Saves from the PC version load as they are.
Sign-in uses [JavaSteam](https://github.com/Longi94/JavaSteam).

## Building on a PC

Most people won't need this: the phone builds the game itself. A PC build is faster for
development, though. It makes an APK with the game's code built in, plus the converted data.

One command does the whole build. Give it your game folder:

```bash
# from the repository root, in Git Bash
bash tools/build_pc.sh "D:\SteamLibrary\steamapps\common\MOUSE"
```

- The game's code and its data are built at the same time.
- Data steps whose inputs haven't changed are skipped: after a Steam update only the replaced
  bundles are redone, and after a converter change only the bundles with shaders.
- It checks the toolchain first and lists anything missing before it starts.
- The first build takes about 3.5 minutes, later builds about 2.5 minutes (on a 24-thread PC).

Outputs: `build/MouseDroid-dev.apk` (the app, with the game's code) and `build/data.apk` (the
game's converted data, about 4.2 GB). Logs: `work/logs/code.log`, `work/logs/data.log`.

| Option | What it does |
| --- | --- |
| `--install` | Also puts the build on the phone: installs the APK and sends `data.apk` (changed chunks only), the bundles and the sound banks (newer files only). Uses `ADB_SERIAL`, or the one connected phone. **This replaces the game data on the phone.** |
| `--code-only` | Builds only the code and the APK |
| `--data-only` | Builds only the data (needs one earlier code build) |
| `--force-data` | Reconverts all data, even if nothing changed |

To build the APK that goes on Releases (no game, engine or Wwise in it; the phone builds the
rest):

```bash
NO_GAME=1 bash tools/apk/build_apk.sh - work/stubs build/MouseDroid-nogame.apk
```

### What the PC needs

`tools/build_pc.sh` checks all of these and names any that are missing:

| Tool | Where it goes |
| --- | --- |
| Unity 6000.3.13f1 Android player module, and IL2CPP from the Linux editor | `.cache/unity-6000.3.13f1/android`, `.cache/unity-6000.3.13f1/editor` |
| .NET 8 SDK (portable) | `.cache/dotnet` |
| Python venv with `UnityPy`, `lz4`, `dnfile`, `pillow` | `.cache/venv` |
| Android SDK: NDK 27.2.12479018, build-tools 36.0.0, platform 36 | `%LOCALAPPDATA%\Android\Sdk` |
| JDK 17 | `~/.cache/silksong/jdk17` |
| Kotlin 2.1.0 compiler (in the Gradle cache, e.g. after building SilksongAndroid's launcher once) | `~/.gradle/caches` |
| Input System 1.19.0 package source (packages.unity.com) | `.cache/packages/com.unity.inputsystem` |
| Shader compiler (HLSLcc + glslang; MSVC Build Tools) | `tools/shader-port/native/build.bat` → `unityvk.exe` |
| IL patcher | `dotnet build tools/patcher -o tools/patcher/bin` |
| Wwise Unity integration (optional, for the sound-call map; Audiokinetic Launcher) | `.cache/wwise-unity` |

The launcher's libraries and the Mono runtime for the on-phone build are downloaded by the
APK build itself. Run everything from Git Bash on Windows. For the development loop
(deploying, logs, screenshots, debugging tools), see [PROGRESS.md](PROGRESS.md).

## Known issues

- Volumetric lighting and the procedural sky run, but haven't been compared with the PC
  version yet. Rain hasn't been seen in game yet.
- The calibration and settings preview panes are black.
- The first launch after installing a new APK can hang on a black screen. Close the app and
  start it again.
- The game runs the GPU hot: on High at full resolution, a OnePlus Pad 3 reached over 100 °C.
  Automatic heat control (on by default, on the launcher's **Render scale & heat** card) lowers
  the render scale when the GPU gets too hot. A lower render scale with FSR, or a Frame Rate
  Limit, keeps it cooler.
- Tested on two devices only (Samsung Galaxy Z Fold, Snapdragon 8 Elite Gen 5; OnePlus Pad 3).
  Reports from other phones are welcome.

## Support the project

If you enjoy the port and want to support its development, you can buy Cybric a coffee on
[Donatello](https://donatello.to/Cybric):

<a href="https://donatello.to/Cybric"><img src="https://img.shields.io/badge/Donatello-Support%20Cybric-F5A623?style=for-the-badge" alt="Support Cybric on Donatello" /></a>

## AI assistance

Much of this project was written with AI assistance (Claude). Everything is reviewed and
tested on real hardware.

## Legal

This repository and its APK contain no game content: no MOUSE code, data, shaders or sound,
and nothing made by Unity or Audiokinetic. You supply your own copy of the game, and the
build runs on your PC or your phone. MOUSE: P.I. For Hire belongs to its developer and
publisher. Wwise belongs to Audiokinetic and is never included; the built-in sound engine
contains no Audiokinetic code. Lossless Scaling and its `Lossless.dll` are never included.

<!-- Licence: add a LICENSE file and link it here. -->
The licences of the third-party components built into the APK ship inside it, in
`assets/licenses`.

## Credits

- [SilksongAndroid](https://github.com/jakobkhansen/SilksongAndroid) by jakobkhansen (MIT):
  the approach this port follows (no game in the APK, the game built on the phone). The
  on-phone build (Mono builder, IL2CPP conversion, native compile, package compiler) is ported
  from its Kotlin launcher.
- [Bloodborne-Android](https://github.com/ducvd89/Bloodborne-Android) by Cid (ducvd89): the
  model for the Steam downloads and the frame generation setup.
- [Bloodframe](https://github.com/ducvd89/bloodframe) by Cid (ducvd89) (MIT): Lossless
  Scaling frame generation on Android. It is based on lsfg-vk by PancakeTAS, via
  [lsfg-vk-android](https://github.com/Ragnarok93/lsfg-vk-android) by Ragnarok93, and links
  [pe-parse](https://github.com/trailofbits/pe-parse) and [volk](https://github.com/zeux/volk).
- [JavaSteam](https://github.com/Longi94/JavaSteam): Steam sign-in, downloads and cloud saves,
  with zstd-jni, ZXing (QR sign-in), ktor, protobuf and BouncyCastle.
- Shader conversion: [HLSLcc](https://github.com/Unity-Technologies/HLSLcc),
  [glslang](https://github.com/KhronosGroup/glslang), and a Python port of
  [SMOL-V](https://github.com/aras-p/smol-v) by Aras Pranckevičius.
  [lz4](https://github.com/lz4/lz4) for the game data.
- Built-in sound engine: libogg, libvorbis and libopus (Xiph.org), with the
  [aoTuV](https://github.com/AO-Yumi/vorbis_aotuv) codebooks. The Wwise Vorbis setup rebuild
  (from [ww2ogg](https://github.com/hcs64/ww2ogg), via vgmstream) and the PTADPCM table are
  ported from [vgmstream](https://github.com/vgmstream/vgmstream).
- [UnityPy](https://github.com/K0lb3/UnityPy) and [Mono.Cecil](https://github.com/jbevain/cecil):
  data and code patching.
- The on-phone build runs [Termux](https://termux.dev)'s clang and Python packages, Microsoft's
  Mono runtime for Android, and Google's d8.
