package dev.qmd.pycharm

import com.google.gson.JsonParser
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.EditorEmbeddedComponentManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColorUtil
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.intellij.util.ui.JBUI
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.network.CefRequest
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.MouseWheelEvent
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** Interactive HTML outputs (Plotly figures, pandas Styler, any `_repr_html_`) in an embedded browser below the chunk. */
object QmdHtmlOutput {
    private val LOG = logger<QmdHtmlOutput>()
    private const val STALE_PAGE_MS = 24L * 60 * 60 * 1000

    @Volatile
    private var cleanedUp = false

    @Volatile
    private var forceUnsupported = false

    /** For tests: render HTML outputs as painted cards even when JCEF is available. */
    fun setForceUnsupported(value: Boolean) {
        forceUnsupported = value
    }

    fun isSupported(): Boolean = !forceUnsupported && !ApplicationManager.getApplication().isHeadlessEnvironment &&
        try {
            JBCefApp.isSupported()
        } catch (_: Throwable) {
            false
        }

    fun create(editor: Editor, item: OutputItem.Html, offset: Int, priority: Int): Inlay<*>? {
        val ex = editor as? EditorEx ?: return null
        return try {
            val browser = JBCefBrowser.createBuilder()
                .setOffScreenRendering(true)
                .setEnableOpenDevToolsMenuItem(false)
                .build()
            val panel = HtmlPanel(editor, browser, initialHeight(item))
            val props = EditorEmbeddedComponentManager.Properties(
                EditorEmbeddedComponentManager.ResizePolicy.none(), null, true, false, priority, offset,
            )
            val inlay = EditorEmbeddedComponentManager.getInstance().addComponent(ex, panel, props) ?: run {
                Disposer.dispose(browser)
                return null
            }
            val page = writePage(listOf(item), editor, autoHeight = item.kind == HtmlKind.HTML)
            Disposer.register(inlay, browser)
            Disposer.register(inlay) { page.delete() }
            if (item.kind == HtmlKind.HTML) installAutoHeight(browser, panel, inlay)
            installNavigationGuard(browser, page)
            browser.loadURL(page.toURI().toString())
            inlay
        } catch (e: Throwable) {
            LOG.warn("Cannot create embedded HTML output", e)
            null
        }
    }

    fun openInBrowser(items: List<OutputItem.Html>, title: String) {
        val page = writePage(items, null, autoHeight = false, title = title)
        BrowserUtil.browse(page.toURI())
    }

    private fun initialHeight(item: OutputItem.Html): Int = when (item.kind) {
        HtmlKind.PLOTLY -> plotlyHeight(item.content) + JBUI.scale(16)
        HtmlKind.HTML -> JBUI.scale(160)
    }

    private fun plotlyHeight(json: String): Int = try {
        JsonParser.parseString(json).asJsonObject.getAsJsonObject("layout")?.get("height")?.asInt ?: 450
    } catch (_: Exception) {
        450
    }

