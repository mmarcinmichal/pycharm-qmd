package dev.qmd.pycharm

import com.google.gson.JsonObject
import com.intellij.ide.ui.UISettings
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Color
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.datatransfer.StringSelection
import java.awt.image.BufferedImage
import javax.swing.Timer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class ChunkStatus { QUEUED, RUNNING, OK, ERROR, INTERRUPTED, SKIPPED, INFO }
enum class OutputKind { STDOUT, STDERR, RESULT, ERROR, INFO }
enum class HtmlKind { PLOTLY, HTML }

/** A truncated pandas table as sent by `qmd_display.table_payload`. */
class QmdTable(
    val columns: List<String>,
    val numeric: List<Boolean>,
    val rows: List<List<String>>,
    val indexName: String,
    val totalRows: Int,
    val totalCols: Int,
    val ellipsisRow: Int,
    val ellipsisCol: Int,
) {
    fun toTsv(): String = buildString {
        append(indexName).append('\t').append(columns.joinToString("\t")).append('\n')
        rows.forEach { append(it.joinToString("\t")).append('\n') }
    }

    companion object {
        fun fromJson(o: JsonObject): QmdTable? = try {
            val shape = o.getAsJsonArray("shape")
            QmdTable(
                columns = o.getAsJsonArray("columns").map { it.asString },
                numeric = o.getAsJsonArray("numeric")?.map { it.asBoolean } ?: emptyList(),
                rows = o.getAsJsonArray("rows").map { r -> r.asJsonArray.map { it.asString } },
                indexName = o.get("index_name")?.takeIf { !it.isJsonNull }?.asString ?: "",
                totalRows = shape?.get(0)?.asInt ?: 0,
                totalCols = shape?.get(1)?.asInt ?: 0,
                ellipsisRow = o.get("ellipsis_row")?.asInt ?: -1,
                ellipsisCol = o.get("ellipsis_col")?.asInt ?: -1,
            )
        } catch (_: Exception) {
            null
        }
    }
}

sealed class OutputItem {
    class Text(val kind: OutputKind, initial: String) : OutputItem() {
        val buffer = StringBuilder(initial)
        private var cachedLen = -1
        private var cached: List<String> = emptyList()

        /** Terminal-like rendering: handles CRLF, carriage-return progress bars, ANSI codes and tabs. */
        fun lines(): List<String> {
            if (cachedLen == buffer.length) return cached
            val text = ANSI.replace(buffer.toString().replace("\r\n", "\n"), "")
            val result = text.split('\n').map { raw ->
                val parts = raw.split('\r')
                val visible = parts.lastOrNull { it.isNotEmpty() } ?: ""
                visible.replace("\t", "    ")
            }.toMutableList()
            if (result.size > 1 && result.last().isEmpty()) result.removeAt(result.size - 1)
            cached = result
            cachedLen = buffer.length
            return cached
        }

        companion object {
            private val ANSI = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
        }
    }

    class Image(val image: BufferedImage, val dpi: Int) : OutputItem()

    class Table(val table: QmdTable) : OutputItem()

    /** Rendered by an embedded browser (JCEF) when available, else as a card with "Open in browser". */
    class Html(val kind: HtmlKind, val content: String, val plotlyJs: String?) : OutputItem()
}

/** Consecutive non-HTML items are painted by one inlay; every HTML item gets its own component inlay. */
sealed class OutputSegment {
    class Painted(val from: Int, val to: Int, val first: Boolean) : OutputSegment()
    class Html(val index: Int, val item: OutputItem.Html) : OutputSegment()
}

/** Output of one chunk run. Shared by all editors showing the document; mutate on the EDT only. */
class ChunkOutput(val label: String) {
    val items = ArrayList<OutputItem>()
    var status = ChunkStatus.QUEUED
    var executionCount = 0
    var startedAt = 0L
    var durationMs = 0L
    internal val views = ArrayList<QmdOutputView>()

