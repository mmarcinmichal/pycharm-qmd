"""Rich display helpers shared by both qmd kernel engines (pandas tables, Plotly figures, HTML)."""
import importlib.abc
import importlib.util
import math
import os
import sys

TABLE_MIME = "application/vnd.qmd.table+json"
PLOTLY_MIME = "application/vnd.plotly.v1+json"

MAX_ROWS = 60
MAX_COLS = 30
MAX_CELL = 200


# ---------------------------------------------------------------- pandas tables
def _fmt(value):
    try:
        if value is None:
            return "None"
        text = str(value)
    except Exception:  # noqa
        text = "<?>"
    if len(text) > MAX_CELL:
        text = text[:MAX_CELL] + "…"
    return text.replace("\n", " ")


def _is_nan(v):
    try:
        return v is None or (isinstance(v, float) and math.isnan(v))
    except Exception:  # noqa
        return False


def _format_float_column(values, precision):
    """Like pandas: one number of decimals for the whole column, trailing zeros trimmed column-wide."""
    nums = [float(v) for v in values if not _is_nan(v)]
    if not nums:
        return ["NaN" for _ in values]
    big = max(abs(v) for v in nums)
    small = min((abs(v) for v in nums if v != 0), default=1.0)
    if big >= 1e15 or small < 10 ** -precision:
        return ["NaN" if _is_nan(v) else format(float(v), ".%de" % (precision - 1)) for v in values]
    texts = ["%.*f" % (precision, v) for v in nums]
    trim = min(len(t) - len(t.rstrip("0")) for t in texts)
    trim = min(trim, precision - 1)  # keep at least one decimal, e.g. "99.0"
    out = []
    for v in values:
        if _is_nan(v):
            out.append("NaN")
        else:
            t = "%.*f" % (precision, float(v))
            out.append(t[:len(t) - trim] if trim else t)
    return out


def _option(pd, name, default):
    try:
        value = pd.get_option(name)
        return default if value in (None, 0) else int(value)
    except Exception:  # noqa
        return default


def _label(value):
    if isinstance(value, tuple):
        return " / ".join(str(v) for v in value)
    return str(value)


