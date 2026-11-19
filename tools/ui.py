# Helper of ui.sh: reads a uiautomator dump.
import re
import sys
import xml.etree.ElementTree as ET

nodes = []
for node in ET.parse(sys.argv[1]).iter('node'):
    text = node.get('text') or node.get('content-desc') or ''
    if not text:
        continue
    x0, y0, x1, y1 = map(int, re.findall(r'-?\d+', node.get('bounds')))
    nodes.append((text, node.get('class', '').split('.')[-1], x0, y0, x1, y1))

if len(sys.argv) > 3 and sys.argv[2] == 'tap':
    want = ' '.join(sys.argv[3:]).lower()
    for text, cls, x0, y0, x1, y1 in nodes:
        if want in text.lower():
            print('TAP', (x0 + x1) // 2, (y0 + y1) // 2)
            break
    else:
        print('no view with text:', want)
else:
    for text, cls, x0, y0, x1, y1 in nodes:
        print(f'[{x0},{y0}][{x1},{y1}] {cls} {text[:80]}'.encode('ascii', 'replace').decode())