    fun append(kind: OutputKind, text: String) {
        if (text.isEmpty()) return
        val last = items.lastOrNull()
        if (last is OutputItem.Text && last.kind == kind && kind != OutputKind.RESULT) {
            last.buffer.append(text)
            if (last.buffer.length > MAX_CHARS) last.buffer.delete(0, last.buffer.length - MAX_CHARS)
        } else {
            items += OutputItem.Text(kind, text)
        }
    }

    val hasHtml: Boolean get() = items.any { it is OutputItem.Html }

    /** The segments of this output; the first one is always painted (it carries the header). */
    fun segments(htmlAsComponent: Boolean): List<OutputSegment> {
        val result = ArrayList<OutputSegment>()
        var start = 0
        for ((i, item) in items.withIndex()) {
            if (item is OutputItem.Html && htmlAsComponent) {
                if (i > start || result.isEmpty()) result += OutputSegment.Painted(start, i, result.isEmpty())
                result += OutputSegment.Html(i, item)
                start = i + 1
            }
        }
        if (start < items.size || result.isEmpty()) result += OutputSegment.Painted(start, items.size, result.isEmpty())
        return result
    }

    fun plainText(): String = items.joinToString("\n") {
        when (it) {
            is OutputItem.Text -> it.lines().joinToString("\n")
            is OutputItem.Table -> it.table.toTsv()
            is OutputItem.Html -> if (it.kind == HtmlKind.PLOTLY) "<plotly figure>" else it.content
            is OutputItem.Image -> "<image>"
        }
    }

    fun changed() {
        views.removeIf { it.disposed }
        views.forEach { it.refresh() }
    }

    companion object {
        const val MAX_CHARS = 2_000_000
    }
}

/** The inlays showing one [ChunkOutput] in one editor. */
class QmdOutputView(val editor: Editor, val output: ChunkOutput, private var anchorOffset: Int) {
    private val inlays = ArrayList<Inlay<*>>()
    private var signature: List<Any> = emptyList()
    var disposed = false
        private set

    private val htmlAsComponent get() = QmdHtmlOutput.isSupported()

    fun refresh() {
        if (editor.isDisposed) {
            dispose(); return
        }
        val segments = output.segments(htmlAsComponent)
        val sig = segments.map { if (it is OutputSegment.Html) it.item else "P" }
        if (sig != signature || inlays.any { !it.isValid }) rebuild(segments, sig)
        else inlays.forEach { it.update(); it.repaint() }
    }

    private fun rebuild(segments: List<OutputSegment>, sig: List<Any>) {
        inlays.firstOrNull { it.isValid }?.let { anchorOffset = it.offset }
        disposeInlays()
        signature = sig
        val offset = anchorOffset.coerceIn(0, editor.document.textLength)
        for ((i, seg) in segments.withIndex()) {
            val priority = 10_000 - i // higher priority = closer to the chunk
            val inlay: Inlay<*>? = when (seg) {
                is OutputSegment.Painted ->
                    editor.inlayModel.addBlockElement(offset, true, false, priority, QmdOutputRenderer(editor, output, i))
                is OutputSegment.Html -> QmdHtmlOutput.create(editor, seg.item, offset, priority)
            }
            if (inlay != null) inlays += inlay
        }
    }

    private fun disposeInlays() {
        inlays.forEach { if (it.isValid) Disposer.dispose(it) }
        inlays.clear()
    }

    fun dispose() {
        disposeInlays()
        disposed = true
    }
}

