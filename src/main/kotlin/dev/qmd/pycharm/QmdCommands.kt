package dev.qmd.pycharm

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

/** All user-facing operations; used by actions, gutter icons and the editor toolbar. */
object QmdCommands {

    fun runChunkAtCaret(project: Project, editor: Editor) {
        val line = editor.caretModel.logicalPosition.line
        val chunk = QmdChunkParser.chunkAtLine(editor.document, line)
        if (chunk == null) {
            notify(project, "Place the caret inside a ```{python} chunk.", NotificationType.INFORMATION)
            return
        }
        runChunks(project, editor, listOf(chunk), respectEval = false)
    }

    fun runChunkStartingAt(project: Project, editor: Editor, line: Int) {
        val chunk = QmdChunkParser.chunkStartingAt(editor.document, line) ?: return
        runChunks(project, editor, listOf(chunk), respectEval = false)
    }

    fun runAll(project: Project, editor: Editor) =
        runChunks(project, editor, QmdChunkParser.parse(editor.document), respectEval = true)

    /** RStudio "Run All Chunks Above": everything that ends before the caret line (or before [line]). */
    fun runAbove(project: Project, editor: Editor, line: Int = editor.caretModel.logicalPosition.line) {
        val chunks = QmdChunkParser.parse(editor.document).filter { it.endLine < line }
        if (chunks.isEmpty()) notify(project, "No chunks above.", NotificationType.INFORMATION)
        else runChunks(project, editor, chunks, respectEval = true)
    }

    fun runBelow(project: Project, editor: Editor) {
        val line = editor.caretModel.logicalPosition.line
        runChunks(project, editor, QmdChunkParser.parse(editor.document).filter { it.endLine >= line }, respectEval = true)
    }

    fun restartAndRunAll(project: Project, editor: Editor) {
        val file = fileOf(editor) ?: return
        project.service<QmdKernelService>().shutdown(file)
        runAll(project, editor)
    }

    /** RStudio Ctrl+Enter: the selection, or the current line; the caret then moves to the next line. */
    fun runSelectionOrLine(project: Project, editor: Editor) {
        if (!QmdTrust.checkCanExecute(project)) return
        val doc = editor.document
        val sel = editor.selectionModel
        val (start, end) = if (sel.hasSelection()) sel.selectionStart to sel.selectionEnd
        else {
            val line = editor.caretModel.logicalPosition.line
            doc.getLineStartOffset(line) to doc.getLineEndOffset(line)
        }
        val code = QmdUtil.dedent(doc.getText(com.intellij.openapi.util.TextRange(start, end)))
        val startLine = doc.getLineNumber(start)
        val endLine = doc.getLineNumber(end)
        if (!sel.hasSelection()) {
            val next = (endLine + 1).coerceAtMost(doc.lineCount - 1)
            editor.caretModel.moveToOffset(doc.getLineStartOffset(next))
        }
        if (code.isBlank()) return
        val chunk = QmdChunkParser.chunkAtLine(doc, startLine)
        val file = fileOf(editor) ?: return
        val anchorStart = chunk?.startOffset ?: doc.getLineStartOffset(startLine)
        val anchorEnd = chunk?.endOffset ?: doc.getLineEndOffset(endLine)
        val out = prepare(editor, anchorStart, anchorEnd, "lines ${startLine + 1}–${endLine + 1}")
        dispatch(project, editor, file, listOf(Job(out, code, startLine, null)))
    }

    fun runChunks(project: Project, editor: Editor, chunks: List<QmdChunk>, respectEval: Boolean) {
        if (!QmdTrust.checkCanExecute(project)) return
        val file = fileOf(editor) ?: return
        val runnable = chunks.filter { it.isPython && !(respectEval && it.evalDisabled) }
        if (chunks.size == 1 && !chunks[0].isPython) {
            val c = chunks[0]
            val out = QmdOutputManager.create(editor.document, c.startOffset, c.endOffset, "{${c.language}} chunks are not executed — only Python is supported.")
            out.status = ChunkStatus.INFO
            out.changed()
            return
        }
        if (runnable.isEmpty()) return
        // several chunks = one batch: the kernel skips the rest after the first error (like quarto render)
        val batch = if (runnable.size > 1) "b" + System.nanoTime() else null
        val jobs = runnable.map { c -> Job(prepare(editor, c.startOffset, c.endOffset, c.label), c.code, c.codeStartLine, batch) }
        dispatch(project, editor, file, jobs)
    }

    /** Re-evaluates the inline `{python} expr` expressions in the running session. */
    fun evaluateInline(project: Project, editor: Editor) {
        val file = fileOf(editor) ?: return
        val kernel = project.service<QmdKernelService>().kernelFor(file)
        if (kernel == null) {
            notify(project, "Run the chunks first: inline expressions use the variables of the Python session.", NotificationType.INFORMATION)
            return
        }
        if (QmdChunkParser.inlineExpressions(editor.document.charsSequence).isEmpty()) {
            notify(project, "No inline expressions found. Use `{python} expression` in the text.", NotificationType.INFORMATION)
            return
        }
        QmdInlineValues.refresh(editor.document, kernel, project.service<QmdKernelService>())
    }

    private fun clearInline(file: VirtualFile) {
        FileDocumentManager.getInstance().getCachedDocument(file)?.let { QmdInlineValues.clear(it) }
    }

    fun clearOutputs(editor: Editor) = QmdOutputManager.clearAll(editor.document)

