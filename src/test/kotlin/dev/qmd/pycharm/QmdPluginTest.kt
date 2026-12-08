package dev.qmd.pycharm

import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil

class QmdPluginTest : BasePlatformTestCase() {

    private val doc = """
        ---
        title: "Test"
        jupyter: python3
        ---

        # Intro

        ```{python}
        #| label: setup
        x = 20
        print("hello", x)
        ```

        Some prose with `inline` code.

        ```{r}
        summary(cars)
        ```

        ````markdown
        ```{python}
        this_is_not_a_chunk()
        ```
        ````

        ```{python}
        #| eval: false
        raise RuntimeError("skipped by Run All")
        ```

        ```{python}
        y = x + 1
        y * 2
        ```

        ```{python}
        def boom():
            return 1 / 0
        boom()
        ```

        ```{python}
        import matplotlib.pyplot as plt
        plt.plot([1, 2, 3])
        plt.show()
        ```
    """.trimIndent()

    fun testFileTypeIsMarkdown() {
        val file = myFixture.configureByText("doc.qmd", doc)
        assertEquals("Markdown", file.fileType.name)
    }

    fun testChunkParser() {
        val chunks = QmdChunkParser.parse(doc)
        assertEquals(listOf("python", "r", "python", "python", "python", "python"), chunks.map { it.language })
        assertEquals("#| label: setup\nx = 20\nprint(\"hello\", x)", chunks[0].code)
        assertEquals(7, chunks[0].startLine)
        assertEquals(8, chunks[0].codeStartLine)
        assertTrue(chunks[2].evalDisabled)
        assertTrue(QmdChunkParser.parse("```{python}\n#| eval: no\n1\n```").single().evalDisabled)
        assertTrue(QmdChunkParser.parse("    ```{python}\n    1\n    ```").isEmpty()) // indented code block, not a fence
        assertFalse(chunks[3].evalDisabled)
        assertTrue(chunks.all { it.closed })
    }

    fun testGutterIcons() {
        myFixture.configureByText("doc.qmd", doc)
        val gutters = myFixture.findAllGutters()
        val run = gutters.count { it.tooltipText?.startsWith("Run chunk") == true }
        val above = gutters.count { it.tooltipText?.startsWith("Run all chunks above") == true }
        val desc = gutters.map { it.tooltipText }.toString()
        assertEquals(desc, 5, run)
        assertEquals(desc, 5, above)
    }

    fun testNoGuttersInPlainMarkdown() {
        myFixture.configureByText("doc.md", doc)
        assertTrue(myFixture.findAllGutters().none { it.tooltipText?.startsWith("Run chunk") == true })
    }

    fun testPythonInjectedIntoChunks() {
        val file = myFixture.configureByText("doc.qmd", doc)
        val offset = doc.indexOf("y = x + 1")
        val injected = InjectedLanguageManager.getInstance(project).findInjectedElementAt(file, offset)
        assertNotNull("Python must be injected into {python} fences", injected)
        assertEquals("Python", injected!!.language.id)
    }

    fun testRunAllEndToEndJupyter() = runAllScenario("jupyter")

    fun testRunAllEndToEndBuiltin() = runAllScenario("builtin")

