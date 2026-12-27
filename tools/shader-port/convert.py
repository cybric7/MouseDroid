"""D3D11 -> Vulkan conversion of Unity Shader objects.

Per pass, the D3D variants of the stages that Unity can select together become
one Vulkan subprogram (Vulkan keeps every stage in one program; D3D keeps them
apart and selects a variant for each).
Each stage goes DXBC (+ rebuilt RDEF) -> HLSLcc -> GLSL (samplers fused) ->
glslang -> SPIR-V -> SMOL-V, the same road Unity's own Vulkan compile takes.

Work is content-addressed: a program's cache key is the hash of its stages'
DXBC-with-RDEF, so the many shaders duplicated across bundles convert once.
"""
import hashlib, json, os, re, struct, subprocess, sys, zlib
from concurrent.futures import ThreadPoolExecutor

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import lz4.block
import dxbc, glslfix, smolv, spv
from ublob import parse_subprogram, write_subprogram, write_params
from ushader import (PLAT_D3D, PLAT_VULKAN, platform_entries, subprograms, merged_params, name_table, dxbc_of)

UNITYVK = os.environ.get('MOUSE_UNITYVK') or os.path.join(HERE, 'native', 'unityvk.exe')   # the phone names its own build
SUBPROG_VERSION = 0x0C0A75BA
PARAMS_VERSION = 202012090
GPU_SPIRV = 25
# HLSLcc: Vulkan bindings, uniform buffer objects, explicit locations.
HLSLCC_FLAGS = 0x40000 | 0x1 | 0x8000000
STAGE_KEYS = ('progVertex', 'progFragment', 'progGeometry', 'progHull', 'progDomain')
STAGE_GLSL = {'progVertex': 'vert', 'progFragment': 'frag', 'progGeometry': 'geom', 'progHull': 'tesc', 'progDomain': 'tese'}
# Slot in the Vulkan program's stage table, and the stage bit Unity puts in binding indices.
STAGE_SLOT = {'progVertex': 0, 'progFragment': 1, 'progGeometry': 2, 'progHull': 3, 'progDomain': 4}
STAGE_MASK = {'progVertex': 0x04, 'progFragment': 0x08, 'progGeometry': 0x10, 'progHull': 0x20, 'progDomain': 0x40}
GLOBALS_PREFIX = {'progVertex': 'V', 'progFragment': 'P', 'progGeometry': 'G', 'progHull': 'H', 'progDomain': 'D'}
# D3D vertex-input semantic -> Unity's D3D channel target (VertexComponent)
SEMANTIC_TARGET = {'POSITION': 0, 'NORMAL': 1, 'TANGENT': 2, 'COLOR': 3, 'BLENDWEIGHT': 29, 'BLENDWEIGHTS': 29, 'BLENDINDICES': 30}
VK_ATTRIB0 = 13


class ConvertError(Exception):
    pass


# ── pairing ────────────────────────────────────────────────────────────────

def closest(keywords, variants):
    """The variant the engine takes when none has exactly these keywords
    (ShaderLab::Program::FindBestMatchingSubProgram): the first with the best score."""
    return max(variants, key=lambda v: len(v[0] & keywords) - 16 * len(v[0] - keywords))


def pair_programs(ps):
    """[(slot, {stagekey: (sp, pblob)})] -- one entry per Vulkan program to build.

    D3D selects a variant for every stage by itself, so all variants that agree on the keywords
    both stages know can meet, and each such combination needs a program. One per fragment
    variant is not enough: the pass that marks what a light can reach (StencilDeferred, Stencil
    Volume) has one fragment variant and two vertex variants, and without the _SPOT one the
    light of every spot lamp ends a metre away from it."""
    stages = {k: subprograms(ps[k], PLAT_D3D) for k in STAGE_KEYS}
    masks = {k: frozenset(ps[k]['m_SerializedKeywordStateMask']) for k in STAGE_KEYS}
    out = []
    slots = sorted({x[0] for k in STAGE_KEYS for x in stages[k]})
    for si in slots:
        per = {k: [(frozenset(x[2]['m_KeywordIndices']), x) for x in stages[k] if x[0] == si] for k in STAGE_KEYS}
        lead = 'progFragment' if per['progFragment'] else 'progVertex'
        rest = [k for k in STAGE_KEYS if k != lead and per[k]]
        for kl, xl in per[lead]:
            combos = [{lead: (kl, xl)}]
            for k in rest:
                combos = [{**c, k: (kk, x)} for c in combos for kk, x in per[k]
                          if all(kk & masks[o] == ko & masks[k] for o, (ko, _) in c.items())]
            if not combos:      # the variant that belongs to it was stripped from the PC build
                combos = [{lead: (kl, xl), **{k: closest(kl & masks[k], per[k]) for k in rest}}]
            out += [(si, {k: x for k, (_, x) in c.items()}) for c in combos]
    return out


