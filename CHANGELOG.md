# Changelog

All notable changes to QMD Editor. The format follows [Keep a Changelog](https://keepachangelog.com/).

## [0.4.0] - 2026-12-08

### Added
- Settings page (*Settings → Tools → QMD Editor*): engine, interpreter override, Quarto CLI path, stopping the
  session when the document is closed. Stored per user, never in the project.
- Session lifecycle: renaming / moving a document keeps its session; an interpreter change is detected and a
  restart is offered; closing a document stops its session (configurable).
- The embedded browser only shows its own output page: links and popups open in the system browser.
- Plugin icon, English README (Polish in `README.pl.md`), GitHub Releases workflow.
- CI runs the tests on Linux, Windows and macOS.

### Changed
- The Python process starts and code is submitted off the UI thread; outputs appear as *queued* immediately.
- Plugin ID `io.github.mmarcinmichal.qmd`, name *QMD Editor*. Uninstall earlier builds before installing.

## [0.3.0] - 2026-12-08

### Added
- pandas tables drawn natively, interactive Plotly figures and HTML outputs (JCEF), inline `{python} expr`
  expressions, Quarto Render and live Preview.
- Plugin Verifier and GitHub Actions CI.

### Fixed
- `fig.show()` in the Jupyter engine no longer requires `nbformat`.

## [0.1.0] - 2026-12-08

### Added
- Running Python chunks of `.qmd` files with inline outputs, Jupyter and built-in engines, RStudio shortcuts.