    private fun runAllScenario(engine: String) {
        System.setProperty("qmd.engine", engine)
        try {
            myFixture.configureByText("doc.qmd", doc)
            val editor = myFixture.editor
            QmdCommands.runAll(project, editor)
            val outputs = waitForOutputs(editor.document)
            assertEquals(engine, project.getService(QmdKernelService::class.java).kernelFor(myFixture.file.virtualFile)?.engine)

            // eval:false chunk and {r} are not part of Run All -> 4 python chunks
            assertEquals(4, outputs.size)
            val (first, second, third, fourth) = outputs
            assertEquals(ChunkStatus.OK, first.status)
            assertEquals("hello 20", first.plainText().trim())

            assertEquals(ChunkStatus.OK, second.status)
            assertEquals("42", second.plainText().trim())

            assertEquals(ChunkStatus.ERROR, third.status)
            val tb = third.plainText()
            assertTrue(tb, tb.contains("ZeroDivisionError"))
            // traceback points at real document lines (1-based): `return 1 / 0` line
            val zeroLine = doc.lines().indexOfFirst { it.contains("return 1 / 0") } + 1
            assertTrue(tb, tb.contains("line $zeroLine"))

            // stop on error: the chunk after the failing one is skipped
            assertEquals(ChunkStatus.SKIPPED, fourth.status)

            // running the figure chunk on its own works and keeps the session
            val figChunk = QmdChunkParser.parse(editor.document).last()
            QmdCommands.runChunks(project, editor, listOf(figChunk), respectEval = false)
            val after = waitForOutputs(editor.document)
            val fig = after.last()
            assertEquals(ChunkStatus.OK, fig.status)
            assertTrue("matplotlib figure expected", fig.items.any { it is OutputItem.Image })

            // inlays are really in the editor
            val inlays = editor.inlayModel.getBlockElementsInRange(0, editor.document.textLength)
                .filter { it.renderer is QmdOutputRenderer }
            assertEquals(4, inlays.size)
            inlays.forEach { assertTrue(it.heightInPixels > 0) }
            renderToPng(editor, inlays, "build/qmd-render-$engine.png")

            QmdCommands.clearOutputs(editor)
            assertEquals(0, QmdOutputManager.outputs(editor.document).size)
        } finally {
            System.clearProperty("qmd.engine")
        }
    }

    private fun renderToPng(editor: com.intellij.openapi.editor.Editor, inlays: List<com.intellij.openapi.editor.Inlay<*>>, path: String) {
        val w = inlays.maxOf { it.widthInPixels }
        val total = inlays.sumOf { it.heightInPixels }
        val img = java.awt.image.BufferedImage(w, total, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = editor.colorsScheme.defaultBackground
        g.fillRect(0, 0, w, total)
        var y = 0
        for (inlay in inlays) {
            inlay.renderer.paint(inlay, g as java.awt.Graphics, java.awt.Rectangle(0, y, inlay.widthInPixels, inlay.heightInPixels), com.intellij.openapi.editor.markup.TextAttributes())
            y += inlay.heightInPixels
        }
        g.dispose()
        javax.imageio.ImageIO.write(img, "png", java.io.File(System.getProperty("user.dir"), path))
    }

    fun testRunSelectionUsesSameSession() {
        myFixture.configureByText("doc.qmd", doc)
        val editor = myFixture.editor
        val chunk = QmdChunkParser.parse(editor.document)[0]
        QmdCommands.runChunks(project, editor, listOf(chunk), respectEval = false)
        waitForOutputs(editor.document)
        val start = doc.indexOf("x = 20")
        editor.selectionModel.setSelection(start, start + "x = 20".length)
        QmdCommands.clearOutputs(editor)
        val lineStart = doc.indexOf("print(\"hello\", x)")
        editor.selectionModel.setSelection(lineStart, lineStart + "print(\"hello\", x)".length)
        QmdCommands.runSelectionOrLine(project, editor)
        val outs = waitForOutputs(editor.document)
        assertEquals("hello 20", outs.single().plainText().trim())
    }

    private fun waitForOutputs(document: com.intellij.openapi.editor.Document): List<ChunkOutput> {
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            UIUtil.dispatchAllInvocationEvents()
            val outs = QmdOutputManager.outputs(document)
            if (outs.isNotEmpty() && outs.all { it.status != ChunkStatus.QUEUED && it.status != ChunkStatus.RUNNING }) {
                return outs
            }
            Thread.sleep(50)
        }
        fail("Timed out; outputs: " + QmdOutputManager.outputs(document).map { it.status to it.plainText() })
        error("unreachable")
    }

    // ------------------------------------------------------------------ v0.3: tables, Plotly, HTML

    private val richDoc = """
        ```{python}
        import pandas as pd, numpy as np
        df = pd.DataFrame({"id": np.arange(100), "value": np.linspace(0, 1, 100), "name": ["row %d" % i for i in range(100)]})
        df
        ```

        ```{python}
        df.describe().loc[["mean", "max"]]
        ```

        ```{python}
        df.head(3).style.highlight_max(subset=["value"])
        ```
    """.trimIndent()

    fun testPandasTablesJupyter() = tablesScenario("jupyter")

    fun testPandasTablesBuiltin() = tablesScenario("builtin")

