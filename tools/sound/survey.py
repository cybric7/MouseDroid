"""What do the game's SoundBanks actually use? (stage 1 of the built-in sound engine)

Reads every .bnk of a GeneratedSoundBanks/<platform> folder (and the headers of its .wem
files) and prints counts: object types, actions, codecs, RTPCs, states, effects,
positioning, music structure; then, per event, what an engine has to implement to play it.

usage: survey.py <GeneratedSoundBanks/Windows folder> [--events-out events.tsv]
"""
import collections, glob, os, struct, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import bank as B
import bnkdump

C = collections.Counter
MUSIC = {'MusicSegment', 'MusicTrack', 'MusicSwitchCntr', 'MusicRanSeqCntr'}
WEM_FORMATS = {0xffff: 'Vorbis', 0x3041: 'Opus', 0x8311: 'PTADPCM', 0xfffe: 'PCM', 0x0001: 'PCM', 0x0002: 'ADPCM'}


def wem_info(data, pos=0, size=None):
    """(codec, channels, rate, seconds) from a RIFF/WAVE header, or None."""
    end = pos + (size if size is not None else len(data))
    if data[pos:pos + 4] != b'RIFF' or data[pos + 8:pos + 12] != b'WAVE':
        return None
    p = pos + 12; fmt = None; dsize = None
    while p + 8 <= min(end, len(data)):
        tag = data[p:p + 4]; n = struct.unpack_from('<I', data, p + 4)[0]
        if tag == b'fmt ':
            fmt = struct.unpack_from('<HHIIHH', data, p + 8)
        elif tag == b'data':
            dsize = n; break
        p += 8 + n + (n & 1)
    if not fmt:
        return None
    secs = dsize / fmt[3] if dsize and fmt[3] else 0.0
    return WEM_FORMATS.get(fmt[0], f'{fmt[0]:#06x}'), fmt[1], fmt[2], secs


def wem_file_info(path):
    """wem_info for a file, reading only the chunk headers."""
    with open(path, 'rb') as f:
        head = f.read(12)
        if head[:4] != b'RIFF' or head[8:12] != b'WAVE':
            return None
        fmt = None
        while True:
            h = f.read(8)
            if len(h) < 8:
                return None
            n = struct.unpack('<I', h[4:])[0]
            if h[:4] == b'fmt ':
                fmt = struct.unpack_from('<HHIIHH', f.read(n))
                f.seek(n & 1, 1)
            elif h[:4] == b'data':
                break
            else:
                f.seek(n + (n & 1), 1)
        if not fmt:
            return None
        return WEM_FORMATS.get(fmt[0], f'{fmt[0]:#06x}'), fmt[1], fmt[2], n / fmt[3] if fmt[3] else 0.0


def table(title, counter, n=40):
    print(f'\n## {title}')
    for k, v in counter.most_common(n):
        print(f'  {v:7d}  {k if isinstance(k, str) else " | ".join(str(x) for x in k)}')
    if len(counter) > n:
        print(f'          ... {len(counter) - n} more')


