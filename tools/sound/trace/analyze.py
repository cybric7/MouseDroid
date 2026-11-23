"""Summarise a call trace of libaktrace.so (soundtrace.txt + soundtrace_counts.txt).

usage: analyze.py <trace .txt> <counts .txt> <SoundbanksInfo.json> [events.tsv from survey.py]

Prints: how many entry points the game uses, grouped; the events posted (with the stage that
survey.py says each needs); banks loaded; states, switches and game parameters set; the
spatial-audio calls; the callbacks asked for.
"""
import collections, os, re, sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))
import bank as B
import bnkdump

C = collections.Counter
LINE = re.compile(r'^(\d+)\t(\d+)\t(> )?(\w+)\((.*)\)(?: = (.*))?$')

GROUPS = [
    ('init and settings', r'Init|Settings|Term|_set$|_get$|new_|delete_|SetAndroidActivity|BasePath|Language|ErrorLogger|Communication|Wakeup|Suspend|OutputID|GetSizeOf|SWIGUpcast|Clear$'),
    ('banks', r'Bank|Prepare'),
    ('events and playback', r'PostEvent|Stop|ExecuteAction|PlayingID|Seek|Pause|Resume|DynamicSequence|MIDI|Trigger'),
    ('game objects, listeners, position', r'GameObj|Listener|Position|ScalingFactor|AkTransform'),
    ('states, switches, parameters', r'State|Switch|RTPC'),
    ('aux sends, volumes, effects', r'Aux|Volume|Effect|Obstruction|BusConfig|Mix'),
    ('spatial audio (rooms, portals, geometry)', r'Room|Portal|Geometry|Triangle|Acoustic|Spatial|Reflect|Diffract|Extent'),
    ('per frame and callbacks', r'RenderAudio|Callback|IsInitialized'),
]


def split_args(s):
    out, depth, cur, q = [], 0, '', False
    for ch in s:
        if ch == '"': q = not q
        if not q and ch == '(': depth += 1
        if not q and ch == ')': depth -= 1
        if ch == ',' and depth == 0 and not q:
            out.append(cur.strip()); cur = ''
        else:
            cur += ch
    if cur.strip():
        out.append(cur.strip())
    return out


