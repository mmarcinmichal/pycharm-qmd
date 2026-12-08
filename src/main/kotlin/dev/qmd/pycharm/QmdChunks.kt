package dev.qmd.pycharm

import com.intellij.openapi.editor.Document
import com.intellij.openapi.vfs.VirtualFile
import java.io.File

object QmdUtil {
    fun isQmd(file: VirtualFile?): Boolean = file != null && file.extension.equals("qmd", ignoreCase = true)

    /** Removes the common leading indentation of all non-blank lines. */
    fun dedent(text: String): String {
        val lines = text.split("\n")
        val indent = lines.filter { it.isNotBlank() }.minOfOrNull { l -> l.length - l.trimStart().length } ?: 0
        if (indent == 0) return text
        return lines.joinToString("\n") { if (it.length >= indent) it.substring(indent) else it.trimStart() }
    }

    /** All files called [name] in the PATH directories, in PATH order. */
    fun findOnPath(name: String): List<File> {
        val path = System.getenv("PATH") ?: System.getenv("Path") ?: return emptyList()
        return path.split(File.pathSeparatorChar)
            .filter { it.isNotBlank() }
            .map { File(it.trim().removeSurrounding("\""), name) }
            .filter { it.isFile }
    }
}

/**
 * One executable code chunk, e.g.
 * ```{python}
 * #| label: fig-x
 * print(1)
 * ```
 * Lines are 0-based document lines; [endOffset] is the end of the closing fence line.
 */
data class QmdChunk(
    val language: String,
    val options: String,
    val startLine: Int,
    val endLine: Int,
    val startOffset: Int,
    val endOffset: Int,
    val codeStartLine: Int,
    val code: String,
    val closed: Boolean,
) {
    val isPython: Boolean get() = language.equals("python", true) || language.equals("py", true) || language.equals("python3", true)

    /** `#| eval: false` (Quarto) or `{python eval=FALSE}` (knitr style). */
    val evalDisabled: Boolean
        get() = EVAL_FALSE_HEADER.containsMatchIn(options) ||
            code.lineSequence().takeWhile { it.trimStart().startsWith("#|") }.any { EVAL_FALSE_YAML.containsMatchIn(it) }

    val label: String get() = "chunk at line ${startLine + 1}"

    private companion object {
        val EVAL_FALSE_HEADER = Regex("""\beval\s*=\s*(FALSE|False|false|F)\b""")
        val EVAL_FALSE_YAML = Regex("""^\s*#\|\s*eval\s*:\s*(false|no|off)\s*(#.*)?$""", RegexOption.IGNORE_CASE)
    }
}

/** An inline expression; [start]..[end] covers the whole code span including the backticks. */
data class QmdInlineExpr(val start: Int, val end: Int, val expression: String)

object QmdChunkParser {
    /** CommonMark: a fence may be indented by at most 3 spaces (4+ is an indented code block). */
    private val FENCE = Regex("""^( {0,3})(`{3,}|~{3,})(.*)$""")
    private val EXEC_INFO = Regex("""^\s*\{\s*([A-Za-z][\w+-]*)\s*,?([^}]*)}\s*$""")

    fun parse(document: Document): List<QmdChunk> = parse(document.charsSequence)

    /** @param nonProse receives the offset ranges of the front matter and of every fenced block (executable or not). */
    fun parse(text: CharSequence, nonProse: MutableList<IntRange>? = null): List<QmdChunk> {
        val lineStarts = ArrayList<Int>()
        lineStarts.add(0)
        for (i in text.indices) if (text[i] == '\n') lineStarts.add(i + 1)
        val lineCount = lineStarts.size
        fun lineEnd(line: Int): Int {
            val next = if (line + 1 < lineCount) lineStarts[line + 1] - 1 else text.length
            return if (next > lineStarts[line] && text[next - 1] == '\r') next - 1 else next
        }
        fun lineText(line: Int) = text.subSequence(lineStarts[line], lineEnd(line)).toString()

        val chunks = ArrayList<QmdChunk>()
        var line = 0
        val hasFrontMatter = lineCount > 0 && lineText(0).trim() == "---"
        if (hasFrontMatter) {
            line = 1
            while (line < lineCount && lineText(line).trim() != "---" && lineText(line).trim() != "...") line++
            nonProse?.add(0..lineEnd(line.coerceAtMost(lineCount - 1)))
            line++
        }
        while (line < lineCount) {
            val m = FENCE.matchEntire(lineText(line))
            if (m == null) { line++; continue }
            val indent = m.groupValues[1].length
            val fence = m.groupValues[2]
            val info = m.groupValues[3]
            if (fence[0] == '`' && info.contains('`')) { line++; continue } // inline code, not a fence
            // find the closing fence
            var close = line + 1
            while (close < lineCount) {
                val t = lineText(close).trim()
                if (t.length >= fence.length && t.all { it == fence[0] }) break
                close++
            }
            val closed = close < lineCount
            nonProse?.add(lineStarts[line]..lineEnd(if (closed) close else lineCount - 1))
            val exec = EXEC_INFO.matchEntire(info)
            if (exec != null) {
                val codeLines = (line + 1 until (if (closed) close else lineCount)).map { lineText(it) }
                var code = codeLines.joinToString("\n")
                if (indent > 0) code = QmdUtil.dedent(code)
                val endLine = if (closed) close else lineCount - 1
                chunks += QmdChunk(
                    language = exec.groupValues[1],
                    options = exec.groupValues[2].trim(),
                    startLine = line,
                    endLine = endLine,
                    startOffset = lineStarts[line] + indent,
                    endOffset = lineEnd(endLine),
                    codeStartLine = line + 1,
                    code = code,
                    closed = closed,
                )
            }
            line = close + 1
        }
        return chunks
    }

    /** `` `{python} expr` `` in the prose (not inside code blocks or the front matter). */
    fun inlineExpressions(text: CharSequence): List<QmdInlineExpr> {
        val nonProse = ArrayList<IntRange>()
        parse(text, nonProse)
        return INLINE.findAll(text)
            .filter { m -> nonProse.none { m.range.first in it } }
            .map { m -> QmdInlineExpr(m.range.first, m.range.last + 1, m.groupValues[1].trim()) }
            .filter { it.expression.isNotEmpty() }
            .toList()
    }

    private val INLINE = Regex("""(?<!`)`\{python\}[ \t]+([^`\n]+)`(?!`)""")

    fun chunkAtLine(document: Document, line: Int): QmdChunk? =
        parse(document).firstOrNull { line in it.startLine..it.endLine }

    fun chunkStartingAt(document: Document, line: Int): QmdChunk? =
        parse(document).firstOrNull { it.startLine == line }
}