    private fun tablesScenario(engine: String) {
        System.setProperty("qmd.engine", engine)
        try {
            myFixture.configureByText("rich.qmd", richDoc)
            val editor = myFixture.editor
            QmdCommands.runAll(project, editor)
            val outs = waitForOutputs(editor.document)
            assertEquals(outs.map { it.status to it.plainText() }.toString(), listOf(ChunkStatus.OK, ChunkStatus.OK, ChunkStatus.OK), outs.map { it.status })

            val big = outs[0].items.single() as OutputItem.Table
            assertEquals(100, big.table.totalRows)
            assertEquals(listOf("id", "value", "name"), big.table.columns)
            assertEquals(listOf(true, true, false), big.table.numeric)
            assertTrue("truncated with an ellipsis row", big.table.ellipsisRow > 0 && big.table.rows.size < 100)
            assertEquals(listOf("99", "99", "1.000000", "row 99"), big.table.rows.last())
            assertEquals(10, big.table.rows.size) // pandas display.min_rows

            val small = outs[1].items.single() as OutputItem.Table
            assertEquals(listOf("mean", "max"), small.table.rows.map { it[0] })

            // pandas Styler has no plain table form -> HTML output (an inline browser in the IDE)
            val styler = outs[2].items.single() as OutputItem.Html
            assertEquals(HtmlKind.HTML, styler.kind)
            assertTrue(styler.content.contains("<table"))

            assertTrue(outs[0].plainText().startsWith("\tid\tvalue\tname"))
            val inlays = editor.inlayModel.getBlockElementsInRange(0, editor.document.textLength)
                .filter { it.renderer is QmdOutputRenderer }
            renderToPng(editor, inlays, "build/qmd-render-tables-$engine.png")
        } finally {
            System.clearProperty("qmd.engine")
        }
    }

    /** Needs an interpreter with plotly: QMD_TEST_PYTHON=<venv>/python (skipped otherwise). */
    fun testPlotlyFigureBothEngines() {
        val python = System.getenv("QMD_TEST_PYTHON")?.takeIf { java.io.File(it).isFile } ?: return
        System.setProperty("qmd.python", python)
        try {
            for (engine in listOf("jupyter", "builtin")) {
                System.setProperty("qmd.engine", engine)
                project.getService(QmdKernelService::class.java).shutdownAll()
                myFixture.configureByText("plot-$engine.qmd", """
                    ```{python}
                    import plotly.express as px
                    fig = px.scatter(x=[1, 2, 3], y=[3, 1, 2], title="t", height=300)
                    fig.show()
                    print("after show")
                    ```
                """.trimIndent())
                val editor = myFixture.editor
                QmdCommands.runAll(project, editor)
                val out = waitForOutputs(editor.document).single()
                assertEquals(engine + ": " + out.plainText(), ChunkStatus.OK, out.status)
                val fig = out.items.filterIsInstance<OutputItem.Html>().single()
                assertEquals(HtmlKind.PLOTLY, fig.kind)
                assertTrue(engine, fig.content.contains("\"scatter\""))
                assertTrue(engine + ": " + fig.plotlyJs, fig.plotlyJs!!.endsWith("plotly.min.js") && java.io.File(fig.plotlyJs).isFile)
                assertTrue(out.items.last() is OutputItem.Text) // print after fig.show() keeps its order

                val page = QmdHtmlOutput.buildPage(listOf(fig), editor, autoHeight = false, title = "t")
                assertTrue(page.contains("Plotly.newPlot"))
                assertTrue(page.contains(java.io.File(fig.plotlyJs).toURI().toString()))
                assertTrue(page.contains("height:300px"))
                if (engine == "builtin") {
                    val inlays = editor.inlayModel.getBlockElementsInRange(0, editor.document.textLength)
                        .filter { it.renderer is QmdOutputRenderer }
                    renderToPng(editor, inlays, "build/qmd-render-plotly-fallback.png")
                }
            }
        } finally {
            System.clearProperty("qmd.python")
            System.clearProperty("qmd.engine")
        }
    }

