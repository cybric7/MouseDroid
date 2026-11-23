"""Compare the events a run posted on the built-in engine with a reference run on the real Wwise.

Reference: a call trace of tools/sound/trace (work/sound/<run>..txt). Built-in run: the engine's
log (phone.sh pull -> work/sound/<name>.log). Prints, per event, how often each run posted it,
and for the built-in run how many of those posts started no sound. Names come from the banks'
SoundbanksInfo.json when given.

usage: compare_runs.py <reference trace> <engine log> [SoundbanksInfo.json]
"""
import collections, json, re, sys

sys.path.insert(0, __import__('os').path.join(__import__('os').path.dirname(__file__), '..'))
from bank import fnv1  # noqa: E402


def main(ref, log, info=None):
    names = {}
    if info:
        def walk(o):
            if isinstance(o, dict):
                if 'Id' in o and 'Name' in o:
                    try: names[int(o['Id'])] = o['Name']
                    except ValueError: pass
                for v in o.values(): walk(v)
            elif isinstance(o, list):
                for v in o: walk(v)
        walk(json.load(open(info, encoding='utf-8')))
    a = collections.Counter()
    for l in open(ref, encoding='utf-8', errors='replace'):
        m = re.search(r'CSharp_PostEvent__SWIG_\d+\((\d+|"[^"]*")', l)
        if m:
            v = m.group(1)
            a[fnv1(v.strip('"')) if v.startswith('"') else int(v)] += 1
    b, silent = collections.Counter(), collections.Counter()
    for l in open(log, encoding='utf-8', errors='replace'):
        m = re.search(r' post (\d+) on \d+ -> playing \d+, (\d+) voices', l)
        if m:
            b[int(m.group(1))] += 1
            if m.group(2) == '0': silent[int(m.group(1))] += 1
    print(f'reference: {sum(a.values())} posts, {len(a)} events;  built-in: {sum(b.values())} posts, {len(b)} events')
    print(f'{"ref":>5} {"ours":>5} {"no sound":>8}  event')
    for e in sorted(set(a) | set(b), key=lambda e: -(a[e] + b[e])):
        print(f'{a[e]:5} {b[e]:5} {silent[e]:8}  {names.get(e, e)}')


main(*sys.argv[1:])