# ── stage preparation ──────────────────────────────────────────────────────

class Stage:
    def __init__(self, key, sub, params):
        self.key, self.sub, self.params = key, sub, params
        self.prefix, raw = dxbc_of(sub['code'])
        self.dxbc = dxbc.with_rdef(raw, params)


# Bumped whenever the conversion itself changes, so cached programs are rebuilt.
#   2: gl_Position.y flipped in the last pre-raster stage (Unity's Vulkan convention)
#   3: header carries the fragment colour-output mask (was a constant 1)
#   4: framebuffer inputs (_UnityFBInputN) become Vulkan subpass inputs
#   5: ... recorded as texture parameters hlslcc_fbinput_N, which is where the engine looks
#   6: structured buffers are named (they were written with an empty name and never bound)
#   7: ... and textures are never renumbered onto a storage buffer's binding
#  11: the length of instancing tables is listed, so the engine sets it (it stayed 2)
CONVERTER_VERSION = 11


# Debug overrides (debug_overrides.json beside this file), for printf-style shader
# debugging: [{"match": <text the GLSL must contain>, "stage": "frag"|"vert",
# "before_return": <GLSL inserted before every return in main()>}]. Their hash is
# part of every program key, so editing them reconverts and removing them restores.
_OVR_PATH = os.path.join(HERE, 'debug_overrides.json')

# Lasting fixes, in the same form, each for one shader (so only its programs get a new key).
#
# FSR 1 (URP's upscaling filter, chosen by tools/compat/RenderScale.cs): URP converts the image to
# gamma 2.0 in Scaling Setup (_GAMMA_20), EASU upscales it and converts back (its last line
# squares the colour). The PC build stripped Scaling Setup's _GAMMA_20 variant, so the image
# arrives linear, gets squared anyway and comes out far too dark. Without the square, EASU runs
# on linear colour from end to end.
SHADER_FIXES = [
    {"shader": "Hidden/Universal Render Pipeline/Edge Adaptive Spatial Upsampling", "stage": "frag",
     "match": "SV_Target0.xyz = u_xlat0.xyz * u_xlat0.xyz;",
     "replace": ["SV_Target0.xyz = u_xlat0.xyz * u_xlat0.xyz;", "SV_Target0.xyz = u_xlat0.xyz;"]},
]
DEBUG_OVERRIDES = SHADER_FIXES + (json.load(open(_OVR_PATH)) if os.path.exists(_OVR_PATH) else [])


def apply_overrides(src, stage, shader=None):
    for o in overrides_for(shader):
        m = o['match'] if isinstance(o['match'], list) else [o['match']]
        if o.get('stage', 'frag') == stage and all(x in src for x in m):
            if 'replace' in o:      # plain text substitution: [old, new]
                src = src.replace(o['replace'][0], o['replace'][1])
            elif 'after_line' in o:   # insert right after the first line containing the text
                i = src.find(o['after_line'])
                if i >= 0:
                    e = src.index(chr(10), i)
                    src = src[:e + 1] + '    ' + o['insert'] + chr(10) + src[e + 1:]
            else:
                src = src.replace('return;', o['before_return'] + chr(10) + '    return;')
    return src


def overrides_for(shader):
    """Overrides that may apply to a shader: those naming it, and those naming none."""
    return [o for o in DEBUG_OVERRIDES if o.get('shader') in (None, shader)]


