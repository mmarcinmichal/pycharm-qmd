"""
Lightweight execution kernel used by the "Quarto QMD Runner" PyCharm plugin.

Protocol: one JSON object per line.
  IDE -> kernel (stdin):   {"type": "execute", "id", "code", "filename", "line_offset"}
                           {"type": "interrupt"} | {"type": "shutdown"}
                           {"type": "input_reply", "value", "cancelled"}
  kernel -> IDE (the original stdout fd, reserved for the protocol):
                           ready | started | stream | display | error | done | input_request

User code never writes to the protocol channel: sys.stdout / sys.stderr are replaced and the
process-level file descriptors 1 and 2 are redirected into pipes that are forwarded as streams.
"""
import ast
import base64
import builtins
import codecs
import io
import json
import linecache
import os
import queue
import re
import subprocess
import sys
import threading
import time
import traceback
import _thread

# ---------------------------------------------------------------- protocol channel
_PROTO_FD = os.dup(1)
_REAL_ERR_FD = os.dup(2)
_proto = io.open(_PROTO_FD, "w", encoding="utf-8", newline="\n")
_proto_lock = threading.Lock()
_stdin = sys.stdin.buffer


def _send(msg):
    data = json.dumps(msg, ensure_ascii=False)
    with _proto_lock:
        _proto.write(data + "\n")
        _proto.flush()


def _kernel_log(text):
    try:
        os.write(_REAL_ERR_FD, (text + "\n").encode("utf-8", "replace"))
    except OSError:
        pass


# ---------------------------------------------------------------- execution state
_state = {"current": None, "last": None, "count": 0}
_busy = threading.Event()
_requests = queue.Queue()
_input_replies = queue.Queue()


def _target_id():
    return _state["current"] or _state["last"]


class _Stream(io.TextIOBase):
    """File-like object that forwards text to the IDE, batched to ~10 messages per second."""

    def __init__(self, name, fd):
        super().__init__()
        self._name = name
        self._fd = fd
        self._buf = []
        self._lock = threading.Lock()
        self._last = 0.0

    @property
    def name(self):
        return "<%s>" % self._name

    @property
    def encoding(self):
        return "utf-8"

    @property
    def errors(self):
        return "replace"

    def writable(self):
        return True

    def readable(self):
        return False

    def isatty(self):
        return False

    def fileno(self):
        return self._fd

    def write(self, s):
        if not isinstance(s, str):
            raise TypeError("write() argument must be str, not %s" % type(s).__name__)
        if not s:
            return 0
        with self._lock:
            self._buf.append(s)
            due = time.monotonic() - self._last > 0.1
        if due:
            self.flush()
        return len(s)

    def flush(self):
        with self._lock:
            if not self._buf:
                return
            text = "".join(self._buf)
            self._buf = []
            self._last = time.monotonic()
        target = _target_id()
        if target is None:
            _kernel_log(text)
        else:
            _send({"type": "stream", "id": target, "name": self._name, "text": text})


_out = _Stream("stdout", 1)
_err = _Stream("stderr", 2)


def _flush_streams():
    _out.flush()
    _err.flush()


def _redirect_fd(fd, stream):
    """Redirect an OS-level file descriptor (C extensions, subprocesses) into a stream."""
    try:
        r, w = os.pipe()
        os.dup2(w, fd)
        os.close(w)
    except OSError:
        return

    def pump():
        decoder = codecs.getincrementaldecoder("utf-8")("replace")
        while True:
            try:
                data = os.read(r, 8192)
            except OSError:
                break
            if not data:
                break
            text = decoder.decode(data)
            if text:
                stream.write(text)

    threading.Thread(target=pump, name="qmd-fd%d" % fd, daemon=True).start()


def _flusher():
    while True:
        time.sleep(0.1)
        try:
            _flush_streams()
        except Exception:
            pass


# ---------------------------------------------------------------- rich display
_FIG_DPI = 144


def _send_png(data):
    _flush_streams()
    if isinstance(data, str):
        b64 = data
    else:
        b64 = base64.b64encode(data).decode("ascii")
    _send({"type": "display", "id": _target_id(), "mime": "image/png", "data": b64, "dpi": _FIG_DPI})


