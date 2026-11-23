"""Loudness (RMS, dBFS) of a WAV in windows, for comparing renders: wavstats.py <wav> <from-to>..."""
import math, struct, sys, wave


def main(path, *spans):
    w = wave.open(path)
    r, ch = w.getframerate(), w.getnchannels()
    d = w.readframes(w.getnframes())
    s = struct.unpack('<%dh' % (len(d) // 2), d)
    out = []
    for sp in spans:
        a, b = (float(x) for x in sp.split('-'))
        seg = s[int(a * r) * ch:int(b * r) * ch]
        rms = math.sqrt(sum(v * v for v in seg) / max(1, len(seg))) / 32768
        out.append(f'{sp}s {20 * math.log10(max(rms, 1e-9)):6.1f} dB')
    print(path.split('/')[-1], '  '.join(out))


main(*sys.argv[1:])
