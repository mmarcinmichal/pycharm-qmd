# Changelog

All notable changes to QMD Editor. The format follows [Keep a Changelog](https://keepachangelog.com/).
Keep the entries short and user-facing: the section of the current version is shown as "What's New" in
*Settings → Plugins*.

## [Unreleased]

## [0.5.0] - 2026-12-09

### Added
- Available on the JetBrains Marketplace: install and update QMD Editor from *Settings → Plugins*.
- Projects opened in Safe Mode never run code: trust the project to run chunks or Quarto.
- `CITATION.cff`: cite QMD Editor in publications ("Cite this repository" on GitHub).

## [0.4.0] - 2026-12-08

### Added
- Settings page (*Settings → Tools → QMD Editor*): engine, interpreter, Quarto CLI path.
- Renaming or moving a document keeps its Python session.
- Interpreter changes are detected and a restart is offered.
- Closing a document frees its Python session (configurable).
- New plugin icon and *What's New* notes.

### Changed
- Python starts in the background: the editor never waits for it.
- Links in HTML / Plotly outputs open in the system browser.
- Inline values match `quarto render` exactly (strings as they are, other values via `repr()`).
- Two samples: `demo-1.qmd` (interactive features) and `demo-2.qmd` (renders with Quarto).
- New plugin ID: uninstall earlier builds before installing this one.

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
