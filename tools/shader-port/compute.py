"""D3D11 -> Vulkan conversion of Unity ComputeShader objects.

A ComputeShader holds one `variants` entry per graphics API (targetRenderer 2 =
D3D11, 21 = Vulkan). Each kernel has `uniqueVariants` (one per keyword set that
compiled differently); a unique variant carries its code and resource tables.
On D3D the code is DXBC with the reflection chunk stripped, on Vulkan it is
plain SPIR-V (no SMOL-V, no header).

Vulkan bind points (from Unity's own Vulkan build of Internal-Skinning, and from
GfxDeviceVK::UpdateComputeResources): bits 0-15 binding, 16-20 descriptor set.
  cbs         set 1                     `$Globals` is named `CGlobals`
  textures    set 0, combined sampler   samplerBindPoint -1
  inBuffers   set 0
  outBuffers  set 0 | 0x02000000        | 0x80000000 for a texture (image)
An append/consume buffer's counter is bound by the engine at binding + 1.
"""
import os, struct, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import dxbc, glslfix, spv
from convert import write_file, check_room

UNITYVK = os.environ.get('MOUSE_UNITYVK') or os.path.join(HERE, 'native', 'unityvk.exe')   # the phone names its own build
HLSLCC_FLAGS = 0x40000 | 0x1 | 0x8000000
D3D11, VULKAN = 2, 21
OUT_BUFFER, OUT_TEXTURE = 0x02000000, 0x80000000


class ComputeError(Exception):
    pass


def kernel_params(variant, u):
    """The parameter dict dxbc.build_rdef wants, from a D3D unique variant's tables."""
    cbuffers, binds = [], []
    for res, ci in zip(u['cbs'], u['cbVariantIndices']):
        cb = variant['constantBuffers'][ci]
        ps = [dict(name=p['name'], type=p['type'], rows=p['rowCount'] if p['rowCount'] > 1 else 1,
                   cols=4 if p['rowCount'] > 1 else p['colCount'], matrix=int(p['rowCount'] > 1), arr=p['arraySize'], index=p['offset'])
              for p in cb['params']]
        cbuffers.append(dict(name=cb['name'], size=cb['byteSize'], params=ps, structs=[]))
        binds.append(dict(name=cb['name'], kind=1, index=res['bindPoint'], arr=0))
    decl = dxbc.declarations(bytes(u['code']))
    srv = lambda r: decl.get(('srv', r), {}); uav = lambda r: decl.get(('uav', r), {})
    for t in u['textures']:
        binds.append(dict(name=t['name'], kind=0, index=t['bindPoint'], sampler=t['samplerBindPoint'], extra=t['texDimension'] << 1,
                          ret=srv(t['bindPoint']).get('ret', 5)))
    for s in u['builtinSamplers']:
        binds.append(dict(name='', kind=4, bind=s['bindPoint'], sampler=s['sampler']))
    for b in u['inBuffers']:
        binds.append(dict(name=b['name'], kind=2, index=b['bindPoint'], arr=0, stride=srv(b['bindPoint']).get('stride')))
    for b in u['outBuffers']:
        d = uav(b['bindPoint'])
        if b['texDimension'] > 0:
            binds.append(dict(name=b['name'], kind=5, index=b['bindPoint'], dim=b['texDimension'], ret=d.get('ret', 5)))
        else:
            binds.append(dict(name=b['name'], kind=3, index=b['bindPoint'], orig=b['bindPoint'], stride=d.get('stride'), counter=d.get('counter')))
    return dict(cbuffers=cbuffers, binds=binds)


def translate(code, params, work, tag, shader=None):
    """DXBC kernel -> (GLSL, SPIR-V bytes)."""
    os.makedirs(work, exist_ok=True)
    base = os.path.join(work, tag)
    write_file(base + '.dxbc', dxbc.with_rdef(code, params))
    for ext in ('.s.0.glsl', '.s.err', '.spv', '.spv.err'):
        if os.path.exists(base + ext): os.remove(base + ext)
    write_file(base + '.hlsl.jobs', f'{base}.s\t{HLSLCC_FLAGS:x}\t{base}.dxbc\n')
    subprocess.run([UNITYVK, 'hlsl', base + '.hlsl.jobs'], capture_output=True)
    if not os.path.exists(base + '.s.0.glsl'):
        raise ComputeError('hlslcc: ' + (open(base + '.s.err').read() if os.path.exists(base + '.s.err') else 'no output'))
    src, _ = glslfix.fuse([open(base + '.s.0.glsl').read()], {}, keep_bindings=True)
    if shader:      # debug_overrides.json entries with "stage": "comp" (see convert.apply_overrides)
        import convert
        src = [convert.apply_overrides(src[0], 'comp', shader)]
    write_file(base + '.glsl', src[0])
    write_file(base + '.spv.jobs', f'{base}.glsl\tcomp\t{base}.spv\n')
    subprocess.run([UNITYVK, 'spv', base + '.spv.jobs'], capture_output=True)
    if not os.path.exists(base + '.spv'):
        raise ComputeError('glslang: ' + open(base + '.spv.err').read())
    code = open(base + '.spv', 'rb').read()
    if not spv.complete(code):
        raise ComputeError('glslang: the output is cut short')
    return src[0], code


