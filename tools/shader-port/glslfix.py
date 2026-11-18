"""Rewrite HLSLcc's Vulkan GLSL into the shape Unity's Vulkan backend binds.

HLSLcc (the public one) declares every D3D texture and sampler separately --
`texture2D _MainTex; sampler sampler_MainTex;` -- and samples through
`sampler2D(_MainTex, sampler_MainTex)`. Unity's Vulkan programs use one
combined image sampler per texture, named after the texture, and the engine
binds the texture's own sampler state to it. So each texture is fused with
whatever sampler it is used with, which is also how Unity treats inline
sampler states on platforms without separate samplers.

Precision qualifiers are dropped: the D3D bytecode has no notion of them, so
any mediump HLSLcc emits is a guess, and on Adreno RelaxedPrecision really
does compute in fp16.
"""
import re

_PREC = r'(?:(?:highp|mediump|lowp)\s+)?'
DECL = re.compile(r'^layout\(set = (\d+), binding = (\d+)(?P<rest>[^)]*)\)\s*(?P<q>(?:readonly |writeonly |coherent |restrict )*)uniform\s+' + _PREC +
                  r'(?P<type>\w+)\s+(?P<name>\w+)(?P<arr>\[[^\]]*\])?\s*(?P<tail>[;{])', re.M)
USE = re.compile(r'\b(?P<ctor>[iu]?sampler\w+)\(\s*(?P<tex>\w+)\s*,\s*(?P<smp>\w+)\s*\)')
TEX_TO_SMP = {
    'texture1D': 'sampler1D', 'texture2D': 'sampler2D', 'texture3D': 'sampler3D', 'textureCube': 'samplerCube',
    'texture1DArray': 'sampler1DArray', 'texture2DArray': 'sampler2DArray', 'textureCubeArray': 'samplerCubeArray',
    'texture2DMS': 'sampler2DMS', 'texture2DMSArray': 'sampler2DMSArray', 'textureBuffer': 'samplerBuffer',
}


class FuseError(Exception):
    pass


FB_TEX = '_UnityFBInput'


def _replace_calls(src, head, repl):
    """Replace every call that starts with `head` (up to its matching parenthesis) by `repl`."""
    out = []; i = 0
    while True:
        j = src.find(head, i)
        if j < 0:
            return ''.join(out) + src[i:]
        depth = 0; k = j
        while True:
            c = src[k]
            if c == '(': depth += 1
            elif c == ')':
                depth -= 1
                if depth == 0: break
            k += 1
        out.append(src[i:j]); out.append(repl); i = k + 1


def flip_y(src, stage):
    """Negate gl_Position.y in the last stage before rasterisation.

    Unity's own (internal) HLSLcc ends every Vulkan vertex shader with
    `gl_Position.y = -gl_Position.y;` -- seen in its compiled output -- and the
    engine's Vulkan backend is set up for that. The public HLSLcc does not,
    and without it everything renders upside down. Wrapping main() covers
    every early return; a geometry shader flips before each EmitVertex()."""
    if stage == 'geom':
        return re.sub(r'\bEmitVertex\(\);', 'gl_Position.y = -gl_Position.y; EmitVertex();', src)
    if not re.search(r'\bvoid\s+main\s*\(\s*\)', src):
        raise FuseError('no main() to wrap')
    src = re.sub(r'\bvoid\s+main\s*\(\s*\)', 'void hlslcc_main()', src, count=1)
    return src + '\nvoid main()\n{\n    hlslcc_main();\n    gl_Position.y = -gl_Position.y;\n}\n'


def _combined_type(tex_type, ctors):
    if len(ctors) > 1:
        raise FuseError('texture sampled as ' + ', '.join(sorted(ctors)))
    if ctors:
        return next(iter(ctors))
    prefix = tex_type[0] if tex_type[0] in 'iu' and tex_type[1:].startswith('texture') else ''
    base = tex_type[len(prefix):]
    if base not in TEX_TO_SMP:
        raise FuseError('unknown texture type ' + tex_type)
    return prefix + TEX_TO_SMP[base]


