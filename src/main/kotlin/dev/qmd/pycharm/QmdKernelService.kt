package dev.qmd.pycharm

import com.intellij.execution.configurations.PathEnvironmentVariableUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.messages.Topic
import java.io.File

fun interface QmdKernelStateListener {
    fun kernelStateChanged(filePath: String)

    companion object {
        @JvmField
        val TOPIC: Topic<QmdKernelStateListener> = Topic.create("qmd kernel state", QmdKernelStateListener::class.java)
    }
}

/** One kernel per .qmd file, like a notebook. Kernels die with the project. */
@Service(Service.Level.PROJECT)
class QmdKernelService(private val project: Project) : Disposable {
    private val kernels = HashMap<String, QmdKernel>()

    @Synchronized
    fun kernelFor(file: VirtualFile): QmdKernel? = kernels[file.path]?.takeIf { it.isAlive }

    /** Returns a live kernel for [file], starting one if needed. Throws [QmdKernelException] when no Python is found. */
    @Synchronized
    fun getOrStart(file: VirtualFile): QmdKernel {
        kernels[file.path]?.let { if (it.isAlive) return it else kernels.remove(file.path) }
        val python = QmdInterpreter.resolve(project, file)
            ?: throw QmdKernelException(
                "No Python interpreter found.\nConfigure one in Settings | Project | Python Interpreter."
            )
        val workDir = listOfNotNull(file.parent?.path, project.basePath, System.getProperty("user.home"))
            .map(::File).first { it.isDirectory }
        val path = file.path
        val kernel = try {
            QmdKernel(python, workDir, listOfNotNull(project.basePath)) { fireChanged(path) }
        } catch (e: Exception) {
            throw QmdKernelException("Cannot start Python ($python):\n${e.message}", e)
        }
        kernel.inputHandler = { prompt -> askForInput(prompt) }
        kernels[path] = kernel
        fireChanged(path)
        return kernel
    }

    fun restart(file: VirtualFile) {
        shutdown(file)
        getOrStart(file)
    }

    fun shutdown(file: VirtualFile) {
        val k = synchronized(this) { kernels.remove(file.path) }
        k?.shutdown()
        fireChanged(file.path)
    }

    fun interrupt(file: VirtualFile) {
        kernelFor(file)?.interrupt()
    }

    private fun fireChanged(path: String) {
        if (project.isDisposed) return
        ApplicationManager.getApplication().invokeLater({
            if (!project.isDisposed) project.messageBus.syncPublisher(QmdKernelStateListener.TOPIC).kernelStateChanged(path)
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

    override fun dispose() {
        val all = synchronized(this) { kernels.values.toList().also { kernels.clear() } }
        all.forEach { it.shutdown() }
    }
}

class QmdKernelException(message: String, cause: Throwable? = null) : Exception(message, cause)

object QmdInterpreter {
    /** The Python SDK of the file's module, else the project SDK, else `python` from PATH. */
    fun resolve(project: Project, file: VirtualFile): String? {
        System.getProperty("qmd.python")?.let(::File)?.takeIf { it.isFile }?.let { return it.absolutePath }
        val sdk: Sdk? = runReadAction {
            val module = ModuleUtilCore.findModuleForFile(file, project)
            module?.let { ModuleRootManager.getInstance(it).sdk } ?: ProjectRootManager.getInstance(project).projectSdk
        }
        sdk?.homePath?.let { home ->
            val f = File(home)
            if (f.isFile) return f.absolutePath
        }
        val names = if (SystemInfo.isWindows) listOf("python.exe", "py.exe") else listOf("python3", "python")
        for (name in names) {
            val found = PathEnvironmentVariableUtil.findAllExeFilesInPath(name)
                .firstOrNull { !it.path.contains("WindowsApps", ignoreCase = true) }
            if (found != null) return found.absolutePath
        }
        return null
    }

    fun describe(project: Project, file: VirtualFile): String = resolve(project, file) ?: "no interpreter"
}
