# Unity 6 shader blobs: D3D11 vs Vulkan

What the converter has to read (MOUSE, D3D11) and write (Android, Vulkan).
Everything here was checked against real data: Silksong's Linux depot
(6000.0.50f1) and MOUSE's Windows `unity default resources`, which carries
D3D *and* Vulkan slices of the same 6000.3.13f1 compile.

## Container (`Shader` object)

- `platforms[]` — ShaderCompilerPlatform: 4 = D3D11, 9 = GLES3, 14 = Metal,
  15 = GLCore, 18 = Vulkan. MOUSE ships `[4]` only.
- `offsets / compressedLengths / decompressedLengths` are per platform
  (nested `[[x]]` in 6000.x). Each slice of `compressedBlob` is one LZ4 block.
- Decompressed slice = `int count; {int offset, length, segment}[count];` then
  the entries. Entries are either subprograms or parameter blocks; both start
  with a version int (`0x0C0A75BA` subprogram, `202012090` params).
- `m_ParsedForm…progVertex/progFragment.m_PlayerSubPrograms` is a list of
  slots; each `SerializedPlayerSubProgram` has `m_BlobIndex`, `m_KeywordIndices`,
  `m_ShaderRequirements`, `m_GpuProgramType`. Multiple platforms are concatenated
  in one slot; the GPU program type tells which platform an entry belongs to.
  `m_ParameterBlobIndices` runs parallel to it.

## GPU program types

| type | meaning |
| --- | --- |
| 15 / 16 | D3D11 vertex SM4 / SM5 |
| 17 / 18 | D3D11 pixel SM4 / SM5 |
| 19 / 21 / 22 | D3D11 geometry / hull / domain |
| 6 | GLCore (GLSL text, VS+FS in one program) |
| 25 | SPIR-V (Vulkan) |

**D3D keeps VS and PS as separate subprograms. Vulkan (type 25) puts every
stage into ONE subprogram under `progVertex`; `progFragment` is empty.** D3D
picks a variant for each stage by itself, so the converter writes one program for
every combination of variants that agree on the keywords both stages know (their
`m_SerializedKeywordStateMask`s). The engine takes the program with exactly the
keywords that are on, else the first with the highest score: keywords in common
minus 16 for each one the program has beyond them.

## Subprogram entry

```
int version (0x0C0A75BA); int gpuProgramType; int stats[4] (ALU, TEX, flow, temps)
int nKeywords; string[nKeywords]           the variant's keyword NAMES, alphabetical. The engine matches
                                           variants by these; leave them out and it always uses the first.
int codeLen; byte code[codeLen]; align4
int sourceMap; int nChannels; {int source, target}[nChannels]
```

`ublob.py` reads and writes it; round trip is byte-identical.

### Vulkan `code`

```
u32  flags                  0x02000060 | 0x1 FS has OpKill (discard) | 0x2 FS writes FragDepth
                            | 0x10 VS writes Layer (instanced stereo)
{u32 offset, u32 size}[9]   per stage; [0] = vertex, [1] = fragment, rest 0 so far
u32  colour output mask     bit n = fragment stage writes target n (1 usually, 15 for 4 targets, 0 for none)
byte[16][6]  per-stage hash, same slot order; not MD5/SHA of SPIR-V or SMOL-V
             (we write MD5 of the SPIR-V: unique per module, which is what a cache key needs)
SMOL-V chunks at the offsets above (header is 0xB0 bytes)
```

The flag bits were derived by correlating 900+ Unity-compiled programs with
their SPIR-V: bit 0 is set exactly when the fragment module contains OpKill.

Each chunk is SMOL-V-encoded SPIR-V 1.0 from glslang (generator `0x8000A`),
i.e. Unity's pipeline is DXBC → HLSLcc → GLSL → glslang. `smolv.py` encodes
and decodes it byte-identically to the C++ library.

### Vulkan bindings

- Textures: combined image samplers, descriptor set 0.
- Uniform blocks: descriptor set 1.
- Param `index` = `stageMask << 24 | set << 16 | binding`; vertex = 0x04,
  fragment = 0x08. Example: `VGlobals…` = `0x04010001` (VS, set 1, binding 1).
- `$Globals` becomes `VGlobals<hash>` / `PGlobals<hash>` per stage.
- Vertex inputs are `Location n`, mirrored in `channels` as (location, VertexComponent).

### Segments

Large shaders split a platform's blob into several LZ4 segments
(`offsets[platform][segment]`). The entry table is in segment 0 and each
entry's third field names the segment holding it.

### Vertex channels

`channels` pairs a mesh channel (0 position, 3 color, 4 texcoord0, …) with a
target. D3D targets are semantic-based (POSITION 0, NORMAL 1, TANGENT 2,
COLOR 3, TEXCOORDn 5+n); Vulkan targets are `13 + location` (Attrib0 = 13).

## Parameter entry

```
int version (202012090)
int nCB; { string name; int size; int nParams; CBParam[]; int nStructs; Struct[] }[nCB]
int nBinds; { string name; int kind; ... }[nBinds]
  kind 0 texture { int index; int samplerIndex; u32 (dim << 1 | multisampled) }
  kind 1 cbuffer binding / 2 buffer { int index; int arraySize }
  kind 3 UAV { int index; int originalIndex }
  kind 4 sampler { int bindPoint; u32 sampler }
CBParam = { string name; int type, rows, cols, isMatrix, arraySize, offset }
```

The first cbuffer has no name and size 0: its params are values outside any buffer. A
Vulkan program lists its specialization constants there, `offset` = `stageMask << 24 |
constant id`. The one that matters is `UNITY_RUNTIME_INSTANCING_ARRAY_SIZE` (int, constant
0), the length of the tables in `UnityInstancing_…` buffers. HLSLcc declares it as 2, and
`VKGpuProgram::Prepare` sets the real length only for programs that list it. Without the
entry nothing complains, but every instance after the second reads past the table.

In 6000.3 the D3D compile factors parameters shared across variants out into
`m_CommonParameters` (cbuffers flagged `m_IsPartialCB`). The converter writes
complete per-program parameter blocks and empties the common set.
