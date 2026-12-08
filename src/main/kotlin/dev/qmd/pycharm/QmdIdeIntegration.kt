package dev.qmd.pycharm

import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.daemon.GutterIconNavigationHandler
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.lang.Language
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.actionSystem.ActionPromoter
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.EditorMouseMotionListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import org.intellij.plugins.markdown.injection.CodeFenceLanguageProvider
import java.awt.Cursor
import java.awt.Point
import java.awt.event.MouseEvent
import java.util.function.Function
import javax.swing.JComponent
import javax.swing.SwingUtilities

/** Python highlighting & code insight inside ```{python} fences (Markdown alone does not understand the braces). */
class QuartoFenceLanguageProvider : CodeFenceLanguageProvider {
    override fun getLanguageByInfoString(infoString: String): Language? {
        val m = INFO.find(infoString.trim()) ?: return null
        val name = m.groupValues[1].lowercase()
        val ids = ALIASES[name] ?: listOf(name)
        for (id in ids) {
            Language.findLanguageByID(id)?.let { return it }
            Language.getRegisteredLanguages().firstOrNull { it.id.equals(id, true) }?.let { return it }
        }
        return null
    }

    override fun getCompletionVariantsForInfoString(parameters: CompletionParameters): List<LookupElement> =
        if (QmdUtil.isQmd(parameters.originalFile.virtualFile))
            listOf(LookupElementBuilder.create("{python}").withIcon(AllIcons.FileTypes.Text).withTypeText("Quarto executable chunk"))
        else emptyList()

    private companion object {
        val INFO = Regex("""^\{\s*([A-Za-z][\w+-]*)""")
        val ALIASES = mapOf(
            "python" to listOf("Python"), "py" to listOf("Python"), "python3" to listOf("Python"),
            "r" to listOf("R"), "bash" to listOf("Shell Script"), "sh" to listOf("Shell Script"),
            "sql" to listOf("SQL"), "julia" to listOf("Julia"), "ojs" to listOf("JavaScript"),
            "mermaid" to listOf("Mermaid"), "dot" to listOf("DOT"),
        )
    }
}

/** ▶ "Run chunk" and ⏫ "Run all chunks above" icons on every ```{python} line. */
class QmdRunLineMarkerProvider : LineMarkerProvider, DumbAware {
    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element.firstChild != null || element.textLength == 0) return null
        val file = element.containingFile ?: return null
        if (!QmdUtil.isQmd(file.virtualFile)) return null
        if (InjectedLanguageManager.getInstance(element.project).isInjectedFragment(file)) return null
        val doc = PsiDocumentManager.getInstance(element.project).getDocument(file) ?: return null
        val start = element.textRange.startOffset
        if (start >= doc.textLength) return null
        val line = doc.getLineNumber(start)
        val lineStart = doc.getLineStartOffset(line)
        val lineText = doc.charsSequence.subSequence(lineStart, doc.getLineEndOffset(line)).toString()
        val m = OPEN.matchEntire(lineText) ?: return null
        if (!m.groupValues[1].lowercase().let { it == "python" || it == "py" || it == "python3" }) return null
        val before = doc.charsSequence.subSequence(lineStart, start)
        val elementText = element.text
        val isRunMarker = before.isBlank() && (elementText.startsWith("`") || elementText.startsWith("~"))
        val isAboveMarker = !isRunMarker && elementText.trimStart().startsWith("{") && before.isNotBlank() &&
            before.trim().all { it == '`' || it == '~' }
        if (!isRunMarker && !isAboveMarker) return null
        // a real chunk start (not e.g. an example inside a ````markdown block)
        if (QmdChunkParser.parse(doc).none { it.startLine == line && it.isPython }) return null

        return when {
            isRunMarker ->
                LineMarkerInfo(
                    element, element.textRange, AllIcons.Actions.Execute,
                    { "Run chunk (Ctrl+Shift+Enter)" },
                    GutterIconNavigationHandler { e, el -> editorFor(e, el)?.let { QmdCommands.runChunkStartingAt(el.project, it, line) } },
                    GutterIconRenderer.Alignment.RIGHT,
                    { "Run chunk" },
                )
            else ->
                LineMarkerInfo(
                    element, element.textRange, AllIcons.Actions.MoveUp,
                    { "Run all chunks above (Ctrl+Alt+P)" },
                    GutterIconNavigationHandler { e, el -> editorFor(e, el)?.let { QmdCommands.runAbove(el.project, it, line) } },
                    GutterIconRenderer.Alignment.LEFT,
                    { "Run all chunks above" },
                )
        }
    }

    private fun editorFor(e: MouseEvent, element: PsiElement): Editor? {
        val doc = PsiDocumentManager.getInstance(element.project).getDocument(element.containingFile) ?: return null
        val editors = EditorFactory.getInstance().getEditors(doc, element.project)
        return editors.firstOrNull { SwingUtilities.isDescendingFrom(e.component, it.component) } ?: editors.firstOrNull()
    }

    private companion object {
        val OPEN = Regex("""^\s*(?:`{3,}|~{3,})\s*\{\s*([A-Za-z][\w+-]*)[^}]*}\s*$""")
    }
}

