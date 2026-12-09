<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/logo-dark.svg">
    <img alt="QMD Editor" src="assets/logo-light.svg" width="360">
  </picture>
</p>

# QMD Editor for PyCharm

[![Build](https://github.com/mmarcinmichal/pycharm-qmd/actions/workflows/build.yml/badge.svg?branch=main&event=push)](https://github.com/mmarcinmichal/pycharm-qmd/actions/workflows/build.yml?query=branch%3Amain+event%3Apush)
[![JetBrains Marketplace](https://img.shields.io/jetbrains/plugin/v/37173-qmd-editor?label=Marketplace)](https://plugins.jetbrains.com/plugin/37173-qmd-editor)
[![Downloads](https://img.shields.io/jetbrains/plugin/d/37173-qmd-editor)](https://plugins.jetbrains.com/plugin/37173-qmd-editor)

**Interactive computational documents for PyCharm.** Run the Python chunks of Quarto (`.qmd`) documents right in
the editor, RStudio style: click ▶ next to a chunk and its output appears directly below it. Notebook-style
execution, while the document stays a plain, diff-friendly Markdown file.

*Polska wersja: [README.pl.md](README.pl.md)*

## Features

- **▶ in the gutter** of every ```` ```{python} ```` chunk (run the chunk) and ⏫ (run all chunks above).
- **Inline outputs** below each chunk: stdout, stderr, the value of the last expression (a trailing `;` hides it),
  tracebacks with **the real line numbers of the .qmd file**, and matplotlib figures. Every output has *Copy* and
  *✕* buttons, a status, an execution counter `[n]` and the duration.
- **A persistent Python session per document**: variables live across chunks, like in a notebook.
- **Two engines, selected automatically**:
  - **Jupyter (ipykernel)**, used when the interpreter has `ipykernel` and `jupyter_client`. This is how Quarto
    itself executes code, and it gives you full IPython: all magics including `%%`, `clear_output`, rich reprs,
    reliable interrupts and retina figures.
  - **Built-in**: plain Python 3.8+ without any extra packages, used as the fallback.
- **Run All / Run Above stop at the first error**, like `quarto render`. The following chunks are marked *skipped*.
  *Interrupt* also cancels the chunks still waiting in the queue.
- **pandas tables** (DataFrame / Series) are drawn natively in the editor: aligned numbers, zebra rows, `⋮`
  truncation following pandas' `display.max_rows` / `min_rows`, and the `N rows × M columns` size. *Copy* puts the
  table on the clipboard as TSV, ready to paste into a spreadsheet.
- **Interactive Plotly figures** and any HTML output (e.g. pandas Styler) are shown in an embedded browser (JCEF)
  below the chunk. plotly.js always comes from the `plotly` package of your interpreter, **never from the
  internet**. `fig.show()` works in both engines, and dark IDE themes get the `plotly_dark` template.
  *Open ↗* shows the output in the system browser.
- **Inline expressions** in the text use the same syntax as Quarto, so `quarto render` inserts the same values:

  ```markdown
  The result for **`{python} city`** is `{python} result`; gross: `{python} round(result * 1.23, 2)`.
  ```

  After the chunks run, every expression is evaluated in the same session and its value appears right after it
  (`⇒ Warsaw`), with errors shown in red. Values are inserted as Quarto does: strings as they are, other values
  via `repr()` (use `float()` / `int()` for numpy numbers). Editing an expression hides its stale value. Use *Evaluate Inline
  Expressions* to re-evaluate without running chunks.
- **Quarto Preview** (Ctrl+Shift+K) runs `quarto preview` and shows a live-reloading preview tab in the IDE.
  **Quarto Render** runs `quarto render` and opens the result: HTML in the IDE, PDF / DOCX in the system application.
  `QUARTO_PYTHON` points Quarto at the interpreter your chunks run in.
- `display()`, `input()` (a dialog), `!shell`, `%pip install …`, `%cd`, `%time` and `\r` progress bars all work.
- `#| eval: false` chunks are skipped by Run All / Run Above (clicking ▶ still runs them).
- Python highlighting and code insight inside `{python}` chunks. `.qmd` files open as Markdown, so the Markdown
  preview works too.

## Shortcuts (as in RStudio)

| Action                      | Windows / Linux   | macOS            |
|-----------------------------|-------------------|------------------|
| Run chunk                   | Ctrl+Shift+Enter  | Cmd+Shift+Enter  |
| Run selection / line        | Ctrl+Enter        | Cmd+Enter        |
| Run all chunks              | Ctrl+Alt+R        | Cmd+Alt+R        |
| Run all chunks above        | Ctrl+Alt+P        | Cmd+Alt+P        |
| Quarto Preview              | Ctrl+Shift+K      | Cmd+Shift+K      |

The shortcuts take precedence only in `.qmd` files. Outside a chunk, Ctrl+Enter and Ctrl+Shift+Enter keep their
usual meaning. Every action is also in the editor context menu and in *Tools → QMD Editor*.

## Settings

*Settings → Tools → QMD Editor* (also the *Settings* link in the editor toolbar). Stored per user in the IDE
configuration, never in the project:

- **Engine**: automatic, Jupyter or built-in.
- **Interpreter**: empty means the project interpreter (*Settings → Python Interpreter*).
- **Stop the Python session when the document is closed** (on by default) frees the memory held by large data or
  models.
- **Quarto CLI**: empty means auto-detection (`PATH`, `QUARTO_PATH`, the default install locations, including the
  copies bundled with RStudio and Positron).

## Session lifecycle

- One session per document. It starts on the first run, off the UI thread, and the outputs appear as *queued*
  right away.
- **Renaming or moving** the document keeps its session.
- **When the interpreter changes** (project interpreter or settings), the running session is not killed. The
  toolbar shows a warning and a notification offers *Restart Python*.
- The session stops on *Restart* / *Stop*, when the project closes, or when the document is closed (configurable).

## Security

- **Code runs only in trusted projects.** In a project opened in Safe Mode, running chunks and Quarto Render /
  Preview are refused until you trust the project.
- Code runs only when you ask for it (▶, a shortcut or a toolbar action), never on opening a document.
- HTML and Plotly outputs come from your own code. They are shown in an embedded browser that can display only its
  own output page: links and popups open in the system browser. This restricts navigation; it is not a sandbox for
  untrusted HTML or JavaScript, so treat outputs like the code that produced them.
- plotly.js is loaded from your interpreter's `plotly` package, never from the internet.

## Requirements

| What                                  | Required? | For                                                         |
|---------------------------------------|-----------|-------------------------------------------------------------|
| PyCharm 2026.3.x                      | yes       | see [Compatibility](#compatibility)                          |
| Python 3.8+                           | yes       | the interpreter the chunks run in                           |
| `ipykernel`, `jupyter_client`         | optional  | the Jupyter engine; the built-in engine works without them  |
| `matplotlib`, `pandas`, `plotly`      | optional  | figures, tables and interactive plots, only if you use them |
| [Quarto CLI](https://quarto.org/docs/get-started/) 1.4+ | optional | Render / Preview                       |

Install the Python packages into the project interpreter, e.g.
`pip install ipykernel jupyter_client matplotlib pandas plotly`. The same lists are kept as dependency groups
(`jupyter`, `rich-outputs`) in `pyproject.toml`.

## Installation

1. *Settings → Plugins → Marketplace*, search for **QMD Editor** and click *Install*
   ([plugin page](https://plugins.jetbrains.com/plugin/37173-qmd-editor)). Updates arrive through the IDE.
2. Alternatively, download the signed ZIP from the [latest release](https://github.com/mmarcinmichal/pycharm-qmd/releases)
   (or the `plugin-zip` artifact of a [CI run](https://github.com/mmarcinmichal/pycharm-qmd/actions)), or build it
   yourself, then *Settings → Plugins → ⚙ → Install Plugin from Disk…* and select the ZIP.
3. Restart PyCharm and open `samples/demo-1.qmd` (interactive features, including deliberate errors) or
   `samples/demo-2.qmd` (an error-free document that also renders with Quarto).

## Compatibility

| PyCharm            | Build | Status                                      |
|--------------------|-------|---------------------------------------------|
| 2026.3 – 2026.3.x  | 263.* | supported, checked by the Plugin Verifier   |

The plugin is compiled against the lowest supported version (2026.3). On every push the
[IntelliJ Plugin Verifier](https://github.com/JetBrains/intellij-plugin-verifier) checks binary compatibility with
both ends of the declared range (`verifierPycharmVersions` in `gradle.properties`). The range is deliberately not
open-ended: the next PyCharm line (264.*) will be added after it has been verified. The tests run on Linux, Windows
and macOS.

## Building and development

All you need is Git and any Java 17+ to run Gradle. The build downloads PyCharm 2026.3 (`platformVersion`) and,
if no JDK 25 is installed, a JDK 25 toolchain (via foojay).

```shell
./gradlew buildPlugin   # -> build/distributions/*.zip
./gradlew test          # headless tests, including real chunk execution in both engines
./gradlew verifyPlugin  # Plugin Verifier for the versions in verifierPycharmVersions
./gradlew runIde        # a sandbox PyCharm with the plugin installed
```

The kernel tests need a Python 3 on `PATH` with the `test` dependency group of `pyproject.toml`
(`pip install --group test`, pip >= 25.1, or `uv pip install --group test`). The Plotly test runs only when
`QMD_TEST_PYTHON` points to an interpreter with `plotly`. `pyproject.toml` holds dependency groups only (PEP 735):
the repository is a plugin, not a Python package.

**Optional local settings** belong in `~/.gradle/gradle.properties`, never in the repository:

```properties
# use an installed PyCharm instead of downloading it (or the PYCHARM_PATH environment variable)
pycharmPath=<PyCharm installation directory>
# use an existing JDK 25 (e.g. the JBR of PyCharm) instead of downloading a toolchain
org.gradle.java.installations.paths=<JDK 25 directory>
```

**CI** (`.github/workflows/build.yml`) builds the plugin and runs the tests with a real Python on Linux, Windows and
macOS, publishes the ZIP as an artifact and runs the Plugin Verifier. **Releases**
(`.github/workflows/release.yml`): bump `pluginVersion`, update `CHANGELOG.md`, then push a tag `v<pluginVersion>`.
The workflow builds and verifies the plugin, signs it, uploads it to the JetBrains Marketplace and attaches it to a
GitHub Release. See [RELEASING.md](RELEASING.md) for the one-time signing and Marketplace setup.

## Architecture

```
src/main/kotlin/dev/qmd/pycharm/
  QmdChunks.kt          chunk and inline-expression parser (front matter, nested fences, #| options)
  QmdKernel.kt          the Python process and its JSON-lines protocol (stdin/stdout)
  QmdKernelService.kt   one session per document, lifecycle, interpreter resolution, input()
  QmdSettings.kt        settings page and per-user state
  QmdOutputs.kt         output model, inlay renderer (text, images, tables), segments, output manager
  QmdHtmlOutput.kt      HTML / Plotly in an embedded JCEF browser, navigation guard, "Open in browser"
  QmdInline.kt          values of inline `{python} expr` expressions
  QmdQuarto.kt          Quarto Render / Preview, Quarto CLI lookup
  QmdCommands.kt        run chunk / all / above / below / selection, interrupt, restart, clear
  QmdIdeIntegration.kt  gutter icons, {python} language injection, ActionPromoter, toolbar, mouse handling
  QmdActions.kt         IDE actions
src/main/resources/qmd/
  qmd_kernel.py         the kernel bridge: Jupyter engine via jupyter_client, or the built-in engine
  qmd_mpl_backend.py    matplotlib backend: plt.show() sends PNGs to the IDE
  qmd_display.py        pandas tables, Plotly figures, inline values, IPython formatters
```

`qmd_kernel.py` is one bridge with two engines. With ipykernel it starts a real Jupyter kernel and translates its
iopub messages into the plugin's JSON-lines protocol; without it, it executes the code itself. The Kotlin side does
not know which engine runs. Tracebacks from both engines are mapped to the line numbers of the `.qmd` file.

## Limitations

- Only Python chunks are executed. `{r}`, `{bash}`, etc. are highlighted but not run.
- Outputs live in the IDE until the project is closed; they are not saved into the document.
- The built-in engine cannot interrupt a blocking C call (e.g. `time.sleep`) on Windows; the Jupyter engine can.
- Very wide tables are clipped to the editor width (*Copy* gives the full data). ipywidgets are not supported.
- Cell magics (`%%…`) work only in the Jupyter engine.

## Citing

If you use QMD Editor in research, please cite it: see [CITATION.cff](CITATION.cff) or *Cite this repository* on
the GitHub page.

## License

[Apache License 2.0](LICENSE)
