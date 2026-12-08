package dev.qmd.pycharm

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

/** Base for every plugin action: only active in .qmd editors. */
abstract class QmdAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val ok = e.project != null && e.getData(CommonDataKeys.EDITOR) != null && QmdUtil.isQmd(e.getData(CommonDataKeys.VIRTUAL_FILE))
        e.presentation.isVisible = ok
        e.presentation.isEnabled = ok && isEnabledIn(e.getData(CommonDataKeys.EDITOR)!!)
    }

    /** Disabled actions let the keystroke fall through to the regular editor action. */
    protected open fun isEnabledIn(editor: Editor): Boolean = true

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        perform(project, editor, file)
    }

    abstract fun perform(project: Project, editor: Editor, file: VirtualFile)

    protected fun caretInChunk(editor: Editor) =
        QmdChunkParser.chunkAtLine(editor.document, editor.caretModel.logicalPosition.line) != null
}

class QmdRunChunkAction : QmdAction() {
    override fun isEnabledIn(editor: Editor) = caretInChunk(editor)
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QmdCommands.runChunkAtCaret(project, editor)
}

class QmdRunSelectionAction : QmdAction() {
    override fun isEnabledIn(editor: Editor) = editor.selectionModel.hasSelection() || caretInChunk(editor)
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QmdCommands.runSelectionOrLine(project, editor)
}

class QmdRunAllAction : QmdAction() {
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QmdCommands.runAll(project, editor)
}

class QmdRunAboveAction : QmdAction() {
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QmdCommands.runAbove(project, editor)
}

class QmdRunBelowAction : QmdAction() {
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QmdCommands.runBelow(project, editor)
}

class QmdRestartAndRunAllAction : QmdAction() {
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QmdCommands.restartAndRunAll(project, editor)
}

class QmdInterruptAction : QmdAction() {
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QmdCommands.interrupt(project, file)
}

class QmdRestartKernelAction : QmdAction() {
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QmdCommands.restart(project, file)
}

class QmdShutdownKernelAction : QmdAction() {
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QmdCommands.shutdown(project, file)
}

class QmdClearOutputsAction : QmdAction() {
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QmdCommands.clearOutputs(editor)
}

class QmdEvaluateInlineAction : QmdAction() {
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QmdCommands.evaluateInline(project, editor)
}

class QuartoRenderAction : QmdAction() {
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QuartoCommands.render(project, file)
}

class QuartoPreviewAction : QmdAction() {
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QuartoCommands.preview(project, file)
}

class QmdClearChunkOutputAction : QmdAction() {
    override fun isEnabledIn(editor: Editor) = caretInChunk(editor)
    override fun perform(project: Project, editor: Editor, file: VirtualFile) = QmdCommands.clearChunkOutput(editor)
}
