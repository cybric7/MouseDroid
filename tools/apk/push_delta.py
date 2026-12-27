"""Bring a large file on the device up to date by sending only what changed.

Keeps <local>.pushed: SHA-1 per 4 MiB chunk of what the device holds. The
first chunk that differs and everything after it is sent as one piece and
spliced in with dd; chunks that differ before that are sent one by one.
The device file is truncated to the new length. With the data.apk layout
make_data.py writes, a code rebuild changes only the last few tens of MB.
The record is dropped while the device's file is being changed: after a push
that failed or was cut off, the next one sends the whole file.

usage: push_delta.py <local file> <device path> [adb serial]
"""
import hashlib, json, os, subprocess, sys

CHUNK = 4 * 1024 * 1024


def adb(serial, *args, check=True):
    env = dict(os.environ, MSYS_NO_PATHCONV='1')
    r = subprocess.run(['adb', '-s', serial, *args], capture_output=True, text=True, env=env)
    if check and r.returncode:
        raise SystemExit(f'adb {" ".join(args)} failed: {r.stderr or r.stdout}')
    return r.stdout


def hashes(path):
    out = []
    with open(path, 'rb') as f:
        while True:
            b = f.read(CHUNK)
            if not b: break
            out.append(hashlib.sha1(b).hexdigest())
    return out


def forget(path):
    if os.path.exists(path): os.remove(path)


def main():
    local, remote = sys.argv[1], sys.argv[2]
    serial = sys.argv[3] if len(sys.argv) > 3 else 'RFGL7221FCD'
    state = local + '.pushed'
    new = hashes(local)
    size = os.path.getsize(local)
    remote_size = adb(serial, 'shell', f'stat -c %s {remote} 2>/dev/null || echo -1').strip()
    old = None
    if os.path.exists(state):
        try: s = json.load(open(state))
        except ValueError: s = {'size': None}       # cut off while it was written
        if str(s['size']) == remote_size: old = s['chunks']
    if old is None:
        print(f'no record of the device copy; pushing all {size / 1e9:.2f} GB')
        forget(state)
        adb(serial, 'push', local, remote)
    else:
        diff = [i for i in range(len(new)) if i >= len(old) or old[i] != new[i]]
        if not diff and len(old) == len(new):
            print('device copy is current'); return
        forget(state)
        # one contiguous tail from the first change if the rest is mostly changed, else chunk by chunk
        first = diff[0] if diff else len(new)
        tail_chunks = len(new) - first
        pieces = [(first, len(new))] if tail_chunks <= 2 * len(diff) else [(i, i + 1) for i in diff]
        tmp = '/data/local/tmp/push_delta.bin'
        sent = 0
        with open(local, 'rb') as f:
            for a, b in pieces:
                f.seek(a * CHUNK); data = f.read((b - a) * CHUNK)
                part = local + '.part'
                try:
                    with open(part, 'wb') as p: p.write(data)
                    adb(serial, 'push', part, tmp)
                    adb(serial, 'shell', f'dd if={tmp} of={remote} bs={CHUNK} seek={a} conv=notrunc 2>&1; r=$?; rm -f {tmp}; exit $r')
                finally:
                    forget(part)
                sent += len(data)
        adb(serial, 'shell', f'truncate -s {size} {remote}')
        print(f'sent {sent / 1e6:.1f} MB in {len(pieces)} piece(s) of {size / 1e9:.2f} GB')
    got = adb(serial, 'shell', f'stat -c %s {remote}').strip()
    if got != str(size):
        raise SystemExit(f'device size {got} != local {size}')
    with open(state, 'w') as f: json.dump({'size': size, 'chunks': new}, f)


main()