class QmdOutputRenderer(private val editor: Editor, val output: ChunkOutput, private val segmentIndex: Int) :
    EditorCustomElementRenderer {
    enum class Hit { COPY, OPEN, CLOSE }

    private var copyRect = Rectangle()
    private var openRect = Rectangle()
    private var closeRect = Rectangle()

    private val pad get() = JBUI.scale(6)
    private val leftMargin get() = JBUI.scale(2)
    private val headerHeight get() = JBUI.scale(18)
    private val gap get() = JBUI.scale(4)

    private fun segment(): OutputSegment? = output.segments(QmdHtmlOutput.isSupported()).getOrNull(segmentIndex)

    override fun calcWidthInPixels(inlay: Inlay<*>): Int = outputWidth(editor)

    override fun calcHeightInPixels(inlay: Inlay<*>): Int {
        val seg = segment() as? OutputSegment.Painted ?: return JBUI.scale(4)
        val width = calcWidthInPixels(inlay)
        var h = pad + if (seg.first) headerHeight else 0
        for (i in seg.from until seg.to) h += gap + itemHeight(output.items[i], width)
        return max(h + pad, JBUI.scale(8))
    }

    private fun visibleLines(item: OutputItem.Text): Pair<Int, List<String>> {
        val lines = item.lines()
        return if (lines.size > MAX_LINES) (lines.size - MAX_LINES) to lines.subList(lines.size - MAX_LINES, lines.size)
        else 0 to lines
    }

    private fun itemHeight(item: OutputItem, width: Int): Int = when (item) {
        is OutputItem.Text -> {
            val (hidden, lines) = visibleLines(item)
            (lines.size + if (hidden > 0) 1 else 0) * editor.lineHeight
        }
        is OutputItem.Image -> imageSize(item, width).height
        is OutputItem.Table -> (item.table.rows.size + 2 + if (item.table.ellipsisRow >= 0) 1 else 0) * editor.lineHeight + JBUI.scale(4)
        is OutputItem.Html -> editor.lineHeight * 2
    }

    private fun imageSize(item: OutputItem.Image, width: Int): Rectangle {
        val logicalScale = 100.0 / item.dpi.coerceAtLeast(1)
        var w = item.image.width * logicalScale * JBUIScale.scale(1f)
        var h = item.image.height * logicalScale * JBUIScale.scale(1f)
        val maxW = (width - 2 * pad - JBUI.scale(8)).toDouble()
        val maxH = JBUI.scale(700).toDouble()
        val f = min(1.0, min(maxW / w, maxH / h))
        w *= f; h *= f
        return Rectangle(0, 0, w.roundToInt(), h.roundToInt())
    }

    override fun paint(inlay: Inlay<*>, g: java.awt.Graphics, r: Rectangle, textAttributes: TextAttributes) {
        val seg = segment() as? OutputSegment.Painted ?: return
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            val scheme = editor.colorsScheme
            val bg = outputBackground(editor)
            val box = Rectangle(r.x + leftMargin, r.y + JBUI.scale(2), r.width - leftMargin, r.height - JBUI.scale(4))
            g2.color = bg
            g2.fillRoundRect(box.x, box.y, box.width, box.height, JBUI.scale(8), JBUI.scale(8))
            g2.color = statusColor()
            g2.fillRect(box.x, box.y, JBUI.scale(3), box.height)

            var y = box.y + pad
            if (seg.first) {
                paintHeader(g2, box, r, y)
                y += headerHeight
            }

            val font = scheme.getFont(EditorFontType.PLAIN)
            g2.font = font
            val efm = g2.getFontMetrics(font)
            val lineH = editor.lineHeight
            val x = box.x + pad + JBUI.scale(4)
            val clip = g2.clip
            g2.clipRect(box.x, box.y, box.width - pad, box.height)
            for (i in seg.from until seg.to) {
                val item = output.items[i]
                y += gap
                when (item) {
                    is OutputItem.Text -> {
                        g2.color = textColor(item.kind, scheme.defaultForeground)
                        val (hidden, lines) = visibleLines(item)
                        if (hidden > 0) {
                            g2.font = font.deriveFont(Font.ITALIC)
                            val c = g2.color
                            g2.color = UIUtil.getContextHelpForeground()
                            g2.drawString("… $hidden earlier lines hidden (Copy shows everything)", x, y + efm.ascent)
                            g2.color = c
                            g2.font = font
                            y += lineH
                        }
                        for (line in lines) {
                            g2.drawString(if (line.length > 2000) line.substring(0, 2000) + "…" else line, x, y + efm.ascent)
                            y += lineH
                        }
                    }
                    is OutputItem.Image -> {
                        val s = imageSize(item, r.width)
                        g2.drawImage(item.image, x, y, s.width, s.height, null)
                        y += s.height
                    }
                    is OutputItem.Table -> y += paintTable(g2, item.table, x, y, box.x + box.width - pad - x)
                    is OutputItem.Html -> {
                        g2.color = UIUtil.getContextHelpForeground()
                        val what = if (item.kind == HtmlKind.PLOTLY) "Interactive Plotly figure" else "HTML output"
                        g2.drawString("$what — click \"Open ↗\" above to view it in the browser", x, y + efm.ascent)
                        y += lineH * 2
                    }
                }
            }
            g2.clip = clip
        } finally {
            g2.dispose()
        }
    }

    private fun paintHeader(g2: Graphics2D, box: Rectangle, r: Rectangle, top: Int) {
        val small = JBUI.Fonts.smallFont()
        g2.font = small
        val fm = g2.getFontMetrics(small)
        val baseline = top + (headerHeight - fm.height) / 2 + fm.ascent
        g2.color = UIUtil.getContextHelpForeground()
        g2.drawString(headerText(), box.x + pad + JBUI.scale(4), baseline)
        val closeW = fm.stringWidth(CLOSE)
        val copyW = fm.stringWidth(COPY)
        val openW = fm.stringWidth(OPEN)
        val closeX = box.x + box.width - pad - closeW
        val copyX = closeX - JBUI.scale(14) - copyW
        val openX = copyX - JBUI.scale(14) - openW
        val link = JBColor.namedColor("Link.activeForeground", JBColor(0x2470B3, 0x589DF6))
        g2.color = link
        g2.drawString(COPY, copyX, baseline)
        val btnTop = top - r.y
        if (output.hasHtml) {
            g2.drawString(OPEN, openX, baseline)
            openRect = Rectangle(openX - r.x - 3, btnTop, openW + 6, headerHeight)
        } else {
            openRect = Rectangle()
        }
        g2.color = UIUtil.getContextHelpForeground()
        g2.drawString(CLOSE, closeX, baseline)
        copyRect = Rectangle(copyX - r.x - 3, btnTop, copyW + 6, headerHeight)
        closeRect = Rectangle(closeX - r.x - 4, btnTop, closeW + 8, headerHeight)
    }

    /** Draws a pandas table; returns its height. */
    private fun paintTable(g2: Graphics2D, t: QmdTable, x0: Int, y0: Int, maxWidth: Int): Int {
        val scheme = editor.colorsScheme
        val plain = scheme.getFont(EditorFontType.PLAIN)
        val bold = scheme.getFont(EditorFontType.BOLD)
        val fm = g2.getFontMetrics(plain)
        val bfm = g2.getFontMetrics(bold)
        val lineH = editor.lineHeight
        val cellPad = JBUI.scale(8)
        val maxCol = JBUI.scale(320)

        // columns: index + data columns, with an optional "…" column
        val headers = ArrayList<String>()
        val numeric = ArrayList<Boolean>()
        val sourceCol = ArrayList<Int>() // -1 = index, -2 = ellipsis
        headers += t.indexName; numeric += false; sourceCol += -1
        for (c in t.columns.indices) {
            if (c == t.ellipsisCol) { headers += "…"; numeric += false; sourceCol += -2 }
            headers += t.columns[c]; numeric += t.numeric.getOrElse(c) { false }; sourceCol += c
        }
        fun cell(row: List<String>, col: Int): String = when (val s = sourceCol[col]) {
            -1 -> row.getOrElse(0) { "" }
            -2 -> "…"
            else -> row.getOrElse(s + 1) { "" }
        }
        val widths = IntArray(headers.size) { col ->
            var w = bfm.stringWidth(headers[col])
            for (row in t.rows) w = max(w, fm.stringWidth(cell(row, col)))
            min(w, maxCol) + 2 * cellPad
        }

        val fg = scheme.defaultForeground
        val muted = UIUtil.getContextHelpForeground()
        val grid = ColorUtil.mix(outputBackground(editor), fg, 0.18)
        val zebra = ColorUtil.mix(outputBackground(editor), fg, 0.05)
        val clip = g2.clip
        g2.clipRect(x0, y0, maxWidth, Int.MAX_VALUE / 4)

        var y = y0
        fun drawRow(values: List<String>, font: Font, metrics: FontMetrics, color: Color, isHeader: Boolean) {
            var x = x0
            for (col in values.indices) {
                val w = widths[col]
                var text = values[col]
                if (metrics.stringWidth(text) > w - 2 * cellPad) {
                    while (text.isNotEmpty() && metrics.stringWidth("$text…") > w - 2 * cellPad) text = text.dropLast(1)
                    text += "…"
                }
                g2.font = if (!isHeader && col == 0) bold else font
                g2.color = if (!isHeader && col == 0) muted else color
                val m = g2.fontMetrics
                val tx = if (numeric[col] && !isHeader) x + w - cellPad - m.stringWidth(text)
                else if (numeric[col]) x + w - cellPad - m.stringWidth(text) else x + cellPad
                g2.drawString(text, tx, y + m.ascent + (lineH - m.height) / 2)
                x += w
            }
        }

        drawRow(headers, bold, bfm, fg, true)
        y += lineH
        g2.color = grid
        g2.fillRect(x0, y - 1, min(widths.sum(), maxWidth), max(1, JBUI.scale(1)))
        for ((ri, row) in t.rows.withIndex()) {
            if (ri == t.ellipsisRow) {
                drawRow(headers.indices.map { "⋮" }, plain, fm, muted, false)
                y += lineH
            }
            if (ri % 2 == 1) {
                g2.color = zebra
                g2.fillRect(x0, y, min(widths.sum(), maxWidth), lineH)
            }
            drawRow(headers.indices.map { cell(row, it) }, plain, fm, fg, false)
            y += lineH
        }
        g2.font = JBUI.Fonts.smallFont()
        g2.color = muted
        g2.drawString("${t.totalRows} rows × ${t.totalCols} columns", x0 + cellPad, y + g2.fontMetrics.ascent + JBUI.scale(3))
        y += lineH + JBUI.scale(4)
        g2.clip = clip
        return y - y0
    }

    fun hitTest(p: Point): Hit? = when {
        closeRect.contains(p) -> Hit.CLOSE
        copyRect.contains(p) -> Hit.COPY
        openRect.contains(p) -> Hit.OPEN
        else -> null
    }

    private fun headerText(): String {
        val count = if (output.executionCount > 0) "[${output.executionCount}]  " else ""
        return when (output.status) {
            ChunkStatus.QUEUED -> "⧗ queued — ${output.label}"
            ChunkStatus.RUNNING -> {
                val secs = (System.currentTimeMillis() - output.startedAt) / 1000.0
                "$count● running… ${"%.1f".format(secs)} s"
            }
            ChunkStatus.OK -> "$count✓ ${formatDuration(output.durationMs)}"
            ChunkStatus.ERROR -> "$count✗ error after ${formatDuration(output.durationMs)}"
            ChunkStatus.INTERRUPTED -> "$count■ interrupted after ${formatDuration(output.durationMs)}"
            ChunkStatus.SKIPPED -> "⊘ skipped — an earlier chunk failed or was interrupted"
            ChunkStatus.INFO -> output.label
        }
    }

    private fun formatDuration(ms: Long) = if (ms < 1000) "$ms ms" else "%.2f s".format(ms / 1000.0)

    private fun statusColor(): Color = when (output.status) {
        ChunkStatus.QUEUED -> JBColor.GRAY
        ChunkStatus.RUNNING -> JBColor(0x3574F0, 0x548AF7)
        ChunkStatus.OK -> JBColor(0x369650, 0x57965C)
        ChunkStatus.ERROR, ChunkStatus.INTERRUPTED -> JBColor(0xDB3B4B, 0xDB5C5C)
        ChunkStatus.INFO, ChunkStatus.SKIPPED -> JBColor.GRAY
    }

    private fun textColor(kind: OutputKind, fg: Color): Color = when (kind) {
        OutputKind.STDOUT, OutputKind.RESULT -> fg
        OutputKind.STDERR -> JBColor(0xB0631F, 0xD69A5C)
        OutputKind.ERROR -> JBColor(0xC7222D, 0xF07178)
        OutputKind.INFO -> UIUtil.getContextHelpForeground()
    }

    private companion object {
        const val MAX_LINES = 400
        const val COPY = "Copy"
        const val OPEN = "Open ↗"
        const val CLOSE = "✕"
    }
}

