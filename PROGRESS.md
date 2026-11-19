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
| On-device build (as Silksong does) | Not started; everything is built on the PC |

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
```

Gotchas:
- Use `MSYS_NO_PATHCONV=1` for any adb command with a `/sdcard/...` path.
- The Python tools need a venv with `UnityPy`, `lz4`, `dnfile` and `pillow`.
- The game folder on the phone is `/sdcard/Android/data/dev.mousedroid/files/` (`data.apk`, `aa/StandaloneWindows64/`).
