#!/usr/bin/env python3
"""离线预览: 用固件真实的字库/图标数据渲染 360x360 圆屏 UI, 输出 PNG。
   不依赖 PIL, 纯 Python + zlib。用于在烧录前检查排版。"""
import re, zlib, struct, sys, os

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.dirname(HERE)
W = H = 360

# ---------------------------------------------------------------- 头文件解析
def parse_u8_arrays(path, prefix):
    txt = open(path, encoding='utf-8', errors='ignore').read()
    out = {}
    pat = r'static const uint8_t ((?:' + prefix + r')[A-Za-z0-9_]*)\[(\d+)\]\s*=\s*\{(.*?)\};'
    for m in re.finditer(pat, txt, re.S):
        name, n, body = m.group(1), int(m.group(2)), m.group(3)
        data = bytes(int(x, 16) for x in re.findall(r'0x([0-9A-Fa-f]{2})', body))
        assert len(data) == n, (name, len(data), n)
        out[name] = data
    return out

fonts = parse_u8_arrays(os.path.join(SRC, 'navi_font2bpp.h'), 'naviAA')
GLYPHS = {}
for name, data in fonts.items():
    m = re.match(r'naviAA(\d+)_([0-9A-F]{4})$', name)
    if m:
        size, cp = int(m.group(1)), int(m.group(2), 16)
        GLYPHS[(size, cp)] = data

icons = parse_u8_arrays(os.path.join(SRC, 'navi_official_icons_data.h'), 'navi(?:Turn|Lane)')
TURNS, LANES = {}, {}
txt = open(os.path.join(SRC, 'navi_official_icons_data.h'), encoding='utf-8', errors='ignore').read()
for m in re.finditer(r'\{\s*(-?\d+),\s*(\d+),\s*(\d+),\s*(naviTurn_\d+|\w*Lane_\d+)\s*\}', txt):
    code, w, h, arr = int(m.group(1)), int(m.group(2)), int(m.group(3)), m.group(4)
    if arr in icons:
        (TURNS if arr.startswith('naviTurn') else LANES)[code] = (w, h, icons[arr])

light = {}
lt = open(os.path.join(SRC, 'navi_light_icons_data.h'), encoding='utf-8', errors='ignore').read()
for color_name, alpha_name in (('Red', 'Red'), ('Green', 'Green'), ('Yellow', 'Yellow')):
    c = re.search(r'naviLight%sColor\[(\d+)\]\s*=\s*\{(.*?)\};' % color_name, lt, re.S)
    a = re.search(r'naviLight%sAlpha\[(\d+)\]\s*=\s*\{(.*?)\};' % alpha_name, lt, re.S)
    if c and a:
        cols = [int(x, 16) for x in re.findall(r'0x([0-9A-Fa-f]{4})', c.group(2))]
        alps = bytes(int(x, 16) for x in re.findall(r'0x([0-9A-Fa-f]{2})', a.group(2)))
        light[color_name] = (cols, alps)