fun outputWidth(editor: Editor): Int {
    val visible = editor.scrollingModel.visibleArea.width
    return max(JBUI.scale(320), (if (visible > 0) visible else 800) - JBUI.scale(24))
}

fun outputBackground(editor: Editor): Color {
    val editorBg = editor.colorsScheme.defaultBackground
    return if (ColorUtil.isDark(editorBg)) ColorUtil.brighter(editorBg, 1) else ColorUtil.darker(editorBg, 1)
}

/** Keeps chunk outputs per document (survives editor re-opening while the IDE runs) and their views per editor. */
object QmdOutputManager {
    private class Entry(val marker: RangeMarker, val output: ChunkOutput)

    private val KEY = Key.create<MutableList<Entry>>("qmd.chunk.outputs")

    private val running = LinkedHashSet<ChunkOutput>()
    private val ticker = Timer(500) {
        running.removeIf { it.status != ChunkStatus.RUNNING }
        running.forEach { it.changed() }
    }

    private fun entries(doc: Document): MutableList<Entry> =
        doc.getUserData(KEY) ?: ArrayList<Entry>().also { doc.putUserData(KEY, it) }

    fun create(doc: Document, start: Int, end: Int, label: String): ChunkOutput {
        removeIn(doc, start, end)
        val marker = doc.createRangeMarker(start, end)
        val out = ChunkOutput(label)
        val entry = Entry(marker, out)
        entries(doc).add(entry)
        EditorFactory.getInstance().getEditors(doc).forEach { attach(it, entry) }
        return out
    }