/** Lets RStudio shortcuts (Ctrl+Enter, Ctrl+Shift+Enter, …) win over editor actions inside .qmd files. */
class QmdActionPromoter : ActionPromoter {
    override fun promote(actions: List<AnAction>, context: DataContext): List<AnAction>? {
        val file = CommonDataKeys.VIRTUAL_FILE.getData(context) ?: return null
        if (!QmdUtil.isQmd(file)) return null
        val ours = actions.filterIsInstance<QmdAction>()
        return if (ours.isEmpty()) null else ours + actions.filter { it !is QmdAction }
    }
}

/** Notebook-like toolbar above every .qmd editor. */
class QmdToolbarProvider : EditorNotificationProvider, DumbAware {
    override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
        if (!QmdUtil.isQmd(file)) return null
        return Function { fileEditor -> (fileEditor as? TextEditor)?.let { QmdToolbarPanel(project, file, it) } }
    }
}

private class QmdToolbarPanel(private val project: Project, private val file: VirtualFile, fileEditor: TextEditor) :
    EditorNotificationPanel(fileEditor, Status.Info) {
    private val editor = fileEditor.editor

    init {
        icon(AllIcons.FileTypes.Text)
        createActionLabel("▶ Run All") { QmdCommands.runAll(project, editor) }
        createActionLabel("Run Above") { QmdCommands.runAbove(project, editor) }
        createActionLabel("Interrupt") { QmdCommands.interrupt(project, file) }
        createActionLabel("Restart") { QmdCommands.restart(project, file) }
        createActionLabel("Restart & Run All") { QmdCommands.restartAndRunAll(project, editor) }
        createActionLabel("Clear Outputs") { QmdCommands.clearOutputs(editor) }
        createActionLabel("Render") { QuartoCommands.render(project, file) }
        createActionLabel("Preview") { QuartoCommands.preview(project, file) }
        createActionLabel("Settings") {
            com.intellij.openapi.options.ShowSettingsUtil.getInstance()
                .showSettingsDialog(project, QmdSettingsConfigurable::class.java)
        }
        refresh()
        val connection = project.messageBus.connect(fileEditor)
        connection.subscribe(QmdKernelStateListener.TOPIC, QmdKernelStateListener { path -> if (path == file.path) refresh() })
    }

    private fun refresh() {
        val kernel = project.getService(QmdKernelService::class.java).kernelFor(file)
        text = if (kernel == null) {
            "Python: ${QmdInterpreter.describe(project, file)} — kernel not started"
        } else {
            val state = when (kernel.state) {
                QmdKernel.State.STARTING -> "starting…"
                QmdKernel.State.IDLE -> "idle"
                QmdKernel.State.BUSY -> "busy (${kernel.queuedCount} queued)"
                QmdKernel.State.DEAD -> "dead"
            }
            val engine = when (kernel.engine) {
                "jupyter" -> " · Jupyter kernel"
                "builtin" -> " · built-in engine" + if (kernel.engineNote != null) " (Jupyter failed: ${kernel.engineNote})" else ""
                else -> ""
            }
            val outdated = kernel.newerInterpreter?.let { "  ⚠ interpreter changed to $it — Restart to use it" } ?: ""
            "Python ${kernel.pythonVersion ?: ""}: ${kernel.python}$engine — $state$outdated"
        }
    }
}

/** Restores outputs into new editors and handles clicks on the output header buttons. */
class QmdEditorListener : EditorFactoryListener {
    override fun editorCreated(event: EditorFactoryEvent) {
        val editor = event.editor
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return
        if (!QmdUtil.isQmd(file)) return
        editor.addEditorMouseListener(MouseHandler)
        editor.addEditorMouseMotionListener(MouseHandler)
        QmdOutputManager.restore(editor)
        QmdInlineValues.restore(editor)
    }

    private object MouseHandler : EditorMouseListener, EditorMouseMotionListener {
        private fun hit(e: EditorMouseEvent): Pair<QmdOutputRenderer, QmdOutputRenderer.Hit>? {
            val inlay = e.inlay ?: return null
            val renderer = inlay.renderer as? QmdOutputRenderer ?: return null
            val bounds = inlay.bounds ?: return null
            val p = e.mouseEvent.point
            val h = renderer.hitTest(Point(p.x - bounds.x, p.y - bounds.y)) ?: return null
            return renderer to h
        }

        override fun mouseClicked(e: EditorMouseEvent) {
            val (renderer, h) = hit(e) ?: return
            when (h) {
                QmdOutputRenderer.Hit.CLOSE -> QmdOutputManager.remove(e.editor.document, renderer.output)
                QmdOutputRenderer.Hit.COPY -> QmdOutputManager.copyToClipboard(renderer.output)
                QmdOutputRenderer.Hit.OPEN -> QmdOutputManager.openInBrowser(renderer.output)
            }
            e.consume()
        }

        override fun mouseMoved(e: EditorMouseEvent) {
            val ex = e.editor as? EditorEx ?: return
            ex.setCustomCursor(MouseHandler, if (hit(e) != null) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else null)
        }
    }
}