    fun clearChunkOutput(editor: Editor) {
        val chunk = QmdChunkParser.chunkAtLine(editor.document, editor.caretModel.logicalPosition.line) ?: return
        QmdOutputManager.removeIn(editor.document, chunk.startOffset, chunk.endOffset)
    }

    fun interrupt(project: Project, file: VirtualFile) = project.service<QmdKernelService>().interrupt(file)

    fun restart(project: Project, file: VirtualFile) {
        clearInline(file) // a fresh session has none of the old variables
        if (!QmdTrust.checkCanExecute(project)) {
            project.service<QmdKernelService>().shutdown(file)
            return
        }
        val service = project.service<QmdKernelService>()
        service.executor.execute {
            try {
                service.restart(file)
            } catch (e: QmdKernelException) {
                edt { notify(project, e.message ?: "Cannot start Python", NotificationType.ERROR) }
            }
        }
    }

    fun shutdown(project: Project, file: VirtualFile) {
        clearInline(file)
        project.service<QmdKernelService>().shutdown(file)
    }

    // ------------------------------------------------------------------------------------------------

    private fun fileOf(editor: Editor): VirtualFile? = FileDocumentManager.getInstance().getFile(editor.document)

    private class Job(val out: ChunkOutput, val code: String, val codeLine: Int, val batch: String?)

    /** Shows the (queued) output right away, on the EDT. */
    private fun prepare(editor: Editor, anchorStart: Int, anchorEnd: Int, label: String): ChunkOutput =
        QmdOutputManager.create(editor.document, anchorStart, anchorEnd, label).also { it.changed() }

    /**
     * Starts the kernel if needed and submits [jobs], then the inline expressions of the document — all on the
     * service's sequential executor, so the EDT never waits for a Python process and the order is preserved.
     */
    private fun dispatch(project: Project, editor: Editor, file: VirtualFile, jobs: List<Job>) {
        val service = project.service<QmdKernelService>()
        val document = editor.document
        service.executor.execute {
            val kernel = try {
                service.getOrStart(file)
            } catch (e: QmdKernelException) {
                val message = e.message ?: "Cannot start Python"
                edt {
                    jobs.forEach { j ->
                        j.out.status = ChunkStatus.ERROR
                        j.out.append(OutputKind.ERROR, message + "\n")
                        j.out.changed()
                    }
                    notify(project, message, NotificationType.ERROR)
                }
                return@execute
            }
            for (j in jobs) execute(kernel, file, j)
            QmdInlineValues.refresh(document, kernel, service) // evaluated after the chunks above
        }
    }

    private fun execute(kernel: QmdKernel, file: VirtualFile, job: Job) {
        val out = job.out
        val code = job.code
        val codeLine = job.codeLine
        val batch = job.batch
        fun ui(block: () -> Unit) = edt { block(); out.changed() }
        kernel.execute(code, file.path, codeLine, object : QmdExecutionListener {
            override fun started(executionCount: Int) = ui {
                out.status = ChunkStatus.RUNNING
                out.executionCount = executionCount
                out.startedAt = System.currentTimeMillis()
                QmdOutputManager.markRunning(out)
            }

            override fun stream(name: String, text: String) = ui {
                out.append(if (name == "stderr") OutputKind.STDERR else OutputKind.STDOUT, text)
            }

            override fun displayText(text: String) = ui { out.append(OutputKind.RESULT, text) }

            override fun displayImage(png: ByteArray, dpi: Int) {
                if (pngPixels(png) > MAX_IMAGE_PIXELS) {
                    ui { out.append(OutputKind.STDERR, "<image too large to display>\n") }
                    return
                }
                val img = try {
                    ImageIO.read(ByteArrayInputStream(png))
                } catch (_: Exception) {
                    null
                }
                ui {
                    if (img != null) out.items += OutputItem.Image(img, dpi)
                    else out.append(OutputKind.STDERR, "<image could not be decoded>\n")
                }
            }

            override fun displayTable(table: QmdTable) = ui { out.items += OutputItem.Table(table) }

            override fun displayHtml(kind: HtmlKind, content: String, plotlyJs: String?) =
                ui { out.items += OutputItem.Html(kind, content, plotlyJs) }

            override fun error(text: String) = ui { out.append(OutputKind.ERROR, text) }

            override fun clear() = ui { out.items.clear() }

            override fun done(status: String, durationMs: Long) = ui {
                out.durationMs = durationMs
                out.status = when (status) {
                    "ok" -> ChunkStatus.OK
                    "interrupted" -> ChunkStatus.INTERRUPTED
                    "skipped" -> ChunkStatus.SKIPPED
                    else -> ChunkStatus.ERROR
                }
            }
        }, batch)
    }

    private const val MAX_IMAGE_PIXELS = 25_000_000L

    /** Width × height from the PNG IHDR header, without decoding the image. */
    private fun pngPixels(png: ByteArray): Long {
        if (png.size < 24) return 0
        fun int(at: Int) = ((png[at].toLong() and 0xFF) shl 24) or ((png[at + 1].toLong() and 0xFF) shl 16) or
            ((png[at + 2].toLong() and 0xFF) shl 8) or (png[at + 3].toLong() and 0xFF)
        return int(16) * int(20)
    }

    private fun edt(block: () -> Unit) {
        ApplicationManager.getApplication().invokeLater(block, ModalityState.any())
    }

    fun notify(project: Project?, message: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup("Quarto QMD Runner")
            .createNotification(message, type)
            .notify(project)
    }
}
