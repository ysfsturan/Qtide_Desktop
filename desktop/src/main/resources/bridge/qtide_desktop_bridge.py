"""Qtide desktop bridge: JSON-lines RPC over stdio in front of the unmodified Python bridges.

The Android app talks to ``qtide_apple.py`` and ``qtide_amazon.py`` through Chaquopy.
On Windows the same modules run in a regular CPython 3.13 process and this file is the
transport. The desktop app writes one JSON request per line to stdin::

    {"id": 1, "fn": "search", "args": ["C:/.../apple_state", "query", 20]}

and reads one JSON response per line from stdout::

    {"id": 1, "ok": true, "result": "<the JSON string the bridge function returned>"}
    {"id": 1, "ok": false, "error": "RuntimeError: ..."}

Requests are served on worker threads so a long download never blocks search or session
calls (the bridge modules keep their own locks, exactly like under Chaquopy). Anything the
bridge modules print is redirected to stderr so stdout stays a clean protocol channel.
"""

from __future__ import annotations

import importlib
import json
import os
import sys
import threading

MAX_WORKERS = 8


def _serve(module_name: str, out) -> int:
    here = os.path.dirname(os.path.abspath(__file__))
    if here not in sys.path:
        sys.path.insert(0, here)
    write_lock = threading.Lock()
    slots = threading.Semaphore(MAX_WORKERS)
    module = None
    module_error = None
    try:
        module = importlib.import_module(module_name)
    except Exception as exc:  # reported to the app on every call until the environment is fixed
        module_error = f"{type(exc).__name__}: {exc}"

    def send(payload: dict) -> None:
        data = (json.dumps(payload, ensure_ascii=True) + "\n").encode("ascii")
        with write_lock:
            out.write(data)
            out.flush()

    def run(request: dict) -> None:
        rid = request.get("id")
        fn = str(request.get("fn") or "")
        args = request.get("args") or []
        if fn == "__ping__":
            send({
                "id": rid,
                "ok": module is not None,
                "result": json.dumps({"module": module_name, "ready": module is not None}),
                "error": module_error or "",
            })
            return
        if module is None:
            send({"id": rid, "ok": False, "error": module_error or "module not loaded"})
            return
        target = getattr(module, fn, None)
        if not callable(target):
            send({"id": rid, "ok": False, "error": f"unknown function: {fn}"})
            return
        try:
            result = target(*args)
            if not isinstance(result, str):
                result = json.dumps(result)
            send({"id": rid, "ok": True, "result": result})
        except BaseException as exc:  # noqa: BLE001 - the bridge functions return JSON errors themselves
            send({"id": rid, "ok": False, "error": f"{type(exc).__name__}: {exc}"})

    def worker(request: dict) -> None:
        try:
            run(request)
        finally:
            slots.release()

    stdin = sys.stdin.buffer
    while True:
        raw = stdin.readline()
        if not raw:
            break
        line = raw.decode("utf-8", errors="replace").strip()
        if not line:
            continue
        try:
            request = json.loads(line)
        except Exception:
            continue
        if not isinstance(request, dict):
            continue
        slots.acquire()
        threading.Thread(target=worker, args=(request,), daemon=True).start()
    return 0


def main() -> int:
    if len(sys.argv) < 2:
        sys.stderr.write("usage: qtide_desktop_bridge.py <qtide_apple|qtide_amazon>\n")
        return 2
    # Keep the real stdout for the protocol only: stray print() calls go to stderr.
    out = sys.stdout.buffer
    sys.stdout = sys.stderr
    return _serve(sys.argv[1], out)


if __name__ == "__main__":
    sys.exit(main())