    fun markRunning(out: ChunkOutput) {
        running.add(out)
        if (!ticker.isRunning) ticker.start()
    }

    private fun attach(editor: Editor, entry: Entry) {
        if (!entry.marker.isValid || editor.isDisposed) return
        val doc = editor.document
        val offset = doc.getLineEndOffset(doc.getLineNumber(entry.marker.endOffset.coerceAtMost(doc.textLength)))
        val view = QmdOutputView(editor, entry.output, offset)
        entry.output.views.add(view)
        view.refresh()
    }

    /** Re-creates inlays for a freshly opened editor. */
    fun restore(editor: Editor) {
        val list = editor.document.getUserData(KEY) ?: return
        list.removeIf { !it.marker.isValid }
        list.forEach { attach(editor, it) }
    }

    fun removeIn(doc: Document, start: Int, end: Int) {
        val list = doc.getUserData(KEY) ?: return
        val it = list.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (!e.marker.isValid || (e.marker.startOffset <= end && e.marker.endOffset >= start)) {
                dispose(e)
                it.remove()
            }
        }
    }

    fun remove(doc: Document, output: ChunkOutput) {
        val list = doc.getUserData(KEY) ?: return
        list.filter { it.output === output }.forEach { dispose(it); list.remove(it) }
    }

    fun clearAll(doc: Document) {
        val list = doc.getUserData(KEY) ?: return
        list.forEach(::dispose)
        list.clear()
    }

    fun outputs(doc: Document): List<ChunkOutput> = doc.getUserData(KEY)?.map { it.output } ?: emptyList()

    private fun dispose(e: Entry) {
        e.output.views.forEach { it.dispose() }
        e.output.views.clear()
        e.marker.dispose()
        running.remove(e.output)
    }

    fun copyToClipboard(output: ChunkOutput) {
        CopyPasteManager.getInstance().setContents(StringSelection(output.plainText()))
    }

    fun openInBrowser(output: ChunkOutput) {
        val html = output.items.filterIsInstance<OutputItem.Html>()
        if (html.isNotEmpty()) QmdHtmlOutput.openInBrowser(html, output.label)
    }
}
