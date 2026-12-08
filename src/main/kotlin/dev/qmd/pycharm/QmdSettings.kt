package dev.qmd.pycharm

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import java.io.File

/** Execution engine of the chunk kernel. */
enum class QmdEngine(val id: String, val title: String) {
    AUTO("auto", "Automatic (Jupyter if ipykernel is installed)"),
    JUPYTER("jupyter", "Jupyter kernel (ipykernel)"),
    BUILTIN("builtin", "Built-in (plain Python)");

    override fun toString() = title
}

class QmdSettingsState : BaseState() {
    var engine by enum(QmdEngine.AUTO)
    /** Empty = the project interpreter. */
    var pythonPath by string("")
    /** Empty = auto-detect (PATH, QUARTO_PATH, default install locations). */
    var quartoPath by string("")
    /** Free the Python process (and its RAM/VRAM) when the last editor of a document closes. */
    var stopKernelOnClose by property(true)
}

/** Per-user settings (stored in the IDE config directory, never in the project). */
@Service(Service.Level.APP)
@State(name = "QmdEditorSettings", storages = [Storage("qmdEditor.xml")])
class QmdSettings : SimplePersistentStateComponent<QmdSettingsState>(QmdSettingsState()) {
    /** -Dqmd.engine wins (handy for tests / one-off overrides), then the settings page. */
    val engine: QmdEngine
        get() = System.getProperty("qmd.engine")?.let { p -> QmdEngine.entries.firstOrNull { it.id.equals(p, true) } }
            ?: state.engine

    val pythonOverride: String?
        get() = (System.getProperty("qmd.python") ?: state.pythonPath)?.trim()?.takeIf { it.isNotEmpty() && File(it).isFile }

    val quartoOverride: String?
        get() = (System.getProperty("qmd.quarto") ?: state.quartoPath)?.trim()?.takeIf { it.isNotEmpty() && File(it).isFile }

    val stopKernelOnClose: Boolean get() = state.stopKernelOnClose

    companion object {
        fun get(): QmdSettings = service()
    }
}

class QmdSettingsConfigurable : BoundConfigurable("QMD Editor") {
    override fun apply() {
        super.apply()
        // a new interpreter override: offer a restart to the sessions still running the old one
        ProjectManager.getInstance().openProjects.forEach { it.serviceIfCreated<QmdKernelService>()?.checkInterpreters() }
    }

    override fun createPanel(): DialogPanel {
        val s = QmdSettings.get().state
        return panel {
            group("Python Session") {
                row("Engine:") {
                    comboBox(QmdEngine.entries.toList())
                        .bindItem({ s.engine }, { s.engine = it ?: QmdEngine.AUTO })
                }
                row("Interpreter:") {
                    textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile().withTitle("Python Interpreter"))
                        .align(AlignX.FILL)
                        .bindText({ s.pythonPath ?: "" }, { s.pythonPath = it.trim() })
                        .comment("Leave empty to use the project interpreter (Settings | Python Interpreter).")
                }
                row {
                    checkBox("Stop the Python session when the document is closed")
                        .bindSelected({ s.stopKernelOnClose }, { s.stopKernelOnClose = it })
                        .comment("Frees memory held by large data or models. Variables are lost when the document is closed.")
                }
                row {
                    comment("Engine and interpreter changes apply to new sessions: use Restart in the editor toolbar.")
                }
            }
            group("Quarto") {
                row("Quarto CLI:") {
                    textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile().withTitle("Quarto Executable"))
                        .align(AlignX.FILL)
                        .bindText({ s.quartoPath ?: "" }, { s.quartoPath = it.trim() })
                        .comment("Leave empty to auto-detect. Currently found: ${QuartoCli.find() ?: "not found"}")
                }
            }
        }
    }
}
