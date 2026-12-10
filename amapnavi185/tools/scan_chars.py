import io
import re

cs = io.open('tools/charset.txt', encoding='utf-8').read().strip()
have = set(cs)
missing = {}
pattern = re.compile(r'"([^"\\]*(?:\\.[^"\\]*)*)"')
for f in ('amapnavi185.ino', 'ui_round.cpp', 'road_render.cpp', 'navi_icons.cpp'):
    try:
        s = io.open(f, encoding='utf-8').read()
    except Exception:
        continue
    for lit in pattern.findall(s):
        for c in lit:
            if '\u4e00' <= c <= '\u9fff' and c not in have:
                missing.setdefault(c, set()).add(lit[:14])

if missing:
    add = ''.join(sorted(missing))
    io.open('tools/charset.txt', 'w', encoding='utf-8', newline='').write(cs + add)
    print('新增', len(add), '字:', add)
    for c in sorted(missing):
        print('  ', c, '<-', list(missing[c])[:2])
else:
    print('字库已完整', len(cs), '字')
