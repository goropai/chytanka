package io.github.goropai.chytanka.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import io.github.goropai.chytanka.core.book.Chapter
import io.github.goropai.chytanka.core.book.EpubBook
import io.github.goropai.chytanka.core.book.esc
import io.github.goropai.chytanka.core.book.percentDecode
import io.github.goropai.chytanka.data.ReaderTheme
import io.github.goropai.chytanka.data.Settings
import java.io.ByteArrayInputStream

data class Selection(val text: String, val startBlock: Int, val startOffset: Int, val endBlock: Int, val endOffset: Int)

interface ReaderEvents {
    fun onReady(); fun onPage(page: Int, pages: Int, block: Int, offset: Int, text: String); fun onEdge(d: Int); fun onMenu()
    fun onLink(href: String); fun onImage(src: String); fun onQuote(id: Long); fun onSelection(s: Selection?); fun onCrash()
}

/** WebView, що показує лише вміст книги: мережі, скриптів книги й системного меню виділення немає. */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class ReaderWeb(context: Context, private val events: ReaderEvents) : WebView(context) {
    @Volatile var book: EpubBook? = null
    @Volatile private var html = ""
    @Volatile private var path = ""
    private val script by lazy { context.assets.open("reader.js").use { it.readBytes() } }

    init {
        // З WRAP_CONTENT WebView вважає висоту сторінки нульовою, і 100vh перестає працювати.
        layoutParams = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
        settings.javaScriptEnabled = true; settings.allowFileAccess = false; settings.allowContentAccess = false; settings.setSupportZoom(false)
        isVerticalScrollBarEnabled = false; isHorizontalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER
        addJavascriptInterface(Bridge(), "Host")
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse = serve(request.url.toString())
            /** Без цього падіння рушія сторінок закриває весь застосунок. */
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean { events.onCrash(); return true }
        }
    }

    private inner class Bridge {
        @JavascriptInterface fun onReady() { post { events.onReady() } }
        @JavascriptInterface fun onPage(page: Int, pages: Int, block: Int, offset: Int, text: String) { post { events.onPage(page, pages, block, offset, text) } }
        @JavascriptInterface fun onEdge(d: Int) { post { events.onEdge(d) } }
        @JavascriptInterface fun onMenu() { post { events.onMenu() } }
        @JavascriptInterface fun onLink(href: String) { post { events.onLink(href) } }
        @JavascriptInterface fun onImage(src: String) { post { events.onImage(src) } }
        @JavascriptInterface fun onQuote(id: String) { post { events.onQuote(id.toLongOrNull() ?: return@post) } }
        @JavascriptInterface fun onSelection(t: String, sb: Int, so: Int, eb: Int, eo: Int) { post { events.onSelection(if (t.isBlank()) null else Selection(t, sb, so, eb, eo)) } }
    }

    private fun serve(url: String): WebResourceResponse {
        fun reply(type: String, data: ByteArray, code: Int = 200, headers: Map<String, String> = emptyMap()) =
            WebResourceResponse(type, if (type.startsWith("text") || type.contains("svg")) "utf-8" else null, code, if (code == 200) "OK" else "Not Found", headers, ByteArrayInputStream(data))
        if (!url.startsWith(HOST)) return reply("text/plain", ByteArray(0), 404)
        val name = percentDecode(url.removePrefix(HOST).substringBefore('#').substringBefore('?'))
        return when {
            name == "__reader.js" -> reply("text/javascript", script)
            name.startsWith("__page/") -> reply("text/html", html.toByteArray(), 200, mapOf("Content-Security-Policy" to
                "default-src 'none'; img-src https://book.local data:; media-src https://book.local; font-src https://book.local data:; style-src https://book.local 'unsafe-inline'; script-src https://book.local/__reader.js"))
            else -> runCatching { book?.bytes(name) }.getOrNull()?.let { reply(book!!.mediaType(name), it) } ?: reply("text/plain", ByteArray(0), 404)
        }
    }

    fun show(ch: Chapter, s: Settings, language: String?, start: String) {
        path = ch.path; settings.textZoom = s.fontSize * 100 / 16; setBackgroundColor(Color.parseColor(s.theme.bg))
        val base = HOST + ch.path.split('/').dropLast(1).joinToString("") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") + "/" }
        html = """<!DOCTYPE html><html lang="${esc(language ?: "")}" class="${classes(s)}" data-start="${esc(start)}" style="--w:__Wpx;--h:__Hpx"><head><meta charset="utf-8"><base href="$base"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">${if (s.publisherStyles) ch.head else ""}<style id="__style">${css(s)}</style><script src="${HOST}__reader.js"></script></head><body${ch.bodyAttrs}>${ch.body}<div id="__end"></div></body></html>"""
        // Без розміру вікна колонки сторінок мають нульову висоту й розростаються, доки не скінчиться пам'ять.
        if (width > 0 && height > 0) load() else waiting = true
    }

    private var waiting = false
    private fun load() {
        waiting = false; val d = resources.displayMetrics.density
        html = html.replaceFirst("--w:__Wpx;--h:__Hpx", "--w:${(width / d).toInt()}px;--h:${(height / d).toInt()}px")
        loadUrl("${HOST}__page/${System.nanoTime()}")
    }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); if (waiting && w > 0 && h > 0) post { if (waiting) load() } }

    fun restyle(s: Settings) {
        settings.textZoom = s.fontSize * 100 / 16; setBackgroundColor(Color.parseColor(s.theme.bg))
        js("R.style(${quote(css(s))},${quote(classes(s))})")
    }

    fun js(code: String) = evaluateJavascript("window.R&&($code)", null)

    override fun startActionMode(callback: ActionMode.Callback, type: Int): ActionMode? = super.startActionMode(object : ActionMode.Callback2() {
        // Ручки виділення лишаються, а замість системного меню працює панель читалки.
        override fun onCreateActionMode(m: ActionMode, menu: Menu) = callback.onCreateActionMode(m, menu).also { menu.clear() }
        override fun onPrepareActionMode(m: ActionMode, menu: Menu): Boolean { menu.clear(); return true }
        override fun onActionItemClicked(m: ActionMode, i: MenuItem) = false
        override fun onDestroyActionMode(m: ActionMode) = callback.onDestroyActionMode(m)
        override fun onGetContentRect(m: ActionMode, v: View, r: Rect) { r.set(0, 0, 1, 1) }
    }, type)

    companion object {
        const val HOST = "https://book.local/"
        fun quote(s: String) = kotlinx.serialization.json.JsonPrimitive(s).toString()
        private fun classes(s: Settings) = if (s.scroll) "scroll" else "paged"

        fun css(s: Settings): String {
            val t = s.theme; val m = s.margin
            val recolor = if (t != ReaderTheme.DAY || !s.publisherStyles) ":root:root body *:not(img):not(svg):not(svg *){color:inherit!important;background-color:transparent!important;border-color:currentColor}:root:root body a[href]{color:${t.link}!important}" else "a[href]{color:${t.link}}"
            return """
html{height:100%!important;margin:0!important;padding:0!important;color:${t.fg}!important;background:${t.bg}!important;-webkit-text-size-adjust:none}
body{color:${t.fg}!important;background:transparent!important;margin:0!important;max-width:none!important;min-width:0!important;box-sizing:border-box!important;position:static!important;float:none!important;
 line-height:${s.lineHeight / 100.0}!important;font-family:${s.font}!important;overflow-wrap:break-word;-webkit-hyphens:${if (s.hyphens) "auto" else "manual"};hyphens:${if (s.hyphens) "auto" else "manual"}}
html.paged{overflow:hidden!important}
html.paged body{width:var(--w,100vw)!important;height:var(--h,100vh)!important;padding:28px ${m}px 34px!important;column-width:calc(var(--w,100vw) - ${2 * m}px)!important;column-gap:${2 * m}px!important;column-count:auto!important;column-fill:auto!important;overflow:visible!important}
html.scroll body{width:auto!important;height:auto!important;padding:28px ${m}px 60px!important;overflow-x:hidden}
html.paged #__end{break-before:column;height:1px;width:1px}
p,li,dd,blockquote,div,span,a,td,th,h1,h2,h3,h4,h5,h6{font-family:inherit!important;line-height:inherit}
${if (s.justify) "p,li,dd,blockquote{text-align:justify}h1,h2,h3,h4,h5,h6,td,th,.center,.center p{text-align:initial}.center{text-align:center!important}" else "p,li,dd,blockquote,div{text-align:start!important}"}
img,svg,video{max-width:100%!important;max-height:calc(var(--h,100vh) - 80px)!important;object-fit:contain;break-inside:avoid}img{height:auto}
pre,code,kbd,samp,tt{font-family:monospace!important;hyphens:none;-webkit-hyphens:none;text-align:left}pre{white-space:pre-wrap!important;overflow-wrap:anywhere;font-size:.82em}
table{max-width:100%!important;height:auto!important;font-size:.88em}td,th{overflow-wrap:anywhere;white-space:normal!important}h1,h2,h3,h4{break-after:avoid;break-inside:avoid;hyphens:manual;-webkit-hyphens:manual}p{orphans:2;widows:2}
[data-b]{position:static}
$recolor
::selection{background:#4c8bf566}
::highlight(q0){background:#ffd54f88}::highlight(q1){background:#81c78488}::highlight(q2){background:#64b5f688}::highlight(q3){background:#f0629288}
::highlight(found){background:#ff980099}::highlight(speech){background:${if (t.dark) "#5c6bc099" else "#bbdefbcc"}}"""
        }
    }
}