    fun testSegmentsSplitAroundHtml() {
        val out = ChunkOutput("x")
        out.append(OutputKind.STDOUT, "a\n")
        out.items += OutputItem.Html(HtmlKind.PLOTLY, "{}", null)
        out.append(OutputKind.STDOUT, "b\n")
        val segs = out.segments(htmlAsComponent = true)
        assertEquals(3, segs.size)
        assertTrue((segs[0] as OutputSegment.Painted).first)
        assertTrue(segs[1] is OutputSegment.Html)
        assertFalse((segs[2] as OutputSegment.Painted).first)
        // html first: a header-only painted segment comes before it
        val out2 = ChunkOutput("y").apply { items += OutputItem.Html(HtmlKind.HTML, "<b>x</b>", null) }
        val segs2 = out2.segments(true)
        assertEquals(listOf(true, false), segs2.map { it is OutputSegment.Painted })
        // without JCEF everything is painted in one segment
        assertEquals(1, out.segments(htmlAsComponent = false).size)
        // no plotly.js in the interpreter -> a message, never a network (CDN) fallback
        val page = QmdHtmlOutput.buildPage(listOf(OutputItem.Html(HtmlKind.PLOTLY, "{}", null)), null, false, "t")
        assertFalse(page, page.contains("http"))
        assertTrue(page.contains("plotly.min.js was not found"))
    }

    // ------------------------------------------------------------------ inline expressions

    private val inlineDoc = """
        ---
        title: "`{python} not_in_front_matter`"
        ---

        ```{python}
        #| echo: false
        miasto = "Warszawa"
        wynik = 42
        lista = [1, "a"]
        ```

        Obliczony wynik dla miasta **`{python} miasto`** to `{python} wynik`.
        Brutto: `{python} round(wynik * 1.23, 2)`, błąd: `{python} nie_ma`, lista: `{python} lista`.

        ````markdown
        Example only: `{python} not_evaluated`
        ````
    """.trimIndent()

    fun testInlineExpressionParser() {
        val exprs = QmdChunkParser.inlineExpressions(inlineDoc)
        assertEquals(listOf("miasto", "wynik", "round(wynik * 1.23, 2)", "nie_ma", "lista"), exprs.map { it.expression })
        val first = exprs[0]
        assertEquals("`{python} miasto`", inlineDoc.substring(first.start, first.end))
        assertTrue(QmdChunkParser.inlineExpressions("plain `code` and ```{python}``` and `{r} x`").isEmpty())
    }

    fun testInlineValuesJupyter() = inlineScenario("jupyter")

    fun testInlineValuesBuiltin() = inlineScenario("builtin")

    private fun inlineScenario(engine: String) {
        System.setProperty("qmd.engine", engine)
        try {
            myFixture.configureByText("inline.qmd", inlineDoc)
            val editor = myFixture.editor
            val doc = editor.document
            QmdCommands.runAll(project, editor)
            waitForOutputs(doc)
            val deadline = System.currentTimeMillis() + 30_000
            while (QmdInlineValues.values(doc).size < 5 && System.currentTimeMillis() < deadline) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                Thread.sleep(50)
            }
            val values = QmdInlineValues.values(doc)
            assertEquals(engine, listOf("miasto", "wynik", "round(wynik * 1.23, 2)", "nie_ma", "lista"), values.map { it.first })
            // Quarto's rule: strings as they are, everything else repr()
            assertEquals("[1, 'a']", values[4].second.text)
            assertEquals(listOf("Warszawa", "42", "51.66"), values.take(3).map { it.second.text })
            assertTrue(values.take(3).all { it.second.ok })
            assertFalse(values[3].second.ok)
            assertTrue(values[3].second.text, values[3].second.text.contains("NameError"))

            // inline inlays are in the editor, right after each expression
            val inlays = editor.inlayModel.getInlineElementsInRange(0, doc.textLength)
                .filter { it.renderer is QmdInlineValueRenderer }
            assertEquals(5, inlays.size)
            val firstEnd = inlineDoc.indexOf("`{python} miasto`") + "`{python} miasto`".length
            assertEquals(firstEnd, inlays.minOf { it.offset })
            if (engine == "builtin") renderInlineToPng(editor, inlays, "build/qmd-render-inline.png")

            // editing an expression drops its stale value, the others stay
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                val at = doc.text.indexOf("{python} wynik`") + "{python} wynik".length
                doc.insertString(at, " + 1")
            }
            assertEquals(listOf("miasto", "round(wynik * 1.23, 2)", "nie_ma", "lista"), QmdInlineValues.values(doc).map { it.first })