def program_key(stages, shader=None):
    ovr = overrides_for(shader)
    salt = hashlib.sha1(json.dumps(ovr, sort_keys=True).encode()).hexdigest().encode() if ovr else b''
    h = hashlib.sha1(b'unityvk-v%d' % CONVERTER_VERSION + salt)
    for st in stages:
        h.update(st.key.encode()); h.update(st.dxbc)
    return h.hexdigest()


# ── assembling the Unity program ───────────────────────────────────────────

def _blocks(refl):
    """Uniform blocks of one SPIR-V module: [(block type name, set, binding, {member: offset})]."""
    out = []
    for vid, sc, tp in refl['vars']:
        if sc != 'Uniform':
            continue
        base = refl['types'].get(tp, (None, None, None))[2]
        if not any(x[0] == 'Block' for x in refl['dec'].get(base, [])):
            continue   # BufferBlock: a storage buffer in SPIR-V 1.0 spelling
        d = dict((x[0], x[1:]) for x in refl['dec'].get(vid, []))
        mem_off = {}
        for (tid, idx), off in refl.get('member_offsets', {}).items():
            if tid == base:
                mem_off[refl['members'].get(base, {}).get(idx, str(idx))] = off
        out.append((refl['names'].get(base, ''), d.get('DescriptorSet', (0,))[0], d.get('Binding', (0,))[0], mem_off))
    return out


def _combined_samplers(refl):
    out = []
    for vid, sc, tp in refl['vars']:
        if sc != 'UniformConstant':
            continue
        d = dict((x[0], x[1:]) for x in refl['dec'].get(vid, []))
        out.append((refl['names'].get(vid, ''), d.get('DescriptorSet', (0,))[0], d.get('Binding', (0,))[0]))
    return out


def _storage(refl):
    """Storage buffers of a module: [(Unity name, set, binding)]."""
    out = []
    for vid, sc, tp in refl['vars']:
        base = refl['types'].get(tp, (0, 0, 0))[2]
        if sc not in ('StorageBuffer',) and not (sc == 'Uniform' and any(x[0] == 'BufferBlock' for x in refl['dec'].get(base, []))):
            continue
        d = dict((x[0], x[1:]) for x in refl['dec'].get(vid, []))
        # HLSLcc declares the block without an instance name, so the variable is anonymous and
        # the buffer's name is the block's. A writable one carries a suffix naming its D3D slot.
        name = refl['names'].get(vid) or refl['names'].get(base, '')
        name = re.sub(r'_origX\d+X$', '', name)
        if name.endswith('_counterBuf'):
            continue        # an append buffer's counter: bound by the engine at the buffer's binding + 1
        out.append((name, d.get('DescriptorSet', (0,))[0], d.get('Binding', (0,))[0]))
    return out


def _layout_hash(cb):
    s = ';'.join(f"{p['name']}:{p['index']}:{p['type']}:{p['rows']}x{p['cols']}:{p['arr']}" for p in sorted(cb['params'], key=lambda p: p['index']))
    return zlib.crc32(f"{cb['size']}|{s}".encode())