def _send_text(text):
    _flush_streams()
    _send({"type": "display", "id": _target_id(), "mime": "text/plain", "data": text})


def _send_rich(mime, data, cid=None):
    """Tables (structured JSON), Plotly figures (JSON) and HTML fragments."""
    _flush_streams()
    msg = {"type": "display", "id": cid or _target_id(), "mime": mime, "data": data}
    if mime == "application/vnd.plotly.v1+json":
        msg["plotlyjs"] = _qmd_display().plotly_js_path()
    _send(msg)


_display_mod = []


def _qmd_display():
    if not _display_mod:
        import qmd_display  # bundled next to this script
        _display_mod.append(qmd_display)
    return _display_mod[0]


def _figure_png(fig):
    buf = io.BytesIO()
    fig.savefig(buf, format="png", dpi=_FIG_DPI, bbox_inches="tight")
    return buf.getvalue()


def _flush_figures():
    plt = sys.modules.get("matplotlib.pyplot")
    if plt is None:
        return
    try:
        for num in plt.get_fignums():
            fig = plt.figure(num)
            try:
                _send_png(_figure_png(fig))
            except Exception as e:  # noqa
                _err.write("Could not render figure: %r\n" % (e,))
    finally:
        plt.close("all")


def _display_one(obj):
    if obj is None:
        return
    qd = _qmd_display()
    try:
        table = qd.table_payload(obj)
        if table is not None:
            _send_rich(qd.TABLE_MIME, table)
            return
        if qd.is_plotly_figure(obj):
            _send_rich(qd.PLOTLY_MIME, qd.plotly_json(obj))
            return
    except Exception as e:  # noqa - fall back to repr
        _err.write("qmd: rich display failed: %r\n" % (e,))
    mfig = sys.modules.get("matplotlib.figure")
    if mfig is not None and isinstance(obj, mfig.Figure):
        _send_png(_figure_png(obj))
        plt = sys.modules.get("matplotlib.pyplot")
        if plt is not None:
            try:
                plt.close(obj)
            except Exception:
                pass
        return
    if not isinstance(obj, type):
        repr_png = getattr(obj, "_repr_png_", None)
        if callable(repr_png):
            try:
                data = repr_png()
                if isinstance(data, tuple):
                    data = data[0]
                if data:
                    _send_png(data)
                    return
            except Exception:
                pass
        repr_html = getattr(obj, "_repr_html_", None)
        if callable(repr_html):
            try:
                html = repr_html()
                if isinstance(html, tuple):
                    html = html[0]
                if html:
                    _send_rich("text/html", str(html))
                    return
            except Exception:
                pass
    try:
        text = repr(obj)
    except Exception as e:  # noqa
        text = "<repr failed: %r>" % (e,)
    _send_text(text)


def display(*objs, **kwargs):
    """IPython-like display() available in every chunk."""
    for obj in objs:
        _display_one(obj)


# ---------------------------------------------------------------- input()
def _input(prompt=""):
    _flush_streams()
    prompt = str(prompt)
    _send({"type": "input_request", "id": _target_id(), "prompt": prompt, "password": False})
    _state["waiting_input"] = True
    try:
        reply = _input_replies.get()
    finally:
        _state["waiting_input"] = False
    if reply.get("cancelled"):
        raise KeyboardInterrupt("input cancelled")
    value = reply.get("value", "")
    _out.write(prompt + value + "\n")
    return value


# ---------------------------------------------------------------- IPython-ish syntax
_ANSI_RE = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]")
_MAGIC_RE = re.compile(r"^(\s*)%(\w+)(.*)$")
_SHELL_RE = re.compile(r"^(\s*)!(.*)$")


