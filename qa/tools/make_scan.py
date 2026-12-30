"""Створює qa_scan.pdf (українською) і qa_scan_en.pdf: сторінки лише знімками, з перекосом, шумом і тінню корінця."""
import os, random
import numpy as np
from PIL import Image, ImageDraw, ImageFont

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "books")
W, H = 1748, 2480  # A5, 300 точок на дюйм
F = "C:/Windows/Fonts/"
font = lambda n, s: ImageFont.truetype(F + n, s)
BODY, HEAD, SMALL = font("times.ttf", 46), font("timesbd.ttf", 76), font("times.ttf", 36)

UK = [("Маяк на краю світу", [
    "Старий доглядач щоранку піднімався крутими сходами на самий верх вежі. Він протирав товсте скло лампи, записував у журнал погоду й довго дивився на море, де між хвилями з’являлися рибальські човни.",
    "Узимку, коли північний вітер приносив кригу, пароплави не заходили до гавані тижнями. Тоді в будинку біля маяка пахло сушеними яблуками, чаєм і гасом, а єдиною новиною був лист, отриманий ще восени.",
    "«Світло має горіти завжди», — казав доглядач своїй онуці Їліні. Дівчинка кивала, хоча й не розуміла, навіщо світити порожньому морю."], "photo"),
  ("Будова лампи", [
    "Лампа складалася з трьох частин: резервуара, пальника та великої лінзи. Гас піднімався ґнотом до пальника, полум’я нагрівало сітку, і вона починала яскраво світитися. Схему показано на рисунку нижче.",
    "Лінза збирала світло у вузький промінь, видимий за двадцять вісім кілометрів. Механізм обертав її рівно за 12 секунд, тому моряки легко відрізняли цей маяк від сусіднього."], "diagram"),
  ("Журнал погоди", [
    "Записи велися щодня протягом сорока років. Навіть у найгіршу бурю доглядач виходив надвір, щоб зняти покази приладів. Частину спостережень за 1912 рік наведено в таблиці.",
    "Пізніше ці дані придалися вченим: за ними вдалося відновити історію штормів на всьому узбережжі. Онука доглядача зберегла журнали й передала їх до міського музею."], "table")]
EN = [("The Lighthouse Keeper", [
    "Every morning the old keeper climbed the steep stairs to the top of the tower. He wiped the thick glass of the lamp, wrote the weather in his journal and watched the sea, where fishing boats appeared between the waves.",
    "In winter, when the north wind brought ice, no steamer entered the harbour for weeks. The house smelled of dried apples, tea and lamp oil, and the only news was a letter received in the autumn."], "photo")]

def wrap(d, text, width, indent):
    line, first = "", True
    for w in text.split():
        t = (line + " " + w).strip()
        if d.textlength(t, BODY) > width - (indent if first else 0): yield line, first; line, first = w, False
        else: line = t
    yield line, first

def photo():
    y, x = np.mgrid[0:620, 0:1000]; a = 150 + 60 * np.sin(x / 90) * np.cos(y / 70) - y / 8
    a[(x - 500) ** 2 / 3 + (y - 300) ** 2 < 9000] = 40
    return Image.fromarray(np.clip(a + np.random.default_rng(1).normal(0, 12, a.shape), 20, 225).astype("uint8"))

def page(n, title, paras, extra, running, labels):
    im = Image.new("L", (W, H), 236); d = ImageDraw.Draw(im); L, R = 190, W - 160
    d.text((W / 2, 120), running, 30, SMALL, "mm"); d.text((W / 2, H - 130), str(n), 30, SMALL, "mm")
    y = 260; d.text((L, y), title, 25, HEAD); y += 150
    for p in paras:
        for line, first in wrap(d, p, R - L, 70):
            d.text((L + (70 if first else 0), y), line, 25, BODY); y += 62
    y += 40
    if extra == "photo": im.paste(photo(), (370, y)); y += 650; d.text((W / 2, y + 20), labels[0], 25, SMALL, "mm")
    if extra == "diagram":
        for i, t in enumerate(labels[1:4]):
            x = 230 + i * 460; d.rectangle((x, y, x + 340, y + 170), outline=25, width=5); d.text((x + 170, y + 85), t, 25, BODY, "mm")
            if i: d.line((x - 120, y + 85, x, y + 85), 25, 5); d.polygon([(x, y + 85), (x - 26, y + 70), (x - 26, y + 100)], 25)
        d.text((W / 2, y + 230), labels[4], 25, SMALL, "mm")
    if extra == "table":
        for i, row in enumerate(labels[5]):
            for j, t in enumerate(row): d.rectangle((L + j * 460, y + i * 84, L + (j + 1) * 460, y + (i + 1) * 84), outline=25, width=4); d.text((L + j * 460 + 24, y + i * 84 + 18), t, 25, BODY)
    im = im.rotate(random.Random(n).uniform(-.7, .7), Image.BICUBIC, fillcolor=236); a = np.asarray(im).astype(float)
    a += np.random.default_rng(n).normal(0, 7, a.shape); a[:, :46] *= np.linspace(.25, 1, 46)
    return Image.fromarray(np.clip(a, 0, 255).astype("uint8"))

def book(name, chapters, running, labels):
    pages = [page(i + 1, t, p, e, running, labels) for i, (t, p, e) in enumerate(chapters)]
    pages[0].save(os.path.join(OUT, name), save_all=True, append_images=pages[1:], resolution=300, quality=60)
    # Еталон для перевірки на пристрої: заголовок і абзаци кожної сторінки.
    with open(os.path.join(OUT, name.replace('.pdf', '.txt')), 'w', encoding='utf8', newline='\n') as f:
        for t, p, _ in chapters: f.write('\n'.join([t] + p) + '\n')

if __name__ == "__main__":
    book("qa_scan.pdf", UK, "Оповідання про море", ["Рис. 1. Вежа маяка восени", "Гас", "Пальник", "Лінза", "Рис. 2. Будова лампи", [["Місяць", "Вітер, м/с", "Бурі"], ["Січень", "14", "9"], ["Квітень", "8", "3"], ["Жовтень", "12", "7"]]])
    book("qa_scan_en.pdf", EN, "Stories of the Sea", ["Fig. 1. The tower in autumn"])
