package dev.qmd.pycharm

import com.intellij.ide.ui.UISettings
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle

/**
 * Values of inline expressions (`` `{python} expr` ``) shown right after them in the editor, like Quarto renders them.
 * Kept per document; an edited expression drops its (now stale) value until the next evaluation.
 */
object QmdInlineValues {
    private class Entry(val marker: RangeMarker, val source: String, val result: InlineResult) {
        val inlays = ArrayList<Inlay<*>>()
    }

    private val KEY = Key.create<MutableList<Entry>>("qmd.inline.values")
    private val LISTENING = Key.create<Boolean>("qmd.inline.listening")

    /** Evaluates every inline expression of [document]; the request runs after the chunks already queued in [kernel]. */
    fun refresh(document: Document, kernel: QmdKernel, parent: Disposable) {
        // may be called off the EDT (kernel executor): read the text under a read lock
        val exprs = com.intellij.openapi.application.runReadActionBlocking {
            QmdChunkParser.inlineExpressions(document.immutableCharSequence)
        }
        if (exprs.isEmpty()) {
            edt { clear(document) }
            return
        }
        val expressions = exprs.map { it.expression }.distinct()
        kernel.evaluate(expressions) { results ->
            val byExpression = expressions.zip(results).toMap()
            edt { apply(document, byExpression, parent) }
        }
    }

    /** Values computed so far, in document order (for tests and tooltips). */
    fun values(document: Document): List<Pair<String, InlineResult>> =
        document.getUserData(KEY)?.filter { it.marker.isValid }?.sortedBy { it.marker.startOffset }
            ?.map { expressionOf(it.source) to it.result } ?: emptyList()

    fun clear(document: Document) {
        val list = document.getUserData(KEY) ?: return
        list.forEach(::dispose)
        list.clear()
    }

    fun restore(editor: Editor) {
        val list = editor.document.getUserData(KEY) ?: return
        list.filter { it.marker.isValid }.forEach { attach(editor, it) }
    }

    private fun apply(document: Document, byExpression: Map<String, InlineResult>, parent: Disposable) {
        clear(document)
        val list = document.getUserData(KEY) ?: ArrayList<Entry>().also { document.putUserData(KEY, it) }
        // re-parse: the user may have typed while the kernel was busy
        for (expr in QmdChunkParser.inlineExpressions(document.charsSequence)) {
            val result = byExpression[expr.expression] ?: continue
            val marker = document.createRangeMarker(expr.start, expr.end)
            val entry = Entry(marker, document.getText(TextRange(expr.start, expr.end)), result)
            list += entry
            EditorFactory.getInstance().getEditors(document).forEach { attach(it, entry) }
        }
        ensureListening(document, parent)
    }

    private fun attach(editor: Editor, entry: Entry) {
        if (editor.isDisposed) return
        val inlay = editor.inlayModel.addInlineElement(entry.marker.endOffset, true, QmdInlineValueRenderer(editor, entry.result))
        if (inlay != null) entry.inlays += inlay
    }

    private fun dispose(entry: Entry) {
        entry.inlays.forEach { if (it.isValid) Disposer.dispose(it) }
        entry.inlays.clear()
        entry.marker.dispose()
    }

    private fun ensureListening(document: Document, parent: Disposable) {
        if (document.getUserData(LISTENING) == true) return
        document.putUserData(LISTENING, true)
        Disposer.register(parent) { document.putUserData(LISTENING, null) }
        document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val list = document.getUserData(KEY) ?: return
                val stale = list.filter {
                    !it.marker.isValid || document.getText(TextRange(it.marker.startOffset, it.marker.endOffset)) != it.source
                }
                stale.forEach { dispose(it); list.remove(it) }
            }
        }, parent)
    }

    private fun expressionOf(source: String) = source.removePrefix("`").removeSuffix("`").removePrefix("{python}").trim()

    private fun edt(block: () -> Unit) = ApplicationManager.getApplication().invokeLater(block, ModalityState.any())
}

/** "⇒ value" (or "⚠ error") pill right after an inline expression. */
class QmdInlineValueRenderer(private val editor: Editor, val result: InlineResult) : EditorCustomElementRenderer {
    private val label: String = run {
        val text = result.text.replace('\n', ' ').replace('\r', ' ').trim()
        (if (result.ok) "⇒ " else "⚠ ") + if (text.length > MAX) text.take(MAX) + "…" else text
    }

    private fun font(): Font = editor.colorsScheme.getFont(EditorFontType.ITALIC)

    override fun calcWidthInPixels(inlay: Inlay<*>): Int =
        editor.contentComponent.getFontMetrics(font()).stringWidth(label) + 2 * PAD + MARGIN

    override fun paint(inlay: Inlay<*>, g: Graphics, r: Rectangle, textAttributes: TextAttributes) {
        val g2 = g.create() as Graphics2D
        try {
            UISettings.setupAntialiasing(g2)
            val bg = editor.colorsScheme.defaultBackground
            val fill = if (result.ok) ColorUtil.mix(bg, JBColor(0x3574F0, 0x548AF7), 0.12)
            else ColorUtil.mix(bg, JBColor(0xDB3B4B, 0xDB5C5C), 0.15)
            val top = r.y + JBUI.scale(2)
            val h = r.height - JBUI.scale(4)
            g2.color = fill
            g2.fillRoundRect(r.x + MARGIN, top, r.width - MARGIN, h, JBUI.scale(8), JBUI.scale(8))
            g2.font = font()
            val fm = g2.fontMetrics
            g2.color = if (result.ok) UIUtil.getContextHelpForeground() else JBColor(0xC7222D, 0xF07178)
            g2.drawString(label, r.x + MARGIN + PAD, top + (h - fm.height) / 2 + fm.ascent)
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val MAX = 80
        val PAD get() = JBUI.scale(5)
        val MARGIN get() = JBUI.scale(3)
    }
}