def main(argv):
    folder = argv[0]
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
    names = bnkdump.load_names(os.path.join(folder, 'SoundbanksInfo.json'))
    objs = {}; where = collections.defaultdict(set); banks = {}; inbank = {}; total_items = 0
    settings = None; environment = None; errors = []
    for path in sorted(glob.glob(os.path.join(folder, '*.bnk'))):
        with open(path, 'rb') as f:
            data = f.read()
        b = B.read_bank(data); bn = os.path.basename(path); banks[bn] = b
        errors += [f'{bn}: {e}' for e in b['errors']]
        if 'settings' in b:
            settings, environment = b['settings'], b.get('environment')
        for it in b.get('hirc', []):
            total_items += 1; objs[it['id']] = it; where[it['id']].add(bn)
        if 'media' in b and 'data' in b:
            for m in b['media']:
                if m['id'] not in inbank:
                    inbank[m['id']] = (wem_info(data, b['data'][0] + m['offset'], m['size']), m['size'])
    print(f'# Sound bank survey: {folder}')
    print(f'{len(banks)} banks, {total_items} items, {len(objs)} distinct by id; reader errors: {len(errors)}')
    for e in errors[:20]:
        print('  ERROR', e)

    by_type = collections.defaultdict(list)
    for it in objs.values():
        by_type[it['type']].append(it)
    table('Objects (distinct ids)', C({t: len(v) for t, v in by_type.items()}))

    # ---- media
    loose = {}
    for sub in ('', 'Media', 'VO'):
        for p in glob.glob(os.path.join(folder, sub, '*.wem')):
            with open(p, 'rb') as f:
                head = f.read(4096)
            loose[os.path.basename(p)] = (wem_info(head + b'\0' * 8, 0, 1 << 40), os.path.getsize(p), sub)
    for label, media in (('Loose .wem files', {k: v[:2] for k, v in loose.items()}), ('Media inside banks (DIDX)', inbank)):
        c = C(); secs = C(); size = C()
        for info, sz in media.values():
            k = (info[0], f'{info[1]}ch', info[2]) if info else ('unreadable',)
            c[k] += 1; secs[k[0]] += info[3] if info else 0; size[k[0]] += sz
        table(f'{label}: {len(media)} files, {sum(size.values()) / 1e6:.0f} MB', c)
        for k in secs:
            print(f'  {k}: {secs[k] / 3600:.2f} h by byte rate, {size[k] / 1e6:.0f} MB')
    vo = sum(1 for v in loose.values() if v[2] == 'VO')
    print(f'  loose files by folder: Media {sum(1 for v in loose.values() if v[2] == "Media")}, VO {vo}')

    # ---- sources
    c = C()
    for it in by_type['Sound']:
        s = it['source']; c[('Sound', s['codec'], s['stream'])] += 1
    for it in by_type['MusicTrack']:
        for s in it['sources']:
            c[('MusicTrack', s['codec'], s['stream'])] += 1
    table('Sources (codec as the bank names it, where the data is)', c)

    # ---- actions
    table('Actions', C((a['action'], a['scope']) for a in by_type['Action']))
    c = C()
    for a in by_type['Action']:
        for k in a['props']:
            c[(a['action'], 'prop ' + k)] += 1
        for k in a['ranges']:
            c[(a['action'], 'random range ' + k)] += 1
        if a.get('except'):
            c[(a['action'], 'has exception list')] += 1
        if a.get('fadeCurve') not in (None, 'Linear'):
            c[(a['action'], 'fade curve ' + a['fadeCurve'])] += 1
    table('Action details', c)
    c = C()
    for a in by_type['Action']:
        t = objs.get(a['target'])
        if a['action'] in ('SetState', 'SetSwitch', 'SetGameParameter', 'ResetGameParameter', 'Trigger'):
            continue
        c[(a['action'], t['type'] if t else ('nothing' if a['target'] == 0 else 'not in any bank'))] += 1
    table('Action targets', c)
    print(f'\nevents: {len(by_type["Event"])}; actions per event: '
          + ', '.join(f'{k}: {v}' for k, v in sorted(C(len(e["actions"]) for e in by_type["Event"]).items())))

    # ---- node features
    nodes = [it for it in objs.values() if 'base' in it]
    c = C(); pc = C(); rc = C(); posc = C()
    for it in nodes:
        b = it['base']; t = it['type']
        for k, v in b['props'].items():
            pc[k] += 1
        for k in b['ranges']:
            rc[k] += 1
        if b['fx']['fx']: c['has effects'] += 1
        if b['fx'].get('overrideParent'): c['overrides parent effects'] += 1
        if b['metadata']['fx']: c['has metadata'] += 1
        if b['aux'].get('aux') and any(b['aux']['aux']): c['user aux sends'] += 1
        if b['aux']['reflectionsAuxBus']: c['reflections aux bus'] += 1
        if b['rtpc']: c['has RTPC curves'] += 1
        if b['states']['groups']: c['has state groups'] += 1
        if b['bus']: c['names an output bus'] += 1
        a = b['adv']
        if a['maxNumInstances']: c['instance limit'] += 1
        c['below threshold: ' + a['belowThreshold']] += 1
        c['virtual queue: ' + a['virtualQueueBehavior']] += 1
        if a['enableEnvelope']: c['envelope tracking'] += 1
        if a['normalizeLoudness']: c['loudness normalisation'] += 1
        p = b['positioning']
        if p['overrideParent']:
            posc[(f'3D routing {p["listenerRelativeRouting"]}', p['panner'], p['position3D'],
                  p.get('spatialization', '-'), f'atten {p.get("enableAttenuation", "-")}',
                  f'diffraction {p.get("enableDiffraction", "-")}')] += 1
            if p.get('vertices'): c['3D automation path'] += 1
    table(f'Node features ({len(nodes)} sound, container and music nodes)', c, 60)
    table('Node properties set', pc, 60)
    table('Node properties with a random range', rc)
    table('Positioning, where a node sets its own (3D routing, panner, position, spatialization)', posc)

    rt = C(); rn = collections.defaultdict(C)
    def rtpc_of(lst, kind):
        for e in lst:
            rt[(kind, e['paramName'], e['type'], e['accum'], e['scaling'])] += 1
            rn[e['type']][names.get(e['rtpc'], str(e['rtpc']))] += 1
    stc = C(); sgroups = C()
    for it in objs.values():
        kind = it['type'] if 'base' not in it else 'node'
        b = it.get('base', it)
        rtpc_of(b.get('rtpc', []), kind)
        for l in it.get('layers', []):
            rtpc_of(l['rtpc'], 'layer')
            rt[('layer', 'crossfade by ' + l['crossfadeRtpcType'], '', '', '')] += 1
        s = b.get('states')
        if s:
            for g in s['groups']:
                sgroups[(kind, names.get(g['group'], str(g['group'])), g['sync'])] += 1
                for st in g['states']:
                    for k, v in st['values'].items():
                        if v:
                            stc[(kind, k)] += 1
    table('RTPC curves (owner, property, driven by, accumulation, scaling)', rt, 60)
    table('Game parameters driving curves', rn['GameParameter'], 70)
    print(f'  modulators driving curves: {sum(rn["Modulator"].values())} curves, {len(rn["Modulator"])} modulators')
    table('State groups on objects (owner, group, sync)', sgroups, 50)
    table('State-driven properties with a non-zero value', stc)

    # ---- containers
    c = C()
    for it in by_type['RanSeqCntr']:
        c[(it['mode'], 'continuous' if it['continuous'] else 'step', it['randomMode'],
           'trans ' + it['transitionMode'], 'loop ' + ('inf' if it['loop'] == 0 else '1' if it['loop'] == 1 else 'n'),
           'global' if it['isGlobal'] else 'per object')] += 1
    table('Random/sequence containers', c)
    print(f'  with weights other than 50000: {sum(1 for it in by_type["RanSeqCntr"] if any(w != 50000 for _, w in it["playlist"]))}; '
          f'avoid-repeat count > 0: {sum(1 for it in by_type["RanSeqCntr"] if it["avoidRepeatCount"])}')
    c = C()
    for it in by_type['SwitchCntr']:
        c[(it['groupType'], names.get(it['group'], str(it['group'])), 'continuous validation' if it['continuousValidation'] else '')] += 1
    table('Switch containers (group type, group)', c, 60)
    c = C()
    for it in by_type['LayerCntr']:
        c[(f'{len(it["layers"])} layers', 'crossfade curves' if any(l['assoc'] and any(a['points'] for a in l['assoc']) for l in it['layers']) else 'no crossfade',
           'continuous validation' if it['continuousValidation'] else '')] += 1
    table('Blend (layer) containers', c)

    # ---- buses, effects
    print('\n## Bus hierarchy')
    buses = by_type['Bus'] + by_type['AuxBus']
    kids = collections.defaultdict(list)
    for b in buses:
        kids[b['parent']].append(b)
    fxobj = {it['id']: it for it in by_type['FxShareSet'] + by_type['FxCustom'] + by_type['AudioDevice']}
    def show(b, d):
        fx = ', '.join(fxobj[f['id']]['pluginName'] if f['id'] in fxobj else str(f['id']) for f in b['fx']['fx'])
        extra = []
        if b['props']: extra.append(' '.join(f'{k}={v:.4g}' for k, v in b['props'].items()))
        if fx: extra.append('fx: ' + fx)
        if b['ducks']: extra.append(f'ducks {len(b["ducks"])}')
        if b['isHdr']: extra.append('HDR')
        if b['rtpc']: extra.append('rtpc: ' + ','.join(sorted({e["paramName"] + '<-' + names.get(e["rtpc"], str(e["rtpc"])) for e in b['rtpc']})))
        if b['states']['groups']: extra.append('states: ' + ','.join(names.get(g['group'], str(g['group'])) for g in b['states']['groups']))
        if b['channels']: extra.append(f'{b["channels"]}ch')
        if b['positioning'].get('listenerRelativeRouting'): extra.append('3D')
        if 'device' in b: extra.append('device ' + (fxobj[b['device']]['pluginName'] if b['device'] in fxobj else str(b['device'])))
        print(f'  {"  " * d}{"aux " if b["type"] == "AuxBus" else ""}{names.get(b["id"], b["id"])}  ' + '; '.join(extra))
        for k in sorted(kids.get(b['id'], []), key=lambda x: str(names.get(x['id'], x['id']))):
            show(k, d + 1)
    for b in kids.get(0, []):
        show(b, 0)
    c = C(); used = C()
    for it in objs.values():
        b = it.get('base', it)
        for f in (b.get('fx') or {}).get('fx', []) if isinstance(b.get('fx'), dict) else []:
            if f['id'] in fxobj:
                used[(fxobj[f['id']]['pluginName'], 'on a bus' if it['type'] in ('Bus', 'AuxBus') else 'on a device' if it['type'] == 'AudioDevice' else 'on a node')] += 1
    for f in fxobj.values():
        c[(f['type'], f['pluginName'])] += 1
    table('Effect and device objects by plug-in', c)
    table('Effect slots in use (plug-in, owner)', used)
    c = C()
    for it in by_type['Sound']:
        if it['source']['plugin'] & 0xf == 2:
            c[it['source']['codec']] += 1
    table('Plug-in sources (no .wem)', c)
    table('Modulators', C(t for t in ('LFOModulator', 'EnvelopeModulator', 'TimeModulator') for _ in by_type[t]))

    # ---- attenuation
    c = C()
    curve_names = ['VolumeDry', 'VolumeAuxGame', 'VolumeAuxUser', 'LPF', 'HPF', 'HighShelf', 'Spread', 'Focus',
                   'ObsVolume', 'ObsLPF', 'ObsHPF', 'OccVolume', 'OccLPF', 'OccHPF', 'DiffVolume', 'DiffLPF', 'DiffHPF',
                   'TransVolume', 'TransLPF']
    maxd = []
    for a in by_type['Attenuation']:
        for i, u in enumerate(a['curveToUse']):
            if u >= 0:
                c['curve ' + (curve_names[i] if i < len(curve_names) else str(i))] += 1
        if a['cone']: c['cone'] += 1
        if a['heightSpread']: c['height spread'] += 1
        if a['rtpc']: c['rtpc'] += 1
        if a['curves'] and a['curves'][0]['points']:
            maxd.append(a['curves'][0]['points'][-1][0])
    table(f'Attenuations: {len(by_type["Attenuation"])} (slot names are my reading of the 19 slots)', c)
    if maxd:
        maxd.sort(); print(f'  max distance: min {maxd[0]:.0f}, median {maxd[len(maxd) // 2]:.0f}, max {maxd[-1]:.0f}')
    interp = C(p[2] for it in objs.values() for cu in it.get('curves', []) for p in cu['points'])
    table('Attenuation curve segment shapes', interp)

    # ---- music
    c = C()
    for t in by_type['MusicTrack']:
        c[('track', t['trackType'], f'{len(t["sources"])} sources', f'{t.get("numSubTracks", 0)} subtracks')] += 1
        for ca in t['clipAutomation']:
            c[('clip automation', ca['type'])] += 1
    for s in by_type['MusicSegment']:
        c[('segment', f'{len(s["children"])} tracks', 'stingers' if s['stingers'] else '', f'{len(s["markers"])} markers')] += 1
    table('Music: tracks and segments', c)
    c = C()
    for m in by_type['MusicSwitchCntr'] + by_type['MusicRanSeqCntr']:
        for r_ in m['rules']:
            c[(m['type'], 'rule src sync ' + r_['srcRule']['sync'], 'fade out' if r_['srcRule']['time'] else '',
               'fade in' if r_['dstRule']['time'] else '', 'transition segment' if 'transitionObject' in r_ else '')] += 1
        if m['stingers']: c[(m['type'], 'stingers', '', '', '')] += 1
    for m in by_type['MusicSwitchCntr']:
        c[('MusicSwitchCntr', 'tree depth ' + str(len(m['arguments'])), ','.join(f'{a["type"]}:{names.get(a["group"], a["group"])}' for a in m['arguments']), m['mode'], '')] += 1
    def pl(items, depth=0):
        for e in items:
            if e['children']:
                c[('MusicRanSeqCntr playlist group', e['type'], f'loop {e["loop"]}', f'depth {depth}', '')] += 1
                pl(e['children'], depth + 1)
    for m in by_type['MusicRanSeqCntr']:
        pl(m['playlist'])
    table('Music: containers, transition rules, playlists', c, 80)

    # ---- global settings
    if settings:
        print(f'\n## Init.bnk settings\n  volume threshold {settings["volumeThreshold"]} dB, max voices {settings["maxVoices"]}, '
              f'state groups {len(settings["stateGroups"])}, switch groups driven by a game parameter '
              f'{sum(1 for g in settings["switchGroups"])}, game parameters {len(settings["gameParameters"])}, '
              f'acoustic textures {len(settings["acousticTextures"])}')
        c = C((g['builtIn'], g['ramp']) for g in settings['gameParameters'])
        table('Game parameters (built-in binding, interpolation)', c)
        for g in settings['gameParameters']:
            if g['builtIn'] != 'None':
                print(f'    built-in {g["builtIn"]}: {names.get(g["id"], g["id"])}')
        for g in settings['switchGroups']:
            print(f'    switch group {names.get(g["id"], g["id"])} follows {names.get(g["rtpc"], g["rtpc"])}')
        print('  state groups with transition times: '
              + ', '.join(f'{names.get(g["id"], g["id"])} {g["defaultTransitionTime"]}ms' for g in settings['stateGroups'] if g['defaultTransitionTime'] or g['transitions']))
    if environment:
        print('  obstruction/occlusion curves enabled: ' + ', '.join(k for k, v in environment.items() if v['enabled']))

    # ---- what each event needs
    parent_of = {it['id']: it['base']['parent'] for it in nodes}
    def effective_positioning(i):
        seen = 0
        while i in objs and 'base' in objs[i] and seen < 64:
            p = objs[i]['base']['positioning']
            if p['overrideParent']:
                return p, objs[i]
            i = parent_of.get(i, 0); seen += 1
        return None, None
    def chain_flags(i):
        """Features set on the node or any ancestor."""
        f = set(); seen = 0
        while i in objs and 'base' in objs[i] and seen < 64:
            b = objs[i]['base']
            if b['rtpc']: f.add('rtpc')
            if b['states']['groups']: f.add('state')
            if b['fx']['fx']: f.add('fx')
            if b['aux'].get('aux') and any(b['aux']['aux']): f.add('aux')
            i = b['parent']; seen += 1
        return f
    def subtree(i, acc, depth=0):
        it = objs.get(i)
        if not it or depth > 64:
            acc['missing'] += 1; return
        acc['types'].add(it['type'])
        if it['type'] == 'Sound':
            s = it['source']
            acc['sounds'].add(i)
            if s['plugin'] & 0xf == 2: acc['plugin'].add(s['codec'])
            else: acc['media'].add(s['sourceId']); acc['codecs'].add(s['codec'])
            p, _ = effective_positioning(i)
            if p and p['listenerRelativeRouting']:
                acc['3d'] += 1
                if p.get('enableAttenuation'): acc['atten'] += 1
            else:
                acc['2d'] += 1
            acc['flags'] |= chain_flags(i)
            if it['base']['props'].get('Loop', 1) != 1: acc['loop'] += 1
        elif it['type'] == 'MusicTrack':
            for s in it['sources']:
                acc['media'].add(s['sourceId'])
        for ch in it.get('children', []):
            subtree(ch, acc, depth + 1)
    stage = C(); stage_media = collections.defaultdict(set); rows = []
    kind_count = C()
    for ev in by_type['Event']:
        acc = {'types': set(), 'sounds': set(), 'plugin': set(), 'media': set(), 'codecs': set(), 'flags': set(),
               '3d': 0, '2d': 0, 'atten': 0, 'missing': 0, 'loop': 0}
        acts = C(); other_event = False
        for aid in ev['actions']:
            a = objs.get(aid)
            if not a:
                acts['(action missing)'] += 1; continue
            acts[a['action']] += 1
            if a['action'] == 'Play':
                subtree(a['target'], acc)
            if a['action'] == 'PlayEvent':
                other_event = True
            if a['props'].get('DelayTime') or 'DelayTime' in a['ranges']: acc['flags'].add('delay')
            if a['props'].get('TransitionTime') or 'TransitionTime' in a['ranges']: acc['flags'].add('fade')
        t = acc['types']
        simple_actions = set(acts) <= {'Play', 'Stop'}
        if t & MUSIC:
            need = 4
        elif not acts.get('Play') and not other_event:
            need = 3 if not simple_actions else 2      # control events: stop, set state, ...
        elif t <= {'Sound', 'ActorMixer'} and simple_actions and not acc['plugin']:
            need = 2
        else:
            need = 3
        positional = acc['3d'] > 0
        key = (f'stage {need}', '3D positioned' if positional else 'not positioned' if acts.get('Play') else 'no Play action')
        stage[key] += 1; stage_media[key] |= acc['media']
        kind_count[('+'.join(sorted(acts)), '+'.join(sorted(t)) or '-')] += 1
        rows.append((names.get(ev['id'], str(ev['id'])), ev['id'], need, int(positional), '+'.join(sorted(acts)),
                     '+'.join(sorted(t)), len(acc['media']), '+'.join(sorted(acc['flags'])), '+'.join(sorted(acc['plugin'])),
                     ';'.join(sorted(where[ev['id']] - {'LOAD_ALL_SOUNDBANKS.bnk'})[:3])))
    print('\n## What each event needs (lowest stage that can play it; 3D = any of its sounds uses listener-relative routing)')
    allmedia = set().union(*stage_media.values()) if stage_media else set()
    for k, v in sorted(stage.items()):
        print(f'  {v:6d} events ({100 * v / len(rows):5.1f}%)  {k[0]}, {k[1]}: {len(stage_media[k])} media files')
    cum = set(); n = 0
    for s in (2, 3, 4):
        for k in stage:
            if k[0] == f'stage {s}':
                cum |= stage_media[k]; n += stage[k]
        print(f'  up to stage {s}: {n} events ({100 * n / len(rows):.1f}%), {len(cum)} of {len(allmedia)} media files reachable from events')
    table('Events by actions and the object types they play', kind_count, 45)
    for i, a in enumerate(argv):
        if a == '--events-out':
            with open(argv[i + 1], 'w', encoding='utf-8') as f:
                f.write('name\tid\tstage\tpositional\tactions\ttypes\tmedia\tflags\tpluginSources\tbanks\n')
                for r_ in sorted(rows):
                    f.write('\t'.join(str(x) for x in r_) + '\n')
            print(f'\nper-event table: {argv[i + 1]}')
    return 0


if __name__ == '__main__':
    if len(sys.argv) < 2:
        print(__doc__); sys.exit(2)
    sys.exit(main(sys.argv[1:]))
