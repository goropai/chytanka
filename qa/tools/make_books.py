"""Створює невеликі тестові книги в qa/books. Запуск: python qa/tools/make_books.py"""
import base64, os, struct, zipfile, zlib
out = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'books'); os.makedirs(out, exist_ok=True)

def png(w=240, h=120):
    rows = b''.join(b'\0' + b''.join(bytes((40, 90, 200) if (x // 20 + y // 20) % 2 else (250, 210, 60)) for x in range(w)) for y in range(h))
    ch = lambda t, d: struct.pack('>I', len(d)) + t + d + struct.pack('>I', zlib.crc32(t + d))
    return b'\x89PNG\r\n\x1a\n' + ch(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 2, 0, 0, 0)) + ch(b'IDAT', zlib.compress(rows)) + ch(b'IEND', b'')

uk = ['Старий доглядач маяка щовечора запалював лампу й записував погоду в журнал.', 'Їжак, ґава та єнот зустрілися біля під’їзду о п’ятій.', 'Чи встигне човен до берега, якщо вітер зміниться?']
en = ['The old keeper lit the lamp every evening and wrote the weather in his log.', 'A small boat was waiting <b>behind the rocks</b>, and nobody on shore had <i>noticed</i> it.', 'Would the boat reach the shore if the wind changed?']
plain = lambda s: s.replace('<b>', '').replace('</b>', '').replace('<i>', '').replace('</i>', '')
def write(name, data): open(os.path.join(out, name), 'wb').write(data if isinstance(data, bytes) else data.encode('utf8'))
def chapter(lang, n):
    p = en if lang == 'en' else uk
    body = ''.join(f'<p>{n}.{i + 1}. {p[i % 3]}</p>' for i in range(24))
    extra = '<table><tr><th>Day</th><th>Wind</th></tr><tr><td>Monday</td><td>North</td></tr></table><pre>for (int i = 0; i &lt; 3; i++) {\n    lamp.on();\n}</pre>' if n == 1 else ''
    return f'<h1>{"Chapter" if lang == "en" else "Розділ"} {n}</h1>{body}{extra}'

def epub(name, title, lang, css=''):
    with zipfile.ZipFile(os.path.join(out, name), 'w', zipfile.ZIP_DEFLATED) as z:
        z.writestr('mimetype', 'application/epub+zip', zipfile.ZIP_STORED)
        z.writestr('META-INF/container.xml', '<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="O/c.opf" media-type="application/oebps-package+xml"/></rootfiles></container>')
        items = ''.join(f'<item id="c{i}" href="c{i}.xhtml" media-type="application/xhtml+xml"/>' for i in (1, 2, 3)); spine = ''.join(f'<itemref idref="c{i}"/>' for i in (1, 2, 3))
        z.writestr('O/c.opf', f'<?xml version="1.0" encoding="utf-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">{name}</dc:identifier><dc:title>{title}</dc:title><dc:creator>QA Tester</dc:creator><dc:language>{lang}</dc:language></metadata><manifest>{items}<item id="n" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/><item id="i" href="i.png" media-type="image/png"/><item id="s" href="s.css" media-type="text/css"/></manifest><spine>{spine}</spine></package>')
        page = lambda b: f'<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>{title}</title><link rel="stylesheet" href="s.css"/></head><body>{b}</body></html>'
        z.writestr('O/nav.xhtml', page('<nav epub:type="toc"><ol>' + ''.join(f'<li><a href="c{i}.xhtml">{"Chapter" if lang == "en" else "Розділ"} {i}</a></li>' for i in (1, 2, 3)) + '</ol></nav>'))
        for i in (1, 2, 3): z.writestr(f'O/c{i}.xhtml', page(chapter(lang, i) + ('<p><img src="i.png" alt="pattern"/></p>' if i == 1 else '')))
        z.writestr('O/i.png', png()); z.writestr('O/s.css', css)

epub('qa_en.epub', 'QA English Story', 'en')
epub('qa_uk.epub', 'QA Ukrainian Story', 'uk')
# Книга з власними жорсткими кольорами: у темних темах текст усе одно має бути видимим.
epub('qa_colors.epub', 'QA Hard Colors', 'en', 'body{color:#000;background:#fff}p{color:black!important;background:white}h1{color:#222}')
html = lambda lang, title: f'<html lang="{lang}"><head><meta charset="utf-8"><title>{title}</title></head><body>{''.join(chapter(lang, i) for i in range(1, 6))}</body></html>'
write('qa_html.html', html('en', 'QA Html'))
write('qa_md.md', '# QA Markdown\n\n' + '\n\n'.join(plain(p).replace('Старий', '**Старий**') for p in uk * 30) + '\n\n- one\n- two\n')
# Бібліотека не показує .txt/.html/.md до 8000 байтів (Library.acceptable), тому файли мають бути більшими.
write('qa_utf8.txt', '\n\n'.join(uk * 60)); write('qa_cp1251.txt', '\r\n\r\n'.join(uk * 60).encode('cp1251'))
write('qa_empty.epub', b'')          # порожній файл: бібліотека його не показує
write('qa_broken.epub', open(os.path.join(out, 'qa_en.epub'), 'rb').read()[:1500])   # обірваний файл: очікується зрозуміла помилка, а не падіння
write('qa_fb2.fb2', '<?xml version="1.0" encoding="utf-8"?><FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0" xmlns:l="http://www.w3.org/1999/xlink"><description><title-info><author><first-name>QA</first-name><last-name>Tester</last-name></author><book-title>QA FB2</book-title><lang>uk</lang></title-info></description><body>' + ''.join(f'<section><title><p>Розділ {n}</p></title>' + ''.join(f'<p>{p}</p>' for p in uk * 8) + ('<image l:href="#i.png"/>' if n == 1 else '') + '</section>' for n in (1, 2, 3)) + '</body><binary id="i.png" content-type="image/png">' + base64.b64encode(png()).decode() + '</binary></FictionBook>')
para = lambda t, st='': f'<w:p>{f"<w:pPr><w:pStyle w:val=\"{st}\"/></w:pPr>" if st else ""}<w:r><w:t>{t}</w:t></w:r></w:p>'
with zipfile.ZipFile(os.path.join(out, 'qa_docx.docx'), 'w', zipfile.ZIP_DEFLATED) as z:
    z.writestr('[Content_Types].xml', '<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
    z.writestr('_rels/.rels', '<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="r1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
    z.writestr('word/styles.xml', '<?xml version="1.0"?><w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:pPr><w:outlineLvl w:val="0"/></w:pPr></w:style></w:styles>')
    z.writestr('word/document.xml', '<?xml version="1.0" encoding="utf-8"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>' + ''.join(para(f'Розділ {n}', 'Heading1') + ''.join(para(p) for p in uk * 6) for n in (1, 2)) + '</w:body></w:document>')
print(*sorted(os.listdir(out)), sep='\n')
