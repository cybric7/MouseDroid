"""Count the RIFF layouts of .wem files: format tag, fmt size, chunk list, channels, rates.

Loose .wem files in a folder, and (with --banks) the media inside the folder's .bnk files.
A PC survey tool for the decoders of tools/sound/engine.

usage: wemscan.py <Windows bank folder> [--banks] [--show N]
"""
import collections, os, struct, sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))


def chunks(b):
    if b[:4] not in (b'RIFF', b'RIFX') or b[8:12] != b'WAVE':
        return None
    out, p = [], 12
    while p + 8 <= len(b):
        tag = b[p:p + 4].decode('latin-1'); n = struct.unpack_from('<I', b, p + 4)[0]
        out.append((tag, p + 8, n)); p += 8 + n + (n & 1)
    return out


def describe(b):
    cs = chunks(b)
    if cs is None:
        return None
    d = {c[0]: c for c in cs}
    if 'fmt ' not in d:
        return ('nofmt',)
    _, o, n = d['fmt ']
    tag, ch, rate, avg, align, bits = struct.unpack_from('<HHIIHH', b, o)
    extra = n
    return (f'{tag:#06x}', n, ch, rate, '+'.join(c[0].strip() for c in cs), align, bits)


def main():
    folder = sys.argv[1]; with_banks = '--banks' in sys.argv
    show = int(sys.argv[sys.argv.index('--show') + 1]) if '--show' in sys.argv else 3
    by = collections.Counter(); ex = collections.defaultdict(list)
    for f in sorted(os.listdir(folder)):
        p = os.path.join(folder, f)
        if f.endswith('.wem'):
            b = open(p, 'rb').read(4096)
            k = describe(b)
            k = (k[0], k[1], k[4]) if k else ('?',)
            by[k] += 1
            if len(ex[k]) < show: ex[k].append(f)
        elif with_banks and f.endswith('.bnk'):
            import bank
            data = open(p, 'rb').read()
            bk = bank.read_bank(data)
            if 'data' not in bk: continue
            ds = bk['data'][0]
            for m in bk.get('media', []):
                b = data[ds + m['offset']: ds + m['offset'] + min(m['size'], 4096)]
                k = describe(b)
                k = ('bank',) + ((k[0], k[1], k[4]) if k else ('?',))
                by[k] += 1
                if len(ex[k]) < show: ex[k].append(f'{f}:{m["id"]}')
    for k, n in by.most_common():
        print(n, k, ex[k])


main()