def _resources(refl):
    """{name: (kind, set, binding, type id)} of a module; kind 'ubo' | 'buffer' | 'opaque' (sampler or image)."""
    out = {}
    for vid, sc, tp in refl['vars']:
        if sc not in ('Uniform', 'UniformConstant', 'StorageBuffer'):
            continue
        base = refl['types'].get(tp, (None, None, None))[2]
        d = dict((x[0], x[1:]) for x in refl['dec'].get(vid, []))
        if 'Binding' not in d:
            continue
        tdec = {x[0] for x in refl['dec'].get(base, [])}
        kind = 'opaque' if sc == 'UniformConstant' else 'ubo' if 'Block' in tdec and sc == 'Uniform' else 'buffer'
        name = refl['names'].get(vid) or refl['names'].get(base, '')
        out[name] = (kind, d.get('DescriptorSet', (0,))[0], d['Binding'][0], base)
    return out


def _res(name, bind, dim=-1):
    return dict(name=name, generatedName='', bindPoint=bind, samplerBindPoint=-1, texDimension=dim, resType=0)


def _s32(v):
    return v - (1 << 32) if v & 0x80000000 else v


def convert_variant(d3d, work, tag):
    """A Vulkan ComputeShaderPlatformVariant built from the D3D11 one. Returns (variant, kernels converted, errors)."""
    import copy
    out = copy.deepcopy(d3d)
    out['targetRenderer'] = VULKAN; out['targetLevel'] = 0
    cbs_out, cb_index = [], {}
    done, errors = 0, []
    for ki, k in enumerate(out['kernels']):
        for ui, u in enumerate(k['uniqueVariants']):
            src_u = d3d['kernels'][ki]['uniqueVariants'][ui]
            code = None
            for _ in range(2):      # a failure counts the second time only (see Converter.run)
                try:
                    glsl, code = translate(bytes(src_u['code']), kernel_params(d3d, src_u), work, f'{tag}_{k["name"]}_{ui}', tag)
                    break
                except ComputeError as e:
                    check_room(work); why = str(e)
            if code is None:
                errors.append(f'{k["name"]}[{ui}]: {why[:200]}')
                u['code'] = []      # an empty kernel is reported by the engine instead of crashing the driver
                continue
            refl = spv.reflect(code); res = _resources(refl)
            uav_name = lambda n: next((x for x in res if x == n or (x.startswith(n + '_origX') and x.endswith('X'))), None)

            cbs, idx = [], []
            for r, ci in zip(src_u['cbs'], src_u['cbVariantIndices']):
                cb = d3d['constantBuffers'][ci]
                name = 'CGlobals' if cb['name'] == '$Globals' else cb['name']
                if name not in res:
                    continue            # declared in D3D, unused by the code
                _, set_, binding, tid = res[name]
                off = {refl['members'].get(tid, {}).get(i): o for (t, i), o in refl['member_offsets'].items() if t == tid}
                missing = [p['name'] for p in cb['params'] if p['name'] not in off]
                if missing:
                    raise ComputeError(f'{name}: members missing from SPIR-V: {missing[:4]}')
                shift = max([off[p['name']] - p['offset'] for p in cb['params']] + [0])
                new = dict(name=name, byteSize=cb['byteSize'] + shift,
                           # (Unity's Vulkan compile reports uint members as type 1 where D3D says 5)
                           params=sorted((dict(p, offset=off[p['name']], type=1 if p['type'] == 5 else p['type']) for p in cb['params']),
                                         key=lambda p: p['name']))
                key = repr(new)
                if key not in cb_index:
                    cb_index[key] = len(cbs_out); cbs_out.append(new)
                cbs.append(_res(name, (set_ << 16) | binding)); idx.append(cb_index[key])
            u['cbs'], u['cbVariantIndices'] = cbs, idx
            u['textures'] = [_res(t['name'], res[t['name']][2], t['texDimension']) for t in src_u['textures'] if t['name'] in res]
            u['builtinSamplers'] = []       # fused into the textures (glslfix)
            u['inBuffers'] = sorted((_res(b['name'], res[b['name']][2]) for b in src_u['inBuffers'] if b['name'] in res), key=lambda r: r['name'])
            outs = []
            for b in src_u['outBuffers']:
                n = uav_name(b['name'])
                if n is None:
                    continue
                flag = OUT_TEXTURE if res[n][0] == 'opaque' else OUT_BUFFER
                outs.append(_res(b['name'], _s32(flag | res[n][2]), b['texDimension']))
            u['outBuffers'] = outs
            u['code'] = list(code)
            done += 1
    out['constantBuffers'] = cbs_out
    return out, done, errors


def convert_compute_shader(tt, work):
    """Rewrite a ComputeShader typetree in place as Vulkan-only. Returns (kernels converted, errors) or None if it has no D3D11 variant."""
    d3d = next((v for v in tt['variants'] if v['targetRenderer'] == D3D11), None)
    if d3d is None:
        return None
    v, done, errors = convert_variant(d3d, work, tt['m_Name'])
    tt['variants'] = [v]
    return done, errors