def fuse(sources, bindings, keep_bindings=False):
    """Rewrite every stage of one program.

    sources: list of GLSL strings, in pipeline order.
    bindings: dict name -> set-0 binding, shared by the stages (filled in here).
    Returns (new sources, textures: dict name -> combined type)."""
    textures = {}
    fb_bindings = {}
    out = []
    # Storage buffers are not `uniform` declarations and keep the bindings HLSLcc gave them;
    # the textures renumbered below must not land on one of those.
    taken = {int(b) for src in sources for b in re.findall(r'layout\(set = 0, binding = (\d+)[^)]*\)\s*(?:readonly |coherent )*buffer\b', src)}

    def fresh():
        used = taken | set(bindings.values())
        return next(i for i in range(len(used) + 1) if i not in used)

    for src in sources:
        decls = list(DECL.finditer(src))
        tex_types = {m['name']: m['type'] for m in decls if 'texture' in m['type'] and not m['type'].startswith('image')}
        samplers = {m['name'] for m in decls if m['type'] in ('sampler', 'samplerShadow')}
        uses = {}
        for u in USE.finditer(src):
            if u['tex'] in tex_types:
                uses.setdefault(u['tex'], set()).add(u['ctor'])
        combined = {n: _combined_type(t, uses.get(n, set())) for n, t in tex_types.items()}
        for n, t in combined.items():
            if textures.setdefault(n, t) != t:
                raise FuseError(f'{n} sampled as {textures[n]} and {t} in different stages')

        src = USE.sub(lambda u: u['tex'] if u['tex'] in tex_types else u.group(0), src)

        # Framebuffer inputs. The D3D11 compile reads the attachments of the current render
        # pass as textures `_UnityFBInputN` (Load at the pixel's own coordinate); on Vulkan
        # the engine supplies them as input attachments of the subpass and looks for a
        # variable `hlslcc_fbinput_N`, which is what Unity's own Vulkan compile declares
        # (HLSLcc: set 2, bindings in order of appearance).
        # (array and multisampled inputs -- XR and MSAA variants -- are left as textures)
        fb = {n: int(n[len(FB_TEX):]) for n in tex_types if re.fullmatch(FB_TEX + r'\d', n) and combined[n] == 'sampler2D'}
        for n, i in fb.items():
            src = _replace_calls(src, 'texelFetch(' + n + ',', f'subpassLoad(hlslcc_fbinput_{i})')
            if re.search(r'' + n + r'(?!;)', src):
                raise FuseError(f'framebuffer input {n} used other than through texelFetch')
            del combined[n]; del textures[n]

        def redecl(m):
            name, set_ = m['name'], int(m.group(1))
            if name in samplers:
                return ''
            if name in fb:
                k = fb_bindings.setdefault(name, len(fb_bindings))
                return f'layout(input_attachment_index = {fb[name]}, set = 2, binding = {k}) uniform highp subpassInput hlslcc_fbinput_{fb[name]};'
            if set_ != 0:
                return m.group(0)
            # keep_bindings (compute): storage buffers are not `uniform` declarations and keep
            # HLSLcc's numbers, so everything else must keep them too
            b = int(m.group(2)) if keep_bindings else bindings[name] if name in bindings else bindings.setdefault(name, fresh())
            if name in combined:
                return f'layout(set = 0, binding = {b}) uniform {combined[name]} {name}{m["arr"] or ""};'
            q = m['q'] or ''
            return f'layout(set = 0, binding = {b}{m["rest"]}) {q}uniform {m["type"]} {name}{m["arr"] or ""}{m["tail"]}' if m['tail'] == '{' else \
                   f'layout(set = 0, binding = {b}{m["rest"]}) {q}uniform {m["type"]} {name}{m["arr"] or ""};'
        src = DECL.sub(redecl, src)
        # A write-only image: HLSLcc can only guess a format from the HLSL type (float4 ->
        # rgba32f), and in Vulkan a declared format that differs from the image's own is
        # undefined behaviour. Without a format the write uses whatever the image has.
        src = re.sub(r'^(writeonly layout\(set = \d+, binding = \d+), \w+\)', lambda m: m.group(1) + ')', src, flags=re.M)
        src = re.sub(r'\b(?:mediump|lowp)\s+', '', src)
        # Explicit-LOD compare on cube/array shadow maps is ordinary SPIR-V
        # (OpImageSampleDrefExplicitLod); GLSL just wants the extension named.
        lod_shadow = [n for n, t in combined.items() if t in ('samplerCubeShadow', 'sampler2DArrayShadow', 'samplerCubeArrayShadow')]
        if any(re.search(r'\btextureLod(?:Offset)?\(\s*' + n + r'\b', src) for n in lod_shadow):
            src = re.sub(r'^(#version[^\n]*\n)', r'\1#extension GL_EXT_texture_shadow_lod : require\n', src, count=1, flags=re.M)
        out.append(src)
    return out, textures