def table_payload(obj):
    """Structured, truncated view of a DataFrame / Series that the IDE draws as a native table."""
    pd = sys.modules.get("pandas")
    if pd is None:
        return None
    if isinstance(obj, pd.Series):
        obj = obj.to_frame(obj.name if obj.name is not None else 0)
    if not isinstance(obj, pd.DataFrame):
        return None
    precision = _option(pd, "display.precision", 6)
    nrows, ncols = obj.shape
    # same truncation rules as pandas in Jupyter: more than max_rows -> show min_rows
    max_rows = _option(pd, "display.max_rows", MAX_ROWS)
    min_rows = min(_option(pd, "display.min_rows", 10), max_rows)
    max_cols = _option(pd, "display.max_columns", 20)

    if nrows > max_rows:
        half = max(1, min_rows // 2)
        row_parts, ellipsis_row = [obj.iloc[:half], obj.iloc[nrows - half:]], half
    else:
        row_parts, ellipsis_row = [obj], -1
    if ncols > max_cols:
        half = max(1, max_cols // 2)
        col_idx, ellipsis_col = list(range(half)) + list(range(ncols - half, ncols)), half
    else:
        col_idx, ellipsis_col = list(range(ncols)), -1

    columns = [_label(obj.columns[i]) for i in col_idx]
    numeric = []
    for i in col_idx:
        try:
            numeric.append(bool(pd.api.types.is_numeric_dtype(obj.dtypes.iloc[i])) and
                           not pd.api.types.is_bool_dtype(obj.dtypes.iloc[i]))
        except Exception:  # noqa
            numeric.append(False)

    shown = pd.concat(row_parts).iloc[:, col_idx] if len(row_parts) > 1 else obj.iloc[:, col_idx]
    columns_text = []
    for j in range(len(col_idx)):
        col = shown.iloc[:, j]
        try:
            is_float = pd.api.types.is_float_dtype(col.dtype)
        except Exception:  # noqa
            is_float = False
        values = col.tolist()
        columns_text.append(_format_float_column(values, precision) if is_float else [_fmt(v) for v in values])
    rows = [[_label(idx)] + [columns_text[j][i] for j in range(len(col_idx))]
            for i, idx in enumerate(shown.index)]

    names = [n for n in obj.index.names if n is not None]
    return {
        "columns": columns,
        "numeric": numeric,
        "rows": rows,
        "index_name": " / ".join(str(n) for n in names),
        "shape": [nrows, ncols],
        "ellipsis_row": ellipsis_row,
        "ellipsis_col": ellipsis_col,
        "dtypes": [str(obj.dtypes.iloc[i]) for i in col_idx],
    }


# ---------------------------------------------------------------- plotly
def plotly_js_path():
    try:
        spec = importlib.util.find_spec("plotly")
        if spec and spec.submodule_search_locations:
            p = os.path.join(list(spec.submodule_search_locations)[0], "package_data", "plotly.min.js")
            if os.path.isfile(p):
                return p
    except Exception:  # noqa
        pass
    return None


def is_plotly_figure(obj):
    mod = type(obj).__module__ or ""
    return mod.startswith("plotly.") and hasattr(obj, "to_plotly_json")


def plotly_json(fig):
    import plotly.io as pio
    return pio.to_json(fig, validate=False)


class _PostImportHook(importlib.abc.MetaPathFinder, importlib.abc.Loader):
    """Runs a callback right after a given module is imported (used to configure plotly lazily)."""

    def __init__(self, name, callback):
        self.name, self.callback, self._busy = name, callback, False

    def find_spec(self, fullname, path=None, target=None):
        if fullname != self.name or self._busy:
            return None
        self._busy = True
        try:
            spec = importlib.util.find_spec(fullname)
        finally:
            self._busy = False
        if spec is None or spec.loader is None:
            return None
        self._loader = spec.loader
        spec.loader = self
        return spec

    def create_module(self, spec):
        return self._loader.create_module(spec) if hasattr(self._loader, "create_module") else None

    def exec_module(self, module):
        self._loader.exec_module(module)
        try:
            sys.meta_path.remove(self)
        except ValueError:
            pass
        try:
            self.callback(module)
        except Exception as e:  # noqa
            sys.stderr.write("qmd: could not configure %s: %r\n" % (self.name, e))


def on_import(name, callback):
    if name in sys.modules:
        callback(sys.modules[name])
    else:
        sys.meta_path.insert(0, _PostImportHook(name, callback))


def _dark_template(pio):
    if os.environ.get("QMD_DARK") == "1":
        try:
            pio.templates.default = "plotly_dark"
        except Exception:  # noqa
            pass


def install_builtin_plotly(display_plotly):
    """fig.show() in the built-in engine sends the figure to the IDE instead of opening a web browser."""

    def configure(pio):
        _dark_template(pio)
        from plotly.io.base_renderers import ExternalRenderer

        class QmdRenderer(ExternalRenderer):
            def render(self, fig_dict):
                display_plotly(pio.to_json(fig_dict, validate=False))

        pio.renderers["qmd"] = QmdRenderer()
        pio.renderers.default = "qmd"

    on_import("plotly.io", configure)


# ---------------------------------------------------------------- inline expressions (`{python} expr`)
def inline_text(value):
    """
    Exactly what Quarto puts into the document for an inline expression: strings as they are, Markdown for display
    objects, repr() for everything else (so a numpy scalar shows as np.float64(3.5), as in the rendered document).
    """
    if isinstance(value, str):
        return value
    md = getattr(value, "_repr_markdown_", None)
    if callable(md) and not isinstance(value, type):
        try:
            text = md()
            if isinstance(text, tuple):
                text = text[0]
            if text is not None:
                return str(text)
        except Exception:  # noqa
            pass
    try:
        return repr(value)
    except Exception as e:  # noqa
        return "<repr failed: %r>" % (e,)


class InlineText(object):
    """Its repr() is the inline text, so IPython's text/plain of a user expression is exactly that text."""

    def __init__(self, value):
        self.text = inline_text(value)

    def __repr__(self):
        return self.text


# ---------------------------------------------------------------- IPython (Jupyter engine)
def install_ipython():
    """Called inside the Jupyter kernel: adds the table mimetype and makes plotly emit its JSON mimetype."""
    from IPython import get_ipython
    from IPython.core.formatters import BaseFormatter
    from traitlets import ObjectName, Unicode

    ip = get_ipython()
    ip.user_ns_hidden["__qmd_inline__"] = InlineText
    ip.user_ns["__qmd_inline__"] = InlineText

    class QmdTableFormatter(BaseFormatter):
        format_type = Unicode(TABLE_MIME)
        print_method = ObjectName("_qmd_table_")
        _return_type = dict

    formatter = QmdTableFormatter(parent=ip.display_formatter)
    ip.display_formatter.formatters[TABLE_MIME] = formatter
    if TABLE_MIME not in ip.display_formatter.active_types:
        ip.display_formatter.active_types.append(TABLE_MIME)

    def register_pandas(pd):
        # register the real classes (their __module__ differs between pandas versions)
        formatter.for_type(pd.DataFrame, table_payload)
        formatter.for_type(pd.Series, table_payload)

    on_import("pandas", register_pandas)

    def configure(pio):
        # plotly's own "plotly_mimetype" renderer needs nbformat; publish the figure JSON directly instead
        import json
        from IPython.display import display as ipy_display
        from plotly.basedatatypes import BaseFigure
        from plotly.io.base_renderers import ExternalRenderer

        def figure_json(fig):
            return json.loads(pio.to_json(fig, validate=False))

        class QmdJupyterRenderer(ExternalRenderer):
            def render(self, fig_dict):
                ipy_display({PLOTLY_MIME: figure_json(fig_dict)}, raw=True)

        _dark_template(pio)
        pio.renderers["qmd"] = QmdJupyterRenderer()
        pio.renderers.default = "qmd"

        class QmdPlotlyFormatter(BaseFormatter):
            format_type = Unicode(PLOTLY_MIME)
            print_method = ObjectName("_qmd_plotly_")
            _return_type = dict

        plotly_formatter = QmdPlotlyFormatter(parent=ip.display_formatter)
        ip.display_formatter.formatters[PLOTLY_MIME] = plotly_formatter
        if PLOTLY_MIME not in ip.display_formatter.active_types:
            ip.display_formatter.active_types.append(PLOTLY_MIME)
        plotly_formatter.for_type(BaseFigure, figure_json)  # a figure as the last expression of a chunk

    on_import("plotly.io", configure)