def build_program(stages, spirvs, d3d_vs_sub):
    """stages: [Stage]; spirvs: SPIR-V bytes per stage. Returns (subprogram bytes, params bytes)."""
    refl = [spv.reflect(b) for b in spirvs]
    # ── code: header + SMOL-V per stage
    hdr_len = 0xB0
    table = [(0, 0)] * 9
    hashes = [b'\0' * 16] * 6
    body = b''
    flags = 0x02000060
    out_mask = 0     # bit n = the fragment stage writes colour target n (15 for a 4-target G-buffer pass)
    for st, b, r in zip(stages, spirvs, refl):
        sm = smolv.encode(b, strip_debug=True)
        slot = STAGE_SLOT[st.key]
        table[slot] = (hdr_len + len(body), len(sm))
        hashes[slot] = hashlib.md5(b).digest()
        body += sm
        if st.key == 'progFragment':
            ops = {op for op, _, _ in spv.instrs(b)}
            for vid, sc, tp in r['vars']:
                loc = dict((x[0], x[1:]) for x in r['dec'].get(vid, [])).get('Location')
                if sc == 'Output' and loc is not None:
                    out_mask |= 1 << loc[0]
            if 252 in ops: flags |= 0x1                                  # OpKill: discard
            if any(d[0] == 'BuiltIn' and d[1] == 22 for ds in r['dec'].values() for d in ds): flags |= 0x2   # FragDepth
    header = struct.pack('<I', flags) + b''.join(struct.pack('<II', o, s) for o, s in table) + struct.pack('<I', out_mask) + b''.join(hashes)
    header += b'\0' * (hdr_len - len(header))
    code = header + body

    # ── vertex inputs -> channels
    vs = next((i for i, s in enumerate(stages) if s.key == 'progVertex'), None)
    channels, source_map = [], 0
    if vs is not None:
        d3d = d3d_vs_sub
        by_target = {t: s for s, t in d3d['channels']}
        source_map = d3d['sourceMap']
        r = refl[vs]
        for vid, sc, tp in r['vars']:
            if sc != 'Input':
                continue
            nm = r['names'].get(vid, '')
            loc = dict((x[0], x[1:]) for x in r['dec'].get(vid, [])).get('Location')
            if loc is None or not nm.startswith('in_'):
                continue
            sem = nm[3:].rstrip('0123456789'); idx = int(nm[3 + len(sem):] or 0)
            target = SEMANTIC_TARGET.get(sem, 5 + idx if sem == 'TEXCOORD' else None)
            if target is None or target not in by_target:
                raise ConvertError(f'vertex input {nm} has no D3D channel ({d3d["channels"]})')
            channels.append((by_target[target], VK_ATTRIB0 + loc[0]))

    sub = dict(version=SUBPROG_VERSION, type=GPU_SPIRV, stats=[0, 0, 0, 0], keywords=[], code=code,
               sourceMap=source_map, channels=channels, tail=b'')

    # ── parameters
    cbuffers = {}   # unity name -> (cb dict, mask, binding)
    textures = {}   # name -> [mask, binding, extra]
    buffers = {}
    constants = {}  # name -> [mask, constant id]
    for st, r in zip(stages, refl):
        mask = STAGE_MASK[st.key]
        d3d_cbs = {c['name']: c for c in st.params['cbuffers'] if c['name']}
        for blk, set_, binding, mem_off in _blocks(r):
            src = '$Globals' if blk == GLOBALS_PREFIX[st.key] + 'Globals' else blk
            cb = d3d_cbs.get(src)
            if cb is None:
                raise ConvertError(f'uniform block {blk} has no D3D cbuffer')
            # The padding reproduces D3D's offsets wherever std140 can. Where it cannot -- a
            # scalar array's last register shared with the next member in D3D -- every later
            # member moves; the engine writes at whatever offsets the parameters report, so
            # report the SPIR-V ones.
            missing = [p['name'] for p in cb['params'] if p['name'] not in mem_off] + \
                      [s['name'] for s in cb['structs'] if s['name'] not in mem_off]
            if missing:
                raise ConvertError(f'{blk}: members missing from SPIR-V: {missing[:5]}')
            shift = max([mem_off[p['name']] - p['index'] for p in cb['params']] +
                        [mem_off[s['name']] - s['index'] for s in cb['structs']] + [0])
            cb = dict(cb, size=cb['size'] + shift,
                      params=[dict(p, index=mem_off[p['name']]) for p in cb['params']],
                      structs=[dict(s, index=mem_off[s['name']]) for s in cb['structs']])
            name = blk + str(_layout_hash(cb)) if src == '$Globals' else blk
            if name in cbuffers:
                prev, m, b = cbuffers[name]
                if b != binding:
                    raise ConvertError(f'{name} bound at {b} and {binding}')
                have = {p['name'] for p in prev['params']}
                prev['params'] += [p for p in cb['params'] if p['name'] not in have]
                cbuffers[name] = (prev, m | mask, b)
            else:
                cbuffers[name] = (dict(cb, params=list(cb['params']), structs=list(cb['structs'])), mask, binding)
        d3d_tex = {b['name']: b for b in st.params['binds'] if b['kind'] == 0}
        for name, set_, binding in _combined_samplers(r):
            # A subpass input (see glslfix.fuse) is declared to the engine as a texture
            # parameter named hlslcc_fbinput_N: VKGpuProgram::Prepare scans the texture
            # list for that prefix and reads N from the name.
            t = d3d_tex.get(name)
            extra = t['extra'] if t else 4
            if name in textures:
                textures[name][0] |= mask
            else:
                textures[name] = [mask, (set_ << 16) | binding, extra]
        for name, set_, binding in _storage(r):
            buffers.setdefault(name, [0, (set_ << 16) | binding])[0] |= mask
        for vid, dec in r['dec'].items():
            for d in dec:
                if d[0] == 'SpecId':
                    constants.setdefault(r['names'][vid], [0, d[1]])[0] |= mask

    # Values outside any buffer: the specialization constants. VKGpuProgram::Prepare sets the
    # length of the instancing tables (UNITY_RUNTIME_INSTANCING_ARRAY_SIZE) only if it is listed
    # here. Left out, a table keeps the 2 entries HLSLcc declares, and every further instance of
    # a draw reads past its end: decals, which are all drawn that way, came and went.
    loose = [dict(name=n, type=1, rows=1, cols=1, matrix=0, arr=0, index=(m << 24) | i) for n, (m, i) in sorted(constants.items())]
    params = dict(version=PARAMS_VERSION, cbuffers=[dict(name='', size=0, params=loose, structs=[])], binds=[], tail=b'')
    for name in sorted(cbuffers):
        cb, mask, binding = cbuffers[name]
        params['cbuffers'].append(dict(name=name, size=(cb['size'] + 15) & ~15,
                                       params=sorted(cb['params'], key=lambda p: p['name']), structs=cb['structs']))
    for name in sorted(textures):
        mask, b, extra = textures[name]
        params['binds'].append(dict(name=name, kind=0, index=(mask << 24) | b, sampler=-1, extra=extra))
    for name in sorted(buffers):
        mask, b = buffers[name]
        params['binds'].append(dict(name=name, kind=2, index=(mask << 24) | b, arr=1))   # 1 as in Unity's own Vulkan programs
    for name in sorted(cbuffers):
        cb, mask, binding = cbuffers[name]
        params['binds'].append(dict(name=name, kind=1, index=(mask << 24) | (1 << 16) | binding, arr=0))
    return write_subprogram(sub), write_params(params)


