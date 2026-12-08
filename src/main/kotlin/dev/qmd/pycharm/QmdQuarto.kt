package dev.qmd.pycharm

import com.intellij.execution.RunContentExecutor
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessListener
import com.intellij.ide.BrowserUtil
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.HTMLEditorProvider
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/** Locates the Quarto CLI. */
object QuartoCli {
    fun find(): String? {
        QmdSettings.get().quartoOverride?.let { return it }
        System.getenv("QUARTO_PATH")?.takeIf { File(it).isFile }?.let { return it }
        val names = if (SystemInfo.isWindows) listOf("quarto.exe", "quarto.cmd") else listOf("quarto")
        for (n in names) QmdUtil.findOnPath(n).firstOrNull()?.let { return it.absolutePath }
        val home = System.getProperty("user.home")
        val candidates = if (SystemInfo.isWindows) {
            // default install locations of Quarto and of the copies bundled with RStudio / Positron
            val programFiles = System.getenv("ProgramFiles")
            val localAppData = System.getenv("LOCALAPPDATA")
            listOfNotNull(
                programFiles?.let { "$it/Quarto/bin/quarto.exe" },
                localAppData?.let { "$it/Programs/Quarto/bin/quarto.exe" },
                programFiles?.let { "$it/RStudio/resources/app/bin/quarto/bin/quarto.exe" },
                programFiles?.let { "$it/Posit/Positron/resources/app/quarto/bin/quarto.exe" },
                localAppData?.let { "$it/Programs/Positron/resources/app/quarto/bin/quarto.exe" },
            )
        } else listOf(
            "/usr/local/bin/quarto", "/opt/quarto/bin/quarto", "/Applications/quarto/bin/quarto",
            "$home/.local/bin/quarto", "/Applications/RStudio.app/Contents/Resources/app/quarto/bin/quarto",
        )
        return candidates.firstOrNull { File(it).isFile }
    }
}

/** Parses the interesting lines of `quarto render` / `quarto preview` output. */
object QuartoOutputParser {
    private val OUTPUT_CREATED = Regex("""Output created:\s*(.+?)\s*$""")
    private val BROWSE_AT = Regex("""Browse at\s+(https?://\S+)""")

    fun outputCreated(line: String): String? = OUTPUT_CREATED.find(line)?.groupValues?.get(1)
    fun browseUrl(line: String): String? = BROWSE_AT.find(line)?.groupValues?.get(1)
}

/** `quarto render` (one-shot, opens the result) and `quarto preview` (live-reloading preview tab), per document. */
@Service(Service.Level.PROJECT)
class QuartoService(private val project: Project) : Disposable {
    private class Preview(val handler: ProcessHandler) {
        @Volatile var url: String? = null
    }

    private val previews = ConcurrentHashMap<String, Preview>()

    fun render(file: VirtualFile) {
        val cmd = commandLine(file, "render", file.name) ?: return
        var output: String? = null
        val handler = KillableColoredProcessHandler(cmd)
        handler.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                event.text.lineSequence().forEach { line -> QuartoOutputParser.outputCreated(line)?.let { output = it } }
            }

            override fun processTerminated(event: ProcessEvent) {
                val result = output
                ApplicationManager.getApplication().invokeLater {
                    when {
                        project.isDisposed -> Unit
                        event.exitCode == 0 && result != null -> openRendered(File(cmd.workDirectory, result))
                        event.exitCode != 0 -> QmdCommands.notify(project, "quarto render failed (exit code ${event.exitCode}) — see the Run tool window.", NotificationType.ERROR)
                    }
                }
            }
        })
        RunContentExecutor(project, handler)
            .withTitle("Quarto Render: ${file.name}")
            .withActivateToolWindow(true)
            .withStop({ handler.destroyProcess() }, { !handler.isProcessTerminated })
            .run()
    }

    fun preview(file: VirtualFile) {
        previews[file.path]?.let { p ->
            if (!p.handler.isProcessTerminated) {
                p.url?.let { openUrl(it, file) } // already running: just bring the preview back
                return
            }
        }
        val cmd = commandLine(file, "preview", file.name, "--no-browser") ?: return
        val handler = KillableColoredProcessHandler(cmd)
        val preview = Preview(handler)
        previews[file.path] = preview
        handler.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                if (preview.url != null) return
                event.text.lineSequence().forEach { line ->
                    val url = QuartoOutputParser.browseUrl(line)
                    if (url != null && preview.url == null) {
                        preview.url = url
                        ApplicationManager.getApplication().invokeLater { if (!project.isDisposed) openUrl(url, file) }
                    }
                }
            }

            override fun processTerminated(event: ProcessEvent) {
                previews.remove(file.path, preview)
            }
        })
        RunContentExecutor(project, handler)
            .withTitle("Quarto Preview: ${file.name}")
            .withActivateToolWindow(false)
            .withStop({ handler.destroyProcess() }, { !handler.isProcessTerminated })
            .run()
    }

    fun isPreviewRunning(file: VirtualFile): Boolean = previews[file.path]?.handler?.isProcessTerminated == false

    fun stopPreview(file: VirtualFile) {
        previews.remove(file.path)?.handler?.destroyProcess()
    }

    /** Builds the quarto command; QUARTO_PYTHON points Quarto at the same interpreter the chunks run in. */
    fun commandLine(file: VirtualFile, vararg args: String): GeneralCommandLine? {
        if (!QmdTrust.checkCanExecute(project)) return null // quarto render / preview execute the chunks
        val quarto = QuartoCli.find()
        if (quarto == null) {
            NotificationGroupManager.getInstance().getNotificationGroup("Quarto QMD Runner")
                .createNotification(
                    "Quarto CLI not found. Install it from quarto.org, put it on PATH or set QUARTO_PATH.",
                    NotificationType.ERROR,
                )
                .addAction(NotificationAction.createSimple("Download Quarto…") {
                    BrowserUtil.browse("https://quarto.org/docs/get-started/")
                })
                .notify(project)
            return null
        }
        FileDocumentManager.getInstance().saveAllDocuments()
        val cmd = GeneralCommandLine(quarto, *args)
            .withWorkingDirectory(File(file.parent.path).toPath())
            .withCharset(StandardCharsets.UTF_8)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
        QmdInterpreter.resolve(project, file)?.let { cmd.withEnvironment("QUARTO_PYTHON", it) }
        return cmd
    }

    private fun openRendered(output: File) {
        LocalFileSystem.getInstance().refreshAndFindFileByIoFile(output)
        if (!output.isFile) return
        if (output.extension.equals("html", true) && QmdHtmlOutput.isSupported()) {
            HTMLEditorProvider.openEditor(project, output.name, output.toURI().toString(), null)
        } else {
            BrowserUtil.browse(output.toURI()) // PDF, DOCX, … open with the system application
        }
    }

    private fun openUrl(url: String, file: VirtualFile) {
        if (QmdHtmlOutput.isSupported()) HTMLEditorProvider.openEditor(project, "Preview: ${file.name}", url, null)
        else BrowserUtil.browse(url)
    }

    override fun dispose() {
        previews.values.forEach { it.handler.destroyProcess() }
        previews.clear()
    }
}

object QuartoCommands {
    fun render(project: Project, file: VirtualFile) = project.service<QuartoService>().render(file)
    fun preview(project: Project, file: VirtualFile) = project.service<QuartoService>().preview(file)
}
