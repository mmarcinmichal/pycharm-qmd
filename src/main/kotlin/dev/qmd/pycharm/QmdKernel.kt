package dev.qmd.pycharm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Callbacks are invoked on kernel reader threads, never on the EDT. */
interface QmdExecutionListener {
    fun started(executionCount: Int) {}
    fun stream(name: String, text: String) {}
    fun displayText(text: String) {}
    fun displayImage(png: ByteArray, dpi: Int) {}
    /** A pandas DataFrame / Series, already truncated by the kernel. */
    fun displayTable(table: QmdTable) {}
    /** Plotly figure JSON or an HTML fragment; [plotlyJs] is the local plotly.min.js of the interpreter. */
    fun displayHtml(kind: HtmlKind, content: String, plotlyJs: String?) {}
    fun error(text: String) {}
    /** IPython `clear_output()`: drop everything shown so far for this execution. */
    fun clear() {}
    /** status: ok | error | interrupted | skipped */
    fun done(status: String, durationMs: Long) {}
}

/** Result of one inline expression: the text Quarto would insert, or an error message. */
data class InlineResult(val ok: Boolean, val text: String)

/** A running `qmd_kernel.py` process with a persistent Python namespace. */
class QmdKernel(
    val python: String,
    val workDir: File,
    extraPythonPath: List<String>,
    private val onStateChanged: () -> Unit,
) {
    enum class State { STARTING, IDLE, BUSY, DEAD }

    @Volatile var state: State = State.STARTING
        private set
    @Volatile var pythonVersion: String? = null
        private set
    /** "jupyter" (ipykernel found in the interpreter) or "builtin". */
    @Volatile var engine: String? = null
        private set
    @Volatile var engineNote: String? = null
        private set
    /** Set when the document would now get a different interpreter (project SDK / settings changed). */
    @Volatile var newerInterpreter: String? = null

    /** Asked (on a reader thread) when user code calls input(); returns null when cancelled. */
    @Volatile var inputHandler: ((prompt: String) -> String?)? = null

    private val process: Process
    private val stdin: BufferedWriter
    private val listeners = ConcurrentHashMap<String, QmdExecutionListener>()
    private val evaluations = ConcurrentHashMap<String, (List<InlineResult>) -> Unit>()
    private val pending = ConcurrentLinkedDeque<String>()
    private val finished = ConcurrentLinkedDeque<String>()
    private val ids = AtomicLong()
    private val stderrTail = StringBuilder()

    init {
        val scriptDir = QmdKernelScripts.ensureExtracted()
        val pb = ProcessBuilder(python, "-u", File(scriptDir, "qmd_kernel.py").absolutePath)
            .directory(workDir)
        val env = pb.environment()
        env["PYTHONIOENCODING"] = "utf-8"
        env["PYTHONUNBUFFERED"] = "1"
        env.remove("MPLBACKEND")
        // lets qmd_display pick the plotly_dark template under a dark IDE theme
        env["QMD_DARK"] = if (com.intellij.ui.JBColor.isBright()) "0" else "1"
        // auto | jupyter | builtin, from Settings | Tools | QMD Editor (or -Dqmd.engine)
        env["QMD_ENGINE"] = QmdSettings.get().engine.id
        val pyPath = (extraPythonPath + listOfNotNull(env["PYTHONPATH"])).filter { it.isNotBlank() }
        if (pyPath.isNotEmpty()) env["PYTHONPATH"] = pyPath.joinToString(File.pathSeparator)
        // Make venv / conda environments work without activation (DLL lookup on Windows).
        val pyDir = File(python).absoluteFile.parentFile
        if (pyDir != null) {
            val extra = listOf(pyDir, File(pyDir, "Scripts"), File(pyDir, "Library/bin"), File(pyDir, "bin"))
                .filter { it.isDirectory }.map { it.path }
            val pathKey = env.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
            env[pathKey] = (extra + listOfNotNull(env[pathKey])).joinToString(File.pathSeparator)
        }
        process = pb.start()
        stdin = process.outputStream.bufferedWriter(StandardCharsets.UTF_8)
        startDaemon("qmd-kernel-stdout") { readProtocol() }
        startDaemon("qmd-kernel-stderr") { readStderr() }
    }

    val isAlive: Boolean get() = state != State.DEAD && process.isAlive
    val isBusy: Boolean get() = pending.isNotEmpty()
    val queuedCount: Int get() = pending.size

    /**
     * Queues [code]. Executions sharing a [batch] id (Run All / Run Above) are skipped by the kernel
     * after the first error, like `quarto render`.
     */
    fun execute(code: String, filename: String, lineOffset: Int, listener: QmdExecutionListener, batch: String? = null) {
        val id = "e" + ids.incrementAndGet()
        if (!isAlive) {
            listener.error("Python kernel is not running.\n")
            listener.done("error", 0)
            return
        }
        listeners[id] = listener
        pending.add(id)
        if (state == State.IDLE) setState(State.BUSY)
        val msg = JsonObject().apply {
            addProperty("type", "execute")
            addProperty("id", id)
            addProperty("code", code)
            addProperty("filename", filename)
            addProperty("line_offset", lineOffset)
            if (batch != null) addProperty("batch", batch)
        }
        send(msg)
    }

    /**
     * Evaluates inline `{python} expr` expressions in the session namespace. The request is queued behind running
     * chunks, so the values reflect their results. [callback] runs on a reader thread.
     */
    fun evaluate(expressions: List<String>, callback: (List<InlineResult>) -> Unit) {
        if (!isAlive || expressions.isEmpty()) return
        val id = "v" + ids.incrementAndGet()
        evaluations[id] = callback
        send(JsonObject().apply {
            addProperty("type", "evaluate")
            addProperty("id", id)
            add("expressions", com.google.gson.JsonArray().apply { expressions.forEach { add(it) } })
        })
    }

    fun interrupt() {
        send(JsonObject().apply { addProperty("type", "interrupt") })
    }

    fun shutdown() {
        if (process.isAlive) {
            try {
                send(JsonObject().apply { addProperty("type", "shutdown") })
            } catch (_: Exception) {
            }
            startDaemon("qmd-kernel-shutdown") {
                if (!process.waitFor(1500, TimeUnit.MILLISECONDS)) kill()
            }
        }
        failAll("Kernel was shut down.\n")
        setState(State.DEAD)
    }

    fun kill() {
        try {
            process.descendants().forEach { it.destroyForcibly() }
        } catch (_: Exception) {
        }
        process.destroyForcibly()
    }

    private fun send(msg: JsonObject) {
        try {
            synchronized(stdin) {
                stdin.write(msg.toString())
                stdin.write("\n")
                stdin.flush()
            }
        } catch (e: IOException) {
            LOG.info("qmd kernel write failed", e)
            onExit()
        }
    }

    private fun setState(s: State) {
        if (state == s) return
        if (state == State.DEAD) return
        state = s
        onStateChanged()
    }

    private fun readProtocol() {
        try {
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    try {
                        handle(line)
                    } catch (e: Exception) {
                        LOG.warn("qmd kernel: cannot handle message", e)
                    }
                }
            }
        } catch (_: IOException) {
        }
        onExit()
    }

    private fun onExit() {
        if (state == State.DEAD) return
        val code = try {
            if (process.waitFor(500, TimeUnit.MILLISECONDS)) process.exitValue().toString() else "?"
        } catch (_: Exception) {
            "?"
        }
        val tail = synchronized(stderrTail) { stderrTail.toString().trim() }
        failAll("Python kernel exited (exit code $code).\n" + if (tail.isNotEmpty()) "\n$tail\n" else "")
        state = State.DEAD
        onStateChanged()
    }

    private fun readStderr() {
        try {
            process.errorStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    synchronized(stderrTail) {
                        stderrTail.append(line).append('\n')
                        if (stderrTail.length > 8000) stderrTail.delete(0, stderrTail.length - 8000)
                    }
                    val current = pending.peekFirst()
                    if (current != null) listeners[current]?.stream("stderr", line + "\n")
                    else LOG.info("qmd kernel: $line")
                }
            }
        } catch (_: IOException) {
        }
    }

    private fun failAll(message: String) {
        while (true) {
            val id = pending.pollFirst() ?: break
            val l = listeners.remove(id) ?: continue
            l.error(message)
            l.done("error", 0)
        }
    }

    private fun handle(line: String) {
        if (line.isBlank()) return
        val obj = JsonParser.parseString(line).asJsonObject
        val type = obj.str("type")
        val id = obj.str("id")
        val listener = id?.let { listeners[it] }
        when (type) {
            "ready" -> {
                pythonVersion = obj.str("python")
                engine = obj.str("engine") ?: "builtin"
                engineNote = obj.str("fallback_reason")
                setState(if (pending.isEmpty()) State.IDLE else State.BUSY)
            }
            "started" -> {
                // Forget listeners of executions finished long ago (late output is still accepted for the last one).
                while (finished.size > 1) finished.pollFirst()?.let { listeners.remove(it) }
                setState(State.BUSY)
                listener?.started(obj.int("execution_count"))
            }
            "stream" -> listener?.stream(obj.str("name") ?: "stdout", obj.str("text") ?: "")
            "display" -> when (obj.str("mime")) {
                "image/png" -> {
                    val bytes = Base64.getDecoder().decode(obj.str("data") ?: "")
                    listener?.displayImage(bytes, obj.int("dpi").takeIf { it > 0 } ?: 100)
                }
                TABLE_MIME -> {
                    val data = obj.get("data")
                    val table = if (data != null && data.isJsonObject) QmdTable.fromJson(data.asJsonObject) else null
                    if (table != null) listener?.displayTable(table)
                }
                PLOTLY_MIME -> {
                    val data = obj.get("data")
                    // built-in engine sends the JSON as a string, Jupyter as an object
                    val json = if (data != null && data.isJsonPrimitive) data.asString else data?.toString() ?: "{}"
                    listener?.displayHtml(HtmlKind.PLOTLY, json, obj.str("plotlyjs"))
                }
                "text/html" -> listener?.displayHtml(HtmlKind.HTML, obj.str("data") ?: "", null)
                else -> listener?.displayText(obj.str("data") ?: "")
            }
            "error" -> listener?.error(obj.str("traceback") ?: (obj.str("ename") ?: "Error"))
            "clear" -> listener?.clear()
            "evaluated" -> {
                val results = obj.getAsJsonArray("results")?.map {
                    val r = it.asJsonObject
                    InlineResult(r.get("ok")?.asBoolean == true, r.get("text")?.asString ?: "")
                } ?: emptyList()
                id?.let { evaluations.remove(it) }?.invoke(results)
            }
            "done" -> {
                if (id != null) {
                    pending.remove(id)
                    finished.add(id)
                }
                listener?.done(obj.str("status") ?: "ok", obj.int("duration_ms").toLong())
                if (pending.isEmpty()) setState(State.IDLE)
            }
            "input_request" -> {
                val answer = try {
                    inputHandler?.invoke(obj.str("prompt") ?: "")
                } catch (e: Exception) {
                    LOG.warn(e)
                    null
                }
                send(JsonObject().apply {
                    addProperty("type", "input_reply")
                    addProperty("value", answer ?: "")
                    addProperty("cancelled", answer == null)
                })
            }
        }
    }

    private fun JsonObject.str(key: String): String? = get(key)?.takeIf { !it.isJsonNull }?.asString
    private fun JsonObject.int(key: String): Int = get(key)?.takeIf { !it.isJsonNull }?.asInt ?: 0

    companion object {
        private fun startDaemon(name: String, body: () -> Unit) {
            Thread(body, name).apply { isDaemon = true }.start()
        }

        private val LOG = logger<QmdKernel>()
        const val TABLE_MIME = "application/vnd.qmd.table+json"
        const val PLOTLY_MIME = "application/vnd.plotly.v1+json"
    }
}

/** Copies the bundled kernel scripts to the IDE system directory. */
object QmdKernelScripts {
    private val FILES = listOf("qmd_kernel.py", "qmd_mpl_backend.py", "qmd_display.py")

    @Synchronized
    fun ensureExtracted(): File {
        val dir = File(PathManager.getSystemPath(), "qmd-kernel")
        dir.mkdirs()
        for (name in FILES) {
            val bytes = QmdKernelScripts::class.java.getResourceAsStream("/qmd/$name")?.use { it.readBytes() }
                ?: error("Missing bundled resource /qmd/$name")
            val target = File(dir, name)
            if (!target.isFile || !target.readBytes().contentEquals(bytes)) target.writeBytes(bytes)
        }
        return dir
    }
}