def _shell(cmd):
    _flush_streams()
    proc = subprocess.Popen(cmd, shell=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    decoder = codecs.getincrementaldecoder(sys.getfilesystemencoding() or "utf-8")("replace")
    for chunk in iter(lambda: proc.stdout.read1(4096) if hasattr(proc.stdout, "read1") else proc.stdout.read(4096), b""):
        _out.write(decoder.decode(chunk))
    return proc.wait()


def _magic(name, arg):
    arg = arg.strip()
    if name in ("matplotlib", "config", "load_ext", "reload_ext", "autoreload"):
        return None  # inline plotting is always on
    if name in ("pip", "conda"):
        return _shell('"%s" -m %s %s' % (sys.executable, name, arg) if name == "pip" else "conda " + arg)
    if name in ("cd",):
        os.chdir(os.path.expanduser(arg or "~"))
        _out.write(os.getcwd() + "\n")
        return None
    if name == "pwd":
        return os.getcwd()
    if name in ("time", "timeit"):
        t0 = time.perf_counter()
        res = eval(compile(arg, "<magic>", "eval"), _ns)
        _out.write("Wall time: %.3f s\n" % (time.perf_counter() - t0))
        return res
    _err.write("Magic %%%s is not supported by the qmd kernel - skipped.\n" % name)
    return None


def _transform(code):
    """Translate `%magic` and `!shell` lines into plain Python (line count is preserved)."""
    lines = code.split("\n")
    out = []
    for line in lines:
        m = _MAGIC_RE.match(line)
        if m and not line.lstrip().startswith("%%"):
            out.append("%s__qmd_magic__(%r, %r)" % (m.group(1), m.group(2), m.group(3)))
            continue
        m = _SHELL_RE.match(line)
        if m and not m.group(2).startswith("="):
            out.append("%s__qmd_shell__(%r)" % (m.group(1), m.group(2)))
            continue
        out.append(line)
    if out and out[0].lstrip().startswith("%%"):
        _err.write("Cell magics (%%...) are not supported by the qmd kernel.\n")
        out[0] = "pass  # " + out[0]
    return "\n".join(out)


# ---------------------------------------------------------------- execution
_ns = {"__name__": "__main__", "__builtins__": builtins, "__doc__": None}
_file_lines = {}


def _register_source(filename, code, offset):
    """Keep a synthetic copy of executed lines so tracebacks can show source for every chunk."""
    lines = _file_lines.setdefault(filename, [])
    new = code.split("\n")
    needed = offset + len(new)
    if len(lines) < needed:
        lines.extend([""] * (needed - len(lines)))
    for i, text in enumerate(new):
        lines[offset + i] = text
    linecache.cache[filename] = (0, None, [l + "\n" for l in lines], filename)


def _format_error(e, filename):
    if isinstance(e, SyntaxError) and e.filename == filename:
        return "".join(traceback.format_exception_only(type(e), e))
    tb = e.__traceback__
    while tb is not None and tb.tb_frame.f_code.co_filename != filename:
        tb = tb.tb_next
    return "".join(traceback.format_exception(type(e), e, tb))


# ---------------------------------------------------------------- batches / stop on error
_aborted_batches = set()


def _skip_if_aborted(req):
    """Run All stops at the first error, Interrupt cancels everything queued before it."""
    batch = req.get("batch")
    if (batch and batch in _aborted_batches) or req.get("_seq", 0) <= _state.get("abort_upto", 0):
        _send({"type": "done", "id": req["id"], "status": "skipped", "duration_ms": 0, "execution_count": 0})
        return True
    return False


def _after_run(req, status):
    if status in ("error", "interrupted") and req.get("batch"):
        _aborted_batches.add(req["batch"])


def _run(req):
    if _skip_if_aborted(req):
        return
    cid = req["id"]
    code = req.get("code", "")
    filename = req.get("filename") or "<chunk>"
    offset = int(req.get("line_offset") or 0)

    _state["count"] += 1
    _state["current"] = cid
    _state["last"] = cid
    _send({"type": "started", "id": cid, "execution_count": _state["count"]})

    status = "ok"
    t0 = time.perf_counter()
    try:
        source = _transform(code)
        _register_source(filename, code, offset)
        try:
            tree = ast.parse(source, filename, "exec")
        except SyntaxError as se:
            if se.lineno:
                se.lineno += offset
            raise
        ast.increment_lineno(tree, offset)
        last = None
        if tree.body and isinstance(tree.body[-1], ast.Expr) and not code.rstrip().endswith(";"):
            last = ast.Expression(tree.body.pop().value)
        _busy.set()
        exec(compile(tree, filename, "exec"), _ns)
        if last is not None:
            value = eval(compile(last, filename, "eval"), _ns)
            if value is not None:
                _ns["_"] = value
                _display_one(value)
    except KeyboardInterrupt:
        status = "interrupted"
        _flush_streams()
        _send({"type": "error", "id": cid, "ename": "KeyboardInterrupt", "traceback": "KeyboardInterrupt\n"})
    except BaseException as e:  # noqa - user code may raise anything, incl. SystemExit
        status = "error"
        _flush_streams()
        try:
            text = _format_error(e, filename)
        except Exception:
            text = "%s: %s\n" % (type(e).__name__, e)
        _send({"type": "error", "id": cid, "ename": type(e).__name__, "traceback": text})
    finally:
        _busy.clear()
        try:
            _flush_figures()
        except BaseException as e:  # noqa
            _err.write("Error while rendering figures: %r\n" % (e,))
        try:
            sys.stdout.flush()
            sys.stderr.flush()
        except Exception:
            pass
        time.sleep(0.02)  # let fd pump threads forward trailing output
        _flush_streams()
        _after_run(req, status)
        _send({"type": "done", "id": cid, "status": status,
               "duration_ms": int((time.perf_counter() - t0) * 1000),
               "execution_count": _state["count"]})
        _state["current"] = None


def _inline_error(e):
    return "".join(traceback.format_exception_only(type(e), e)).strip()


def _evaluate(req):
    """Inline `{python} expr` expressions: evaluated in the session namespace, results as Quarto would insert them."""
    qd = _qmd_display()
    results = []
    for expr in req.get("expressions") or []:
        try:
            value = eval(compile(expr.strip(), "<inline>", "eval"), _ns)
            results.append({"ok": True, "text": qd.inline_text(value)})
        except BaseException as e:  # noqa - report, never kill the kernel
            results.append({"ok": False, "text": _inline_error(e)})
    _send({"type": "evaluated", "id": req["id"], "results": results})


def _start_reader():
    if not _state.get("reader_started"):
        _state["reader_started"] = True
        threading.Thread(target=_reader, name="qmd-reader", daemon=True).start()


def _reader():
    while True:
        line = _stdin.readline()
        if not line:
            _requests.put(None)
            return
        try:
            msg = json.loads(line.decode("utf-8"))
        except Exception:
            continue
        kind = msg.get("type")
        if kind == "interrupt":
            _state["abort_upto"] = _state.get("seq", 0)
            if _state.get("waiting_input"):
                _input_replies.put({"cancelled": True})
            elif _state.get("engine") == "jupyter":
                _state["interrupt_requested"] = True
            elif _busy.is_set():
                _thread.interrupt_main()
        elif kind == "input_reply":
            _input_replies.put(msg)
        else:
            if kind == "execute":
                _state["seq"] = _state.get("seq", 0) + 1
                msg["_seq"] = _state["seq"]
            _requests.put(msg)


# ---------------------------------------------------------------- Jupyter engine
def _jupyter_available():
    import importlib.util
    return all(importlib.util.find_spec(m) is not None for m in ("jupyter_client", "ipykernel"))


def _png_dpi(data, metadata):
    """Retina PNGs carry their logical width in the metadata; translate it into an effective DPI."""
    try:
        width_px = int.from_bytes(data[16:20], "big")
        logical = (metadata or {}).get("width")
        if logical:
            return max(50, int(round(100.0 * width_px / float(logical))))
    except Exception:
        pass
    return 100


class _JupyterEngine:
    def __init__(self, cwd):
        from jupyter_client import KernelManager
        from jupyter_client.kernelspec import KernelSpec, KernelSpecManager

        class _Specs(KernelSpecManager):
            def get_kernel_spec(self, kernel_name):
                # always launch ipykernel in *this* interpreter (the project interpreter chosen in PyCharm)
                return KernelSpec(argv=[sys.executable, "-Xfrozen_modules=off", "-m", "ipykernel_launcher",
                                        "-f", "{connection_file}"],
                                  display_name="qmd", language="python")

        env = dict(os.environ)
        env.pop("MPLBACKEND", None)  # ipykernel selects matplotlib-inline
        env["PYDEVD_DISABLE_FILE_VALIDATION"] = "1"
        import tempfile
        self._log = open(os.path.join(tempfile.gettempdir(), "qmd-jupyter-%d.log" % os.getpid()),
                         "w", encoding="utf-8", errors="replace")
        self.offsets = {}
        self.km = KernelManager(kernel_name="python3", kernel_spec_manager=_Specs())
        self.km.start_kernel(cwd=cwd, env=env, stdout=subprocess.DEVNULL, stderr=self._log)
        self.kc = self.km.client()
        self.kc.start_channels()
        self.kc.wait_for_ready(timeout=90)
        self._silent("%config InlineBackend.figure_formats = ['retina']\n%colors nocolor")
        here = os.path.dirname(os.path.abspath(__file__))
        self._silent("import sys as _qs\nif %r not in _qs.path: _qs.path.append(%r)\n"
                     "import qmd_display as _qd\n_qd.install_ipython()\ndel _qs, _qd" % (here, here))

    def _silent(self, code):
        try:
            mid = self.kc.execute(code, silent=True, store_history=False)
            self.kc.get_shell_msg(timeout=30)
        except Exception:
            pass

    def _log_tail(self):
        try:
            self._log.flush()
            with open(self._log.name, encoding="utf-8", errors="replace") as f:
                return f.read()[-4000:]
        except Exception:
            return ""

    def run(self, req):
        import queue as _q
        if _skip_if_aborted(req):
            return
        cid = req["id"]
        offset = int(req.get("line_offset") or 0)
        code = req.get("code", "")
        filename = req.get("filename") or "chunk"
        _state["current"] = cid
        _state["last"] = cid
        _state["interrupt_requested"] = False
        t0 = time.perf_counter()
        mid = self.kc.execute(code, allow_stdin=True, stop_on_error=False)
        status, idle, reply, deferred_clear, interrupted = "ok", False, False, False, False
        count = 0
        while not (idle and reply):
            if _state.get("interrupt_requested"):
                _state["interrupt_requested"] = False
                interrupted = True
                try:
                    self.km.interrupt_kernel()
                except Exception as e:  # noqa
                    _kernel_log("interrupt failed: %r" % (e,))
            got = False
            try:
                msg = self.kc.get_iopub_msg(timeout=0.05)
                got = True
                if msg.get("parent_header", {}).get("msg_id") == mid:
                    kind, content = msg["msg_type"], msg["content"]
                    if kind == "status":
                        idle = idle or content.get("execution_state") == "idle"
                    elif kind == "execute_input":
                        count = content.get("execution_count") or 0
                        self.offsets[count] = (offset, filename)
                        _send({"type": "started", "id": cid, "execution_count": count})
                    elif kind == "clear_output":
                        if content.get("wait"):
                            deferred_clear = True
                        else:
                            _send({"type": "clear", "id": cid})
                    elif kind in ("stream", "display_data", "execute_result", "update_display_data", "error"):
                        if deferred_clear:
                            _send({"type": "clear", "id": cid})
                            deferred_clear = False
                        if kind == "stream":
                            _send({"type": "stream", "id": cid, "name": content.get("name", "stdout"),
                                   "text": content.get("text", "")})
                        elif kind == "error":
                            status = "error"
                            tb = "\n".join(content.get("traceback") or []) or \
                                 "%s: %s" % (content.get("ename"), content.get("evalue"))
                            _send({"type": "error", "id": cid, "ename": content.get("ename"),
                                   "traceback": self._doc_lines(_ANSI_RE.sub("", tb)) + "\n"})
                        else:
                            self._display(cid, content)
            except _q.Empty:
                pass
            try:
                smsg = self.kc.get_shell_msg(timeout=0)
                got = True
                if smsg.get("parent_header", {}).get("msg_id") == mid:
                    reply = True
                    st = smsg["content"].get("status", "ok")
                    if st != "ok":
                        status = "error"
            except _q.Empty:
                pass
            try:
                imsg = self.kc.get_stdin_msg(timeout=0)
                got = True
                if imsg["msg_type"] == "input_request":
                    _send({"type": "input_request", "id": cid, "prompt": imsg["content"].get("prompt", ""),
                           "password": bool(imsg["content"].get("password"))})
                    _state["waiting_input"] = True
                    try:
                        ans = _input_replies.get()
                    finally:
                        _state["waiting_input"] = False
                    if ans.get("cancelled"):
                        interrupted = True
                        self.km.interrupt_kernel()
                        self.kc.input("")
                    else:
                        self.kc.input(ans.get("value", ""))
            except _q.Empty:
                pass
            if not got and not self.km.is_alive():
                _send({"type": "error", "id": cid, "ename": "KernelDied",
                       "traceback": "The Jupyter kernel died.\n" + self._log_tail()})
                status = "error"
                break
        if interrupted and status == "error":
            status = "interrupted"
        _after_run(req, status)
        _send({"type": "done", "id": cid, "status": status, "execution_count": count,
               "duration_ms": int((time.perf_counter() - t0) * 1000)})
        _state["current"] = None
        return self.km.is_alive()

    _CELL_RE = re.compile(r"Cell In\[(\d+)\], line (\d+)")
    _NUM_RE = re.compile(r"^(\s*-*>?\s*)(\d+)(\s.*)?$")

    def _doc_lines(self, tb):
        """Rewrite IPython's cell-relative line numbers ("Cell In[3], line 2") into .qmd document lines."""
        out, shift = [], None
        for line in tb.split("\n"):
            m = self._CELL_RE.search(line)
            if m:
                info = self.offsets.get(int(m.group(1)))
                shift = info[0] if info else None
                if info:
                    line = line[:m.start()] + 'File "%s", line %d' % (info[1], int(m.group(2)) + info[0]) + line[m.end():]
            elif not line.strip():
                shift = None
            elif shift:
                n = self._NUM_RE.match(line)
                if n:
                    new = str(int(n.group(2)) + shift)
                    prefix = n.group(1)
                    grow = len(new) - len(n.group(2))
                    if grow > 0:  # keep the column: shorten the arrow ("---->") or the indentation
                        prefix = prefix[grow:] if prefix.startswith("-") else prefix[:max(0, len(prefix) - grow)]
                    line = prefix + new + (n.group(3) or "")
            out.append(line)
        return "\n".join(out)

    def evaluate(self, req):
        """Inline expressions via Jupyter user_expressions (no execution count, no history)."""
        import queue as _q
        exprs = req.get("expressions") or []
        user_expressions = {str(i): "__qmd_inline__((%s))" % e.strip() for i, e in enumerate(exprs)}
        results = [{"ok": False, "text": "no reply from kernel"} for _ in exprs]
        try:
            mid = self.kc.execute("", silent=True, store_history=False, user_expressions=user_expressions)
            deadline = time.time() + 60
            while time.time() < deadline:
                try:
                    reply = self.kc.get_shell_msg(timeout=0.5)
                except _q.Empty:
                    if not self.km.is_alive():
                        break
                    continue
                if reply.get("parent_header", {}).get("msg_id") != mid:
                    continue
                values = reply["content"].get("user_expressions") or {}
                for i in range(len(exprs)):
                    v = values.get(str(i)) or {}
                    if v.get("status") == "ok":
                        results[i] = {"ok": True, "text": (v.get("data") or {}).get("text/plain", "")}
                    else:
                        results[i] = {"ok": False, "text": "%s: %s" % (v.get("ename", "Error"), v.get("evalue", ""))}
                break
        except Exception as e:  # noqa
            results = [{"ok": False, "text": _inline_error(e)} for _ in exprs]
        _send({"type": "evaluated", "id": req["id"], "results": results})

    def _display(self, cid, content):
        data = content.get("data", {}) or {}
        meta = content.get("metadata", {}) or {}
        qd = _qmd_display()
        for mime in (qd.TABLE_MIME, qd.PLOTLY_MIME):
            if data.get(mime):
                _send_rich(mime, data[mime], cid)
                return
        png = data.get("image/png")
        if png:
            if isinstance(png, list):
                png = "".join(png)
            raw = base64.b64decode(png)
            _send({"type": "display", "id": cid, "mime": "image/png", "data": png,
                   "dpi": _png_dpi(raw, meta.get("image/png"))})
            return
        html = data.get("text/html")
        if html:
            _send_rich("text/html", "".join(html) if isinstance(html, list) else str(html), cid)
            return
        text = data.get("text/plain")
        if text is not None:
            _send({"type": "display", "id": cid, "mime": "text/plain",
                   "data": "".join(text) if isinstance(text, list) else str(text)})
        elif "image/svg+xml" in data:
            svg = data["image/svg+xml"]
            _send_rich("text/html", "".join(svg) if isinstance(svg, list) else str(svg), cid)

    def shutdown(self):
        try:
            self.kc.stop_channels()
        finally:
            try:
                self.km.shutdown_kernel(now=True)
            except Exception:
                pass
            try:
                self._log.close()
                os.remove(self._log.name)
            except Exception:
                pass


def _jupyter_main(cwd):
    # stray prints of jupyter_client must never reach the protocol channel
    sys.stdout = sys.stderr
    try:
        os.dup2(2, 1)
    except OSError:
        pass
    # the reader must own stdin before KernelManager spawns the kernel (otherwise it sees EOF on Windows)
    _state["engine"] = "jupyter"
    _start_reader()
    try:
        engine = _JupyterEngine(cwd)
    except BaseException:
        _state["engine"] = "builtin"
        raise
    _send({"type": "ready", "python": sys.version.split()[0], "executable": sys.executable,
           "pid": os.getpid(), "cwd": cwd, "engine": "jupyter"})
    try:
        while True:
            msg = _requests.get()
            if msg is None or msg.get("type") == "shutdown":
                break
            if msg.get("type") == "execute":
                if engine.run(msg) is False:
                    break
            elif msg.get("type") == "evaluate":
                engine.evaluate(msg)
    except BaseException:
        _kernel_log("qmd jupyter bridge crashed:\n" + traceback.format_exc())
        raise
    finally:
        engine.shutdown()
        os._exit(0)


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    cwd = os.getcwd()
    if sys.path and sys.path[0] == here:
        sys.path.pop(0)
    sys.path.insert(0, cwd)
    if here not in sys.path:
        sys.path.append(here)  # for qmd_mpl_backend

    engine = os.environ.get("QMD_ENGINE", "auto").lower()
    if engine in ("auto", "jupyter") and _jupyter_available():
        try:
            _jupyter_main(cwd)
            return
        except Exception as e:  # noqa - fall back to the built-in engine
            _kernel_log("Jupyter engine unavailable, using built-in: %r" % (e,))
            _state["fallback_reason"] = "%s: %s" % (type(e).__name__, e)
    _state["engine"] = "builtin"

    os.environ["MPLBACKEND"] = "module://qmd_mpl_backend"
    try:
        import qmd_mpl_backend  # noqa
        qmd_mpl_backend.flush = _flush_figures
    except Exception:
        pass

    _redirect_fd(1, _out)
    _redirect_fd(2, _err)
    sys.stdout = _out
    sys.stderr = _err
    sys.stdin = io.StringIO("")
    builtins.display = display
    builtins.input = _input
    try:
        qd = _qmd_display()
        qd.install_builtin_plotly(lambda fig_json: _send_rich(qd.PLOTLY_MIME, fig_json))
    except Exception as e:  # noqa
        _kernel_log("qmd: plotly integration unavailable: %r" % (e,))
    _ns["__qmd_magic__"] = _magic
    _ns["__qmd_shell__"] = _shell

    # start reading stdin only after all fd juggling (blocking pipe reads can stall dup2 on Windows)
    _start_reader()
    threading.Thread(target=_flusher, name="qmd-flusher", daemon=True).start()

    _send({"type": "ready", "python": sys.version.split()[0], "executable": sys.executable,
           "pid": os.getpid(), "cwd": cwd, "engine": "builtin",
           "fallback_reason": _state.get("fallback_reason")})

    while True:
        try:
            msg = _requests.get()
            if msg is None or msg.get("type") == "shutdown":
                break
            if msg.get("type") == "execute":
                _run(msg)
            elif msg.get("type") == "evaluate":
                _evaluate(msg)
        except KeyboardInterrupt:
            continue
        except BaseException as e:  # noqa
            _kernel_log("qmd kernel internal error: %r" % (e,))
    try:
        _flush_streams()
    finally:
        os._exit(0)


if __name__ == "__main__":
    main()