    /** The page reports its content height so the inlay can grow or shrink to fit. */
    private fun installAutoHeight(browser: JBCefBrowser, panel: HtmlPanel, inlay: Inlay<*>) {
        val query = JBCefJSQuery.create(browser as JBCefBrowserBase)
        Disposer.register(inlay, query)
        query.addHandler { value ->
            value.toDoubleOrNull()?.let { h ->
                SwingUtilities.invokeLater {
                    if (inlay.isValid) {
                        panel.setContentHeight(h.toInt().coerceIn(JBUI.scale(30), JBUI.scale(900)))
                        inlay.update()
                    }
                }
            }
            null
        }
        browser.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadEnd(cefBrowser: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
                if (!frame.isMain) return
                val report = query.inject("String(Math.ceil(document.documentElement.scrollHeight))")
                cefBrowser.executeJavaScript(
                    "(function(){function r(){$report}; r(); if(window.ResizeObserver){new ResizeObserver(r).observe(document.body);} })();",
                    cefBrowser.url, 0,
                )
            }
        }, browser.cefBrowser)
    }

    /** The embedded browser may only show its own output page; links and popups open in the system browser. */
    fun isAllowedNavigation(url: String, page: File): Boolean {
        if (url == "about:blank") return true
        return try {
            val target = java.net.URI(url)
            target.scheme == "file" && File(target).canonicalFile == page.canonicalFile
        } catch (_: Exception) {
            false
        }
    }

    private fun isExternal(url: String) = url.startsWith("http://") || url.startsWith("https://") || url.startsWith("mailto:")

    private fun installNavigationGuard(browser: JBCefBrowser, page: File) {
        browser.jbCefClient.addRequestHandler(object : CefRequestHandlerAdapter() {
            override fun onBeforeBrowse(
                cefBrowser: CefBrowser, frame: CefFrame, request: CefRequest, userGesture: Boolean, isRedirect: Boolean,
            ): Boolean {
                val url = request.url ?: return true
                if (isAllowedNavigation(url, page)) return false
                if (userGesture && isExternal(url)) BrowserUtil.browse(url)
                return true // cancel: never replace the output with another page
            }
        }, browser.cefBrowser)
        browser.jbCefClient.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
            override fun onBeforePopup(cefBrowser: CefBrowser, frame: CefFrame, targetUrl: String, targetFrameName: String?): Boolean {
                if (isExternal(targetUrl)) BrowserUtil.browse(targetUrl)
                return true // no popup windows from outputs
            }
        }, browser.cefBrowser)
    }

    private fun hex(c: java.awt.Color) = "#" + ColorUtil.toHex(c)

    fun writePage(items: List<OutputItem.Html>, editor: Editor?, autoHeight: Boolean, title: String = "qmd output"): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "qmd-html").apply { mkdirs() }
        if (!cleanedUp) {
            // pages opened in the external browser cannot be deleted right away; drop old ones once per session
            cleanedUp = true
            val cutoff = System.currentTimeMillis() - STALE_PAGE_MS
            dir.listFiles { f -> f.isFile && f.name.endsWith(".html") && f.lastModified() < cutoff }?.forEach { it.delete() }
        }
        val file = File(dir, UUID.randomUUID().toString() + ".html")
        file.writeText(buildPage(items, editor, autoHeight, title), StandardCharsets.UTF_8)
        return file
    }

    fun buildPage(items: List<OutputItem.Html>, editor: Editor?, autoHeight: Boolean, title: String): String {
        val bg = editor?.let { outputBackground(it) }
        val fg = editor?.colorsScheme?.defaultForeground
        val font = editor?.colorsScheme?.getFont(EditorFontType.PLAIN)
        val plotlyJs = items.firstNotNullOfOrNull { it.plotlyJs?.let(::File)?.takeIf(File::isFile) }
        val needsPlotly = items.any { it.kind == HtmlKind.PLOTLY }
        val sb = StringBuilder()
        sb.append("<!doctype html><html><head><meta charset=\"utf-8\"><title>").append(escape(title)).append("</title>")
        // plotly.js always comes from the interpreter's own plotly package: no network access, ever
        if (needsPlotly && plotlyJs != null) {
            sb.append("<script src=\"").append(plotlyJs.toURI().toString()).append("\"></script>")
        }
        sb.append("<style>")
        sb.append("html,body{margin:0;padding:0;").append(if (autoHeight || editor != null) "overflow:hidden;" else "")
        if (bg != null && fg != null) sb.append("background:${hex(bg)};color:${hex(fg)};")
        sb.append("font-family:-apple-system,'Segoe UI',sans-serif;font-size:13px}")
        sb.append(".qmd-out{padding:6px 10px}")
        sb.append("table{border-collapse:collapse;font-size:12px}")
        sb.append("th,td{padding:3px 10px;text-align:right;border-bottom:1px solid rgba(128,128,128,.25)}")
        sb.append("thead th{border-bottom:1px solid rgba(128,128,128,.6)}")
        if (font != null) sb.append("code,pre{font-family:'${font.family}',monospace}")
        sb.append("</style></head><body>")
        for ((i, item) in items.withIndex()) {
            when (item.kind) {
                HtmlKind.PLOTLY -> {
                    if (plotlyJs == null) {
                        sb.append("<div class=\"qmd-out\">Cannot show the Plotly figure: plotly.min.js was not found ")
                            .append("in the plotly package of the Python interpreter.</div>")
                        continue
                    }
                    val h = plotlyHeight(item.content)
                    val json = item.content.replace("</", "<\\/")
                    sb.append("<div id=\"plot$i\" style=\"width:100%;height:${h}px\"></div><script>")
                    sb.append("(function(){var fig=").append(json).append(";")
                    sb.append("var layout=Object.assign({},fig.layout||{},{autosize:true});delete layout.width;")
                    sb.append("Plotly.newPlot('plot$i',fig.data||[],layout,Object.assign({responsive:true,displaylogo:false},fig.config||{}));")
                    sb.append("})();</script>")
                }
                HtmlKind.HTML -> sb.append("<div class=\"qmd-out\">").append(item.content).append("</div>")
            }
        }
        sb.append("</body></html>")
        return sb.toString()
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** Hosts the browser; mouse-wheel events scroll the editor instead of being swallowed by the page. */
    private class HtmlPanel(private val editor: Editor, browser: JBCefBrowser, private var contentHeight: Int) :
        JPanel(BorderLayout()) {
        init {
            isOpaque = false
            border = JBUI.Borders.empty(2, 2, 4, 0)
            add(browser.component, BorderLayout.CENTER)
            browser.component.addMouseWheelListener { e -> forwardWheel(e) }
        }

        fun setContentHeight(h: Int) {
            contentHeight = h
            revalidate()
        }

        override fun getPreferredSize(): Dimension = Dimension(outputWidth(editor), contentHeight + JBUI.scale(6))

        private fun forwardWheel(e: MouseWheelEvent) {
            val pane = (editor as? EditorEx)?.scrollPane ?: return
            pane.dispatchEvent(SwingUtilities.convertMouseEvent(e.component, e, pane))
        }
    }
}
