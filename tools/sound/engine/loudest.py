"""Summarise the engine's "dbg:" lines (sounddebug.txt switched on): which sounds were the
loudest, how often and how loud, with names from the banks' SoundbanksInfo.json.

usage: loudest.py <engine log> <SoundbanksInfo.json> [after seconds]
"""
import collections, json, re, sys


def names_of(info):
    names = {}

    def walk(o):
        if isinstance(o, dict):
            if 'Id' in o and ('Name' in o or 'ShortName' in o):
                try: names.setdefault(int(o['Id']), o.get('Name') or o['ShortName'])
                except ValueError: pass
            for v in o.values(): walk(v)
        elif isinstance(o, list):
            for v in o: walk(v)
    walk(json.load(open(info, encoding='utf-8')))
    return names


def main(log, info, after='0'):
    names = names_of(info)
    after = float(after)
    stats = collections.defaultdict(lambda: [0, -999.0, 0.0, set()])   # count, max dB, sum dB, distances
    snaps = 0
    for l in open(log, encoding='utf-8', errors='replace'):
        m = re.match(r'\s*([\d.]+) dbg:\s+gain ([\d.]+) \(([-\d.]+) dB\)\s+event (\d+)\s+sound (\d+)\s+media (\d+)\s+obj (\d+)\s+dist ([\d.]+)\s+lpf_a ([\d.]+)\s+hpf_a ([\d.]+)(.*)', l)
        if not m:
            if ' dbg: ' in l and 'loudest' in l and float(l.split()[0]) >= after: snaps += 1
            continue
        if float(m.group(1)) < after: continue
        ev, snd, media = int(m.group(4)), int(m.group(5)), int(m.group(6))
        db, dist = float(m.group(3)), float(m.group(8))
        key = (names.get(ev, ev), names.get(snd, snd), m.group(11).strip())
        s = stats[key]
        s[0] += 1; s[1] = max(s[1], db); s[2] += db; s[3].add(round(dist))
    print(f'{snaps} snapshots; per sound: times among the 12 loudest, loudest dB, mean dB, distances (m)')
    for key, s in sorted(stats.items(), key=lambda kv: -kv[1][1])[:30]:
        d = sorted(s[3])
        print(f'{s[0]:4} {s[1]:7.1f} {s[2] / s[0]:7.1f}  {d[0]}-{d[-1]:<5} {key[0]}  /  {key[1]} {key[2]}')


main(*sys.argv[1:])