# ── batch driver ───────────────────────────────────────────────────────────

def write_file(path, data):
    """The whole file, or an error and no file. open(path).write(data) can leave an empty one
    behind on a full disk without a word, and it would count as finished from then on."""
    with open(path + '.part', 'wb' if isinstance(data, bytes) else 'w') as f:
        f.write(data)
    os.replace(path + '.part', path)


def check_room(folder):
    """Raises OSError when nothing more fits on the disk.

    unityvk does not notice a full disk: what it wrote is then empty or cut short, which looks
    like a shader that cannot be converted. So this is asked before a failure is believed."""
    p = os.path.join(folder, f'_room{os.getpid()}')
    try:
        with open(p, 'wb') as f:
            f.write(os.urandom(1 << 20)); f.flush(); os.fsync(f.fileno())
    finally:
        if os.path.exists(p): os.remove(p)


def _run_parallel(mode, jobs, work, n=os.cpu_count() or 4):
    if not jobs:
        return
    n = max(1, min(n, len(jobs)))
    files = []
    for i in range(n):
        p = os.path.join(work, f'{mode}-{i}.jobs')
        with open(p, 'w') as f:
            f.write('\n'.join(jobs[i::n]) + '\n')
        files.append(p)
    with ThreadPoolExecutor(n) as ex:
        list(ex.map(lambda p: subprocess.run([UNITYVK, mode, p], capture_output=True), files))