            // a restart clears every value (the session lost its variables)
            QmdCommands.restart(project, myFixture.file.virtualFile)
            assertTrue(QmdInlineValues.values(doc).isEmpty())
        } finally {
            System.clearProperty("qmd.engine")
        }
    }

    private fun renderInlineToPng(editor: com.intellij.openapi.editor.Editor, inlays: List<com.intellij.openapi.editor.Inlay<*>>, path: String) {
        val gap = 12
        val w = inlays.sumOf { it.widthInPixels + gap }
        val h = editor.lineHeight + 8
        val img = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = editor.colorsScheme.defaultBackground
        g.fillRect(0, 0, w, h)
        var x = 0
        for (inlay in inlays.sortedBy { it.offset }) {
            inlay.renderer.paint(inlay, g as java.awt.Graphics, java.awt.Rectangle(x, 4, inlay.widthInPixels, editor.lineHeight), com.intellij.openapi.editor.markup.TextAttributes())
            x += inlay.widthInPixels + gap
        }
        g.dispose()
        javax.imageio.ImageIO.write(img, "png", java.io.File(System.getProperty("user.dir"), path))
    }

    // ------------------------------------------------------------------ v0.4: Quarto render / preview

    fun testQuartoOutputParser() {
        assertEquals("doc.html", QuartoOutputParser.outputCreated("Output created: doc.html"))
        assertEquals("_output/report.pdf", QuartoOutputParser.outputCreated("Output created: _output/report.pdf  "))
        assertEquals("http://localhost:4200/", QuartoOutputParser.browseUrl("Browse at http://localhost:4200/"))
        assertNull(QuartoOutputParser.browseUrl("Watching files for changes"))
    }

    fun testQuartoCommandLineWithFakeCli() {
        val dir = com.intellij.openapi.util.io.FileUtil.createTempDirectory("qmd-quarto", null)
        val fake = java.io.File(dir, if (com.intellij.openapi.util.SystemInfo.isWindows) "quarto.cmd" else "quarto")
        if (com.intellij.openapi.util.SystemInfo.isWindows) {
            fake.writeText("@echo off\r\necho args: %*\r\necho python: %QUARTO_PYTHON%\r\necho Output created: doc.html\r\n")
        } else {
            fake.writeText("#!/bin/sh\necho \"args: $*\"\necho \"python: \$QUARTO_PYTHON\"\necho 'Output created: doc.html'\n")
            fake.setExecutable(true)
        }
        val qmd = java.io.File(dir, "doc.qmd").apply { writeText("# hi\n") }
        val vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(qmd)!!
        System.setProperty("qmd.quarto", fake.absolutePath)
        try {
            val cmd = project.getService(QuartoService::class.java).commandLine(vf, "render", vf.name)!!
            assertEquals(dir.canonicalPath, cmd.workDirectory.canonicalPath)
            val expectedPython = QmdInterpreter.resolve(project, vf)
            assertEquals(expectedPython, cmd.environment["QUARTO_PYTHON"])
            val out = com.intellij.execution.util.ExecUtil.execAndGetOutput(cmd)
            assertEquals(out.stderr, 0, out.exitCode)
            assertTrue(out.stdout, out.stdout.contains("args: render doc.qmd"))
            assertTrue(out.stdout, out.stdout.contains("python: $expectedPython"))
            assertEquals("doc.html", out.stdoutLines.firstNotNullOfOrNull { QuartoOutputParser.outputCreated(it) })
        } finally {
            System.clearProperty("qmd.quarto")
        }
    }

    // ------------------------------------------------------------------ v0.4: settings & kernel lifecycle

    private val service get() = project.getService(QmdKernelService::class.java)

    private fun runFirstChunk(name: String, code: String): com.intellij.openapi.editor.Editor {
        myFixture.configureByText(name, "```{python}\n$code\n```\n\nprint(x)\n")
        val editor = myFixture.editor
        QmdCommands.runAll(project, editor)
        assertEquals(ChunkStatus.OK, waitForOutputs(editor.document).single().status)
        return editor
    }

    fun testEngineFromSettingsPage() {
        val state = QmdSettings.get().state
        try {
            state.engine = QmdEngine.BUILTIN
            runFirstChunk("engine.qmd", "x = 1")
            assertEquals("builtin", service.kernelFor(myFixture.file.virtualFile)!!.engine)
        } finally {
            state.engine = QmdEngine.AUTO
        }
    }

    fun testRenameKeepsSession() {
        val editor = runFirstChunk("before.qmd", "x = 5")
        val vf = myFixture.file.virtualFile
        val kernel = service.kernelFor(vf)!!
        com.intellij.openapi.application.WriteAction.run<Exception> { vf.rename(this, "after.qmd") }
        assertEquals("after.qmd", vf.name)
        assertSame(kernel, service.kernelFor(vf))
        // the renamed document still sees its variables
        val doc = editor.document
        val at = doc.text.indexOf("print(x)")
        editor.selectionModel.setSelection(at, at + "print(x)".length)
        QmdCommands.clearOutputs(editor)
        QmdCommands.runSelectionOrLine(project, editor)
        assertEquals("5", waitForOutputs(doc).single().plainText().trim())
    }

    fun testClosingTheDocumentStopsTheSession() {
        val state = QmdSettings.get().state
        runFirstChunk("close.qmd", "x = 1")
        val vf = myFixture.file.virtualFile
        val kernel = service.kernelFor(vf)!!
        try {
            state.stopKernelOnClose = false
            service.fileClosed(vf)
            assertSame("kept when disabled", kernel, service.kernelFor(vf))
            state.stopKernelOnClose = true
            service.fileClosed(vf)
            assertNull(service.kernelFor(vf))
            assertFalse(kernel.isAlive)
        } finally {
            state.stopKernelOnClose = true
        }
    }

    fun testInterpreterChangeIsDetected() {
        val state = QmdSettings.get().state
        runFirstChunk("interp.qmd", "x = 1")
        val vf = myFixture.file.virtualFile
        val kernel = service.kernelFor(vf)!!
        val other = com.intellij.openapi.util.io.FileUtil.createTempFile("other-python", ".exe")
        try {
            service.checkInterpreters()
            assertNull("nothing changed yet", kernel.newerInterpreter)
            state.pythonPath = other.absolutePath
            service.checkInterpreters()
            assertEquals(other.absolutePath, kernel.newerInterpreter)
            assertTrue("still running until the user restarts", kernel.isAlive)
        } finally {
            state.pythonPath = ""
        }
    }

    fun testNothingRunsInAnUntrustedProject() {
        myFixture.configureByText("safe.qmd", "```{python}\nx = 1\n```\n")
        val editor = myFixture.editor
        // the platform trusts every project in unit-test mode, so simulate Safe Mode
        QmdTrust.overrideForTests = false
        try {
            assertFalse(QmdTrust.isTrusted(project))
            QmdCommands.runAll(project, editor)
            QmdCommands.runSelectionOrLine(project, editor)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue("no outputs", QmdOutputManager.outputs(editor.document).isEmpty())
            assertNull("no Python process", service.kernelFor(myFixture.file.virtualFile))
            assertNull("no quarto either", project.getService(QuartoService::class.java).commandLine(myFixture.file.virtualFile, "render"))
        } finally {
            QmdTrust.overrideForTests = null
        }
        // and with trust, the same document runs
        assertTrue(QmdTrust.isTrusted(project))
        QmdCommands.runAll(project, editor)
        assertEquals(ChunkStatus.OK, waitForOutputs(editor.document).single().status)
    }

    fun testEmbeddedBrowserNavigationGuard() {
        val page = com.intellij.openapi.util.io.FileUtil.createTempFile("qmd-page", ".html")
        assertTrue(QmdHtmlOutput.isAllowedNavigation(page.toURI().toString(), page))
        assertTrue(QmdHtmlOutput.isAllowedNavigation("about:blank", page))
        assertFalse(QmdHtmlOutput.isAllowedNavigation("https://example.com/", page))
        assertFalse(QmdHtmlOutput.isAllowedNavigation(java.io.File(page.parentFile, "other.html").toURI().toString(), page))
        assertFalse(QmdHtmlOutput.isAllowedNavigation("javascript:alert(1)", page))
    }

    override fun tearDown() {
        try {
            service.shutdownAll()
        } finally {
            super.tearDown()
        }
    }
}