# ---------------------------------------------------------------- 画布
def rgb565(v):
    r = (v >> 11) & 0x1F; g = (v >> 5) & 0x3F; b = v & 0x1F
    return ((r * 255 + 15) // 31, (g * 255 + 31) // 63, (b * 255 + 15) // 31)

class Canvas:
    def __init__(self, w, h, bg=(0, 0, 0)):
        self.w, self.h = w, h
        self.buf = bytearray(bg * (w * h))

    def px(self, x, y, c):
        if 0 <= x < self.w and 0 <= y < self.h:
            i = (y * self.w + x) * 3
            self.buf[i:i+3] = bytes(c)

    def fill_rect(self, x, y, w, h, c):
        if w <= 0 or h <= 0: return
        cb = bytes(c)
        x0, y0 = max(0, x), max(0, y)
        x1, y1 = min(self.w, x + w), min(self.h, y + h)
        for yy in range(y0, y1):
            i = (yy * self.w + x0) * 3
            self.buf[i:i + (x1 - x0) * 3] = cb * (x1 - x0)

    def ring(self, cx, cy, r, c, width=1):
        for y in range(max(0, cy - r - 2), min(self.h, cy + r + 3)):
            for x in range(max(0, cx - r - 2), min(self.w, cx + r + 3)):
                d = ((x - cx) ** 2 + (y - cy) ** 2) ** 0.5
                if r - width / 2 <= d <= r + width / 2:
                    self.px(x, y, c)

    def fill_circle(self, cx, cy, r, c):
        for y in range(cy - r, cy + r + 1):
            if not (0 <= y < self.h): continue
            dx = int((r * r - (y - cy) ** 2) ** 0.5)
            self.fill_rect(cx - dx, y, 2 * dx + 1, 1, c)

    def fill_tri(self, p0, p1, p2, c):
        ys = [p0[1], p1[1], p2[1]]
        y0, y1 = max(0, min(ys)), min(self.h - 1, max(ys))
        def edge(a, b, y):
            if a[1] == b[1]: return None
            t = (y - a[1]) / (b[1] - a[1])
            if 0 <= t <= 1: return a[0] + (b[0] - a[0]) * t
            return None
        for y in range(int(y0), int(y1) + 1):
            xs = [v for v in (edge(p0, p1, y), edge(p1, p2, y), edge(p2, p0, y)) if v is not None]
            if len(xs) >= 2:
                self.fill_rect(int(min(xs)), y, int(max(xs)) - int(min(xs)) + 1, 1, c)

    def save(self, path):
        raw = b''.join(b'\x00' + bytes(self.buf[y * self.w * 3:(y + 1) * self.w * 3])
                       for y in range(self.h))
        def chunk(tag, data):
            c = struct.pack('>I', len(data)) + tag + data
            return c + struct.pack('>I', zlib.crc32(tag + data) & 0xffffffff)
        png = (b'\x89PNG\r\n\x1a\n'
               + chunk(b'IHDR', struct.pack('>IIBBBBB', self.w, self.h, 8, 2, 0, 0, 0))
               + chunk(b'IDAT', zlib.compress(raw, 9))
               + chunk(b'IEND', b''))
        open(path, 'wb').write(png)

# ---------------------------------------------------------------- 文字
def ink_cols(g, size):
    bpr = (size + 3) // 4
    lo, hi = size, -1
    for r in range(size):
        base = r * bpr
        for c in range(size):
            if (g[base + (c >> 2)] >> (6 - 2 * (c & 3))) & 3:
                if c < lo: lo = c
                if c > hi: hi = c
    if hi < lo: return None
    return lo, hi + 1

def adv_of(ch, size):
    g = GLYPHS.get((size, ord(ch)))
    if g is None:
        return size // 2 if ord(ch) < 0x80 else size
    if ord(ch) < 0x80:
        ic = ink_cols(g, size)
        if ic is None: return size * 3 // 5
        return (ic[1] - ic[0]) + max(1, size * 12 // 100)
    return size

def draw_text(cv, s, x, y, size, fg, bg):
    bpr = (size + 3) // 4
    cx = x
    for ch in s:
        g = GLYPHS.get((size, ord(ch)))
        if g is None:
            cx += size // 2 if ord(ch) < 0x80 else size
            continue
        if ord(ch) < 0x80:
            ic = ink_cols(g, size)
            if ic is None:
                cx += size * 3 // 5
                continue
            c0, c1 = ic
            adv = (c1 - c0) + max(1, size * 12 // 100)
            pad = adv - (c1 - c0)
            sx = cx + pad // 2
            cols = range(c0, c1)
            advance = adv
        else:
            c0, c1 = 0, size
            sx = cx
            cols = range(size)
            advance = size
        cv.fill_rect(sx, y, c1 - c0, size, bg)
        for r in range(size):
            for c in cols:
                lv = (g[r * bpr + (c >> 2)] >> (6 - 2 * (c & 3))) & 3
                if lv:
                    t = lv / 3.0
                    col = tuple(int(bg[i] + (fg[i] - bg[i]) * t) for i in range(3))
                    cv.px(sx + (c - c0), y + r, col)
        cx += advance
    return cx - x

def tw(s, size):
    return sum(adv_of(ch, size) for ch in s)

def draw_center(cv, s, cx, y, size, fg, bg):
    draw_text(cv, s, cx - tw(s, size) // 2, y, size, fg, bg)

def draw_right(cv, s, rx, y, size, fg, bg):
    draw_text(cv, s, rx - tw(s, size), y, size, fg, bg)

# ---------------------------------------------------------------- 图标
def draw_mask(cv, mask, mw, mh, x, y, size, fg, bg):
    sc = size / mw
    w = size; h = int(mh * sc + 0.5)
    bpr = (mw + 7) // 8
    cv.fill_rect(x, y, w, h, bg)
    for dy in range(h):
        my = min(mh - 1, int(dy / sc))
        base = my * bpr
        for dx in range(w):
            mx = min(mw - 1, int(dx / sc))
            if mask[base + (mx >> 3)] & (0x80 >> (mx & 7)):
                cv.px(x + dx, y + dy, fg)

def draw_action(cv, act, x, y, size, fg, bg):
    if act in TURNS:
        mw, mh, mask = TURNS[act]
        draw_mask(cv, mask, mw, mh, x, y, size, fg, bg)
        return
    cv.fill_rect(x, y, size, size, bg)

def draw_light(cv, cx, cy, name, bg):
    cols, alps = light[name]
    w = h = 34
    x, y = cx - 17, cy - 17
    bpr = (w + 3) // 4
    cv.fill_rect(x - 2, y - 2, w + 4, h + 4, bg)
    for r in range(h):
        for c in range(w):
            lv = (alps[r * bpr + (c >> 2)] >> (6 - 2 * (c & 3))) & 3
            if lv == 0: continue
            col = rgb565(cols[r * w + c])
            if lv < 3:
                t = lv / 3.0
                col = tuple(int(bg[i] + (col[i] - bg[i]) * t) for i in range(3))
            cv.px(x + c, y + r, col)

# ---------------------------------------------------------------- 调色板
def c565(r, g, b):
    return (r, g, b)
BG      = c565(0x04, 0x07, 0x0C)
LINE    = c565(0x1D, 0x2E, 0x40)
TEXT    = c565(0xF3, 0xF7, 0xFB)
MUTED   = c565(0x8C, 0xA0, 0xB4)
AMBER   = c565(0xFF, 0xC8, 0x57)
GREEN   = c565(0x4B, 0xE0, 0x86)
RED     = c565(0xFF, 0x55, 0x66)
WHITE   = c565(0xFF, 0xFF, 0xFF)

# ---------------------------------------------------------------- 导航页
def render_nav(path, act=2, nextM=320, distM=12800, eta="18:20", spd=62,
               tl_status="Red", tl_s=62, lanes=(1, 0, 3), road="高德导航", nxt="路口"):
    cv = Canvas(W, H, BG)
    cv.ring(180, 180, 172, LINE, 2)

    # area1: 当前道路 (模拟 App 下发的 20px 位图, 放大 1.35)
    sc = 1.35
    w = int(tw(road, 20) * sc)
    draw_text(cv, road, 180 - w // 2, 14, 20, TEXT, BG)

    # 转向图标
    draw_action(cv, act, 136, 44, 88, AMBER, BG)

    # 左侧行程
    unit = "公里" if distM >= 1000 else "米"
    num = ("%.1f" % (distM / 1000.0)) if 1000 <= distM < 10000 else str(distM // 1000)
    l1 = "剩余 %s%s" % (num, unit)
    draw_center(cv, l1, 76, 80, 16, MUTED, BG)
    draw_center(cv, "预计 " + eta, 76, 104, 16, MUTED, BG)

    # 右侧红绿灯
    draw_light(cv, 286, 86, tl_status, BG)
    draw_center(cv, str(tl_s), 286, 106, 24, WHITE, BG)

    # 距离
    unit2 = "公里" if nextM >= 1000 else "米"
    num2 = ("%.1f" % (nextM / 1000.0)) if 1000 <= nextM < 10000 else str(nextM // 1000 if nextM >= 10000 else nextM)
    wn = tw(num2, 56); wu = tw(unit2, 24)
    total = wn + 8 + wu
    x = 180 - total // 2
    draw_text(cv, num2, x, 136, 56, AMBER, BG)
    draw_text(cv, unit2, x + wn + 8, 136 + 56 - 24, 24, MUTED, BG)

    # 下一道路
    draw_center(cv, nxt, 180, 198, 20, MUTED, BG)

    # 车道
    n = len(lanes)
    size, gap = 48, 2
    if n * (size + gap) > 300:
        size = max(30, 300 // n - gap)
    totalW = n * size + (n - 1) * gap
    lx = 180 - totalW // 2
    for code in lanes:
        if code in LANES:
            mw, mh, mask = LANES[code]
            draw_mask(cv, mask, mw, mh, lx, 230, size, TEXT, BG)
        lx += size + gap

    # 车速
    sn = str(spd); wn2 = tw(sn, 40); wu2 = tw("km/h", 16)
    x2 = 180 - (wn2 + 6 + wu2) // 2
    draw_text(cv, sn, x2, 290, 40, TEXT, BG)
    draw_text(cv, "km/h", x2 + wn2 + 6, 290 + 40 - 16, 16, MUTED, BG)

    cv.save(path)

# ---------------------------------------------------------------- 待机页
def render_standby(path, clock="21:08", connected=True):
    cv = Canvas(W, H, BG)
    cv.ring(180, 180, 172, LINE, 2)
    draw_center(cv, clock, 180, 112, 56, TEXT, BG)
    draw_center(cv, "已连接" if connected else "未连接", 180, 186, 24,
                GREEN if connected else MUTED, BG)
    draw_center(cv, "请开启高德导航" if connected else "手机蓝牙", 180, 224, 20, MUTED, BG)
    draw_center(cv, "手机导航", 180, 288, 16, MUTED, BG)
    cv.save(path)

if __name__ == '__main__':
    out = os.path.join(SRC, 'preview')
    os.makedirs(out, exist_ok=True)
    render_nav(os.path.join(out, 'nav_left_turn.png'))
    render_nav(os.path.join(out, 'nav_straight_lanes.png'), act=9, nextM=1500,
               distM=4300, eta="19:05", spd=38, tl_status="Green", tl_s=12,
               lanes=(1, 2, 0, 4, 3), road="高德导航", nxt="进入环岛")
    render_standby(os.path.join(out, 'standby_connected.png'))
    render_standby(os.path.join(out, 'standby_disconnected.png'), clock="--:--", connected=False)
    print("ok", out, "turns", len(TURNS), "lanes", len(LANES), "glyphs", len(GLYPHS))
