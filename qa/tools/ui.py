"""Читає дамп uiautomator. ui.py FILE - список написів; ui.py FILE ТЕКСТ - центр найкоротшого елемента з цим текстом."""
import re, sys
import xml.etree.ElementTree as T

s = open(sys.argv[1], encoding='utf8', errors='replace').read()
if '<?xml' not in s or '</hierarchy>' not in s: sys.exit('дамп екрана порожній: екран анімується або заблокований')
s = s[s.index('<?xml'):s.rindex('</hierarchy>') + 12]
s = re.sub(r'&#(?:[0-8]|1[124-9]|2\d|3[01]);', '', s)
found = []
for n in T.fromstring(s).iter('node'):
    b = n.get('bounds', '')
    if b in ('', '[0,0][0,0]'): continue
    for t in {n.get('text', ''), n.get('content-desc', '')} - {''}:
        if len(sys.argv) < 3: print(t[:160].replace('\n', ' '), b)
        elif sys.argv[2] in t: found.append((len(t), b))
if found:
    x1, y1, x2, y2 = map(int, re.findall(r'-?\d+', min(found)[1]))
    print((x1 + x2) // 2, (y1 + y2) // 2)