class Converter:
    """Converts many programs in batches, caching finished programs by content."""

    def __init__(self, cache):
        self.cache = cache
        os.makedirs(cache, exist_ok=True)
        self.pending = {}

    def _dir(self, key):
        return os.path.join(self.cache, key[:2], key)

    def result(self, key):
        d = self._dir(key); status = self.result_status(key)
        if status == 'ok':
            return open(os.path.join(d, 'sub.bin'), 'rb').read(), open(os.path.join(d, 'params.bin'), 'rb').read()
        if status == 'error':
            raise ConvertError(open(os.path.join(d, 'error.txt'), encoding='utf-8', errors='replace').read())
        return None

    def submit(self, stages, d3d_vs_sub, shader=None):
        """A program that failed in an earlier run is tried again: there are few, and that run may
        have had a full disk."""
        for st in stages: st.shader = shader
        key = program_key(stages, shader)
        if key not in self.pending and self.result_status(key) != 'ok':
            self.pending[key] = (stages, d3d_vs_sub)
        return key

    def result_status(self, key):
        d = self._dir(key)
        size = lambda f: os.path.getsize(os.path.join(d, f)) if os.path.exists(os.path.join(d, f)) else 0
        if size('sub.bin') and size('params.bin'): return 'ok'      # empty: left by a full disk
        if os.path.exists(os.path.join(d, 'error.txt')): return 'error'
        return None

    def run(self):
        """Converts what was submitted, and what fails once more from the start: the fault can have
        been the moment's (no room for a while, unityvk killed) and not the shader's."""
        for _ in range(2):
            self._convert()
            self.pending = {k: v for k, v in self.pending.items() if self.result_status(k) != 'ok'}
        self.pending = {}

    def _convert(self):
        if not self.pending:
            return
        work = os.path.join(self.cache, '_jobs'); os.makedirs(work, exist_ok=True)
        hl = []
        for key, (stages, _) in self.pending.items():
            d = self._dir(key); os.makedirs(d, exist_ok=True)
            for f in os.listdir(d): os.remove(os.path.join(d, f))   # of a run that was cut off
            paths = []
            for i, st in enumerate(stages):
                p = os.path.join(d, f'{i}.dxbc'); write_file(p, st.dxbc); paths.append(p)
            hl.append(f'{os.path.join(d, "s")}\t{HLSLCC_FLAGS:x}\t{"|".join(paths)}')
        # Said out loud because on a phone this is minutes ("Build on this phone" shows the lines).
        say = (lambda m: print(f'  {len(self.pending)} programs: {m}', flush=True)) if len(self.pending) >= 100 else (lambda m: None)
        say('DXBC -> GLSL (HLSLcc)')
        _run_parallel('hlsl', hl, work)
        # One unityvk process serves a whole job file; if it dies on one program the rest
        # of its file never runs. Re-queue what has no output until a round changes nothing.
        done = lambda line: os.path.exists(line.split('	')[0] + '.0.glsl') or os.path.exists(line.split('	')[0] + '.err')
        left = [l for l in hl if not done(l)]
        while left:
            _run_parallel('hlsl', left, work)
            still = [l for l in left if not done(l)]
            if len(still) == len(left):
                # no progress in bulk: run the stragglers one per process so a crash costs only itself
                _run_parallel('hlsl', still, work, n=len(still))
                break
            left = still

        failed = lambda key: os.path.exists(os.path.join(self._dir(key), 'error.txt'))
        self._each(self._fuse, lambda key: failed(key) or
                   os.path.exists(os.path.join(self._dir(key), f'f.{len(self.pending[key][0]) - 1}.glsl')))
        sp = []
        for key, (stages, _) in self.pending.items():
            d = self._dir(key)
            if not failed(key):
                sp += [f'{os.path.join(d, f"f.{i}.glsl")}\t{STAGE_GLSL[st.key]}\t{os.path.join(d, f"f.{i}.spv")}'
                       for i, st in enumerate(stages)]
        say('GLSL -> SPIR-V (glslang)')
        _run_parallel('spv', sp, work)

        say('SPIR-V -> Unity programs')
        self._each(self._finish, lambda key: self.result_status(key) is not None)
        if os.environ.get('MOUSE_SLIM_CACHE'):
            # The phone keeps only what a later run reads back (the DXBC, GLSL and SPIR-V on
            # the way are nine tenths of the cache, and it sits in the app's own storage).
            for key in self.pending:
                d = self._dir(key)
                for f in os.listdir(d):
                    if f not in ('sub.bin', 'params.bin', 'error.txt'):
                        os.remove(os.path.join(d, f))

    def _fuse(self, key):
        """HLSLcc's GLSL per stage (s.N.glsl) -> the GLSL glslang gets (f.N.glsl), or error.txt."""
        stages, _ = self.pending[key]
        d = self._dir(key)
        try:
            srcs = []
            for i in range(len(stages)):
                g = os.path.join(d, f's.{i}.glsl')
                if not os.path.exists(g):
                    err = os.path.join(d, 's.err')
                    raise ConvertError('hlslcc: ' + (open(err).read() if os.path.exists(err) else 'no output'))
                srcs.append(open(g).read())
            fused, _ = glslfix.fuse(srcs, {})
            fused = [apply_overrides(src, STAGE_GLSL[st.key], getattr(st, 'shader', None)) for st, src in zip(stages, fused)]
            # the last stage before rasterisation flips Y, as Unity's Vulkan shaders do
            keys = [st.key for st in stages]
            last = max((i for i, k in enumerate(keys) if k in ('progVertex', 'progDomain', 'progGeometry')),
                       key=lambda i: ('progVertex', 'progDomain', 'progGeometry').index(keys[i]), default=None)
            if last is not None:
                fused[last] = glslfix.flip_y(fused[last], STAGE_GLSL[keys[last]])
            for i, src in enumerate(fused):
                write_file(os.path.join(d, f'f.{i}.glsl'), src)
        except (ConvertError, glslfix.FuseError) as e:
            self._failed(d, e)

    def _failed(self, d, e):
        check_room(self.cache)
        write_file(os.path.join(d, 'error.txt'), str(e))

    def _finish(self, key):
        """The stages' SPIR-V (f.N.spv) -> the Unity program (sub.bin, then params.bin), or error.txt."""
        stages, vsub = self.pending[key]
        d = self._dir(key)
        if os.path.exists(os.path.join(d, 'error.txt')):
            return
        try:
            spirvs = []
            for i in range(len(stages)):
                p = os.path.join(d, f'f.{i}.spv')
                if not os.path.exists(p):
                    raise ConvertError('glslang: ' + open(p + '.err').read())
                spirvs.append(open(p, 'rb').read())
                if not spv.complete(spirvs[-1]):
                    raise ConvertError(f'glslang: the output of stage {i} is cut short')
            sub, params = build_program(stages, spirvs, vsub)
            write_file(os.path.join(d, 'sub.bin'), sub)
            write_file(os.path.join(d, 'params.bin'), params)
        except ConvertError as e:
            self._failed(d, e)

    def _each(self, fn, done):
        """fn(key) for every pending program.

        These steps are plain Python: seconds on a PC, minutes of one core on a phone. Where the
        system can fork (the phone; Windows cannot) the programs are dealt out to one child per
        core, each writing its own programs' files. Whatever a child did not get to -- done(key)
        is false -- is done here afterwards, so a child that died costs time and nothing else."""
        keys = list(self.pending)
        n = min(os.cpu_count() or 1, len(keys) // 64)
        if hasattr(os, 'fork') and n > 1:
            sys.stdout.flush()
            pids = []
            for i in range(n):
                pid = os.fork()
                if pid == 0:
                    code = 1
                    try:
                        for k in keys[i::n]: fn(k)
                        code = 0
                    finally:
                        os._exit(code)
                pids.append(pid)
            for pid in pids: os.waitpid(pid, 0)
            keys = [k for k in keys if not done(k)]
        for k in keys: fn(k)


# ── shader-level conversion ────────────────────────────────────────────────

def plan_shader(tt, conv):
    """Submit every program of a D3D shader; returns the plan assemble_shader() consumes."""
    ents = platform_entries(tt, PLAT_D3D)
    plan = []
    for ssi, ss in enumerate(tt['m_ParsedForm']['m_SubShaders']):
        for pi, ps in enumerate(ss['m_Passes']):
            names = name_table(ps)
            progs = []
            for si, combo in pair_programs(ps):
                stages, vsub = [], None
                for k in STAGE_KEYS:
                    if k not in combo:
                        continue
                    _, _, sp, pb = combo[k]
                    sub = parse_subprogram(ents[sp['m_BlobIndex']])
                    stages.append(Stage(k, sub, merged_params(ents, pb, ps[k], names)))
                    if k == 'progVertex':
                        vsub = sub
                kw = sorted(set().union(*(combo[k][2]['m_KeywordIndices'] for k in combo)))
                req = 0
                for k in combo: req |= combo[k][2]['m_ShaderRequirements']
                progs.append((si, kw, req, conv.submit(stages, vsub, tt['m_ParsedForm']['m_Name'])))
            plan.append((ssi, pi, progs))
    return plan


def assemble_shader(tt, plan, conv):
    """Rewrite the Shader typetree in place as a Vulkan-only shader. Returns (programs, failures)."""
    entries, index = [], {}

    def add(b):
        if b not in index:
            index[b] = len(entries); entries.append(b)
        return index[b]

    ok = failed = 0
    errors = []
    keyword_names = tt['m_ParsedForm']['m_KeywordNames']
    for ssi, pi, progs in plan:
        ps = tt['m_ParsedForm']['m_SubShaders'][ssi]['m_Passes'][pi]
        nslots = max(len(ps[k]['m_PlayerSubPrograms']) for k in STAGE_KEYS)
        subs = [[] for _ in range(nslots)]; pbis = [[] for _ in range(nslots)]
        for si, kw, req, key in progs:
            try:
                r = conv.result(key)
            except ConvertError as e:
                failed += 1; errors.append(str(e)[:300]); continue
            if r is None:
                failed += 1; errors.append('not converted'); continue
            sub, params = r
            # The engine matches variants by the keyword NAMES stored in each program blob
            # (alphabetical), not by m_KeywordIndices: with the list empty every variant looks
            # alike and the first one in the slot is used for every keyword state. The cache
            # is keyed by code alone, so the names go in here.
            psub = parse_subprogram(sub)
            psub['keywords'] = sorted(keyword_names[i] for i in kw)
            sub = write_subprogram(psub)
            subs[si].append(dict(m_BlobIndex=add(sub), m_KeywordIndices=kw, m_ShaderRequirements=req, m_GpuProgramType=GPU_SPIRV))
            pbis[si].append(add(params))
            ok += 1
        mask = sorted(set().union(*(ps[k]['m_SerializedKeywordStateMask'] for k in STAGE_KEYS)))
        for k in STAGE_KEYS:
            prog = ps[k]
            empty_common = {c: [] for c in prog['m_CommonParameters']}
            prog['m_CommonParameters'] = empty_common
            if k == 'progVertex' and any(subs):
                prog['m_PlayerSubPrograms'] = subs
                prog['m_ParameterBlobIndices'] = pbis
                prog['m_SerializedKeywordStateMask'] = mask
            else:
                prog['m_PlayerSubPrograms'] = [[] for _ in prog['m_PlayerSubPrograms']]
                prog['m_ParameterBlobIndices'] = [[] for _ in prog['m_ParameterBlobIndices']]

    # one platform, one segment
    hdr = 4 + 12 * len(entries)
    table = struct.pack('<i', len(entries)); off = hdr
    for e in entries:
        table += struct.pack('<iii', off, len(e), 0); off += len(e)
    raw = table + b''.join(entries)
    comp = lz4.block.compress(raw, store_size=False, mode='high_compression')
    tt['platforms'] = [PLAT_VULKAN]
    tt['offsets'] = [[0]]
    tt['compressedLengths'] = [[len(comp)]]
    tt['decompressedLengths'] = [[len(raw)]]
    tt['compressedBlob'] = list(comp)
    tt['stageCounts'] = [1]
    return ok, failed, errors
