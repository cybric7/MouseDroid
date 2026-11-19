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
| Audio | **Wwise runs** (2026-11-18): real Android engine, the PC SoundBanks load, output streams open on the Fold; not yet listened through in gameplay |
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
bash tools/build_game.sh          # code: assemblies → patches → IL2CPP → libil2cpp.so → APK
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
