"""Створює qa/books/qa_pdf.pdf і qa_pdf_list.pdf друком HTML через Microsoft Edge. Запуск: python qa/tools/make_pdf.py [шлях до msedge]"""
import os, pathlib, subprocess, sys, tempfile
edge = sys.argv[1] if len(sys.argv) > 1 else r'C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe'
out = pathlib.Path(__file__).resolve().parent.parent / 'books'
text = 'Старий доглядач маяка щовечора запалював лампу й записував погоду в журнал. Їжак, ґава та єнот зустрілися біля під’їзду о п’ятій. Чи встигне човен до берега, якщо вітер зміниться?'
paras = lambda n, k: ''.join(f'<p>{n}.{i + 1}. {text}</p>' for i in range(k))
# Заголовки «Розділ N» угорі сторінок не повинні зникати в режимі тексту.
main = '<h1>Зміст</h1>' + ''.join(f'<p>Розділ {n} .................... {n + 1}</p>' for n in (1, 2, 3)) + ''.join(
    f'<h1 style="break-before:page">Розділ {n}</h1>{paras(n, 10)}<ul><li>перший маркер</li><li>другий маркер</li><li>third marker</li></ul><pre>for (int i = 0; i &lt; 3; i++) {{ lamp.on(); }}</pre>' for n in (1, 2, 3))
# Списки посеред сторінки: перевірка вигляду маркерів.
lists = ('<h1>Список справ</h1>' + paras(1, 3) + '<ul><li>лампа маяка</li><li>журнал погоди</li><li>човен і весла</li></ul>' + paras(2, 1)
         + '<p>❖ ромб перший</p><p>❖ ромб другий</p><p>• крапка</p><p>▪ квадрат</p><p>– тире</p><p>✓ позначка</p>' + paras(3, 2))
with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as tmp:
    for name, title, body in (('qa_pdf', 'QA Pdf', main), ('qa_pdf_list', 'QA Pdf List', lists)):
        page = pathlib.Path(tmp, name + '.html'); page.write_text(f'<html lang="uk"><meta charset="utf-8"><title>{title}</title><style>body{{font:14pt serif}}</style><body>{body}</body></html>', encoding='utf8')
        subprocess.run([edge, '--headless', '--disable-gpu', f'--user-data-dir={tmp}/profile', '--no-pdf-header-footer', f'--print-to-pdf={out / (name + ".pdf")}', page.as_uri()], check=True, capture_output=True, timeout=60)
        print(name, os.path.getsize(out / (name + '.pdf')))
