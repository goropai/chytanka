"""Створює тестові DjVu в qa/books: з текстовим шаром і без нього. Запуск: python qa/tools/make_djvu.py (потрібен Pillow)
Кодер навмисно простий: кожен рядок тексту - окрема чорно-біла фігура, перелік сторінок без імен."""
import os, re, struct
from PIL import Image, ImageDraw, ImageFont
here = os.path.dirname(os.path.abspath(__file__)); out = os.path.join(here, '..', 'books')
src = open(os.path.join(here, '..', '..', 'djvu', 'djvu.c'), encoding='utf8').read()
TABLE = [tuple(int(x, 0) for x in m) for m in re.findall(r'\{\s*(0x\w+),\s*(0x\w+),\s*(\d+),\s*(\d+)\s*\}', src[src.index('djvu_zp_default_table[256] = {'):])[:256]]

class Zp:
    """Двійковий арифметичний кодер: повторює кроки декодера й збирає число, яке той має прочитати."""
    def __init__(s): s.a = 0; s.n = 0; s.terms = {}
    def put(s, ctx, i, bit):
        c = ctx[i]; p, m, up, dn = TABLE[c]; z = s.a + p
        if bit == (c & 1) and z <= 0x7fff: s.a = z; return
        z = min(z, 0x6000 + ((z + s.a) >> 2))
        if bit == (c & 1):
            if s.a >= m: ctx[i] = up
            s.shift(z, 0x8000, 1)
        else:
            ctx[i] = dn; d = 0x10000 - z; a = s.a + d; k = 0
            while a << k & 0x8000 and k < 16: k += 1
            s.shift(a, 0x10000 - (0x10000 >> k) - d, k)
    def shift(s, a, add, k): s.terms[s.n] = s.terms.get(s.n, 0) + add; s.n += k; s.a = a << k & 0xffff
    def done(s):
        s.terms[s.n] = s.terms.get(s.n, 0) + s.a; size = s.n // 8 + 4; d = [0] * (size + 4)
        for n, v in s.terms.items():   # v * 2^-n, старший байт числа - перший
            v <<= 8 - n % 8
            for j in range(4): d[n // 8 + 2 - j] += v >> 8 * j & 255 if v >= 0 else 0
            if v < 0:
                for j in range(4): d[n // 8 + 2 - j] -= -v >> 8 * j & 255
        for i in range(len(d) - 1, 0, -1): d[i - 1] += d[i] >> 8; d[i] &= 255
        assert 0 <= d[0] < 256; return bytes(d)

class Mask:
    def __init__(s, w, h):
        s.zp = Zp(); s.cells = [0]; s.left = [0]; s.right = [0]; s.slot = {}; s.dist = [0] * 1024; s.flag = [0]; s.row = [0]; s.x = 0; s.y = h
        s.num(0, 0, 11, 'type'); s.num(w, 0, 262142, 'size'); s.num(h, 0, 262142, 'size'); s.zp.put(s.flag, 0, 0)
    def num(s, v, low, high, name):
        neg = False; cut = 0; phase = 1; size = -1; where = (s.slot, name)
        while size != 1:
            i = where[0].get(where[1], 0) if where[0] is s.slot else where[0][where[1]]
            if i == 0: i = len(s.cells); where[0][where[1]] = i; s.cells.append(0); s.left.append(0); s.right.append(0)
            yes = v >= cut
            if low < cut <= high: s.zp.put(s.cells, i, int(yes))
            where = (s.right if yes else s.left, i)
            if phase == 1:
                neg = not yes
                if neg: v, low, high = -v - 1, -high - 1, -low - 1
                phase = 2; cut = 1
            elif phase == 2:
                if yes: cut = cut * 2 + 1
                else:
                    phase = 3; size = (cut + 1) >> 1
                    cut = 0 if size == 1 else cut - (size >> 1)
            else:
                size //= 2
                if size != 1: cut += (size >> 1) if yes else -(size >> 1)
                elif not yes: cut -= 1
    def mark(s, img, left, bottom):
        """img - режим «1», чорне = 0; left, bottom - відстань від лівого нижнього кута сторінки."""
        w, h = img.size; px = img.load(); s.num(3, 0, 11, 'type'); s.num(w, 0, 262142, 'w'); s.num(h, 0, 262142, 'h')
        rows = [[0] * (w + 6) for _ in range(2)] + [[0, 0, 0] + [0 if px[x, y] else 1 for x in range(w)] + [0, 0, 0] for y in range(h)]
        for y in range(2, h + 2):
            a, b, c = rows[y - 2], rows[y - 1], rows[y]
            for x in range(3, w + 3): s.zp.put(s.dist, a[x-1] << 9 | a[x] << 8 | a[x+1] << 7 | b[x-2] << 6 | b[x-1] << 5 | b[x] << 4 | b[x+1] << 3 | b[x+2] << 2 | c[x-2] << 1 | c[x-1], c[x])
        s.zp.put(s.row, 0, 1); left += 1; top = bottom + h
        s.num(left - s.x, -262143, 262142, 'dx'); s.num(top - s.y, -262143, 262142, 'dy'); s.x = left; s.y = top - h + 1
    def done(s): s.num(11, 0, 11, 'type'); return s.zp.done()

def chunk(tag, data): return tag + struct.pack('>I', len(data)) + data + b'\0' * (len(data) % 2)
W, H, DPI = 1240, 1754, 150
font = lambda size, bold=False: ImageFont.truetype('timesbd.ttf' if bold else 'times.ttf', size)

def page(lines, text=True):
    """lines: (x, y, розмір, жирний, текст) або (x, y, зображення)."""
    m = Mask(W, H); words = []
    for l in lines:
        if len(l) == 3: m.mark(l[2], l[0], H - l[1] - l[2].height); continue
        x, y, size, bold, s = l; f = font(size, bold); box = f.getbbox(s); im = Image.new('1', (box[2] + 2, size + size // 3), 1); ImageDraw.Draw(im).text((0, 0), s, 0, f); m.mark(im, x, H - y - im.height)
        row = []
        for w in re.finditer(r'\S+', s): b = f.getbbox(w[0]); a = int(f.getlength(s[:w.start()])); row.append((w[0], x + a, y + b[1], x + a + b[2], y + b[3]))
        words.append(row)
    body = chunk(b'INFO', struct.pack('>HHBB', W, H, 24, 0) + struct.pack('<H', DPI) + bytes([22, 1])) + chunk(b'Sjbz', m.done())
    if text and words:
        t = b''; rows = []
        for r in words:
            a = len(t); r2 = []
            for w in r: r2.append((len(t), len(w[0].encode()), w)); t += w[0].encode() + b' '
            rows.append((a, len(t) - a, r2))
        z = lambda kind, x, y, w, h, off, n, kids: bytes([kind]) + b''.join(struct.pack('>H', v + 0x8000) for v in (x, y, w, h, off)) + n.to_bytes(3, 'big') + kids.to_bytes(3, 'big')
        d = z(1, 0, 0, W, H, 0, len(t), len(rows)); prev = None
        for off, n, r in rows:
            x0 = min(w[1] for *_, w in r); y0 = min(w[2] for *_, w in r); x1 = max(w[3] for *_, w in r); y1 = max(w[4] for *_, w in r)
            # Перший рядок рахується від сторінки, наступні - від попереднього; вісь y у файлі спрямована вгору.
            d += z(5, x0, y0, x1 - x0, y1 - y0, off, n, len(r)) if prev is None else z(5, x0 - prev[0], (H - prev[1]) - (H - y0), x1 - x0, y1 - y0, 0, n, len(r))
            prev = (x0, y1); last = None
            for o, k, (_, a, top, b, low) in r:
                if last is None: d += z(6, a - x0, top - y0, b - a, low - top, 0, k, 0)
                else: d += z(6, a - last[0], (H - low) - (H - last[1]), b - a, low - top, 1, k, 0)
                last = (b, low)
        body += chunk(b'TXTa', len(t).to_bytes(3, 'big') + t + b'\x01' + d)
    return b'DJVU' + body

def book(name, pages):
    forms = [chunk(b'FORM', p) for p in pages]; at = 4 + 8 + 4 + 8 + 3 + 4 * len(forms); at += at % 2; offs = []
    for f in forms: offs.append(at); at += len(f)
    data = b'DJVM' + chunk(b'DIRM', b'\x81' + struct.pack('>H', len(forms)) + b''.join(struct.pack('>I', o) for o in offs)); data += b''.join(forms)
    data = b'AT&T' + chunk(b'FORM', data); assert all(data[o:o + 4] == b'FORM' for o in offs); open(os.path.join(out, name), 'wb').write(data)

uk = ['Старий доглядач маяка щовечора запалював лампу й записував погоду', 'в журнал. Їжак, ґава та єнот зустрілися біля під’їзду о п’ятій, а човен', 'уже чекав за скелями. Чи встигне він до берега, якщо вітер зміниться?']
def sheet(n, text=True, picture=False):
    l = [(480, 150, 54, True, f'Розділ {n}')]; y = 290
    for k in range(8):
        for i, s in enumerate(uk):
            if picture and 3 <= k < 6: continue
            l.append((150 + (50 if i == 0 else 0), y, 28, False, (f'{n}.{k + 1}. ' if i == 0 else '') + s)); y += 46
        if picture and k == 3:
            im = Image.new('1', (620, 330), 1); d = ImageDraw.Draw(im); d.rectangle((4, 4, 615, 325), outline=0, width=6); d.ellipse((60, 60, 260, 260), fill=0); d.polygon([(330, 280), (460, 60), (580, 280)], fill=0); l.append((310, y + 30, im)); y += 420
    return page(l, text)
cover = lambda title, text=True: page([(330, 500, 72, True, title), (480, 700, 40, False, 'QA Tester')], text)
if __name__ == '__main__':
    book('qa_djvu.djvu', [cover('QA DjVu Маяк'), sheet(1), sheet(2, picture=True), sheet(3)])
    book('qa_djvu_scan.djv', [cover('QA DjVu Скан', False), sheet(1, False)])
