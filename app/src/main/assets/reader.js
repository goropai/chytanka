// Сторінки, позиція, виділення та підсвічування. Координата в тексті - (номер блока data-b, зміщення в textContent).
(function () {
  'use strict';
  const J = window.Host;
  let W = 0, H = 0, pages = 1, page = 0, scroll = false, blocks = [], anim = 0, quotes = [];
  const root = () => document.scrollingElement || document.documentElement;
  const pos = () => scroll ? root().scrollTop : root().scrollLeft;

  const sized = () => innerWidth > 60 && innerHeight > 120;
  function layout() {
    W = Math.floor(window.innerWidth); H = Math.floor(window.innerHeight);
    document.documentElement.style.setProperty('--w', W + 'px');
    document.documentElement.style.setProperty('--h', H + 'px');
    scroll = document.documentElement.classList.contains('scroll');
    const end = document.getElementById('__end');
    if (scroll) pages = Math.max(1, Math.ceil(root().scrollHeight / H));
    else pages = Math.max(1, Math.round((end.getBoundingClientRect().left + pos() - W * 0.02) / W));
  }

  function setPos(v, smooth, done) {
    cancelAnimationFrame(anim);
    const from = pos(), t0 = performance.now(), d = 170;
    const put = x => { if (scroll) root().scrollTop = x; else root().scrollLeft = x; };
    if (!smooth || from === v) { put(v); if (done) done(); return; }
    const step = t => { const k = Math.min(1, (t - t0) / d); put(from + (v - from) * (1 - Math.pow(1 - k, 3))); if (k < 1) anim = requestAnimationFrame(step); else if (done) done(); };
    anim = requestAnimationFrame(step);
  }

  function point(el, offset) {
    const w = document.createTreeWalker(el, NodeFilter.SHOW_TEXT); let n, last = null, left = offset;
    while ((n = w.nextNode())) { if (left < n.data.length) return [n, left]; left -= n.data.length; last = n; }
    return last ? [last, last.data.length] : [el, 0];
  }
  function range(b1, o1, b2, o2) {
    const x = blocks[b1], y = blocks[b2]; if (!x || !y) return null;
    const r = document.createRange(), s = point(x, o1), e = point(y, o2);
    try { r.setStart(s[0], s[1]); r.setEnd(e[0], e[1]); } catch (_) { return null; }
    return r;
  }
  // Сторінка (або вертикаль), на якій закінчується прямокутник.
  const endOf = r => scroll ? r.bottom : r.right;
  function charVisible(el, i) {
    const p = point(el, i); if (p[0].nodeType !== 3) return true;
    const r = document.createRange(); r.setStart(p[0], p[1]); r.setEnd(p[0], Math.min(p[1] + 1, p[0].data.length));
    const q = r.getBoundingClientRect(); return (q.width || q.height) ? endOf(q) > 1 : false;
  }
  function here() {
    let lo = 0, hi = blocks.length - 1;
    while (lo < hi) { const m = (lo + hi) >> 1; if (endOf(blocks[m].getBoundingClientRect()) > 1) hi = m; else lo = m + 1; }
    const el = blocks[lo]; if (!el) return [0, 0, ''];
    const r = el.getBoundingClientRect(); const len = el.textContent.length; let a = 0;
    if ((scroll ? r.top : r.left) < 0) { let b = Math.max(0, len - 1); while (a < b) { const m = (a + b) >> 1; if (charVisible(el, m)) b = m; else a = m + 1; } }
    return [lo, a, el.textContent.substr(a, 120)];
  }

  let timer = 0;
  function report() { clearTimeout(timer); timer = setTimeout(() => { const h = here(); J.onPage(page, pages, h[0], h[1], h[2]); }, 60); }
  function show(p, smooth) { page = Math.max(0, Math.min(pages - 1, p)); clearTimeout(timer); setPos(page * (scroll ? H : W), smooth, report); } // позицію міряємо лише після анімації
  function turn(d) {
    mark = null;
    if (scroll) {
      const max = root().scrollHeight - H, y = pos();
      if (d > 0 && y >= max - 2) return J.onEdge(1); if (d < 0 && y <= 2) return J.onEdge(-1);
      setPos(Math.max(0, Math.min(max, y + d * (H - 48))), true); return;
    }
    if (page + d < 0) return J.onEdge(-1); if (page + d >= pages) return J.onEdge(1);
    show(page + d, true);
  }
  // Перша літера після автоматичного переносу має два прямокутники: дефіс на попередньому рядку і саму себе.
  function reveal(r, smooth, last) {
    if (!r) return; const l = r.getClientRects(), q = l[last ? l.length - 1 : 0] || r.getBoundingClientRect();
    if (scroll) { if (q.top < 40 || q.bottom > H - 80) setPos(Math.max(0, q.top + pos() - H * 0.25), smooth); }
    else { const p = Math.floor((q.left + pos() + 1) / W); if (p !== page) show(p, smooth); }
  }

  // Місце, яке має лишитися на екрані після зміни розміру вікна: початок сторінки до зміни або речення, що звучить.
  let mark = null;
  const keep = () => { if (scroll || !mark) mark = here(); return mark; };
  const settle = h => { layout(); page = 0; setPos(0); place(h[0], h[1]); };
  function place(b, o) { const r = range(b, o, b, o + 1); if (r) top(r); report(); }

  // Точне відновлення позиції: рядок стає першим на екрані.
  function top(r) { if (scroll) { const l = r.getClientRects(), q = l[l.length - 1] || r.getBoundingClientRect(); setPos(Math.max(0, q.top + pos())); } else reveal(r, false, true); }

  // Автопрокрутка: speed - пікселів за секунду, auto - режим увімкнено (торкання тоді не гортає, а зупиняє).
  let auto = false, speed = 0, loop = 0, y = 0, set = -1, last = 0, hold = 0, told = 0, since = 0, touch = false;
  function tick(t) {
    if (!speed) { loop = 0; return; }
    loop = requestAnimationFrame(tick); const dt = Math.min(100, Math.max(0, t - last)); last = t;
    if (!scroll || touch) { set = -1; return; }
    const p = pos();
    if (set < 0) y = set = p; else if (Math.abs(p - set) > 1.5) { y = set = p; hold = Math.max(hold, t + 300); since = 0; } // стрічка ще котиться після пальця
    if (t < hold) return;
    const max = root().scrollHeight - H;
    if (y >= max - 1) { // кінець розділу: лишаємо час дочитати останній екран
      const e = blocks[blocks.length - 1], rest = Math.min(H, e ? Math.max(0, e.getBoundingClientRect().bottom) : H) * 0.7;
      if (!since) since = t; else if (t - since > rest / speed * 1000) { speed = 0; since = 0; tell(); J.onEdge(1); }
      return;
    }
    y = Math.min(max, y + speed * dt / 1000); root().scrollTop = y; set = y;
    if (t - told > 3000) { told = t; tell(); }
  }
  function tell() { page = Math.min(pages - 1, Math.round(pos() / H)); const h = here(); J.onPage(page, pages, h[0], h[1], h[2]); }
  addEventListener('touchstart', () => { touch = true; }, { passive: true });
  for (const n of ['touchend', 'touchcancel']) addEventListener(n, e => { if (!e.touches.length) { touch = false; hold = performance.now() + 150; } }, { passive: true });

  const api = window.R = {
    auto(v, on, wait) {
      const stop = speed && !v; auto = on; speed = v; if (wait) hold = performance.now() + 200 * H / Math.max(1, v);
      if (v && !loop) { last = performance.now(); set = -1; since = 0; loop = requestAnimationFrame(tick); } else if (stop && scroll) tell();
    },
    start(o) {
      blocks = Array.from(document.querySelectorAll('[data-b]')); layout();
      if (o.anchor && api.anchor(o.anchor)) return J.onReady();
      if (o.end) show(pages - 1); else if (o.fraction != null) show(Math.round(o.fraction * (pages - 1)));
      else if (o.block || o.offset) { api.go(o.block, o.offset); }
      else show(0);
      J.onReady();
    },
    style(css, cls) { const h = keep(); document.getElementById('__style').textContent = css; document.documentElement.className = cls; requestAnimationFrame(() => settle(h)); },
    go(b, o) { mark = null; place(b, o); },
    page(p) { mark = null; show(p); },
    turn,
    anchor(id) { const e = document.getElementById(id) || document.getElementsByName(id)[0]; if (!e) return false; mark = null; const q = e.getBoundingClientRect(); if (scroll) setPos(q.top + pos() - 20); else show(Math.floor((q.left + pos() + 1) / W)); report(); return true; },
    speak(b, s, e) { if (!window.Highlight) return; const r = b < 0 ? null : range(b, s, b, e); CSS.highlights.delete('speech'); if (r) { CSS.highlights.set('speech', new Highlight(r)); mark = [b, s]; reveal(r, true); } },
    found(b, s, e, last = b) { const r = range(b, s, last, e); if (r) { mark = null; if (window.Highlight) CSS.highlights.set('found', new Highlight(r)); reveal(r); } },
    quotes(list) {
      quotes = list; if (!window.Highlight) return;
      for (let c = 0; c < 4; c++) { const rs = list.filter(q => q.color === c).map(q => range(q.sb, q.so, q.eb, q.eo)).filter(Boolean); if (rs.length) CSS.highlights.set('q' + c, new Highlight(...rs)); else CSS.highlights.delete('q' + c); }
    },
    unselect() { getSelection().removeAllRanges(); }
  };

  // Позиція вказівника в координатах блока.
  function locate(node, off) {
    let el = node.nodeType === 1 ? node : node.parentElement; const b = el && el.closest('[data-b]'); if (!b) return null;
    const r = document.createRange(); r.selectNodeContents(b); try { r.setEnd(node, off); } catch (_) { return null; }
    const f = r.cloneContents(); return [+b.dataset.b, f.textContent.length];
  }
  let selTimer = 0;
  document.addEventListener('selectionchange', () => { clearTimeout(selTimer); selTimer = setTimeout(() => {
    const s = getSelection(); if (!s.rangeCount || s.isCollapsed) return J.onSelection('', 0, 0, 0, 0);
    const r = s.getRangeAt(0), a = locate(r.startContainer, r.startOffset), z = locate(r.endContainer, r.endOffset);
    if (a) J.onSelection(s.toString(), a[0], a[1], z ? z[0] : a[0], z ? z[1] : blocks[a[0]].textContent.length);
  }, 120); });

  let sx = 0, sy = 0, st = 0, multi = false, hadSel = false;
  addEventListener('touchstart', e => { multi = e.touches.length > 1; sx = e.touches[0].clientX; sy = e.touches[0].clientY; st = Date.now(); hadSel = !getSelection().isCollapsed; }, { passive: true });
  addEventListener('touchend', e => {
    if (multi || scroll || hadSel || !getSelection().isCollapsed) return;
    const t = e.changedTouches[0], dx = t.clientX - sx, dy = t.clientY - sy;
    let n = e.target; while (n && n.nodeType === 1 && n !== document.body) { if (n.scrollWidth > n.clientWidth + 4 && /auto|scroll/.test(getComputedStyle(n).overflowX)) return; n = n.parentElement; }
    if (Math.abs(dx) > 45 && Math.abs(dx) > Math.abs(dy) * 1.4 && Date.now() - st < 900) turn(dx < 0 ? 1 : -1);
  }, { passive: true });

  addEventListener('click', e => {
    e.preventDefault();
    if (hadSel || !getSelection().isCollapsed) { api.unselect(); return; }
    const a = e.target.closest('a[href]'); const href = a && (a.getAttribute('href') || a.getAttribute('xlink:href'));
    if (href) return J.onLink(href);
    if (e.target.tagName === 'IMG' && e.target.naturalWidth > 120) return J.onImage(e.target.src);
    const c = document.caretRangeFromPoint(e.clientX, e.clientY); const p = c && locate(c.startContainer, c.startOffset);
    if (p) for (const q of quotes) { const after = p[0] > q.sb || p[0] === q.sb && p[1] >= q.so, before = p[0] < q.eb || p[0] === q.eb && p[1] <= q.eo; if (after && before) return J.onQuote(q.id); }
    if (auto) return J.onMenu();
    const x = e.clientX / W; if (x < 0.28) turn(-1); else if (x > 0.72) turn(1); else J.onMenu();
  });
  addEventListener('scroll', () => { if (scroll) { page = Math.min(pages - 1, Math.round(pos() / H)); if (!speed) report(); } else if (!anim || pos() % W === 0) return; }, { passive: true });
  let rs = 0, lw = 0;
  addEventListener('resize', () => { clearTimeout(rs); rs = setTimeout(() => { if (!blocks.length || lw === innerWidth * 1e5 + innerHeight) return; if (!sized()) return; lw = innerWidth * 1e5 + innerHeight; settle(keep()); }, 120); });
  addEventListener('load', () => { const o = JSON.parse(document.documentElement.dataset.start); (document.fonts ? document.fonts.ready : Promise.resolve()).then(() => requestAnimationFrame(function go() { if (!sized()) { setTimeout(go, 50); return; } lw = innerWidth * 1e5 + innerHeight; api.start(o); })); });
})();