def main(trace, counts, info, events_tsv=None):
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
    names = bnkdump.load_names(info)
    stage = {}
    if events_tsv and os.path.isfile(events_tsv):
        for l in open(events_tsv, encoding='utf-8').read().splitlines()[1:]:
            f = l.split('\t')
            stage[int(f[1])] = (int(f[2]), int(f[3]), f[5], f[4])
    cnt = {}
    for l in open(counts, encoding='utf-8'):
        f = l.rstrip('\n').split('\t')
        if len(f) >= 2 and f[0].isdigit():
            cnt[f[1]] = int(f[0])
    print(f'# {os.path.basename(trace)}: {len(cnt)} distinct entry points called, {sum(cnt.values())} calls')
    left = dict(cnt)
    for title, pat in GROUPS:
        g = {k: v for k, v in left.items() if re.search(pat, k.replace('CSharp_', ''))}
        for k in g:
            del left[k]
        print(f'\n## {title}: {len(g)} entry points, {sum(g.values())} calls')
        shown = sorted(g.items(), key=lambda x: -x[1])
        for k, v in shown[:14]:
            print(f'  {v:6d}  {k}')
        if len(shown) > 14:
            print('          ' + ', '.join(k.replace('CSharp_', '') for k, _ in shown[14:])[:900])
    if left:
        print(f'\n## other: {len(left)}')
        for k, v in sorted(left.items(), key=lambda x: -x[1]):
            print(f'  {v:6d}  {k}')

    events = C(); ev_flags = C(); banks = []; states = C(); switches = C(); rtpc = collections.defaultdict(list)
    rooms = []; portals = 0; objs = {}; listeners = C(); results = C(); first_ms = {}; last_ms = 0
    for l in open(trace, encoding='utf-8', errors='replace'):
        m = LINE.match(l.rstrip('\n'))
        if not m or m.group(3):
            continue
        ms, fn, args, ret = int(m.group(1)), m.group(4).replace('CSharp_', ''), split_args(m.group(5)), m.group(6)
        last_ms = max(last_ms, ms)
        if fn.startswith('PostEvent'):
            a0 = args[0]
            eid = B.fnv1(a0.strip('"')) if a0.startswith('"') else int(a0)
            events[eid] += 1; first_ms.setdefault(eid, ms)
            flags = int(args[2]) if len(args) > 2 else 0
            ev_flags[(fn, f'callback flags {flags:#x}')] += 1
            if ret == '0': results['PostEvent returned 0 (failed)'] += 1
        elif fn.startswith('LoadBank') or fn.startswith('UnloadBank'):
            banks.append((ms, fn.split('__')[0], args[0], ret))
        elif fn.startswith('SetState'):
            states[' = '.join(names.get(int(a), a) if a.isdigit() else a.strip('"') for a in args[:2])] += 1
        elif fn.startswith('SetSwitch'):
            switches[' = '.join(names.get(int(a), a) if a.isdigit() else a.strip('"') for a in args[:2])] += 1
        elif fn.startswith('SetRTPCValue'):
            k = names.get(int(args[0]), args[0]) if args[0].isdigit() else args[0].strip('"')
            try: rtpc[k].append(float(args[1]))
            except ValueError: pass
        elif fn == 'SetRoom': rooms.append(args[-1])
        elif fn == 'SetRoomPortal': portals += 1
        elif fn.startswith('RegisterGameObjInternal'):
            objs[args[0]] = args[1].strip('"') if len(args) > 1 else ''
        elif 'Listener' in fn: listeners[fn] += 1
    print(f'\n## Events posted: {sum(events.values())} posts of {len(events)} distinct events in {last_ms / 1000:.0f} s')
    for k, v in ev_flags.most_common():
        print(f'  {v:6d}  {k[0]}  {k[1]}')
    for k, v in results.items():
        print(f'  {v:6d}  {k}')
    by = C(); byd = C(); unknown = 0
    for eid, n in events.items():
        s = stage.get(eid)
        if not s:
            unknown += n; continue
        key = (f'stage {s[0]}', '3D positioned' if s[1] else 'not positioned')
        by[key] += n; byd[key] += 1
    tot = sum(by.values()) or 1
    print('  by the stage each needs (posts, distinct events):')
    for k in sorted(by):
        print(f'    {k[0]}, {k[1]}: {by[k]} posts ({100 * by[k] / tot:.0f}%), {byd[k]} events')
    if unknown:
        print(f'    not in the banks\' event list: {unknown} posts')
    print('  most posted:')
    for eid, n in events.most_common(45):
        s = stage.get(eid)
        print(f'    {n:5d}  {names.get(eid, eid)}  ' + (f'[stage {s[0]}{", 3D" if s[1] else ""}; {s[3]}; {s[2]}]' if s else '[unknown]'))
    print(f'\n## Banks: {sum(1 for b in banks if b[1] == "LoadBank")} loads, {sum(1 for b in banks if b[1] == "UnloadBank")} unloads')
    for ms, fn, a, r in banks:
        print(f'  {ms / 1000:7.1f}s  {fn}({a}) = {r}')
    print(f'\n## States set: {sum(states.values())}')
    for k, v in states.most_common(40): print(f'  {v:4d}  {k}')
    print(f'\n## Switches set: {sum(switches.values())}')
    for k, v in switches.most_common(40): print(f'  {v:4d}  {k}')
    print(f'\n## Game parameters set (calls written to the trace; value range)')
    for k, v in sorted(rtpc.items(), key=lambda x: -len(x[1])):
        print(f'  {len(v):4d}  {k}: {min(v):g} .. {max(v):g}')
    print(f'\n## Game objects registered: {len(objs)}; rooms: {len(rooms)}; portals: {portals}; listener calls: {dict(listeners)}')
    return 0


if __name__ == '__main__':
    if len(sys.argv) < 4:
        print(__doc__); sys.exit(2)
    sys.exit(main(*sys.argv[1:5]))
