package dev.qmd.pycharm

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.messages.Topic
import java.io.File
import java.util.concurrent.ExecutorService

fun interface QmdKernelStateListener {
    fun kernelStateChanged(filePath: String)

    companion object {
        @JvmField
        val TOPIC: Topic<QmdKernelStateListener> = Topic.create("qmd kernel state", QmdKernelStateListener::class.java)
    }
}

/**
 * One kernel per .qmd document, like a notebook. Kernels are keyed by the VirtualFile itself, so renaming or moving
 * the document keeps its session. They stop with the project, on Restart / Stop, or when the document is closed
 * (configurable).
 */
@Service(Service.Level.PROJECT)
class QmdKernelService(private val project: Project) : Disposable {
    private val kernels = HashMap<VirtualFile, QmdKernel>()

    /** Kernel starts and submissions run here, off the EDT and strictly in order. */
    val executor: ExecutorService = AppExecutorUtil.createBoundedApplicationPoolExecutor("QMD kernel", 1)

    @Synchronized
    fun kernelFor(file: VirtualFile): QmdKernel? = kernels[file]?.takeIf { it.isAlive }

    @Synchronized
    fun runningKernels(): Map<VirtualFile, QmdKernel> = kernels.filterValues { it.isAlive }

    /**
     * Returns a live kernel for [file], starting one if needed (a process start: call it off the EDT, see [executor]).
     * Throws [QmdKernelException] when no Python is found or it cannot be started.
     */
    @Synchronized
    fun getOrStart(file: VirtualFile): QmdKernel {
        kernels[file]?.let { if (it.isAlive) return it else kernels.remove(file) }
        val python = QmdInterpreter.resolve(project, file)
            ?: throw QmdKernelException(
                "No Python interpreter found.\nConfigure one in Settings | Project | Python Interpreter " +
                    "or in Settings | Tools | QMD Editor."
            )
        val workDir = listOfNotNull(file.parent?.path, project.basePath, System.getProperty("user.home"))
            .map(::File).first { it.isDirectory }
        val kernel = try {
            QmdKernel(python, workDir, listOfNotNull(project.basePath)) { fireChanged(file) }
        } catch (e: Exception) {
            throw QmdKernelException("Cannot start Python ($python):\n${e.message}", e)
        }
        kernel.inputHandler = { prompt -> askForInput(prompt) }
        kernels[file] = kernel
        fireChanged(file)
        return kernel
    }

    fun restart(file: VirtualFile) {
        shutdown(file)
        getOrStart(file)
    }

    fun shutdown(file: VirtualFile) {
        val k = synchronized(this) { kernels.remove(file) }
        k?.shutdown()
        fireChanged(file)
    }

    /** The last editor of [file] was closed. */
    fun fileClosed(file: VirtualFile) {
        if (QmdSettings.get().stopKernelOnClose && synchronized(this) { kernels.containsKey(file) }) shutdown(file)
    }

    /**
     * Called when project roots / SDKs or the plugin settings change: sessions still running a different interpreter
     * than the one the document would get now are flagged, and the user is offered a restart.
     */
    fun checkInterpreters() {
        for ((file, kernel) in runningKernels()) {
            if (kernel.newerInterpreter != null) continue
            val now = QmdInterpreter.resolve(project, file) ?: continue
            if (FileUtil.pathsEqual(now, kernel.python)) continue
            kernel.newerInterpreter = now
            fireChanged(file)
            NotificationGroupManager.getInstance().getNotificationGroup("Quarto QMD Runner")
                .createNotification(
                    "The Python interpreter of ${file.name} changed",
                    "The running session still uses ${kernel.python}. Restart it to use $now.",
                    NotificationType.INFORMATION,
                )
                .addAction(NotificationAction.createSimpleExpiring("Restart Python") { QmdCommands.restart(project, file) })
                .notify(project)
        }
    }

    fun interrupt(file: VirtualFile) {
        kernelFor(file)?.interrupt()
    }

    private fun fireChanged(file: VirtualFile) {
        if (project.isDisposed) return
        ApplicationManager.getApplication().invokeLater({
            // the current path: it may have changed since the kernel started (rename / move)
            if (!project.isDisposed) project.messageBus.syncPublisher(QmdKernelStateListener.TOPIC).kernelStateChanged(file.path)
        }, ModalityState.any())
    }

    private fun askForInput(prompt: String): String? {
        var result: String? = null
        ApplicationManager.getApplication().invokeAndWait({
            result = Messages.showInputDialog(
                project,
                prompt.ifBlank { "Input requested by the running chunk:" },
                "Python input()",
                null,
            )
        }, ModalityState.any())
        return result
    }

    /** Stops every session of the project. */
    fun shutdownAll() {
        val all = synchronized(this) { kernels.values.toList().also { kernels.clear() } }
        all.forEach { it.shutdown() }
    }

    override fun dispose() {
        shutdownAll()
        executor.shutdownNow()
    }
}

/** Stops the session of a document when its last editor closes (if enabled in the settings). */
class QmdFileCloseListener(private val project: Project) : FileEditorManagerListener {
    override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
        if (QmdUtil.isQmd(file) && !source.isFileOpen(file)) {
            project.serviceIfCreated<QmdKernelService>()?.fileClosed(file)
        }
    }
}

/** Project SDK / module interpreter changes. */
class QmdRootsListener(private val project: Project) : ModuleRootListener {
    override fun rootsChanged(event: ModuleRootEvent) {
        val service = project.serviceIfCreated<QmdKernelService>() ?: return
        if (service.runningKernels().isEmpty()) return
        // resolve() needs a read action and must not run inside the roots-change write action
        ApplicationManager.getApplication().invokeLater({ if (!project.isDisposed) service.checkInterpreters() }, project.disposed)
    }
}

class QmdKernelException(message: String, cause: Throwable? = null) : Exception(message, cause)

object QmdInterpreter {
    /** The Python SDK of the file's module, else the project SDK, else `python` from PATH. */
    fun resolve(project: Project, file: VirtualFile): String? {
        QmdSettings.get().pythonOverride?.let { return File(it).absolutePath }
        val sdk: Sdk? = runReadActionBlocking {
            val module = ModuleUtilCore.findModuleForFile(file, project)
            module?.let { ModuleRootManager.getInstance(it).sdk } ?: ProjectRootManager.getInstance(project).projectSdk
        }
        sdk?.homePath?.let { home ->
            val f = File(home)
            if (f.isFile) return f.absolutePath
        }
        val names = if (SystemInfo.isWindows) listOf("python.exe", "py.exe") else listOf("python3", "python")
        for (name in names) {
            val found = QmdUtil.findOnPath(name)
                .firstOrNull { !it.path.contains("WindowsApps", ignoreCase = true) }
            if (found != null) return found.absolutePath
        }
        return null
    }

    fun describe(project: Project, file: VirtualFile): String = resolve(project, file) ?: "no interpreter"
}
