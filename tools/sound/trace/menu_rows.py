"""Which main-menu item is highlighted? Prints, per text row of a screenshot's left column,
its brightest value and how wide the text is. usage: menu_rows.py <screenshot.png> [...]"""
import sys
from PIL import Image

for path in sys.argv[1:]:
    im = Image.open(path).convert('L')
    w, h = im.size
    box = im.crop((int(w * 0.03), int(h * 0.38), int(w * 0.25), int(h * 0.76)))
    px = box.load(); bw, bh = box.size
    rows = []; cur = None
    for y in range(bh):
        vals = [px[x, y] for x in range(bw)]
        lit = [x for x, v in enumerate(vals) if v > 110]
        if len(lit) > 3:
            if cur is None:
                cur = [y, y, 0, bw, 0, 0, 0]
            cur[1] = y; cur[2] = max(cur[2], max(vals)); cur[3] = min(cur[3], lit[0]); cur[4] = max(cur[4], lit[-1])
            cur[5] += sum(vals[x] for x in lit); cur[6] += len(lit)
        elif cur is not None:
            if cur[1] - cur[0] > 8:
                rows.append(cur)
            cur = None
    print(path)
    for r in rows:
        print(f'  y {r[0]:3d}-{r[1]:3d} height {r[1] - r[0]:2d} max {r[2]:3d} mean {r[5] / max(r[6], 1):5.1f} x {r[3]}-{r[4]} width {r[4] - r[3]}')
