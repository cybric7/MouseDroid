# MouseDroid: progress report

Android port of **MOUSE: P.I. For Hire** (Steam app 2416450), modelled on
`D:\Games\SilksongAndroid`. Test device: Galaxy Z Fold (SM-F976B, Snapdragon
"canoe", 12 GB RAM, Android 17).

_Last updated: 2026-11-19._

---

## Status at a glance

| Area | Status |
| --- | --- |
| Feasibility study | Done |
| Stage 1: D3D11 → Vulkan shader converter | Done (9,301 / 9,302 programs; 749 / 749 in bundles) |
| Stage 2: silent boot on the Fold | Done: first-run setup, title screen, 3D main menu, New Game starts |
| Gameplay rendering | **Working** (2026-11-17): post-processing and deferred lighting correct on the Fold |
| Compute shaders (volumetric lighting, rain, skybox) | Converted and running (35 kernels); visual result not yet compared with the PC version |
| Audio | **Built-in engine, stage 4** (2026-11-23): our own sound engine (no Audiokinetic code) is the default in both APKs: sound effects, dialogue and the interactive music (Opus, playlists, switch transitions) play in gameplay on the Fold. No reverb or effects yet. Wwise stays as an option on the launcher's Sound card |
| Touch controls | **Working** (2026-11-18): on-screen gamepad with drag-to-look, in-game layout editor, menus tappable |
| Controllers | Work through the game's own gamepad support (checked with a simulated Xbox pad; no real pad tried yet) |
| Saves | **Fixed** (2026-11-19): save slots and checkpoints write and load; PC saves load unchanged |
| Launcher | **Started** (2026-11-19): Play, Steam sign-in, Steam Cloud save sync; no game download / folder pick yet |
| On-device build (as Silksong does) | **Code and data work** (2026-11-19): an APK with no game, engine or Wwise in it (`NO_GAME=1`, 72 MB) plays after building on the phone; compiler, .NET, Python and Unity's files fetched on the Fold; the game's code is compiled, converted and built there (`libil2cpp.so`), and its data converted there (`data.apk`, 1,255 bundles: byte-identical to the PC's); about 40 minutes the first time. Not yet run with a real Steam download as the source, nor on an empty phone in one go |

---

## Why MOUSE is harder than Silksong

| | Silksong | MOUSE |
| --- | --- | --- |
| Unity | 6000.0.50f1 | 6000.3.13f1 (changeset `8c4f11e4fb20`) |
| Steam depots | Linux depot with Vulkan shaders | **Windows only**: shaders are D3D11 bytecode only |
| Player data | ~55 MB loose files | **4 GB `data.unity3d`** (101 scenes, ~11 GB uncompressed) + 4.1 GB Addressables |
| Audio | Unity audio | **Wwise 2024.1.13** (Windows DLLs only; Android runtime needs an Audiokinetic account) |
| Genre | 2D platformer | First-person shooter (needs aim-by-drag touch controls) |

---

## What was done

### Stage 1: shader converter (`tools/shader-port/`)

Unity's own Vulkan pipeline is DXBC → HLSLcc → GLSL → glslang → SPIR-V →
SMOL-V. This port reproduces it:

- **Format reverse-engineered**, documented in `tools/shader-port/FORMAT.md`:
  - the shader blob containers (multi-segment LZ4), and the subprogram and parameter entries;
  - the Vulkan code header: per-stage table, flags (`0x1` discard, `0x2` FragDepth), hashes;
  - the binding encoding `stageMask<<24 | set<<16 | binding` and vertex channels `13 + location`.
- **Oracles** used to check the format:
  - MOUSE's Windows `unity default resources`, which holds D3D *and* Vulkan versions of the same 6000.3.13 compile;
  - Silksong's Linux depot shaders;
  - Star Walk 2 (Unity 6000.3.12), installed on the Fold.
- **`dxbc.py`** rebuilds the RDEF chunk, which Unity strips, from Unity's parameter tables, padding constant buffers to keep D3D offsets.
- **`glslfix.py`** post-processes HLSLcc's GLSL:
  - fuses each texture with its sampler into one combined image sampler, as Unity's Vulkan shaders use;
  - drops precision qualifiers;
  - **flips `gl_Position.y`**: Unity's internal HLSLcc does this, the public one doesn't.
- **`native/unityvk.exe`** wraps HLSLcc and glslang (built with MSVC from `_ref/native`), with `hlsl` and `spv` batch modes.
- **`convert.py`** pairs D3D vertex and fragment variants by keyword, builds the Vulkan programs, and caches them by content hash in `.cache/shadercache`. A full run takes ~2 min.
- **`smolv.py`** is a pure-Python SMOL-V codec, byte-identical to the C++ library.

### Stage 2: building and running the game (all on the PC)

| Step | Tool | Notes |
| --- | --- | --- |
| Toolchain | `.cache/unity-6000.3.13f1` | Android player module (MD5-verified) + IL2CPP/unityaot streamed from the Linux editor archive; portable .NET 8 SDK in `.cache/dotnet` |
| Android InputSystem | `tools/packages/build_inputsystem.py` | 1.19.0 from packages.unity.com, compiled with Android defines; `SwitchProControllerHID` force-included because `Services.dll` references it |
| Compat assembly | `tools/compat/` | `MouseDroid.Compat.dll`: Android stand-ins for desktop-only APIs |
| IL patches | `tools/patcher/` (Mono.Cecil) + `patches.txt` | stub methods, redirect calls, split input bindings |
| IL → C++ | `tools/build_game.sh` | `dotnet il2cpp.dll`, ~10 s |
| Native build | `tools/il2cpp-build/build.py` | NDK 27 clang, 2,151 TUs in ~150 s; incremental by hash |
| Native stubs | `tools/stubs/gen_stubs.py` | 14 `.so` exporting every imported entry (Wwise, Steam, GDK, Sentry, DLSS, GameBar, …) |
| Player data | `tools/data-port/retarget_data.py` | stamps all files Android, converts shaders, sets `m_GraphicsAPIs = [Vulkan]`; reuses untouched LZ4 blocks (~1 min) |
| Bundles | `tools/data-port/retarget_bundles.py` | same for 1,255 Addressables bundles (~2 min); `ONLY_SHADER_BUNDLES=1` rewrites just the 189 with shaders |
| APK | `tools/apk/build_apk.sh` | Unity player + `MouseActivity` (points the engine at an external `data.apk`) + `libmousediag.so` |
| Data package | `tools/apk/make_data.py` | stored zip with Android layout; repoints the catalog; rewrites bundle CRCs |
| Deploy | `tools/deploy.sh` + `tools/apk/push_delta.py` | sends only changed 4 MiB chunks (~50 MB per code change), launches, saves log + screenshot to `work/` |
| Diagnostics | `tools/apk/diag/` | write thread names to `<ext files>/diag_stacks` → native backtraces in logcat (tag `MouseDiag`) |

### IL patches currently applied (`tools/patcher/patches.txt`)

| Target | Change | Why |
| --- | --- | --- |
| `DeviceUtility.CalculateQualityLevelFromDeviceHardware` | return 0 | Uses DXGI and `Screen.mainWindowDisplayInfo` |
| `DllValidateOnLoad.ValidateBuild` | no-op | Checks PC DLL hashes at a Windows path |
| `InputManager.Awake` | `*/<Button>` → `<Gamepad>/<Button>` + `<Keyboard>/anyKey` + `<Mouse>/<Button>` | Catch-all binding exceeds InputSystem's 255-control limit on Android |
| `Screen.get_mainWindowDisplayInfo` (all game code) | redirected to `MouseDroid.Compat` | Throws outside desktop standalone |
| `Rain.Setup` | return false (**temporary**) | Rain uses a compute shader; its exception aborted the whole camera render |

---

## What worked

- The whole Silksong approach carries over to Unity 6000.3: prebuilt `libunity`, a separately built `libil2cpp.so`, and player data read from an external zip.
- **Converted shaders render correctly** on Adreno via Vulkan. Confirmed screens:
  - the privacy notice and the rest of the first-run setup;
  - the title screen;
  - the **3D main menu** (lit desk scene with shadows);
  - difficulty select;
  - the in-game HUD.
- Touch works for menus (Unity's UI module); `adb input` taps and keys drive the game.
- Steam stub: the game logs "SteamAPI_Init failed" and carries on.
- Iteration speed: code change → running on the phone in ~3 min.
- USB is ~4× faster than wireless adb (4.2 GB in 1 min 46 s).

## What did not work (and how it was solved)

| Problem | Cause | Fix |
| --- | --- | --- |
| Building cloned HLSLcc/glslang | Blocked by the auto-mode classifier | User approved |
| `netstandard was not resolved` in IL2CPP | Lives in `unityaot-linux/Facades` | Stage the Facades too |
| Parameter blobs unparsable | Big shaders split blobs into multiple LZ4 segments | Segment-aware reader |
| SPIR-V/D3D offset mismatch | D3D packs a scalar after a float array into its last register; std140 can't | Report SPIR-V offsets to the engine |
| `textureLod` on cube/array shadow maps | GLSL needs `GL_EXT_texture_shadow_lod` | Add the extension when used |
| "Unable to open archive file" for every bundle | `adb push` creates folders `shell:ext_data_rw 2770`, untraversable by the game | `chmod 777` after pushing (in `deploy.sh`) |
| Catalog paths | MOUSE stores `{RuntimePath}\StandaloneWindows64\x.bundle` with backslashes | Rewrite in place; root = the external path, which is exactly 56 bytes |
| "CRC Mismatch" on 4 bundles | Catalog stores CRC32 of the uncompressed stream | Recompute and replace |
| "Not enough storage space to install required resources" | Unity's zip reader can't see entries that *start* past 2 GiB | Small files first, padding, `data.unity3d` at a fixed offset (207,618,048) |
| Everything upside down | Public HLSLcc lacks Unity's Vulkan Y flip | `flip_y` in `glslfix.py` (converter v2) |
| Two engine API calls throwing on Android | Desktop-only APIs | IL patches / Compat redirect |
| InputSystem: >255 controls | `*/<Button>` and even `<Keyboard>/<Button>` on Android | Narrower bindings |
| Device "hang" on the first run (black, threads at 100%) | Most likely the Adreno driver compiling the preloaded `SpriteCharacters` pipelines on a cold start; later runs were fine | Not yet investigated further |

## 2026-11-17: post-processing and lighting fixed

Three format gaps in the converter, all found on the device:

| Symptom | Cause | Fix |
| --- | --- | --- |
| Post-processing black; gameplay world black | The engine matches shader variants by the keyword **names** stored in each program blob (alphabetical). They were written empty, so the first variant of every shader was used for every keyword state | `convert.py` `assemble_shader` writes the names |
| (latent) multi-target passes | Header word at `code+76` is the fragment colour-output mask (1, 15 for four targets, 0 for none), not a constant 1 | computed from the fragment outputs |
| Title and levels far too dark | The PC build only ships deferred-lighting variants with `_RENDER_PASS_ENABLED`; on D3D11 they read the G-buffer as textures `_UnityFBInputN`, on Vulkan the engine supplies subpass inputs and looks for texture parameters named `hlslcc_fbinput_N` | `glslfix.fuse` emits `subpassInput hlslcc_fbinput_N` + `subpassLoad` |

Tools added: `tools/probe.sh` + `tools/compat/Probe.cs` (draw the game's own materials into a float target and
report values; keyword state), `tools/shader-port/debug_overrides.json` (inject GLSL per shader: runtime
"printf" selected by a uniform or screen band), `tools/shot.sh`, `tools/keys.sh` (key events only while the
game has focus), `tools/push_bundles.sh`, `work/xref.py` / `work/armdis.py` (find and disassemble engine
code by string, with symbols). The device is reached over wireless adb (`ADB_SERIAL`, default in the scripts).

Also seen: the first launch after every install hangs in a synchronous bundle load
(`SingletonAddressablesSpawner.SpawnDatabase` -> `GetAssetBundleBlocking`); a second launch works.
About 24 FPS in the first level at native 2504x2256 with the GPU at 100%.

## 2026-11-17 (later): compute shaders

`tools/shader-port/compute.py` converts ComputeShader objects (D3D11 variant -> Vulkan variant); `retarget_data.py` calls it.

- Format taken from Unity's own data: `Internal-Skinning` in `unity default resources` carries D3D11 and Vulkan variants of the
  same kernels. The converter's resource tables for all 40 of its kernels are identical to Unity's.
- Vulkan variant: `targetRenderer` 21; kernel `code` is plain SPIR-V; `$Globals` is `CGlobals`; bind points are
  `set << 16 | binding` (constant buffers in set 1, everything else set 0); writable buffers carry `0x02000000`, writable
  textures `0x80000000`; an append buffer's counter sits at binding + 1 and is bound by the engine.
- HLSLcc needs more reflection than raster shaders: element size of structured buffers, counters, integer image types
  (`dxbc.declarations` reads them from the bytecode).
- Found on the way: structured buffers used by ordinary shaders were written without a name and never bound (the
  "Attempting to draw with missing bindings" warning). Fixed.
- The rain and volumetric patches are gone from `patches.txt`.
- State of volumetric lighting: the pass runs without errors, the chain kernel -> blur -> upscale -> composite and the tile
  binning are verified on the device. In the title scene and the first level its output is zero because every ray sample
  is in the main light's shadow (indoors), and volumetrics for additional lights are disabled by the game's quality setting.
  Whether that matches the PC picture is not verified. Rain is untested (no rainy scene reached yet).
- Run-time switches: `tools/urp.sh "info"`, `"vol=0"`, `"scale=0.7"`, `"<asset property>=<value>"`.

## 2026-11-18: sound (Wwise)

The game now drives Audiokinetic's own Android runtime with the unmodified Windows SoundBanks.

- **Runtime**: `libAkUnitySoundEngine.so` (Profile), `libMasteringSuite.so`, `libAkMotion.so` from the Wwise Unity
  integration 2024.1.13, installed with the Audiokinetic Launcher (free account) into the placeholder project
  `.cache/wwise-unity` (SDK at `C:\Audiokinetic\Wwise2024.1.13.9056`). Not redistributable, so not in the repo;
  `build_apk.sh` copies them (`WWISE_PLUGINS`, `WWISE_CONFIG=Release|Profile`). The stub library is gone.
- **Entry points**: the game's `AK.Wwise.Unity.API.dll` is the Windows build. SWIG numbers overloads per platform
  (Windows has extra wide-string overloads) and Windows passes UTF-16 strings. `tools/wwise/pinvoke_map.py` aligns the
  integration's Windows and Android PINVOKE sources; the patcher's `pinvoke` rule renames 29 entry points and
  narrows 94 string parameters. Nine Windows-only imports (device list, AVX, system audio objects) have no counterpart.
- **Banks**: loose files in `<ext files>/Audio/GeneratedSoundBanks/Windows/` (1.7 GB, pushed with adb, folders
  chmod 777). On Android `SetBasePath` means a folder inside the APK, so the map sends it to `AddBasePath`.
- **Other patches**: activity handed to the engine before `Init` (`tools/compat/Audio.cs`), plug-in path null,
  OS strings read as UTF-8, the Windows-only `uMaxSystemAudioObjects` setter dropped.
- **Seen on the Fold**: both plug-ins load, no bank or event errors, two OpenSL output streams (5.1.2 and stereo)
  run on the title screen and suspend when the app loses focus.
- Open: listen through gameplay (3D positioning, reverb, music transitions, voice-over); try `WWISE_CONFIG=Release`;
  the output is opened as 5.1.2 and downmixed by Android.

## 2026-11-18 (later): on-screen controls and controllers

Ported from SilksongAndroid's shell (`TouchControlsView`, `ControlsLayout`, `InGameControlsEditor`), reworked for a shooter.

- **A virtual gamepad, not key presses.** The overlay (`tools/apk/src/.../TouchControlsView.java`) writes buttons and
  sticks into a block of shared memory (`PadState.java`); `tools/compat/Pad.cs` reads it once a frame and feeds an
  InputSystem `Gamepad` it adds on first use. The game then uses its own controller bindings, prompts and menus.
  A tap shorter than a frame is latched so it is never lost.
- **Look** is not the right stick: finger travel is added in degrees inside `PlayerRotationBehaviour.ApplyGyro` (an
  empty method; new patcher action `call:`), scaled by the game's zoom multiplier. Any touch on empty screen turns
  the view, and so does a thumb sliding off a button it is holding (fire and aim with one thumb).
- **Playing or in a menu** is taken from the cursor: locked (`Cursor.lockState` setter redirected) and not asked for
  by a menu (`Utilities.EnableCursor` / `DisableCursor` prepended). Locked alone is wrong: in controller mode the
  game locks the cursor inside menus too. In menus only OK (A), Back (B) and Menu (Start) are shown and other
  touches go to the game.
- **Menus are tappable.** The game's UI module had mouse and pen bindings only; `tools/compat/TouchUi.cs` adds the
  touchscreen ones at run time. This was broken before, not by the overlay.
- **Editor**: hold the pencil (top centre). Drag to move, pinch or -/+ to resize, Hide/Show, Action (what a button
  does), + Add (incl. weapon number keys), opacity, look sensitivity, Reset, Cancel/Done. The game is paused while
  editing and comes back in its pause menu. Saved to `<ext files>/controls/user.json`; an extracted GameHub theme in
  `controls/theme/` is read if present (untested); an empty file `controls/off` disables the overlay.
- **Controllers** need nothing from the shell. Using one hides the overlay until the screen is touched. Checked with
  a simulated Xbox pad (`adb shell uinput`, numeric event codes; the labels are rejected on this Android): B closed
  the pause menu, the right stick turned the view. Unplugging it shows the game's "Controller disconnected" box,
  which on-screen Back closes.
- Not done: rumble (the game sends haptics through Wwise Motion; not checked), gyro aiming, a real controller,
  per-posture layouts for the folded screen, hiding the status bar (the overlay keeps clear of it instead).
- Build note: do not export `MSYS_NO_PATHCONV` around `build_game.sh` (it breaks the paths it hands to Python);
  it is only for adb commands.

## 2026-11-19: saves fixed, launcher with Steam Cloud saves

**Saves did not work at all** (profile settings did, save slots never): the game writes slots and
checkpoints with OdinSerializer, and the PC build of `OdinSerializer.dll` was compiled with
Reflection.Emit on (`EmitUtilities.CanEmit => true`). Under IL2CPP every slot save died in
`FormatterEmitter.EnsureRuntimeAssembly` (`DefineDynamicAssembly` -> PlatformNotSupportedException),
so no `save*.rsf` / `checkpoint*.rsf` was ever written. Two patches switch Odin to its own no-emit
paths (`get_CanEmit` -> false; `EmitIsIllegalForMember` -> true, which sends every
`EmitUtilities.Create*` to its reflection fallback). The data format is the same.
Checked on the Fold: the PC saves list in Load Game with their metadata and load into the level;
a New Game writes `checkpoint0.rsf` and Load Last Save reads it back; no Odin errors.

Saves live in `Application.persistentDataPath` = `<ext files>/Save/*.rsf` (profile, profile_backup,
save<N>, checkpoint<N>) and `<ext files>/Local/` (per-machine settings). On Windows:
`%USERPROFILE%/AppData/LocalLow/Fumi Games/MOUSE/Save` (Steam Auto-Cloud, root 12); in Steam
Cloud: `%WinAppDataLocalLow%Fumi Games/MOUSE/Save/<name>.rsf`. Windows saves load unchanged.

**Launcher** (`tools/apk/src/dev/mousedroid/launcher`, Java, no Gradle): the app icon now opens
`LauncherActivity` (process `:launcher`, survives the game's exit) with Play, Steam sign-in and
Steam Cloud saves. The game activity is unchanged and still startable directly (`deploy.sh`).
- Sign-in (`LoginActivity`): account name + password (approve in the Steam app, or type an
  emailed / authenticator code) or a QR code for the Steam app on another device. Only the refresh
  token is kept, AES-GCM with an Android Keystore key (`TokenStore`).
- Steam over JavaSteam 1.8.0 (`SteamSession`, `SteamCloud`), ported from SilksongAndroid's Kotlin
  launcher; file bodies over HttpURLConnection; Steam's zip-wrapped files handled both ways.
- Sync (`CloudSync`): per account, the launcher remembers each file's SHA-1 at the last agreement.
  Changed on one side only -> copied (or deleted) the other way; changed on both -> one dialog, keep
  Steam Cloud or keep this phone for the whole set. Steam's listing carries each file's SHA-1, so
  comparing downloads nothing. Phone files are copied to `<ext files>/SaveBackups/<time>/` (newest
  10 kept) before anything overwrites or deletes them. Only `Save/*.rsf` is synced, as on PC.
- Defaults: sync before Play, upload after the game exits (launcher resumes). "More…": replace the
  phone's saves with the cloud's, replace the cloud with the phone's, back up now.
- Log: logcat tag `MouseLauncher` and `<ext files>/launcher.log`.
- Libraries: `tools/apk/fetch_launcher_deps.sh` stages 39 jars in `.cache/launcher-deps` (copied
  from SilksongAndroid's Gradle output, else Maven Central); `build_apk.sh` dexes them once into
  `.cache/launcher-dex/<key>` (APK +30 MB of dex).
- Verified on the Fold: launcher and sign-in screens, JavaSteam connects and gets a QR challenge.
  Steam sign-in and a real cloud sync need the owner's account (pending).

## 2026-11-19: sprites (gun, enemies, HUD faces, pause book) and StretchAndSquash props fixed

Two converter bugs, both found with the new scene dump (`tools/scene.sh`, `tools/compat/Scene.cs`:
renderers near the camera or UI graphics, with materials, keywords and every property).

- **Packed sprites drew nothing or a dot pattern.** The gun, enemies, HUD portraits and the pause
  notebook are `PackedSprite(UI)Renderer`s: a `StructuredBuffer<uint> _CellStatus` (one uint per
  8x8 cell) plus a remap texture. Unity's parameters do not carry a structured buffer's element
  size, and for raster shaders the converter never took it from the bytecode, so HLSLcc invented
  an element of the wrong size (`uint[580]`) and every read past element 0 left the buffer.
  `dxbc.with_rdef` now fills stride and counter from the DXBC declarations for every shader.
  Buffer binds are also written with array size 1, as in Unity's own Vulkan programs.
- **Varying locations disagreed between stages** whenever the pixel shader reads only some of the
  vertex outputs (the typewriter's `Mouse/StretchAndSquash` sampled its texture with the normal;
  window glass and light shafts were affected too). HLSLcc clears its shared varying table when it
  starts a pixel shader, so the pixel stage must be translated first; `unityvk` now does that.
- `CONVERTER_VERSION` 10. Checked on the Fold in the zeppelin level: gun idle and firing, health
  portrait, pause notebook, typewriter, window light shafts. Enemies use the same shader path but
  were not looked at in a fight.
- Trap: `Unlit/SH_PackedSpriteUI` exists in `data.unity3d` and again in a bundle, and the game
  uses the bundle's copy. After a converter change always rebuild and push the bundles too
  (`ONLY_SHADER_BUNDLES=1 retarget_bundles.py`, `tools/push_bundles.sh`), or a fix looks like it
  did nothing. `work/findshader.py <shader name>` lists a shader's passes and cache folders.
- `tools/tap.sh x y [ms]` taps only while the game has focus; `build_game.sh` now stops when the
  compat library fails to compile (it used to continue with the old one).

## 2026-11-19: full screen, and a Resolution setting that fits the phone

- **Status bar over the game.** Unity's player only hides the status bar when the APK's manifest
  says `unity.launch-fullscreen` (application meta-data); ours did not, so the player kept showing
  it. Added, and `MouseActivity.fullScreen()` hides the system bars itself (immersive, bars come
  back for a moment on an edge swipe), again on focus/resume and whenever the bars turn up.
- **Resolution / Window Mode** (`tools/compat/ScreenCompat.cs`, `redirect` rules in `patches.txt`).
  The game listed 16:9 desktop sizes, which Android stretches over the screen, and a window mode
  other than full screen brought the system bars back. Its `Screen` calls now go to ScreenCompat:
  the list is the screen's own shape at 40-100 % (Fold: 1002 x 902 ... 2504 x 2256), any other
  requested size maps to the entry with the nearest pixel count, the real mode is always full
  screen, and Window Mode is only remembered. The chosen scale is applied again when the screen
  size changes (fold / unfold) - not tested, the phone was not folded.
- The shell reports the real screen size to the game (`PadState` offset 40: the player view's size).
- Patcher: a `redirect` target may have overloads (matched by parameter types).
  `UnityEngine.Device.Screen.mainWindowDisplayInfo` is redirected as well: it was what left
  Window Mode stuck on "Loading...".
- `IsUltraWide` is patched to false (every phone is wider than 16:9, and the game refuses such
  sizes unless ultrawide support is on); `AppendStandardResolutionsWithinBounds` is emptied.
- Checked on the Fold (unfolded): no status bar at title, menu and settings; list shown; applying
  1002 x 902 changed the surface buffer (GPU 60 % -> 31 %), declining the confirmation restored it.

- **Menus by finger: lists jumped to the top and fought a drag.** The game has mouse navigation
  and controller navigation; in the second, every frame something must be selected and the list
  scrolls to it. A touchscreen is not a device the game knows, so after any on-screen gamepad
  button it stayed in controller navigation: a tap on a setting's arrow lost the selection, the
  first row was re-selected and the page scrolled to the top. `TouchUi.Tick` now calls
  `InputManager.SetMouseNavigationEnabled(true)` (reflection) on each touch the game sees; the
  next gamepad button switches back. Checked in Settings > Graphics: drag scrolls and stays,
  changing Graphics Preset keeps the position. Side effect: the game's pen cursor is drawn where
  the finger last was.

- **UI pushed off a squarish screen** (gun, pause notebook, compass, HUD corners): the canvases are
  16:9 layouts scaled with the screen's height, so on anything narrower they are narrower than
  their layout. `tools/compat/UiFit.cs`: a canvas whose reference shape is wider than the screen
  scales with the width instead (decided per canvas, four times a second, hidden canvases too;
  the game's own writes of `matchWidthOrHeight` are redirected). Screens 16:9 or wider keep the
  game's values. The gun's canvas (`GUI_WeaponController/Base`) is also moved down so the arm
  still leaves through the bottom edge. Cost: on the unfolded Fold the UI and the gun are about
  78 % of their former size. Checked: title, main menu, gameplay HUD, pause notebook.
  - Follow-up: the flash on being hit covered only a 16:9 band at the bottom. It is
    `GUI_WeaponController/Base/BlinkLight`, stretched inside the gun's frame, and went down with
    it; its top edge is now raised by the same spare height. `GUI_FullScreenEffects/UiOverlays`
    (hot pepper, spinach, final boss) is a fixed 800 x 450 frame too and is made as tall as its
    canvas (the art is stretched vertically, not cropped).

## 2026-11-19 (later): half-folded mode

Ported from SilksongAndroid (`FoldInfo`, `TabletopMode`, `TabletopGeometry` in `tools/apk/src/.../shell`).
Hold the phone half open like a laptop: the game takes the part of the window above the fold, the
on-screen controls the part below it. Opened flat, the game has the whole screen again.

- **What differs from Silksong**: there is no dual-screen menu to put under the fold, so no virtual
  display and no panel. The lower half is the controller: buttons, the move stick, and the rest of it
  turns the view like any empty screen.
- **Fold and posture** come from the window extensions library (`<uses-library
  androidx.window.extensions>`, optional, reached by reflection); hinge-angle sensor as fallback. The
  upright path for passport-shaped foldables and flips (landscape lock lifted while half open) is ported
  as it was, and not tested: the Fold's fold already runs across the landscape window.
- **Game side**: nothing new. The player's view is resized, `PadState.view` reports it, and
  `ScreenCompat.Follow` applies the chosen resolution scale to the new shape (this is also the first
  test of that path: 2504 x 2256 <-> 2504 x 1128, no stretching).
- **Controls**: a second profile, `tabletop`, in `user.json` (`profiles.normal` / `profiles.tabletop`).
  Its default is the normal layout squeezed into the area under the fold; the in-game editor edits
  whichever profile is in use and draws the fold. A floating stick's range stays under the fold; in a
  menu a touch under the fold that hits no button is dropped.
- **Launcher**: "Half-folded mode" box (pref `tabletop`, on by default).
- **Testing without folding**: `adb shell cmd device_state state 2` (HALF_OPENED; `print-states` lists
  them), `... state reset` to undo. Or `echo 1 > <ext files>/tabletop_force` (0 = flat, delete = the
  device's own posture), read once a second. Log tags `MouseTabletop`, `MouseFold`.
- Checked on the Fold with the device state forced: title, main menu (taps land), gameplay, look by
  dragging under the fold, back to flat. Not checked: the editor while half folded, the launcher box,
  a real fold by hand.

## 2026-11-19 (later still): Lossless Scaling frame generation

Shows 2, 3 or 4 frames for every frame the game renders. Modelled on `D:\Games\Bloodborne-Android`
(`docs/ANDROID_LSFG.md` there): the same engine, and the same rule that Lossless Scaling itself is
never in the APK.

- **Lossless.dll is the player's own.** The launcher's "Frame generation" card has "Choose
  Lossless.dll…" (the system file picker); the file is checked (a Windows DLL, at most 64 MB) and
  copied to `<files>/framegen/Lossless.dll` (private storage). "Remove" deletes that copy. There is
  no Steam download of it here (Bloodborne has one); only the picker.
- **Settings** (launcher prefs, read when the game starts): `fg_multiplier` 0/2/3/4, `fg_flow`
  25-100, `fg_performance`, `fg_fp16`. Off by default. A change needs a restart of the game
  (Bloodborne applies them live; not done here).
- **Engine**: Bloodframe, `libbloodframe.so` (github.com/ducvd89/bloodframe, MIT, lsfg-vk 1.0 by
  PancakeTAS via GameNative's fork), built by `tools/framegen/build_framegen.sh` at the commit
  Bloodborne pins (50d1e31); source and build tree are in `.cache`. It reads the shaders out of
  Lossless.dll at run time. Its licence ships in the APK (`assets/licenses`).
- **Host side**: `tools/framegen/mousefg.cpp` -> `libmousefg.so`. Bloodborne calls the engine from
  its own renderer; Unity's is closed, so this gets in between:
  - `FrameGen.start` (before `super.onCreate`) loads libunity.so early and patches the `dlsym`
    slot of its GOT. Unity takes Vulkan from libvulkan.so with dlsym, and asks for functions
    through `vkGetInstanceProcAddr` / `vkGetDeviceProcAddr` as well: all three hand out the wrappers.
  - device creation adds the AHardwareBuffer and sync-file extensions; swapchain creation adds
    images (`+ 2*(multiplier-1) + 1`), transfer usage, and forces FIFO.
  - `vkQueuePresentKHR`: the frame is copied into one of two shared AHardwareBuffers, the engine
    generates on its own VkDevice, each generated frame is copied into a swapchain image of its
    own, and a pacer thread presents them and then the real frame, evenly spaced, each generated
    frame when the GPU has it. Queue access is serialised with Unity's (submit / wait-idle hooks).
  - RGBA8 swapchains (this game: format 43, sRGB) are copied byte for byte, so the engine sees
    the gamma-encoded picture; any other format would go through RGBA16F with a blit (not exercised).
- **Traps found on the Fold**:
  - Unity makes a Vulkan instance to look at the GPU, destroys it and makes another: a kept
    handle of the first crashes inside the loader.
  - Android fails an acquire beyond the swapchain's limit of images that are out at once
    ("attempting to exceed the max dequeued buffer count") instead of waiting, and Unity then
    crashes in `OnscreenSwapChain::AcquireNextImage`. Every acquire (Unity's is hooked too) waits
    until the pacer has given enough images back.
- **Measured on the Fold** (Adreno, system driver, FP16 shaders from the dll, 2504 x 2256):
  title screen 30 -> 30 + 30 (2x) and 30 + 90 (4x, a frame every 8.3 ms); in the first level
  ~23 + 23 (2x) with the GPU at 100 %. Off: nothing is loaded or hooked. A screen recording in the
  level had ~49 different frames a second, and the in-between frames looked right (the usual
  ghosting on fast motion). Leaving the game and coming back works (the context is kept).
- **Log**: tag `MouseFG` (state, and every 5 s the real / generated rates and the spacing of the
  frames); `bb_lsfg` is the engine. The launcher shows the last run's line (`<files>/framegen/status`).
- **Test tool**: `tools/ui.sh` lists what is on the phone's screen as text and taps a view by its
  text (launcher, file picker).
- Not checked: 3x; the quality model and FP32; a fold / unfold while it runs; a picked file that is
  not a DLL; "Remove"; other phones (Mali, older Adreno). There is no FPS limit matched to the
  screen: at ~23 FPS the 46 frames a second do not divide 120 Hz evenly, and the game's real rate
  drops a little (30 -> ~28 on the title screen) because the engine shares the GPU.

## 2026-11-19 (evening): game files and Lossless.dll from Steam, or a chosen folder

First stage of "no game in the APK" as in `D:\Games\SilksongAndroid`: the launcher can now get the
player's own files onto the phone. **It does not build the game from them yet** (see the stages
below): the game still runs from what the PC pipeline pushed.

- `launcher/SteamDepot.java`: downloads files of an app the signed-in account owns from Steam's
  content servers (JavaSteam's `cdn.Client`, as Bloodborne's `SteamDllDialog`, not the
  `javasteam-depotdownloader` artifact Silksong uses). 8 chunks in flight, 16 files open, written
  to `<name>.part` and renamed when whole; a rerun recognises every chunk already there by its
  SHA-1, so a 4 GB file resumes mid-way. Free space is checked first. Needs `zstd-jni` (jar + .so,
  staged by `fetch_launcher_deps.sh`).
- **Game files card** (`GameCard`, `GameFiles`): "Download from Steam" (app 2416450, depot 2416451,
  the Windows build, ~10 GB) into `<ext files>/depot`, with progress, stop / resume and delete; or
  "Choose folder…" for a copy of `steamapps/common/MOUSE`. The folder is used in place and only
  read; it needs "All files access" (`MANAGE_EXTERNAL_STORAGE`, asked for at that moment) because
  the APK targets SDK 33. Validation says what is wrong (the parent folder, `MOUSE_Data` itself,
  a broken copy).
- **Lossless.dll**: "Get from Steam" on the frame generation card downloads that one file from
  Lossless Scaling (app 993090) with the same sign-in; "Choose file…" is still there.
- Checked on the Fold: both cards, the folder route with a stand-in folder (wrong folder, right
  folder, incomplete copy), and that the Steam buttons open the sign-in when signed out.
  **Not run: any real Steam download** (it needs the account's sign-in on the phone).

### What "build on the phone" still needs (SilksongAndroid's SetupActivity, plus MOUSE's extras)

(The list as it stood that evening. Since done: 1 to 3 in stages B1 and B2, 6 in B3, 4 in stage D;
5 was decided as "the player supplies them", with a silent stand-in until then.)

1. Unity 6000.3.13 player and il2cpp fetched on the phone (Silksong: `UnityFetcher`, 6000.0.50 pins).
2. A compiler on the phone: Termux clang + NDK sysroot (`ToolchainFetcher`). Silksong can execute
   them only because it targets SDK 28; this APK targets 33.
3. .NET on the phone (Mono hosted in a service) for il2cpp, Roslyn, the IL patcher; then the
   2151-unit native compile (Silksong: ~17 min for 1550).
4. MOUSE only: the shader conversion (HLSLcc + glslang built for arm64, and the Python around it
   ported: there is no Python on the phone), the 4 GB `data.unity3d` and 1255 bundles rewritten
   (~10 GB more free space), catalog and CRC fixes, native stubs.
5. MOUSE only: Wwise's Android libraries are Audiokinetic's and cannot be downloaded by the app
   or shipped. Needs a decision: no sound, or the player supplies them.
6. Launching from the built files (Silksong's `UnityDex` graft and `GameActivity` redirects; partly
   here already in `MouseActivity`).

## 2026-11-19 (night): on-phone build, stage B1: compiler, .NET and Unity on the phone

The foundation of "build on the phone", ported from SilksongAndroid's Kotlin launcher and checked
on the Fold. **Nothing is built from it yet**, and Play is unchanged: the game still runs from
what the PC built (title screen re-checked after this stage).

- **Kotlin without Gradle.** `build_apk.sh` runs the Kotlin 2.1.0 compiler by hand after javac
  (`java -cp <compiler jars> ...K2JVMCompiler -no-stdlib`, the jars from this PC's Gradle cache,
  nothing downloaded; it stops with a clear message when they are missing). Sources:
  `tools/apk/src-kt/dev/mousedroid/build/` (package `dev.mousedroid.build`). Kotlin calls Java
  (`LauncherLog`); Java reaches Kotlin by class name only. +10 s per APK build.
- **"Build on this phone (experimental)"** on the launcher opens `BuildActivity` (progress line,
  bar, scrolling log, Start / Stop) over `BuildRun`, which runs the stages below in order and skips
  the ones already done. Log lines also go to logcat / `launcher.log` with the prefix `build:`.
- **Compiler** (`Toolchain.kt`, `ToolchainFetcher.kt`): Termux's clang 21.1.8 / lld / libc++ (14
  .debs, each checked against the repository index's SHA-256) and the NDK r27c sysroot (ranged
  reads out of Google's zip), into `<files>/toolchain` (private storage: the only kind Android
  executes from, and only because the APK targets SDK 28). On the Fold: 20 s, 523 MB; the exec
  probe passes and the test library (`verify/libprobe.so`, arm64, libc++ + liblog) builds.
- **.NET** (`MonoRuntime.kt`, `MonoService.kt`, `MonoBridge.kt`, `tools/apk/mono/monojni.c`):
  Microsoft's Mono runtime for android-arm64 9.0.16, hosted through JNI in the builder processes
  `:builder` / `:builder2` (one program per process, alternating). `tools/apk/fetch_mono_runtime.sh`
  stages it in `.cache/mono-runtime` from SilksongAndroid's Gradle output (nupkg sha256
  `60fb0433…1100`); the APK carries 9 `.so`, `libmonojni.so`, the class library as
  `assets/mono-bcl` (171 files, unpacked once to `<files>/mono-bcl`) and the crypto jar (APK +28 MB).
  Checked by running Unity's `il2cpp.dll --help` under it: exit 0, 60 lines back, 0.4 s.
  - **Trap, fixed here and not in Silksong:** the Android class library sends `Console.Out` /
    `Console.Error` to logcat (tag `DOTNET`), not to stdout, so a program's output never reached
    the launcher (exit 0, nothing said). `monojni.c` answers the one P/Invoke behind it
    (`liblog` `__android_log_print`) through the runtime's `PINVOKE_OVERRIDE` property and writes
    each line to stdout as well, so what a tool prints (il2cpp here; a compiler's errors later) comes back.
- **Unity 6000.3.13f1** (`UnityFetcher.kt`, changeset `8c4f11e4fb20`), into `<ext files>/unity`,
  laid out like the PC's `.cache/unity-6000.3.13f1`:
  - `editor/Editor/Data/il2cpp` and `.../MonoBleedingEdge/lib/mono/unityaot-linux` **with
    `Facades`**, streamed out of `LinuxEditorInstaller/Unity-6000.3.13f1.tar.xz` (4.49 GB); the
    transfer stops after 263 MB. 36 s, 128 MB kept. Pinned by SHA-256: `il2cpp.dll`
    `372c5d1a…9d7c`, `il2cpp-config.h` `ff94b7cb…fbe7`, `mscorlib.dll` `318b78ec…990a`,
    `Facades/netstandard.dll` `6c69dfd6…c811`.
  - `packages/com.unity.inputsystem` 1.19.0 (tgz sha256 `4a08d3d4…389c`, 16,115,857 bytes). 1 s.
  - `android/`: the Android module exists for this version as a Windows installer program or a
    macOS `.pkg` (no Linux archive: 404); the `.pkg` is used (xar > gzip > cpio, plain Java).
    2,097,519,884 bytes, MD5 `e8e1c18a4a5ddea1d11f9d4ec4b80d2e` (Unity's ETag). The wanted files
    end 1.5 GB into its single gzip stream, so the whole file is downloaded (resumes with a range
    request after a drop), checked, and deleted after unpacking only
    `Variations/il2cpp/Release/{Libs,StaticLibs}/arm64-v8a`, `Release/Classes`,
    `Variations/il2cpp/Managed` and `Source` (146 MB; `libunity.so` `54392cb6…a379`, `baselib.a`
    `cd8a347c…dc86` checked). About 2.5 min on the Fold's Wi-Fi.
  - Whole Unity fetch: 3 min 11 s, 302 MB kept. Key files compared with the PC's copy: same hashes,
    same counts (142 Facades, 154 Managed).
- **Found on the way:** aapt2 on Windows wrote assets in subfolders with a backslash in the name
  (`assets/licenses\x`), which Android cannot open; assets are now added with `jar --update`.
- **Not exercised:** Stop in the middle of a download, a dropped connection (the resume path), a
  phone with little memory (the runtime's memory budget is ported, untested), other phones.
- **Next stage finds:** `Toolchain.exec` / `Toolchain.targetFlags` (clang with the NDK sysroot),
  `MonoRuntime.exec(context, dll, args, cwd)` (output and exit code back; `Budget` for il2cpp),
  `UnityFetcher.il2cppDll / classLibrary / androidDir / packageDir / engineLibs`. Still to do:
  stage assemblies (class library + Facades + Android `Managed` + the game's), compile the Input
  System and the compat assembly (Roslyn is not fetched yet: Silksong takes it from the editor
  archive's `DotNetSdkRoslyn`), run the IL patcher under Mono, il2cpp convert, the native compile
  (`tools/ondevice/build-il2cpp.sh`), and load `libil2cpp.so` / `libunity.so` / `classes.jar` from
  app storage instead of the APK.

## 2026-11-19 (late night): on-phone build, stage B2: the game's code built on the phone

"Build on this phone" now carries on after the foundation: it builds the game's **code** from the
player's own game files, the way `tools/build_game.sh` does on the PC, installs the result in app
storage, and Play starts the game from it. Checked on the Fold: title screen and main menu with the
phone-built `libil2cpp.so`, sound running. **The game's data is not built on the phone yet**
(`data.apk`, the bundles and the sound banks are still what the PC pushed), and the APK still
carries the PC-built code, which is what runs when no phone build is installed.

New stages in `BuildRun` (each skipped when its result is current), with times on the Fold:

| Stage | Code | Result |
| --- | --- | --- |
| Game assemblies | `GameFiles.managedDir` | `MOUSE_Data/Managed` of the chosen folder or the download; only that folder is needed (28 MB, 175 dlls). Without it the build stops with "the game's files are not on this phone yet…" |
| C# compiler | `PackageCompiler.stageRoslyn` | Roslyn 4.12.0 from nuget.org, 5 files, 9.6 MB, each pinned by SHA-256. 3 s |
| Input System | `PackageCompiler.compileInputSystem` | port of `build_inputsystem.py`. 2 s; **byte-identical** to the PC's dll (1,082,368 bytes) |
| Compat | `PackageCompiler.compileCompat` | `tools/compat/*.cs` ship as `assets/ondevice/compat`. 1 s; byte-identical to the PC's (35,840 bytes) |
| Stage + patch | `Il2cppConverter` | 409 assemblies (72 class library, 142 facades, 77 engine, 117 game, 1 rebuilt, 1 ours), as on the PC; `MousePatcher.dll` under Mono, 30 changes, 2 s. Patched `Mouse.dll`, `AK.Wwise.Unity.API.dll`, `OdinSerializer.dll` byte-identical to the PC's |
| IL -> C++ | `Il2cppConverter.convert` | the PC's `il2cpp.rsp` arguments, 8 cores, no memory limit needed: **3 min 42 s**, 1,745 files (1.7 GB), metadata 36,187,040 bytes (same size as the PC's, different bytes) |
| Native compile | `NativeBuild` + `tools/ondevice/build-il2cpp.sh` | 2,153 translation units, 8 at a time: **15 min 36 s cold** (generated C++ 812 s, generated C 26 s, runtime 46 s, link 9 s); 62 s when nothing changed; `libil2cpp.so` 380,731,384 bytes (not stripped), the same size on both builds |
| Install | `BuildInstallation` | `<files>/pkg/lib/arm64/libil2cpp.so`, `<files>/pkg/il2cpp/{Metadata,Resources}`, marker `<files>/pkg/.built` written last |

Working files: `<ext files>/build` (`asm`, `packages`, `roslyn`, `cpp`, `data`, `obj`, logs:
`inputsystem.log`, `compat.log`, `patch.log`, `convert.log`, `compile.log`, `err.log`), 2.9 GB in all
(sources 1.7 GB, objects 0.8 GB, the library 0.4 GB), and 0.4 GB more in `<files>/pkg` once installed.
A first build of the code alone is about 19.5 min on the Fold; the foundation before it 3.5 min.

- **What decides "already done"**: the conversion records a signature of its inputs (the game's
  assembly names and sizes, the two compiled dlls by content, the patcher with its rules and map,
  il2cpp) in `cpp.done`; the library (`libil2cpp.so.from`) and the installation (`.built`) carry
  the same signature. A changed patch or Compat source in a new APK reconverts; the native
  compile then rebuilds only the units whose text changed (the script hashes them).
- **The Wwise entry-point map** (`ak_pinvoke_map.txt`, 1,330 lines of function names) is made
  by `build_apk.sh` from the integration's C# sources and shipped as an asset beside
  `patches.txt`; the sources stay on the PC. The patcher's `pinvoke` rule is pointed at it on the
  phone (its path in `patches.txt` is relative to the PC's tree).
- **Traps found**:
  - csc names the assembly after the output file: compiling to `Unity.InputSystem.dll.new`
    lost the engine's `InternalsVisibleTo("Unity.InputSystem")` (20 errors, CS0122).
  - **`Il2CppInvokerTable.cpp` cannot be optimised on a phone**: 48 MB, 58,000 small functions.
    At -O1 or -O2 clang holds over 4 GB for it in so many blocks that the process reaches the
    kernel's limit of 65,530 memory mappings and dies ("mprotect failed on atexit array: Out
    of memory"; 30 s alone, 12 minutes inside a full build). The script compiles any generated
    C++ file over 16 MB at -O0 without the precompiled header (10 s, 0.8 GB). The PC build
    optimises it; the cost here is a few instructions per call from the engine into game code.
  - The script sized its job count from the memory free at that moment, right after il2cpp
    ended: 4 of 8 cores. Phones in the roomy memory tier now get `BUILD_JOBS` = all cores.
  - An interrupted or failed native compile starts again from nothing (the script writes its
    list of finished objects only at the end, as Silksong's does).
- **Starting the game from it** (`shell/MouseActivity.java`, `stageCode`):
  - Unity loads `libil2cpp.so` twice over: its loader (libmain) opens
    `<nativeLibraryDir>/libil2cpp.so` and runs its `JNI_OnLoad`, and the engine then asks
    `findLibrary("il2cpp")` for the one it calls into. Putting the phone's folder first in the
    class loader's list alone left **both copies loaded** (the APK's initialised, the phone's
    used). So a folder `<files>/nativelibs` is made on every start: a link to each library of
    the APK, with the phone-built `libil2cpp.so` and the player's Wwise libraries
    (`<files>/wwise`) in place of their namesakes; `nativeLibraryDir` and the front of the class
    loader's list both say that folder. Checked in `/proc/<pid>/maps`: one copy of each, from
    app storage; `libunity.so` / `libmain.so` from the APK.
  - **il2cpp metadata**: the engine does not read it from `data.apk` at run time. It unpacks
    `assets/bin/Data/Managed/{Metadata,Resources}` to `<ext files>/il2cpp` whenever
    `il2cpp/unity.ver` differs from `assets/bin/Data/unity_app_guid` in `data.apk`, and reads
    the unpacked files. With a phone build, `MouseActivity` copies that build's metadata into
    the folder and writes `unity.ver` = data.apk's id (plus `.phone-build`, which build it
    holds), so nothing in the 4 GB `data.apk` is rewritten. Without a phone build, a folder in
    that state loses `unity.ver` and the engine unpacks the PC's metadata again.
  - Without a phone build and without imported Wwise libraries nothing of this runs.
- **Way back**: "Go back to the code in the app" on the build screen removes the installed
  build (the working files stay, so building again is quick).
- **Checked on the Fold**: (1) phone build installed: log `findLibrary("il2cpp") ->
  /data/user/0/dev.mousedroid/files/pkg/lib/arm64/libil2cpp.so`, title screen and main menu
  (`work/b2_play2_s.png`, `b2_play4_s.png`), two started OpenSL players for the game's pid in
  `dumpsys audio`; (2) build removed: the APK's `libil2cpp.so`, PC metadata unpacked again,
  title screen, sound; (3) build removed and `<files>/wwise` moved away: every library from the
  APK, title screen, sound (the state before this stage).
- **Not done: an APK with no game or engine code in it** (`NO_GAME=1`). It needs, as in
  SilksongAndroid: an activity base class of our own in place of Unity's
  `UnityPlayerActivity.java` (Silksong's `PlayerActivity`), Unity's `classes.jar` dexed on the
  phone with a shipped d8 and grafted into the class loader from an `Application` class
  (`UnityDex.kt`), `libunity.so` / `libmain.so` copied from `<ext files>/unity` into app storage
  (the `nativelibs` folder above already takes libraries from anywhere), and the launcher
  refusing Play until a build exists.
- **Not exercised**: Stop during the conversion or compile; a phone with less memory (the
  conversion's retry with a smaller budget is ported, untested); gameplay beyond the main menu
  on the phone-built code; a real game folder from the launcher's card (the test used
  `Managed` pushed with adb to `<ext files>/depot/MOUSE_Data/Managed`).
- **For the next stage (data on the phone)**: the code half leaves `<ext files>/build/data`
  (metadata, Resources) and the installed pair in `<files>/pkg`; the data half has to produce
  `data.apk` with `ScriptingAssemblies.json` / `RuntimeInitializeOnLoads.json` naming
  `MouseDroid.Compat` (`make_data.py`), and may write its own `unity_app_guid`: `MouseActivity`
  follows whatever id `data.apk` carries. Once the phone assembles `data.apk` itself it can put
  the phone's metadata inside and the `unity.ver` handling becomes a no-op. .NET tools run with
  `MonoRuntime.exec` (the patcher shows the pattern: assets -> `<ext files>/build/<tool>`, run,
  log to a file); `GameFiles.current` is the full game folder, `GameFiles.managedDir` only the code.

## 2026-11-19 (later that night): on-phone build, stage B3: an APK with no game, engine or Wwise in it

`NO_GAME=1 bash tools/apk/build_apk.sh - work/stubs build/MouseDroid-nogame.apk` makes a second
kind of APK: **68 MB instead of 356 MB**, with no `libil2cpp.so`, no `libunity.so` / `libmain.so`,
no Wwise library and no class of Unity's in its dex. Installed over the usual APK on the Fold
(app data kept), "Build on this phone" fills in what is missing in 4 s and Play reaches the title
screen with sound. The usual build (no switch) is unchanged in what it packs and still plays.
**The game's data is still the PC's** (`data.apk`, bundles, banks), as before.

- **Where the code comes from in that APK** (`shell/GameCode.java` knows the places):
  | What | From | To |
  | --- | --- | --- |
  | game code | stage B2 | `<files>/pkg/lib/arm64/libil2cpp.so` + `.built` |
  | `libunity.so`, `libmain.so` | `<ext files>/unity/android/.../Libs/arm64-v8a` | `<files>/engine` (`build/EngineInstall.kt`, marker `.staged` written last) |
  | Unity's Java classes | `<ext files>/unity/android/.../Classes/classes.jar` | `<files>/unity-dex/classes.jar`, dex (`build/UnityDex.kt`) |
  | Wwise | the player (`launcher/WwiseFiles`) | `<files>/wwise` |
- **Unity's Java classes** (ported from SilksongAndroid's `UnityDex.kt` / `SilksongApp.kt`): the
  APK carries d8 dexed by itself as `assets/d8.zip` (3.6 MB, made by `build_apk.sh` from the
  SDK's `build-tools/36.0.0/lib/d8.jar`, cached in `.cache/d8dex`; Apache-2.0, notice in
  `assets/licenses`). The build screen runs it in-process on `classes.jar`: 4 s, 76 KB. The
  Application class `build/MouseApp.kt` (named only in the NO_GAME manifest) grafts the result
  into the app's class loader in `attachBaseContext`, in the game's process only.
- **The activity's base class**: `MouseActivity` now extends `dev.mousedroid.shell.PlayerBase`,
  of which there are two (`tools/apk/base/`): `apk-engine` is an empty class over Unity's
  `UnityPlayerActivity` (compiled in from the Unity module as before); `phone-engine` is an
  activity of our own against the player's public interface (Silksong's `PlayerActivity`, with
  the three interfaces Unity 6000.3's activity carries). `build_apk.sh` picks one; for NO_GAME
  `classes.jar` goes to d8 as `--lib` instead of as input.
- **`MouseActivity.stageCode`**: the `nativelibs` folder of links also takes `libunity.so` /
  `libmain.so` from `<files>/engine` when the APK has none. Nothing changes for the usual APK
  (it has the engine, so `<files>/engine` is ignored even when it is there).
- **Build screen**: two new stages right after the Unity fetch, only in the NO_GAME APK
  ("Unity's engine libraries", "Unity's Java classes"), each skipped when current. "Go back to
  the code in the app" is hidden there (no code to go back to).
- **Launcher**: Play in the NO_GAME APK asks `GameCode.missing` first; when something is
  missing a dialog says what and how to get it, with "Open the build screen". Seen on the Fold
  ("Unity's engine is not installed on this phone yet").
- **Silent start without Wwise**. Checked what happens with no sound library at all (NO_GAME
  APK, `<files>/wwise` moved away): the title screen still comes up, but the log fills with
  `DllNotFoundException: Unable to load DLL 'AkUnitySoundEngine'` (122 in the first 50 s, one
  per sound call). So the NO_GAME APK carries `libmousesilent.so`
  (`tools/stubs/gen_silent_wwise.py`): 1,345 entry points that return zero, the names taken
  from the entry-point map plus `EXTRA`, soname `libAkUnitySoundEngine.so`. When there is no
  Wwise in the APK nor in `<files>/wwise`, `MouseActivity` links it in under the engine's name
  and loads it. With it: title screen, **one** exception (`NullReferenceException` in
  `AkCommonUserSettings.CopyTo`, out of `AkInitializer.OnEnable`: the integration's own "no
  sound engine" path), no audio players, no `DllNotFoundException`. `<files>/wwise` was put back.
- **Checked on the Fold** (NO_GAME APK over the usual one, `adb install -r`):
  - build screen: "Done in 4 s", the 15-minute compile not redone;
  - title screen `work/b3_nogame_play1_s.png`; `/proc/<pid>/maps` (`work/b3_nogame_maps.txt`):
    `files/engine/libunity.so`, `files/engine/libmain.so`, `files/pkg/lib/arm64/libil2cpp.so`,
    `files/wwise/{libAkUnitySoundEngine,libMasteringSuite,libAkMotion}.so`; from the APK only
    our own (`libmousediag`, the Steam / DLSS / GameBar stubs); two started OpenSL players;
  - `dexdump` of the NO_GAME APK's five dex files: 19,286 classes, **0 in `com.unity3d`**, 0 in
    `bitter` (the usual APK: 198 in `com.unity3d`); its `lib/` has 28 files: our stubs, Mono, zstd-jni,
    `libbloodframe` / `libmousefg`, `libmousediag`, `libmonojni`, `libmousesilent`;
  - then the usual APK rebuilt with the changed script and installed again: same list of
    libraries and assets as before the change (only `classes.dex` / `classes2.dex` grew by the
    new classes), title screen (`work/b3_default_play_s.png`), `libunity` / `libmain` from the
    APK, `libil2cpp` and Wwise from app storage, two started players.
- **State of the Fold now**: the usual APK (`build/MouseDroid-dev.apk`, 355,585,948 bytes), the
  phone build in `<files>/pkg`, Wwise in `<files>/wwise`, and from this stage `<files>/engine`
  and `<files>/unity-dex` (unused by the usual APK, ready for the NO_GAME one).
- **Not done / not exercised**: the NO_GAME APK on a phone with nothing on it (first install,
  whole fetch and build from zero); Silksong's `UnityDex.repair` (rebuild the dex when it turns
  out not to load) is not ported; starting `MouseActivity` directly (adb, `deploy.sh`) in the
  NO_GAME APK before a build crashes with a missing class, only the launcher's Play is guarded;
  gameplay beyond the title screen with the silent stand-in; the NO_GAME APK still ships the
  port's own patch rules and the Wwise entry-point map (function names) as before.

## 2026-11-19: on-phone build, stage D: the game's data built on the phone

"Build on this phone" now also makes the game's **data** from the player's own game files:
`data.unity3d` and the 1,255 bundles converted for Android / Vulkan, `data.apk` put together, the
sound banks copied. With stages B1 to B3 the NO_GAME APK needs nothing from a PC any more. Checked
on the Fold: the phone's `data.unity3d` and every bundle are **byte-identical** to the PC
pipeline's, `data.apk` differs only in the two entries that belong to the phone-built code, and
Play reaches the title screen and the main menu on it, with sound. About **15 minutes** for the
data the first time (the code before it 19.5 min, the downloads 3.5 min).

**How.** The PC's own Python tools run on the phone as they are, not a port of them:

| Piece | Where | Notes |
| --- | --- | --- |
| Python 3.14.10 | `ToolchainFetcher.fetchPython`: Termux's `python`, `libandroid-posix-semaphore`, `libandroid-support`, `libbz2`, `libexpat`, into `<files>/toolchain` beside the compiler (it shares its libffi, zlib, liblzma) | 2 s, +30 MB; each .deb checked against the index's SHA-256; proven by importing what the tools import (`python-ok 3.14.10 android`). No openssl: hashlib has its own SHA-1 / MD5. The PC's venv is 3.14 too |
| The tools | `assets/ondevice/pytools.zip` (0.7 MB), made by `tools/ondevice/pack_pytools.py`: `tools/shader-port`, `tools/data-port`, `make_data.py` + `patch_catalog_inplace.py`, and from the PC's venv UnityPy 1.25.4 with attrs, fsspec, tpk_ar (MIT / BSD, licences inside) without their compiled helpers | The zip is the same bytes for the same files (sorted, fixed dates): its hash names the tools in every result's note. Unpacked to `<files>/pytools` |
| Stand-ins | `tools/ondevice/pyshim`: `lz4` (ctypes over liblz4), `brotli`, `PIL` (imported by UnityPy, never used here) | UnityPy's C helper has a pure-Python fallback of its own |
| Native half | `tools/shader-port/native/build_android.sh` (run by `build_apk.sh`, cached in `.cache/unityvk-android`): `libunityvk.so` = `unityvk.cpp` with HLSLcc + glslang as an arm64 program (3.5 MB; named like a library so Android unpacks it), `libmouselz4.so` = LZ4 **1.9.4** (120 KB; the version inside the PC's python-lz4, cloned at the tag into `.cache/src/lz4`, commit pinned) | In both kinds of APK. Licences in `assets/licenses` |
| Unity | `UnityFetcher` now also keeps `Data/Resources/unity default resources` (goes into `data.apk`) | A phone that fetched Unity before this fetches the Android module once more (51 s here) |
| The stage | `build/DataBuild.kt`, called last by `BuildRun` (`gameData`) | Needs the whole game folder (`GameFiles.current`), not only `Managed` |

The tools take the phone's places from the environment and are otherwise the PC's files:
`MOUSE_UNITYVK` (`convert.py`, `compute.py`), `MOUSE_LZ4` (the stand-in), `MOUSE_GAME_DATA`,
`MOUSE_UNITY_ANDROID`, `MOUSE_WORK`, `MOUSE_BUNDLES` (`make_data.py`), `MOUSE_SLIM_CACHE`
(`convert.py` keeps only finished programs: the phone's shader cache is 198 MB instead of 1.8 GB).

**Steps and times on the Fold** (second column: the first run, before the change below):

| Step | First run | Now, cold | Now, shaders cached | Result |
| --- | --- | --- | --- | --- |
| `data.unity3d` (`retarget_data.py`) | 10 min 59 s | **6 min 43 s** | 3 min 49 s | `<ext files>/build/image/data.unity3d`, 4,013,523,373 bytes; 5,743 programs converted, 1 dropped (`HDRDebugView`, as on the PC) |
| bundles (`retarget_bundles.py`) | 7 min 33 s | **7 min 28 s** | the same | `<ext files>/aa/StandaloneWindows64`, 1,255 bundles, 4.2 GB; 299 more programs |
| `data.apk` (`make_data.py`) | 1 min 24 s | 50 s | | `<ext files>/data.apk`, 4,221,501,679 bytes, 3,431 files; catalog: 1,255 locations, 4 CRCs |
| sound banks (copied) | 10 s | | | `<ext files>/Audio`, 6,507 files, 1.8 GB |
| all | 20 min 7 s | **15 min 5 s** | | |

- **One change for the phone's sake in `convert.py`**: the two plain-Python steps per program
  (GLSL fix-up; SPIR-V to Unity program with SMOL-V) took 6 of the first run's 11 minutes on one
  core. Where the system can fork they are now dealt out to one child per core
  (`Converter._each`; Windows has no fork and runs them as before); what a child did not finish
  the parent does. 274 s became 61 s. The PC's results did not change (bundles rebuilt from an
  empty cache: identical). Still one core: reading the shaders with UnityPy's pure-Python reader
  (planning: 94 s for `data.unity3d`, 282 s for the bundles). Looking through the bundles in
  parallel first was tried and gained nothing (the time is in the 189 bundles that do carry
  shaders), so it is not in.
- **What decides "already done"**: each result has a note beside it (`data.unity3d.from`,
  `aa/StandaloneWindows64/.from`, `data.apk.from`) naming the tools (hash of `pytools.zip` + the
  two programs' sizes) and the source (size and date of the game's `data.unity3d`; count and
  bytes of its bundles). `data.apk`'s note also names `data.apk` itself, so one pushed over it
  from a PC is made again. An app update that changes any tool file makes all three again (the
  shader cache stays: it is keyed by content and `CONVERTER_VERSION`). A second run with nothing
  changed: "Game data: already made for these game files", 1 s.
- **`data.apk` is not remade when only the code is rebuilt.** It carries the metadata of the code
  built at that moment; `MouseActivity.stageIl2cppData` already puts the installed build's
  metadata where the engine reads it, whatever `data.apk` holds.
- **Space**: beside the game's 10 GB, 14 GB: image 3.8, `data.apk` 4.0, bundles 4.2, banks 1.8,
  shader cache 0.2 (checked before each step; a clear message when short). The image is kept
  after `data.apk` is made (4 GB that only a rebuild of `data.apk` reads; deleting
  `<ext files>/build/image` by hand is safe and costs 7 minutes the next time).
- **Play** (`GameCode.missing`) in the NO_GAME APK now also asks for `data.apk` and `aa/`.
- **Output**: `<ext files>/build/data.log` has everything the tools printed.

**Checked** (Fold, NO_GAME APK, game folder = the PC's `steamapps/common/MOUSE` copied to
`<ext files>/depot` with adb and marked complete, standing in for "Download from Steam"):
- PC first: the tools run the phone's way on the PC (`work/pyphone/run.py`: no site-packages, no
  compiled helper, the lz4 stand-in over a DLL built from the same LZ4 source) write a
  `data.unity3d` and 1,255 bundles identical to the PC pipeline's (`cmp`).
- Phone, both full runs: `data.unity3d` md5 `a9c63520…0120` = the PC's `work/image/data.unity3d`;
  all 1,255 bundles' md5 = the PC's `work/aa`; `data.apk`: 3,432 entries with the PC's CRC, size
  and offset each, except `global-metadata.dat` and `unity_app_guid` (the phone-built code's);
  `Audio`: the same 6,507 names and sizes as the PC-pushed copy.
- Play from the launcher: `work/d_play1_s.png` (title), `work/d_play3_s.png` (main menu, CONTINUE
  listed); log: `game data from …/files/data.apk`, `il2cpp data: this phone's build put in …`;
  the game holds files of `aa`, `Audio`, `data.apk` open; two started OpenSL players; no CRC or
  bundle error in logcat.
- Run again with nothing changed: 1 s.
- **Stop and carry on**: with 587 bundles deleted, Stop 30 s into the bundle step: Python gone
  within 4 s, "Stopped. Start again to carry on from here."; Start again: "587 to examine", done
  in 4 min 1 s, `data.apk` not remade, md5 of the image and of all 1,255 bundles still the PC's.
  (143 deleted: 1 min 21 s.) This needed a fix in `Toolchain.exec`, which every stage uses: Stop
  used to reach a running program only once it had ended by itself (seen: 7 minutes), because
  the handler that kills it ran on completion, not on cancellation.
- An app update that changes a tool: image, bundles and `data.apk` made again, the shaders
  taken from the cache (image 3 min 49 s instead of 6 min 43 s).
- The usual APK still builds with the new pieces (360 MB); it was not installed.

**State of the Fold now**: NO_GAME APK (`build/MouseDroid-nogame.apk`, 72 MB); everything the game
runs on was made on the phone (`data.apk`, `aa`, `Audio`, `<files>/pkg`, `engine`, `unity-dex`) or
is the player's (`<files>/wwise`). **The PC-pushed data is set aside** as `data.apk.pc`, `aa.pc`,
`Audio.pc` in `<ext files>` (10 GB; identical content, so they can simply be deleted; to go back
instead: stop the app, delete `data.apk` / `aa` / `Audio`, rename the three). `<ext files>/depot`
is the 10 GB adb copy of the game. `tools/deploy.sh` still works and replaces the phone's
`data.apk` with the PC's.

**Not done / not exercised**:
- A real Steam download as the source (the game folder was an adb copy), and "Choose folder".
- The NO_GAME APK on a phone with nothing on it, start to end in one go (each stage was run on
  this phone, not all from an empty one).
- Gameplay past the main menu on this data. It is the PC's data byte for byte, so nothing new
  is expected; not continued into a save so as not to touch the saves.
- A phone with less memory: Python peaks at 1.9 GB (rewriting the bundles; plus short-lived
  children) on a 12 GB phone. And heat: after an hour of builds the Fold reported thermal status 4.
- Stop kills Python; `unityvk` or forked children already running end by themselves within seconds.
- The known hang on the first launch after an install (`SpawnDatabase`, see 2026-11-17) showed
  once here too, after the last install: black screen, main thread in
  `AssetBundleCreateRequest.get_assetBundle` (stacks taken with `diag_stacks`, names from the
  phone-built library with the toolchain's `gaddr2line`); the second launch was fine. Not the data.
- The 6 unconverted compute shaders and `HDRDebugView` are the PC's open issues, unchanged.
- Termux's Python is whatever version its repository carries that day (3.14.10 now): a later
  3.15 would still run the tools, but nothing pins it.

## 2026-11-19 (night): built-in sound engine, stage 1 (survey) done

Goal: our own sound library in place of Audiokinetic's three, reading the player's banks at run
time. Stage 1 is the survey. (The changed order proposed below was taken up: stage 2,
2026-11-22, is the next section.)

- **Done: bank reader** `tools/sound/bank.py` (bank version 154 only) and the PC dump tool
  `tools/sound/bnkdump.py <bank> [--type ..] [--id ..] [--summary]`. Own code; the field order
  comes from reading wwiser's parser (wwiser has no licence file, so none of its code is used;
  it was only read, in `.cache/src/wwiser`, and could not be run: the safety check blocks it).
  All 294 banks parse with 0 errors: 132,308 items, every one read exactly to its declared end.
- **Done: bank survey** `tools/sound/survey.py <Windows bank folder> --events-out x.tsv`
  (output kept in `work/sound/survey.txt`, per-event table `work/sound/events.tsv`). Figures:
  - 63,679 distinct objects: 27,162 sounds, 10,529 events, 17,486 actions, 3,583 random/sequence
    containers, 775 blend containers (730 of them with no layers: "play all children"), 439 switch
    containers, 655 actor-mixers, 111 buses (15 aux), 74 attenuations, 256 effect objects,
    357 time modulators + 6 LFOs, music: 1,007 segments, 1,051 tracks, 171 playlists, 14 music
    switch containers (one of them the game's main tree, 8 arguments deep).
  - Media: 6,208 loose .wem (982 MB) + 14,193 inside banks (333 MB). Vorbis 21.5 h, Opus 2.7 h
    (all 693 Opus files are music streams), PTADPCM 1.0 h, PCM a few minutes.
  - Actions: Play 12,827, PlayEvent 1,385, Stop 2,238, SetSwitch 463, SetState 437, Seek 76,
    a handful of Pause/Resume/SetPitch/SetGameParameter/SetVolume/Mute. 1,756 stops and 1,576
    plays carry a fade time, 1,031 plays a delay.
  - **Share of events by the lowest stage that can play them** (static count, not weighted by how
    often the game posts them): stage 2 (plain sounds, play/stop) 36% of events but only 10% of
    the media; stage 3 (containers, states, switches, RTPC) brings it to 98% of events and 98.5%
    of media; stage 4 (music) the last 2% of events (212) and 294 files.
  - **97% of the events that play something are 3D-positioned with a distance attenuation.**
    Without distance attenuation every emitter in a level would play at full volume, so basic
    attenuation and panning (planned for stage 5) has to come with stage 2/3 for the result to be
    usable.
  - RTPC curves in use: Volume, Pitch, LPF/HPF, bus volume (the five volume sliders are
    `UI_*_bus_volume` game parameters on buses), 2D/3D blend by `Azimuth`, effect bypass.
    Built-in parameters: Distance (5), Azimuth (1). 35 state groups; states change Volume, LPF,
    HPF on nodes and buses.
  - Effects in slots: RoomVerb on 12 aux buses (the `ROOM_*` reverbs, 3D aux buses: Wwise rooms),
    Compressor (15), Parametric EQ (25, on nodes), Guitar Distortion + Flanger on the music buses
    (the "degradation" effect), Matrix Reverb, Stereo Delay, Harmonizer, Tremolo, Meter;
    Mastering Suite on the output device. Diffraction is switched on for ~1,130 positioning
    settings; obstruction/occlusion/diffraction/transmission curves are all enabled.
  - Motion: a separate bus tree on the Motion device with 157 Motion Source sounds (rumble).
- **Done: call tracer** `tools/sound/trace/` (`gen_trace.py` makes
  `work/sound/trace/libaktrace.so`, 1,324 entry points). It is a pass-through: logs each call
  with arguments and result to `<ext files>/soundtrace.txt` and hands it to the real library
  beside it as `libAkReal.so`. Test-phone tool only, never in an APK.
  `phone.sh on <so> | run | pull <name> | off` installs it, starts the game, fetches the trace and
  puts the real library back; `play.sh` is a minute of touch input; `analyze.py` summarises.
  `touch <ext files>/soundtrace.sync` makes it write a line before each call and flush (to find a
  crash). One bug cost three runs: array parameters were read as vectors, so `SetGeometry` (nine
  integer arguments, one on the stack) was called through the wrong stub and the game aborted
  with "stack corruption detected" at the first room.
- **Done: one reference run on the Fold with the real Wwise behind the tracer** (title, menu,
  Continue into the Zeppelin level, about a minute of walking, firing, jumping, kicking, pause
  menu; 241 s). Summary in `work/sound/trace_run4.txt`. The save files were not touched (the
  game itself rewrites `profile.rsf` at start, as in earlier sessions).
  - **162 of the 1,324 entry points are called**, 37,371 calls. 121 of them are settings
    accessors and object helpers; the working set is about 40.
  - Banks: `Init.bnk`, then **`LOAD_ALL_SOUNDBANKS`** (71 MB, every object of the game) at 1.9 s,
    then per-level and per-prop banks by name (26 loads, 3 unloads by id).
  - Events: 1,572 posts in 241 s (the trace keeps 412 of them in full: 49 distinct events).
    Of those, **92% need stage 3 and are 3D-positioned** (random containers, footsteps through
    switch containers by `step_material`), 6% are plain stage-2 events, one is the music
    (`PLAY_GLOBAL_MUSIC`, stage 4). 41 posts ask for the end-of-event callback (flag 0x1);
    no marker or music-sync callback was asked for in this run. The game polls the callback
    queue every frame (`AkCallbackSerializer_Lock/Unlock`) and calls `RenderAudio` every frame.
  - Game objects: 281 registered (by name), positions by `SetObjectPosition` (2,971 calls);
    listeners are game objects (`AddDefaultListener`, `RegisterSpatialAudioListener`).
  - **Wwise Spatial Audio is really used**: `InitSpatialAudio`, 35 rooms and 35 portals with
    geometry (780 triangles), `SetGameObjectInRoom` (199), per-object aux sends (272).
    No obstruction/occlusion call was made.
  - States 15 (room inside/outside, level state, music cues), switches 24, game parameters 12
    (the five `UI_*_bus_volume` sliders, `player_hp`, `player_ammo`, `haptic_strength`, ...).
  - Not exercised: combat, dialogue, cutscenes, underwater, bosses, volume sliders being moved,
    pause/resume of sounds, music transitions. One level only.

### Stage 1 conclusions (2026-11-19)

- **Order of work should change**: stage 2 as specified (plain sounds only) would make about 6%
  of what the game posts audible, and everything at full volume wherever it is. Proposed stage 2:
  load banks (all objects come with `LOAD_ALL_SOUNDBANKS`), game objects and listener, Play/Stop
  on sounds **and random/sequence, switch and blend containers**, Vorbis and PTADPCM decoding,
  **distance attenuation and stereo panning**, bus volumes with the sliders, end-of-event
  callbacks. That covers about 98% of events. Stage 3 keeps states, RTPC curves, fades, delays,
  seek, pause/resume, limits; stage 5 keeps rooms, reverb and the other effects.
- **Reachable with good fidelity**: event/action logic, containers, states, switches, RTPC
  curves, bus tree and volumes, fades, attenuation curves and cones, panning, Vorbis/Opus/
  PTADPCM/PCM decoding, streaming, the music structure (segments, playlists, the 8-argument
  music switch tree, transitions on bar/beat/marker, stingers: 1 container).
- **Approximated, and it will be audible**: reverbs (12 RoomVerb aux buses and Matrix Reverb:
  an own reverb tuned by ear, not the same sound); Compressor, Parametric EQ, Flanger, Guitar
  Distortion, Stereo Delay, Tremolo (own DSP from the stored parameters: close, not identical);
  Mastering Suite on the output (a limiter at most); LPF/HPF curves (Wwise's filter shape is
  not published; an own low-pass mapped by ear); voice limits and virtual voices (simplified).
- **Out of reach as designed**: Wwise Spatial Audio's geometry (diffraction around edges,
  transmission through walls, portal spread). Planned substitute: room membership -> the room's
  reverb send and a simple inside/outside filter; portals as openings by distance only.
  Harmonizer (1 use) and the Meter: dropped. Motion (157 sources, 357 time modulators): rumble
  through Android's vibrator from the event, not the authored curves, in stage 6.
- **Not measured yet**: any PCM comparison. No decoder exists yet; vgmstream is not on the PC and
  cannot be downloaded as a program, so the plan is to build it from source for the phone with
  the NDK and compare there, or to compare against ffmpeg where it reads the format.

## 2026-11-22: built-in sound engine, stage 2 (playback of sound effects)

The user chose the changed order proposed at the end of stage 1: stage 2 now includes the
containers, distance attenuation, panning, buses and callbacks.

**What exists** (all in `tools/sound/engine/`, built by `build_engine.sh`):
- `libmousesound.so`, which presents itself to the game as `libAkUnitySoundEngine.so` (877 KB).
  It contains no Audiokinetic code and is not linked against any Audiokinetic library.
  - About 150 of the 1,345 entry points are implemented (`api.cpp`). The rest are generated weak
    stubs (`gen_stubs.py`) that answer from `stub_kinds.txt`, a committed table of names only:
    zero, success, a zeroed settings block, or the block's own pointer for sub-structure getters.
  - Bank reader `bank.cpp` follows `bank.py`. All banks the game loaded read with 0 errors;
    `LOAD_ALL_SOUNDBANKS` parses in 3–5 ms.
  - Playback (`engine.cpp`):
    - actions: Play, Stop (target / all / all-except, with fades), Pause/Resume, SetState,
      SetSwitch, Set/ResetGameParameter, PlayEvent; action delays with random ranges;
    - random/sequence containers in step mode (random with weights, avoid-repeat and shuffle;
      sequence) and continuous mode (immediate, delay, trigger-rate transitions);
    - switch containers (switch or state groups), blend containers (all children);
    - sound loop counts, `smpl` loop points, initial delay, fade-in from the Play action;
    - end-of-event and bank callbacks through the game's `AkCallbackSerializer` polling;
    - `GetPlayingIDsFromGameObject`, `StopPlayingID`, `ExecuteActionOnEvent`, `StopAll`,
      `GetSourcePlayPosition`.
  - Mixing (`mixer.cpp`), recomputed every 512-frame block:
    - volume: the object chain's Volume, Make-Up Gain and Output Bus Volume, random ranges,
      state values, RTPC curves on Volume, Pitch and LPF (game parameters plus built-in Distance
      and Azimuth), then the output bus chain's Volume, Bus Volume, states and RTPCs (so the
      five `UI_*_bus_volume` sliders act);
    - attenuation: the dry-volume, LPF and spread curves by distance (with `SetScalingFactor`);
    - panning: equal-power stereo pan from the listener's position and orientation, narrowed by
      spread;
    - pitch through linear-interpolation resampling to the output rate;
    - output: an AAudio stream (48 kHz float stereo) fed by a mixer thread through a 4-block
      ring, and a peak limiter.
    - Inaudible looping voices are frozen (not decoded); inaudible one-shots are timed out.
  - Decoders (`decoder.cpp`, `vorbis_ww.cpp`): PCM; PTADPCM (step table from vgmstream, ISC);
    Wwise Vorbis (the setup rebuild ported from vgmstream's `vorbis_custom_utils_wwise.c`, which
    comes from ww2ogg; aoTuV 6.03 codebook table from vgmstream; decoding by libvorbis/libogg
    built from source). Pinned commits are in `build_engine.sh`. The licence texts (vgmstream,
    ww2ogg, libvorbis, libogg) go into the APK's licences folder.
- `msetool` (same sources, phone command line): `decode`, `decodeall`, `render` (posts events
  offline and writes a WAV). `phone.sh` installs the engine in `<files>/wwise` for a test without
  a new APK, pulls the engine's log (`<ext files>/mousesound_log.txt`) and runs `msetool`.
  `compare_runs.py` compares a run's posted events with a reference trace on the real Wwise.
- **APK and launcher**:
  - `build_apk.sh` builds the engine into both kinds of APK.
  - `MouseActivity.stageCode` uses it unless the player chose Wwise and Wwise's libraries are
    there; the choice is the file `<files>/sound_engine` (`builtin`, the default, or `wwise`).
  - The launcher's Sound card has a "Built-in engine / Original Wwise" choice and new text.
  - `tools/sound/trace/phone.sh` (the tracer) now needs the `wwise` choice to be set.

**Measured on the Fold**:
- **Decoding** (`msetool decodeall` over the player's files):
  - in-bank media: 56,385 of 56,431 decode; all 46 failures are prefetch copies, cut short by
    design (the engine reads the loose file for those);
  - loose files: 2,192 of 2,885 decode; all 693 failures are Opus (music, not done yet);
  - every decoded file gives exactly the frame count its header declares, with finite samples.
  - Vorbis decodes at about 350–600× real time on one core.
  - **Not compared with vgmstream output.** vgmstream cannot be run on the PC and was not
    built for the phone.
- **Offline render**: events through random, switch and layer containers reach voices. An impact
  placed to the right comes out 6 dB louder on the right.
- **In the game** (new NO_GAME APK installed over the old one; saves untouched): title, main
  menu, Continue into the Zeppelin level, about 2.5 minutes of the scripted input
  (`tools/sound/trace/play.sh`).
  - 683 posts with no crash, no missing media, no undecodable sound, and no callback errors in
    the game's log.
  - Android lists the AAudio track as *started* (`dumpsys audio`). The phone's media volume was
    at zero during the runs (`mutedState:streamVolume`).
  - The mixer thread uses about 10% of one core.
  - Compared with the stage-1 reference run on the real Wwise (`compare_runs.py`): the same 49
    events, with nearly the same counts. `PLAY_GLOBAL_MUSIC` is posted 5 times instead of once,
    probably because the game finds no music playing. Every Play event started voices except
    the music; the one that started none at post time (`Play_Typewriter_Loop_World`) plays
    after its action delay.
  - Both launcher choices start the right library: built-in from the APK, Wwise from
    `<files>/wwise`.
- **Nobody has listened yet.** Loudness, balance, pitch and attenuation have not been compared
  with the original by ear.

**Not done, approximated, missing**:
- Missing:
  - music (Opus decoding and the interactive music objects: stage 4);
  - dialogue (`VO/`, played as Wwise *external sources*);
  - Seek actions (76 in the banks; used by some loops to start at a random point);
  - Mute/SetVolume/SetPitch/SetBusVolume actions;
  - voice limits (MaxNumInstances) and priority;
  - aux sends, reverb and all effects, rooms and portals;
  - cone attenuation, HPF;
  - MotionSource, Silence and Tone sources;
  - switch changes while a sound plays;
  - crossfade transitions (played as immediate);
  - marker and duration callbacks.
- Approximated:
  - the low-pass curve: a one-pole filter with an invented mapping from Wwise's 0–100 to a
    cutoff;
  - 3D panning of stereo and multichannel sources;
  - the master limiter in place of the Mastering Suite;
  - `SetRTPCValueByPlayingID` (applied to the event's game object).
- `msetool render` works offline; `msetool decode` writes WAVs that can be listened to on a PC.

**Listened to** (2026-11-23, the user, on the Fold): "shoot, jump, kick, and other" work.

## 2026-11-23: built-in sound engine, stage 3 (seek, limits, property actions, dialogue)

**What was added** (`tools/sound/engine/`):
- **Seek**: the Seek action (relative to the duration, or in ms, with its random range) and
  `SeekOnEvent` (all 12 overloads; the cutscene controller uses it to keep cutscene audio in
  step). Many of the game's events list the Seek *before* the Play it is meant for, so seeks
  without a delay run after the event's other actions. A seek point on a looping sound wraps (the
  rotor loop seeks to "100%", i.e. its start). The mixer reaches a seek point by decoding and
  dropping, at most 48,000 frames per block over all voices, silent until it gets there.
- **Playback limits** ("limit sound instances", per game object or global). An instance is one
  posted event's playing of the limited object. Where the losers are killed: at the start either
  the new one is not started or the oldest ones stop. Where they go virtual: every block the
  instances with the highest priority play and the rest are silent (loops frozen where they are,
  fading back in). Priority comes from the `Priority` property and is lowered with distance by
  `PriorityDistanceOffset` where the sound says so (the TV static loop: priority 40, 3 at once).
  Which bit of the advanced settings means "global" is inferred (bit 2, by the order of the older
  layout and its use), not documented.
- **Property actions**: Set/Reset Volume, Pitch, LPF, HPF and Bus Volume (default, absolute or
  offset, with random ranges and transition curves), Mute/Unmute, per game object or for all.
- **HPF**: node values, states, RTPC curves and the attenuation's HPF curve, as a one-pole
  high-pass with an invented 0–100 to cutoff mapping (10 Hz to 5 kHz), like the LPF.
- **Dialogue** (external sources): the game's cue library (`PlaySide.CueLibrary.dll`, decompiled
  to `.cache/decomp/CueLibrary`) posts `Play_VO_<character>` with one external source, cookie
  `External_Source`, file `VO/<cue id>.wem` (or `TTSVO/..._TTS.wem`, `VO/FallbackVoBeep.wem`) and
  asks for the end-of-event and **duration** callbacks (the duration paces the subtitles). The
  `AkExternalSourceInfo` accessors and the array the game builds are implemented; the file is
  looked up under the base paths.
- **Duration callback** (`AK_Duration`) for every sound started by an event that asks for it.
- **SetMultiplePositions** (fire zones, talking NPCs): the nearest position to the listener is
  used. Wwise mixes every position as its own source; nearest-only is quieter where several are
  about as near.
- `msetool render` takes `event=file` for an external source and prints the callbacks.
  `phone.sh on` now also sets `<files>/sound_engine` to `wwise` (so the game loads the test
  copy from `<files>/wwise`); `off` sets `builtin` again.

**Measured on the Fold**:
- Offline (`msetool render`): `Play_VO_NPC=VO/_0aQC5EgSb-kUoIzaOjn6Q.wem` plays the line, the
  duration callback says 808 ms and the end-of-event callback comes at 0.81 s. TV static loops
  start at random points; 5 of them on one object: 3 audible.
- In the game (Zeppelin level, the same scripted input as stage 2; a test copy of the engine in
  `<files>/wwise`, then the new NO_GAME APK installed over the old one, saves untouched):
  734 posts, no undecodable or missing sound, no error from the game. 28 seeks
  (TV static, rotor, fan, wind loops), the 11 TV loops limited to 3 audible. Compared with the
  stage-1 reference run on Wwise: 47 of its 49 events, with nearly the same counts; the two
  missing ones are hits that the scripted shots did not land this time (a glass impact and a
  body-shot hit marker).
  Mixer thread about 11% of one core (stage 2: 10%).
- After the run: the real Wwise is back in `<files>/wwise`, the choice is `builtin`, and the game
  starts on the APK's new `libmousesound.so`.
- **Dialogue was not reached in the game**: the scripted stretch has none. The game-side part
  (the cue player filling the external-source structures) is untested on the phone; the engine
  side is tested offline.

**Still missing / approximated** (changes to the stage-2 list):
- Missing: music (stage 4); aux sends, reverb and effects, rooms and portals; cone attenuation;
  switch changes while a sound plays; crossfade transitions; marker callbacks; priority when
  losers are killed (only the oldest/newest rule); the "virtual voice" queue behaviours (a voice
  comes back where it froze); Silence, Tone and Motion sources; Set/Reset actions on "all
  objects"; in-memory external sources (unused by the game).
- Approximated: HPF and LPF curves; several positions as the nearest one; the "global limit" bit.

**Listened to** (2026-11-23, the user): "Sounds fine".

## 2026-11-23: built-in sound engine, stage 4 (music)

**What was added** (`tools/sound/engine/`):
- **Opus decoding** (`opus_ww.cpp`): Wwise's Opus `.wem` (format 0x3041, all 693 music streams).
  The layout comes from vgmstream (`src/meta/wwise.c`, ISC): 48 kHz, a `seek` chunk of 16-bit
  packet sizes, raw Opus packets in `data`, pre-skip and sample count in the `fmt` extra data.
  Decoding is libopus 1.5.2 (BSD), built from source by `build_engine.sh` (float, plain C, decoder
  kept by `--gc-sections`); its licence goes into the APK. The library grew from 0.9 to 1.4 MB.
- **Music objects read from the banks** (`bank.cpp`): segments (duration, entry and exit cues by
  their fixed ids, other cues), tracks (sources, clips, sub-tracks, clip automation, random /
  sequence / switch track types), playlist containers (the playlist tree), switch containers
  (arguments and decision tree), transition rules (sync, fades, entry type, transition segment).
  All of the game's banks still read with 0 errors.
- **Music playback** (`music.cpp`):
  - a played music object walks its playlists (sequence, random with weights and avoid-repeat,
    step and continuous groups, loop counts) and its switch tree (best match with fallback to
    the default path), and plays segment after segment with each entry cue on the previous exit
    cue. Tails after the exit cue play on under the next segment;
  - every clip is a voice scheduled at its exact start, with its trims, repeats and automation
    (fade-in, fade-out, volume, LPF, HPF), so tracks and segments join without a gap. Music
    voices are never made virtual, so silent layers stay in step;
  - a state or switch change that changes a switch container's choice makes a transition by its
    rule: sync now, at the next beat, bar, grid line, user cue or the exit cue; fade-out of the
    current segment (or its tail plays on at an exit-cue transition); the destination from its
    entry cue (with pre-entry) or from the same position, with its fade-in; transition segments;
  - a switch container that matches nothing yet waits, silent, as the game's main music switch
    (8 arguments) does until the game sets its states.
- `SetState` / `SetSwitch` (API and actions) trigger the transitions.

**Measured on the Fold**:
- `msetool decodeall` over the loose files: **2,885 of 2,885 decode** (stage 3: 2,192; the 693
  Opus files now decode), about 490x real time.
- Offline render (`PLAY_GLOBAL_MUSIC`, `mu_Play_Menu`, then the Zeppelin cue at 20 s): the menu
  theme plays, then switches with the rule's 2 s fade-out to the level's music, whose playlist
  moves to its next segment exactly on the exit cue (13.24 s later). The loudness per second shows
  the fade.
- In the game (test copy in `<files>/wwise`, then the new NO_GAME APK installed; saves untouched):
  the title waits on the music switch, the menu theme starts when the game sets `mu_mode`, and
  the level's music takes over on `Continue`, then 5 segments in a row during the scripted
  play. 778 posts, no errors. **`PLAY_GLOBAL_MUSIC` is now posted once, as on Wwise** (stage 2/3:
  5 times; the game re-posted it because no music played). Mixer thread about 15% of one core
  (one sample of `top`).
- After the run: the real Wwise is back in `<files>/wwise`, the choice is `builtin`, the game was
  started on the APK's new engine for the user to listen.

**Not done / approximated in music**:
- stingers (19 in the game), music callbacks (beat, bar, cue, playlist), switch tracks changing
  while they play, "last exit position" entry (played from the entry cue), playlist jumps;
- pausing: paused music voices pause, but the music's timeline does not (the next segment would
  start on time);
- the effects on the music buses (the "degradation" flanger and distortion, reverb) as for all
  sound;
- clip automation time is taken from the clip's start (after its begin trim); not verified.

## 2026-11-23 (later): fixes after listening (wheezing, heartbeat/breathing, roar)

The user listened: music works but "she's wheezing"; then, with music off in the game's
settings, "strange noise as heart beating and another like breathing" in the sound effects, and
a "roar" from the ambient sounds. Music, dialogue and voices otherwise sound right.

- **Wheezing: the output ran dry.** The Fold's AAudio takes 1,920 frames per callback; the
  ring of 4 blocks of 512 (2,048 frames) could hold at most 1,664 ready frames at the next
  callback, so every callback was short. Measured with a new counter in the log: 13 short
  callbacks a second, 3,200 frames of silence a second (about 7%). Now 8 blocks (85 ms) and the
  mixer thread at audio priority (nice -16): 3 short callbacks while the game loads, then none.
  The log reports short callbacks every 10 s when there are any.
- **Heartbeat and breathing: `Play_HP`**, the low-health sounds. It is a blend container whose
  five layers (heartbeat, breathing) carry their volume and pitch curves on `player_hp` and a
  crossfade by `player_hp`, all silent above 20 HP. The bank reader skipped blend tracks, so all
  five played at full volume all the time (found with the new debug log: -2.9 dB, the loudest
  voices in the level). Blend tracks are now read (RTPCs per track, crossfade curve per child)
  and applied; layer containers are now checked to their exact end (0 errors in all banks).
- **Roar: no walls.** The game's Spatial Audio rooms (35) almost all have transmission loss 1,
  and its project curves (Init.bnk `ENVS`) turn that into -6 dB and LPF 65 through a wall;
  around a doorway, diffraction gives up to -6 dB and LPF 100. The engine ignored rooms, so
  the TV static, the zeppelin's engine and rotors in other rooms played bright. Now (simplified,
  `room_path` in `mixer.cpp`): rooms, portals (position, size, open/closed) and objects' rooms
  are kept; for a sound with diffraction enabled whose object is in another room than the
  listener, the louder of two ways is taken: through the wall (transmission curves) or through
  one or two open portals (path length on the distance curves, the bend on the diffraction
  curves, panned from the portal). Measured in the typewriter room: TV static -11.5 -> -17.5 dB
  and muffled, onboard engine -17.5 -> -35 dB, rotor -17.5 -> -23.6 dB.
- Tools: `<ext files>/sounddebug.txt` makes the engine log the 12 loudest voices every 5 s
  (`tools/sound/engine/loudest.py <log> <SoundbanksInfo.json>` names and sums them);
  `<ext files>/soundcapture.txt` (a number of seconds) records the engine's output to
  `capture_builtin.wav`. Both files must be created as the app (`run-as`), not by the shell.
- **Recording Wwise for comparison did not work**: Wwise's own `StartOutputCapture`, called from
  the tracer after `Init`, answers success but writes no file on Android (full path and bare name
  tried). Its output goes through OpenSL ES; catching it there would need hooking the library's
  OpenSL buffer queue (not done).
- New NO_GAME APK installed; the game runs on it. Not yet listened to after these fixes.

**Listened to** (the user): "Yes good, proceed with next".

## 2026-11-23 (evening): built-in sound engine, stage 5 (reverb)

**What was added** (`tools/sound/engine/`):
- **Aux sends.** Each voice is rendered once (its own volume and pan), then goes to the dry
  output (through its output bus chain and the attenuation's dry curve) and to up to six aux
  buses:
  - game-defined sends, which is how the game uses Spatial Audio rooms: a sound whose
    "use game-defined sends" bit is set (bit 1 of the aux byte, inferred like the limit bit;
    7,448 objects) sends to its room's reverb bus at the room's reverb level, the chain's
    `GameAuxSendVolume` and the attenuation's game-wet curve. The game's own
    `SetGameObjectAuxSendValues` calls are all empty (272 in the reference run);
  - user-defined sends stored on objects (up to 4 buses, `UserAuxSendVolume0..3`, the user-wet
    curve).
  Rooms now keep their reverb bus and level (`AkRoomParams_ReverbAuxBus/ReverbLevel`). Objects
  the game never placed in a room count as outdoors (room id all ones, which is what the game
  passes for outdoors).
- **Aux bus effects** (`fx.cpp`, own code), run while fed and for their tail, then through the aux
  bus's own volume chain into the output:
  - RoomVerb (11 `ROOM_*` buses and three FX buses): an 8-line feedback delay network with
    pre-delay, input diffusion, early reflections, HF damping, stereo width and RoomVerb's three
    tone filters, from the stored settings (decay, damping, diffusion, width, levels, pre-delay,
    room size, density; field order from reading wwiser, its code not used). It is not Wwise's
    algorithm: the same settings, a different sound.
  - Matrix Reverb (`ROOM_VentRev`): the same network from its reverb time, HF ratio and levels.
  - Stereo Delay (`FX_SlapBack`): two delay lines with feedback and cross-feed.
  Buses with another effect, or none (`MotionAux`, the rumble), get no sends.
- Effect objects (FxShareSet/FxCustom) and the effect slots of buses and nodes are read.
- `msetool render` takes `MSE_ROOM_BUS=<aux bus id>` to put listener and emitter in a room with
  that reverb.

**Measured on the Fold**:
- Offline: a bullet impact in `ROOM_LargeHall` (decay 2.8 s) leaves a tail of -21 dB half a
  second later, gone a second after; without the room, silence after the hit.
- In the game (Zeppelin level, scripted play, a test copy, then the new APK): the safe room's
  reverb (`ROOM_SmallRoom`, RoomVerb 0.7 s) starts with the player's steps and jumps; the
  ambient loops (TV static, typewriter, rotor, steam) have the game-defined sends switched off
  in the banks and stay dry. Mixer thread about 15% of one core; no output underruns after
  loading.
- Not compared with Wwise by ear or by recording (Wwise's capture does not work on Android).

**Not done**: effects on non-aux buses and on objects (the music's "degradation" flanger and
distortion, compressors, parametric EQ, tremolo, the Mastering Suite: next), reverb heard through
portals from other rooms (an emitter's room reverb is heard as if the listener were there,
scaled by the same wall/portal factor), early reflection patterns (RoomVerb's ER pattern number
is not used), RTPCs on effect parameters, the reflections aux bus.

**Listened to** (the user): "Good, proceed with next last step, cover everything that still missing".

## 2026-11-23 (night): built-in sound engine, stage 6 (the rest)

A survey of what the game actually uses among the remaining features decided the order
(`work/sound` scratch scripts; figures are distinct objects over all banks).

**What was added** (`tools/sound/engine/`):
- **Effects on buses** (effect buses): a bus with effects the engine runs gets a submix; voices
  below it mix into it, its effects run (deepest bus first), and it goes on to the next effect bus
  up or to the output with its chain's volume. Slot bypass flags and the bus RTPCs on
  `BypassFX` (per slot: param `48 | slot << 8`) and `BypassAllFX` are applied every block. In the
  game: compressors on the dialogue buses and the combat music; flanger + guitar distortion on
  the music buses (the "degradation" option in the game's audio settings, bypassed unless the
  player picks a vintage style; `M_Music` bypasses them at both ends of the parameter, as its
  curves say); a band-limited distortion on `M_Music_InGame` (music playing in the world), on by
  default.
- **Effects on objects** (25 Parametric EQ, 5 Compressor, 2 Guitar Distortion, 2 Matrix Reverb on
  objects): run per voice, before its dry path and sends.
- **Effect DSP** (`fx.cpp`, own code from the stored settings): Parametric EQ (3- and 8-band
  layouts, RBJ biquads), Compressor (threshold, ratio, attack, release, make-up; field order
  inferred from the game's values, wwiser does not list it), Guitar Distortion (pre/post EQ,
  overdrive/heavy/fuzz/clip shapers, tone, rectification, wet/dry), Flanger, Gain.
- **Bus ducking** (9 buses): while a bus plays, its targets go down by the stored amount with the
  stored fade-out/fade-in and recovery time, limited by each target's maximum duck. Dialogue
  ducks the music (-6/-8 dB) and ambiences, stingers and the overlay duck the music, the death
  screen silences the combat music.
- **Generated sources**: Silence (34; it times sequences and events), Sine (1), Tone Generator (5:
  waveforms, sweeps, envelope).
- **Modulators** (35 curves, pitch and volume): time modulators (curve read in seconds since the
  sound started, looped or held), LFOs (0..1 along the wave), envelopes (attack ramp).
- **Cone attenuation** (5 attenuations): volume and LPF outside the inner angle.
- **Crossfade transitions** in continuous random/sequence containers (36): the next item starts the
  transition time before a plain sound's end, fading in while it fades out (equal power for
  "crossfade power"). Items whose length is unknown (containers) still change at their end.
- **Continuous switch containers** (3): a switch or state change stops the children no longer
  selected (their fade-out) and starts the new ones (their fade-in).
- `msetool render` takes `MSE_RTPC=<name>:<value>`; an event's `@time` goes before `=file`.
  `tools/sound/engine/wavstats.py` prints a WAV's loudness in time windows.

**Measured on the Fold**:
- Offline: three dialogue lines over the menu music duck it by 6-7 dB (total, with the dialogue
  included) and it comes back to its level after the 1 s release.
- In the game (Zeppelin level, scripted play, test copy, then the new APK): the effect buses with
  compressors and the music's effects come up, no error in 833 posts, mixer thread about 15% of
  one core, no output underruns after loading. The only source not played is MotionSource.
- The game took 2.5 minutes from loading its code to Unity's start once in this session (black
  screen): before any sound call, also seen once on Wwise; not caused by the engine.

**What is still missing or approximate (the whole engine, after stage 6)**:
- **Rumble**: MotionSource (157 sounds). The game adds the haptic output only with a gamepad
  connected (`InputManager`), so on a phone alone Wwise gives no rumble either; with a gamepad it
  would need Android's controller vibrator through Java. Not done.
- **Effects not run**: Tremolo (1), Harmonizer (1), Meter (on the master bus, bypassed), the
  Mastering Suite (a peak limiter stands in). RTPCs on effect parameters and the effect objects'
  stored parameter overrides are not applied (only bypass RTPCs).
- **Music**: stingers (none is ever triggered: no Trigger action in any bank and the game never
  calls `PostTrigger`), music callbacks (the game asks for none), switch tracks changing while they
  play, "last exit position" entry, playlist jumps, pausing the music's timeline.
- **Spatial**: reverb heard through portals from other rooms (an emitter's room reverb is scaled by
  the wall/portal factor instead), the early-reflection pattern, Wwise's geometric diffraction.
- **Voices**: priority when losers are killed (only oldest/newest), virtual-voice queue behaviours,
  multichannel 3D panning; Set/Reset actions on "all objects".
- **Approximations by design**: every filter curve (LPF/HPF 0..100), the reverb, the effects and the
  limiter are own algorithms from Wwise's settings, not Wwise's DSP; several positions as the
  nearest; inferred bank bits (global limit, game-defined sends, compressor field order).
- **Not verified in the game**: dialogue (external sources; tested offline only), crossfades and
  continuous switches (no such object in the tested stretch), the in-world music distortion.
- Nobody has compared it with Wwise by recording: Wwise's own output capture writes nothing on
  Android.

## 2026-11-23 (night): Vorbis codebooks rebuilt from aoTuV

Wwise Vorbis files name their codebooks by number in a fixed list. Until now the engine compiled
in vgmstream's copy of that list, which ww2ogg once extracted from Wwise. The user chose to
rebuild it from aoTuV, the encoder the codebooks come from.

- `tools/sound/engine/make_codebooks.py` reads aoTuV 6.03's codebook headers
  (https://github.com/AO-Yumi/vorbis_aotuv, BSD, pinned at `01157fe`, tag beta6.03-2018), packs
  each codebook as libvorbis does (`vorbis_staticbook_pack`, ported), and:
  - `compare`: unpacks vgmstream's list the way the engine did and compares position by position.
    Result: **all 598 entries bit-identical**, and the list is simply aoTuV's
    `floor_books.h`, `res_books_uncoupled.h` and `res_books_stereo.h` codebooks in declaration
    order (812 in all; the 214 5.1 codebooks are not in the list).
  - `generate`: writes `mse_books.h`, the list in standard Vorbis codebook form, from aoTuV alone.
- `build_engine.sh` fetches aoTuV and generates the table; vgmstream's table is no longer used
  (vgmstream's licence stays: the Vorbis setup rebuild and the PTADPCM table are ported from it).
  The APK's licences folder gains `aotuv-LICENCE.txt`. `vorbis_ww.cpp` copies the standard-form
  codebook instead of unpacking Wwise's reduced form.
- Checked on the Fold: ten Vorbis files decode byte-identically before and after; all 2,885 loose
  files decode, bank media as before (56,385; the 46 cut-short prefetch copies as always). New
  NO_GAME APK installed; the game starts on it.

## 2026-11-23: Frame Rate Limit setting fixed

The user reported that Graphics > Frame Rate Limit changed nothing. The game's logic
(GraphicsStateService.dll, `DisplayOutputHandler.UpdateFrameTiming`) is desktop style: with vSync
On the limit is only `QualitySettings.vSyncCount` = 1..4 (refresh / N) and `targetFrameRate = -1`;
with vSync Off it is `targetFrameRate` = the slider, or -1 at the slider's top ("unlimited").
Measured on the Fold (SurfaceFlinger timestats, `tools/fps.sh`, main menu):

| vSyncCount | targetFrameRate | presented |
|---|---|---|
| 1, 2 or 4 | -1 | ~30 fps every time |
| 0 | -1 | ~30 fps |
| any | 20 / 60 | 20 / 42-46 fps |

Unity on Android ignores vSyncCount, and -1 means Android's default of 30. So every vSync step
and "unlimited" ran at 30; only a number with vSync Off worked.

Fix: `tools/compat/FrameRate.cs` + two `redirect` rules in patches.txt (set_vSyncCount,
set_targetFrameRate). The real target becomes refresh / vSyncCount while vSyncCount > 0, the
display's highest refresh rate for -1, else the number given; vSyncCount is still passed on so
the menu's step labels (read back from it) stay right. Checked through the real settings menu:
vSync On 30 / 60 / 120 -> 31 / 61 / 121 fps; vSync Off slider 30 -> 30, top -> 122 (120 Hz panel).
The menu at 60 is GPU-bound at times (Samsung overlay GPU 80-100 %).

Also: `tools/urp.sh` takes `fps=N` / `vsync=N` (raw Unity values, not through FrameRate.cs) and
`info` reports refresh rates; `tools/fps.sh ["<urp tokens>"]` measures what is really presented.
Testing trick used: build on the PC and copy `work/native/libil2cpp.so` + `work/data/Metadata/
global-metadata.dat` into `<files>/pkg` via `run-as`, changing `<files>/pkg/.built` so the shell
re-stages the metadata (MouseActivity.stageIl2cppData).

Follow-up the same day: with vSync Off at 40, Samsung's FPS overlay showed ~76 while walking.
The game was at 40 (SurfaceFlinger: game layer 252 frames vs. 672 for the controls window
over the same seconds): TouchControlsView invalidated on every touch-move event, so the controls
window redrew at the panel's 120 Hz, and the overlay counts every frame of the app. Now:
- `Pad.cs` writes `Time.frameCount` to the shared PadState buffer (offset 48).
- `TouchControlsView` play-mode redraws go through `requestRedraw()`: a Choreographer callback
  that draws on the first vsync after the game's frame number has changed (or after 100 ms if the
  game shows nothing new, or at once if the number is 0 = old game build). A move event only asks
  for a redraw when a stick moved; a look-drag no longer redraws at all. The editor is unchanged.
- Measured holding the stick: controls 262 frames vs. game 283; overlay reads 40. Look-drag: no
  controls frames.
- Not fixed, noticed: the game's own frames at a 40 limit are not evenly spaced (mostly 20-25 ms,
  some 42-50 ms). Fixed next, below.

### Frame pacing (same day)

Unity's Android cap is a CPU timer that follows a late frame with early ones, and Unity's real
pacer (Swappy, "Optimized Frame Pacing") is `libswappywrapper.so`, which Unity's Gradle build
compiles from `androidx.games:games-frame-pacing`. Neither is available here (only a descriptor of
2.1.2 in the Gradle cache). So `libmousefg.so` (tools/framegen/mousefg.cpp, section "frame
pacing") now also runs with frame generation off, in a pacing-only mode:
- `FrameGen.start` -> `startPacing` -> `installPacing()`: the same GOT patch of libunity's `dlsym`.
  `preloadEngine(path)` first loads libunity.so by path: in the NO_GAME APK it is only reachable
  through MouseActivity's link folder, so `dlopen("libunity.so")` by name failed (frame
  generation itself had the same latent problem there; that path is untested since).
- Device creation adds `VK_GOOGLE_display_timing`; one more swapchain image is asked for.
- `vkQueuePresentKHR`: frames get desired present times on an even grid of the interval; Unity's
  render thread is held until the previous slot. Lead (extra time beyond one interval) learnt from
  `vkGetPastPresentationTimingGOOGLE`: up when a frame is shown later than asked beyond the
  screen's own delay (~1 refresh, measured as the window's minimum), down 1 ms per 5 s. A frame
  too late even for the lead starts a new grid. Log: `MouseFG: paced at ...` every 5 s.
- `FrameRate.cs` calls `mousefg_set_frame_interval` (P/Invoke "mousefg"); when it answers "paced",
  Unity's own cap is lifted to the display rate. Frame generation on (or no display timing):
  Unity's cap as before.
- Tried and dropped: desired time = previous frame's real present time + interval, with the game
  held until that report: too little overlap, the title screen fell to 35 fps.
- Debug: `tools/urp.sh "pace=0|1"` (A/B at the same spot) and `"lead=<ms>"` (-1 = learn).

The on-screen controls also mattered: repainting the full-screen controls window at every game
frame while the stick moved delayed the game's frames (walking paced: 35-44 % on time, 82-93 %
with stick redraws disabled; frame-rate hints/touch boost off made no difference). Each stick is
now drawn by its own small `StickView` next to TouchControlsView (sized to the stick's reach,
moved by translation, repainted alone); the main view draws sticks only in the editor.

Measured at a 40 limit (% of frames 25 ms apart, SurfaceFlinger timestats, A/B by `pace=`):

| | Unity's cap | paced |
|---|---|---|
| title screen | ~64 % (20/29 ms spread) | 100 % |
| gameplay, standing | 29-30 % | 95-97 % |
| turning (look drag) | 30-36 % | 98-100 % |
| stick held, walking back | 31-39 % | 100 % |
| stick held, walking forward (GPU at 100 %, ~37.7 fps) | 30-35 % | 57 % |
| thumb sliding on the stick all the time | 29-33 % | 48-57 % |

Where the GPU cannot render 40 fps no pacing makes it even: a lower limit (30) or render scale
is the remedy there. The lead costs up to one frame interval of latency while it is high (it is
high after loading screens and comes down over ~2 minutes).

## 2026-11-23: crash a few minutes into gameplay (sound engine, generated sources)

- **Seen**: SIGSEGV at address 0x14 on UnityMain, always in `libmousesound.so`
  `mse::make_generator` <- `Engine::start_sound` <- `post_event` (4 tombstones, 1-8 min in).
  Symbolised by relinking `.cache/sound-build/obj` without strip (same code bytes at the pc).
- **Cause**: in these banks every Silence/Sine/Tone Generator sound has an empty inline
  parameter block; its settings are in an FxCustom item whose id is the sound's source id
  (checked over all banks). The engine passed the empty block, and the Tone branch read
  `p[20]` without a size check -> null + 0x14. Tone is used by `Play_PlayerDamage_Switch` and
  the explosion events (barrels, cannon, double barrel, detonate), hence "after a few minutes".
  Silence did not crash but lasted 0 s (sequences that use it as a 1-4 s gap ran short).
- **Fix**: `start_sound` takes the FxCustom's block when the sound's own is empty
  (`engine.cpp`); `make_generator` checks the size before `p[20]` (`decoder.cpp`).
- **Checked** offline on the phone (`msetool render`): Play_PlayerDamage_Switch (tone 100 ms),
  Play_barell_explosion + Play_Cannon_Explode (tone 800 ms), Play_BeepSweep_RTPC (1 s) play
  with no crash. New NO_GAME APK installed. Not yet played in the game.

## 2026-11-25: weapon wheel long press, rumble on the controller

Installed on the Fold the same day (NO_GAME APK + PC game build in `<files>/pkg`); the user
tested the first version, see Rumble below.

- **Weapon wheel (on-screen Weapons = gamepad Y)**: the game opens the wheel after Y is held
  0.25 s (`StarterAssetsInputs.HandleInventoryKey`) and picks the highlighted slot when Y is let go.
  The wheel is a FunctionalUiWindow, which calls `Utilities.EnableCursor` -> the shell sees a menu
  -> `TouchControlsView.modePoll` called `releaseAll()` -> Y went up and the wheel closed at once,
  picking slot 0. Now going into a menu keeps a held Y (everything else is still let go:
  `releaseForMenu`), the button stays drawn while held, and a finger picks the slot through the
  left stick (the wheel reads `UI/InventorySelectionStick` = `<Gamepad>/leftStick`, dead zone
  0.5): the finger holding Y sliding from where it was when the wheel opened, or a second finger
  dragged anywhere; 40 dp of travel = full push. Letting go of Y picks, as on a controller.
- **Rumble**: the game adds a Wwise Motion output (`AddOutput("Default_Motion_Device", 0)`)
  whenever `Gamepad.current != null` -- the on-screen controls' virtual pad counts. Wwise's
  Android `libAkMotion.so` (AkMotionSink/Android) only ever drives the vibrator it gets from the
  activity's `getSystemService("vibrator")` (called from native code), the phone's.
  - First try: return the controller's vibrator there, and re-add the output on controller
    changes (`Rumble.cs`, reflection on `InputManager.UpdateControllerVibration`). On the Fold
    with a DualSense Edge: rumble only when the controller was connected before the game
    started -- the plug-in keeps the object it got for good (it looks it up outside AddOutput),
    and Android 15+ touch feedback (`ViewRootImpl` -> `getSystemService(Vibrator.class)
    .performHapticFeedback`) went to the controller too ("performHapticFeedback is not supported").
  - Now: `ControllerRumble.Target`, a `Vibrator` subclass that forwards every call to whatever is
    connected at that moment (controller motors, else the phone), handed only to native callers
    (the frame below `getSystemService` is a native method, or there is none). The plug-in finds
    its methods with `GetObjectClass`, but Unity's engine also asks from native code
    (`SystemInfo.supportsVibration`) and calls `android/os/Vibrator` methods, so it must be a
    real `Vibrator`. Its constructor is public in the framework but package-private in the
    SDK's android.jar: `tools/apk/compile-stubs/android/os/Vibrator.java` is put ahead of
    android.jar for javac only (build_apk.sh), never dexed. If the device refuses the hidden
    constructor, the shell falls back to the controller's own vibrator (logcat `rumble: no
    forwarding vibrator`). `Rumble.cs` and PadState offset 52 were removed again.
- **Built-in sound engine still has no rumble**: MotionSource (157 sounds) is not played. Each one
  is an FxCustom (plug-in 0x01990002, 38-byte block) whose params 2 and 4 are driven by time
  modulator curves (e.g. kick: 0.5 s curves), on the `GameplayHaptics` bus under
  `Motion Factory Bus` (`haptic_strength` RTPC). Doing it means rendering those two curves per
  voice to motor levels and sending them to the controller's vibrator from Java.
- To check on the phone: hold Weapons in game (wheel stays open, slide to pick, let go to equip);
  short tap still swaps to the previous weapon; with sound engine = Wwise and a controller
  connected, rumble on the controller only; connect or disconnect a controller mid-game
  (logcat tag MouseDroid: `rumble: now on the controller` / `the phone`).

## 2026-11-28: "Get from Steam" for Lossless.dll fixed

Reproduced on a OnePlus Pad 3 (Android 16, NO_GAME APK, signed in): the download failed after a
few seconds with "executor rejected". Two bugs in `launcher/SteamDepot.java`, both only hit by
apps with more than one Windows depot (the game download asks for one depot, so it was fine):

- A JavaSteam CDN `Client` was opened and closed per depot. `Client.close()` shuts down the
  dispatcher of the OkHttp client it shares with the `SteamClient`, so the next depot's manifest
  request was refused ("executor rejected" is OkHttp's message). Now one `Client` per download.
- Lossless Scaling (993090) has depot 993091 (`realm=steamglobal`, Lossless.dll 7,521,280 bytes)
  and 993092 (`realm=steamchina`, an older 5,435,904-byte Lossless.dll). The China one came
  second and overwrote the right file. Depots with a realm other than `steamglobal` are skipped.
  (228989/229007 are Steam's redistributable depots with no public manifest; skipped as before.)

The launcher log now lists each depot's config and which depot a single-file pick came from.
Checked on the Pad 3: Lossless.dll downloads in about 3 s, and its SHA-1 (df6f6066…) is the
same as the PC's Steam copy.

## 2026-11-28: render scale, FSR 1 and automatic heat control

The user saw 100+ °C GPU on the OnePlus Pad 3 (High, Resolution 2714x1920). Measured with
`tools/urp.sh` at one spot (limit 40 fps, display 60 Hz): GPU sensors (`gpuss-*`) 103-105 °C at
31 fps; render scale 0.7 -> ~80 °C, 40 fps; volumetric lighting off at scale 1 -> ~84 °C, 40 fps;
volumetric quality Low -> still 104 °C. Android's HAL calls the GPU severe at 105 °C (shutdown 125).

New launcher card "Render scale & heat" (`launcher/RenderCard.java`): render scale 50-100 %
(no 95: URP draws anything within 5 % of 1 at 1), FSR 1 upscaling, automatic heat control.
Defaults 100 %, FSR off, heat control on. Read when the game starts.

- `shell/HeatControl.java` puts the settings into PadState (offsets 52-63, buffer now 128 bytes)
  and runs a thread: every 2 s the hottest `/sys/class/thermal/*` zone whose type starts with
  `gpu` (readable by the app on the Pad); >= 95 °C lowers a heat factor by 0.05 (every 4 s),
  >= 100 °C by 0.1 every tick, <= 85 °C for 15 s raises it again; never below scale 0.5. No
  sensors -> `PowerManager.getThermalHeadroom(10)` (0.9 / 1.0 / 0.75). Logcat tag `MouseHeat`.
- `tools/compat/RenderScale.cs` (every frame from DiagBehaviour): renderScale = game's own x
  launcher x heat; a value the game sets is taken as the new base. URP's upscalingFilter = FSR
  only while the scale is below 1 (at 1 URP would still run the EASU pass).
- The PC build stripped Scaling Setup's `_GAMMA_20` and FinalPost's `_RCAS` variants. EASU's
  converted program ends by squaring the colour (gamma 2.0 -> linear), so with no encode before it
  the picture came out far too dark. `convert.py` now has `SHADER_FIXES` (same form as the debug
  overrides, keyed by shader name, so only that shader's programs get new keys) that drops the
  square: EASU runs on linear colour. No RCAS sharpening pass. After this, data must be rebuilt
  (PC: build_pc.sh --data-only, only globalgamemanagers changes; phone: its data stage reruns).
- Checked on the Pad 3: the card, settings reaching the game, heat steps applied live (1.0 ->
  0.55 with FSR selected), FSR brightness same as native, edges visibly crisper than Linear at
  0.65. A 90/80 °C band was tried first: a heat-soaked tablet sits at 86-89 °C even at 0.55 /
  40 fps, so it slid to the floor and never came back; hence 95/85.
- `urp.sh` info shows upscalingFilter and FSR sharpness. Note `urp.sh "scale=x"` now becomes the
  base that launcher and heat multiply.

## 2026-11-29: gyro aiming

Asked for by the user: aim by turning the device, turned on in the launcher (off by default since v0.2.0: directions not yet confirmed on a device).

- Launcher card "Gyro aiming" (`launcher/GyroCard.java`): on/off (pref `gyro_aim`, default off) and
  sensitivity 0.5-4.0x (pref `gyro_sens` in tenths, default 15 = 1.5x). Read when the game starts.
- `shell/GyroAim.java` (MouseActivity: created in onCreate, listens between onResume/onPause):
  `TYPE_GYROSCOPE` at 200 Hz on the main thread, rates mapped to the screen's axes by display
  rotation (sensorLandscape can be either way round), yaw = turn about the screen's up axis,
  pitch = about its right axis ("local space"), tightening below 1.2 deg/s against shake and drift,
  gaps over 0.1 s not integrated. Integrated degrees x sensitivity go into PadState offsets 64/68
  (int, 1/4096 degree, ever increasing). Logcat tag `MouseGyro`. No gyroscope -> nothing happens.
- `tools/compat/Pad.cs` adds the differences to the same look the touch area uses, so it goes
  through ApplyGyro (zoom multiplier applies) and is dropped while no one takes it (menus, cutscenes).
- Built: compat compiles, `build/MouseDroid-nogame.apk` rebuilt. Not tried on a device yet
  (directions of yaw/pitch to confirm by hand).

## Known open issues

1. One EXPERIMENT patch is left in `patches.txt` (`applyUIPostProcessToBackbuffer` = false); volumetric lighting and rain run again but are not yet compared with the PC version.
2. **6 ComputeShaders are unconverted**: Rain, TiledDeferredVolumetricLighting, GenerateVolumeTiles, ProceduralSkybox, VrsTexture, a probe-volume debug shader.
3. `HDRDebugView` (debug only) fails to convert: its pixel shader writes a UAV texture.
4. "Attempting to draw with missing bindings" appears 2–4 times per run; the shader isn't identified yet.
5. (fixed 2026-11-18: the real Wwise engine replaced the stubs.)
6. Calibration and settings preview panes are black (probably render-texture or compute related).
7. Shader approximations that may show up as visual differences:
   - inline sampler states are replaced by each texture's own sampler (as Unity does on GLES);
   - `UnityPerMaterial` layouts can differ per variant, so the SRP batcher may refuse some shaders (costs CPU, rendering stays correct);
   - stage bits for geometry, hull and domain shaders are guesses (7 programs).
8. Missing-script warnings (DevConsole, benchmark/test menus): dev-only objects, probably harmless.
9. Performance not measured yet. Debug unstripped `libil2cpp.so` is 391 MB (246 MB APK).

---

## What to do next

### 1. Compute shaders (unblocks gameplay)
- Decode the `ComputeShader` serialized format, and find a Unity 6 Vulkan compute reference (Unity's built-in compute shaders, or another Unity game).
- Extend `convert.py`: HLSLcc compute output → SPIR-V; storage buffers and images (UAVs) in parameters; thread-group sizes.
- Remove the temporary `Rain.Setup` patch.
- Verify gameplay lighting, volumetrics and rain on the Fold.

### 2. Gameplay stabilisation
- Identify the "missing bindings" shader (log shader names in `MouseDiag`, or through a Compat hook).
- Make the Wwise C# layer inert: patch `AkSoundEngine` / `AkRoom` / `AkInitializer` entry points instead of relying on stubs.
- Check the cold-start shader compile time; consider clearing `GraphicsSettings.m_PreloadedShaders` (raw byte patch, since UnityPy's type tree for GraphicsSettings is 4 bytes short).
- Measure FPS and memory. Pick sensible defaults for resolution scale and quality; consider re-enabling `-O2` vs `-Os` and stripping the build.

### 3. Controls (on-screen controls done 2026-11-18, see above)
- Play through a level with the default layout and tune it; try the folded (cover) screen.
- Test a real Bluetooth controller (DualSense / Xbox), including rumble.

### 4. Audio (done 2026-11-18, see above; the options below are history)
- Option A: stay silent.
- Option B: the user supplies Wwise 2024.1.13 Android libraries from Audiokinetic's Launcher. Then rebuild the Wwise C# API for Android and ship the Android SoundBank layout. The Windows banks use Vorbis, Opus and PTADPCM, all supported on Android. MasteringSuite and AkMotion plugins also need checking.

### 5. Launcher and distribution (as in SilksongAndroid)
- Kotlin launcher: Steam login (JavaSteam) to download depot 2416451, or pick a folder that contains MOUSE.
- Move the pipeline on-device:
  - IL2CPP conversion and native compile, as Silksong already does;
  - shader conversion: port `convert.py` to C# and ship HLSLcc+glslang as an arm64 `.so`, or ship a pre-built shader cache;
  - data retargeting: `unityfs.py`/`retarget_*.py` → C# bundle-surgery.
- Folder permissions, catalog root and CRCs handled automatically.
- No game content in the APK (same legal model as Silksong).

### 6. Nice-to-haves
- Foldable: half-folded mode done 2026-11-19 (see above).
- Steam Cloud saves.
- Mod support (BepInEx weaving, as in Silksong).

---

## How to rebuild and test

```bash
# from D:\Games\MouseDroid, Git Bash, phone on USB (serial RFGL7221FCD)
# everything in one command, from the game folder (code and data in parallel, unchanged data skipped;
# checks the toolchain first; --install also puts APK, data.apk, bundles and sound banks on the phone):
bash tools/build_pc.sh "D:\SteamLibrary\steamapps\common\MOUSE" [--install] [--code-only|--data-only] [--force-data]
# or step by step:
bash tools/build_game.sh          # code: assemblies → patches → IL2CPP → libil2cpp.so → APK (game folder: MOUSE_GAME_DATA)
bash tools/deploy.sh 50           # data.apk → install → delta push → launch → work/run-N.log, work/shot_s.png

# after changing the shader converter (bump CONVERTER_VERSION in convert.py):
PY=<venv python>; $PY tools/data-port/retarget_data.py <MOUSE_Data>/data.unity3d work/image/data.unity3d .cache/shadercache
ONLY_SHADER_BUNDLES=1 $PY tools/data-port/retarget_bundles.py <MOUSE_Data>/StreamingAssets/aa/StandaloneWindows64 work/aa/StandaloneWindows64 .cache/shadercache
# then push the bundles listed in work/aa/StandaloneWindows64/changed.txt and run deploy.sh

# the APK with no game in it; everything else happens on the phone ("Build on this phone")
NO_GAME=1 bash tools/apk/build_apk.sh - work/stubs build/MouseDroid-nogame.apk
# the phone's data tools, run the phone's way on this PC (see stage D): python -S -E -s work/pyphone/run.py <tool> <args>
```

Gotchas:
- Use `MSYS_NO_PATHCONV=1` for any adb command with a `/sdcard/...` path.
- The Python tools need a venv with `UnityPy`, `lz4`, `dnfile` and `pillow`.
- The game folder on the phone is `/sdcard/Android/data/dev.mousedroid/files/` (`data.apk`, `aa/StandaloneWindows64/`).
