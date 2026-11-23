"""Print a Wwise SoundBank (.bnk, version 154) as text.

usage: bnkdump.py <bank.bnk> [--names SoundbanksInfo.json] [--type Sound,Event,...] [--id N]
                             [--summary]

--names   resolve ids to names with the bank folder's SoundbanksInfo.json (found by itself
          when it sits beside the bank)
--type    only these HIRC item types
--id      only the item with this id
--summary chunk list and item counts only
"""
import collections, json, os, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import bank as B

ID_KEYS = {'id', 'bus', 'parent', 'target', 'rtpc', 'group', 'state', 'switch', 'default', 'trigger',
           'segment', 'node', 'child', 'stateGroup', 'switchGroup', 'bank', 'event', 'device',
           'crossfadeRtpc', 'defaultSwitch', 'from', 'to', 'key', 'reflectionsAuxBus', 'jumpTo'}


def load_names(path):
    """id -> name from SoundbanksInfo.json: every object that has both an Id and a Name."""
    names = {}

    def walk(o):
        if isinstance(o, dict):
            if 'Id' in o and ('Name' in o or 'ShortName' in o):
                names.setdefault(int(o['Id']), o.get('Name') or o['ShortName'])
            for v in o.values():
                walk(v)
        elif isinstance(o, list):
            for v in o:
                walk(v)
    with open(path, encoding='utf-8') as f:
        walk(json.load(f))
    return names


def fmt(key, v, names):
    if isinstance(v, bytes):
        return f'<{len(v)} bytes> {v[:32].hex()}{"..." if len(v) > 32 else ""}'
    if isinstance(v, float):
        return f'{v:.6g}'
    if isinstance(v, int) and not isinstance(v, bool) and key in ID_KEYS and v in names:
        return f'{v} ({names[v]})'
    return str(v)


def simple(v):
    return not isinstance(v, (dict, list)) or (isinstance(v, (list, tuple)) and all(not isinstance(x, (dict, list)) for x in v) and len(v) <= 8)


def dump(o, out, names, indent=0, key=''):
    pad = '  ' * indent
    if isinstance(o, dict):
        for k, v in o.items():
            if isinstance(v, (dict, list)) and not simple(v):
                if v:
                    out.write(f'{pad}{k}:\n'); dump(v, out, names, indent + 1, k)
            elif isinstance(v, (list, tuple)):
                if v:
                    out.write(f'{pad}{k}: [{", ".join(fmt(k, x, names) for x in v)}]\n')
            else:
                out.write(f'{pad}{k}: {fmt(k, v, names)}\n')
    elif isinstance(o, list):
        for i, v in enumerate(o):
            if isinstance(v, dict):
                out.write(f'{pad}- [{i}]\n'); dump(v, out, names, indent + 1, key)
            elif isinstance(v, (list, tuple)):
                out.write(f'{pad}- ({", ".join(fmt(key, x, names) for x in v)})\n')
            else:
                out.write(f'{pad}- {fmt(key, v, names)}\n')


def main(argv):
    if not argv or argv[0].startswith('-'):
        print(__doc__); return 2
    path = argv[0]; types = None; only = None; summary = '--summary' in argv
    info = os.path.join(os.path.dirname(os.path.abspath(path)), 'SoundbanksInfo.json')
    for i, a in enumerate(argv):
        if a == '--names': info = argv[i + 1]
        if a == '--type': types = set(argv[i + 1].split(','))
        if a == '--id': only = int(argv[i + 1])
    names = load_names(info) if os.path.isfile(info) else {}
    bank = B.load(path)
    out = sys.stdout
    out.reconfigure(encoding='utf-8', errors='replace')
    out.write(f'# {os.path.basename(path)}\n')
    out.write('chunks: ' + ', '.join(f'{t} {s}' for t, _, s in bank['chunks']) + '\n')
    dump({'header': bank.get('header', {})}, out, names)
    count = collections.Counter(it['type'] for it in bank.get('hirc', []))
    out.write('items: ' + ', '.join(f'{k} {v}' for k, v in sorted(count.items())) + '\n')
    for e in bank['errors']:
        out.write(f'ERROR {e}\n')
    if summary:
        return 1 if bank['errors'] else 0
    for k in ('platform', 'plugins', 'names', 'settings', 'environment'):
        if k in bank and not types and only is None:
            dump({k: bank[k]}, out, names)
    if 'media' in bank and not types and only is None:
        out.write(f'media: {len(bank["media"])} files in the bank\n')
        for m in bank['media']:
            out.write(f'  {m["id"]}: offset {m["offset"]}, {m["size"]} bytes\n')
    for it in bank.get('hirc', []):
        if types and it['type'] not in types or only is not None and it.get('id') != only:
            continue
        n = names.get(it.get('id'))
        out.write(f'\n{it["type"]} {it.get("id")}{f" ({n})" if n else ""}  @{it["offset"]:#x} +{it["size"]}\n')
        dump({k: v for k, v in it.items() if k not in ('type', 'id', 'offset', 'size')}, out, names, 1)
    return 1 if bank['errors'] else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
