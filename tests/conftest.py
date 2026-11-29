"""Fixtures de test : serveur HTTP local avec support des plages Range."""

from __future__ import annotations

import hashlib
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from downloader_win.engine import DownloadEngine
from downloader_win.store import Store

# Contenu déterministe de 6 Mo (assez pour le multi-segments).
BIG_SIZE = 6 * 1024 * 1024
SMALL_SIZE = 300 * 1024


def make_content(size: int) -> bytes:
    # Motif déterministe simple et rapide.
    pattern = bytes(range(256))
    reps, rem = divmod(size, 256)
    return pattern * reps + pattern[:rem]


class RangeHandler(BaseHTTPRequestHandler):
    """Sert /big.bin et /small.bin avec Range ; /norange/* sans Range."""

    protocol_version = "HTTP/1.1"

    def log_message(self, *args):  # silence
        pass

    def _payload(self) -> tuple[bytes, str, bool]:
        path = self.path.split("?")[0]
        supports_range = True
        if path.startswith("/big"):
            data = make_content(BIG_SIZE)
            name = "big.bin"
        elif path.startswith("/small"):
            data = make_content(SMALL_SIZE)
            name = "small.bin"
        elif path.startswith("/slownorange"):
            # Sans Range ET lent : idéal pour tester pause/reprise.
            data = make_content(SMALL_SIZE)
            name = "slownorange.bin"
            supports_range = False
        elif path.startswith("/norange"):
            data = make_content(SMALL_SIZE)
            name = "norange.bin"
            supports_range = False
        elif path.startswith("/slow"):
            data = make_content(SMALL_SIZE)
            name = "slow.bin"
        elif path.startswith("/nodisposition"):
            data = make_content(50 * 1024)
            name = ""
        else:
            return b"", "", True
        return data, name, supports_range

    def _common_headers(self, length: int, name: str, supports_range: bool):
        self.send_header("Content-Length", str(length))
        self.send_header("Content-Type", "application/octet-stream")
        if supports_range:
            self.send_header("Accept-Ranges", "bytes")
        else:
            self.send_header("Accept-Ranges", "none")
        if name:
            self.send_header("Content-Disposition", f'attachment; filename="{name}"')
        self.send_header("ETag", '"test-etag-1"')

    def do_HEAD(self):
        data, name, supports_range = self._payload()
        if not data:
            self.send_error(404)
            return
        self.send_response(200)
        self._common_headers(len(data), name, supports_range)
        self.end_headers()

    def do_GET(self):
        data, name, supports_range = self._payload()
        if not data:
            self.send_error(404)
            return

        rng = self.headers.get("Range")
        if rng and supports_range and rng.startswith("bytes="):
            spec = rng[6:]
            start_s, _, end_s = spec.partition("-")
            try:
                start = int(start_s) if start_s else 0
                end = int(end_s) if end_s else len(data) - 1
            except ValueError:
                start, end = 0, len(data) - 1
            end = min(end, len(data) - 1)
            if start > end or start >= len(data):
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{len(data)}")
                self.end_headers()
                return
            body = data[start:end + 1]
            self.send_response(206)
            self.send_header("Content-Range",
                             f"bytes {start}-{end}/{len(data)}")
            self._common_headers(len(body), name, supports_range)
            self.end_headers()
            self._send_body(body)
            return

        # Flux complet (200).
        self.send_response(200)
        self._common_headers(len(data), name, supports_range)
        self.end_headers()
        self._send_body(data)

    def _send_body(self, body: bytes) -> None:
        """Envoie le corps ; /slow est limité à ~250 Ko/s (200 et 206)."""
        if self.path.startswith("/slow"):
            chunk = 8 * 1024
            for i in range(0, len(body), chunk):
                self.wfile.write(body[i:i + chunk])
                self.wfile.flush()
                time.sleep(chunk / (250 * 1024))
        else:
            self.wfile.write(body)


@pytest.fixture(scope="session")
def http_server():
    server = ThreadingHTTPServer(("127.0.0.1", 0), RangeHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    yield f"http://127.0.0.1:{server.server_address[1]}"
    server.shutdown()


@pytest.fixture
def store(tmp_path):
    st = Store(state_path=str(tmp_path / "state.json"))
    st.load()
    # Dossier de téléchargement isolé par test.
    st.settings["download_dir"] = str(tmp_path / "dl")
    return st


@pytest.fixture
def engine(store):
    eng = DownloadEngine(store)
    yield eng
    eng.shutdown()


def wait_status(engine, task_id, statuses, timeout=40):
    """Attend que la tâche atteigne un des statuts donnés."""
    if isinstance(statuses, str):
        statuses = {statuses}
    else:
        statuses = set(statuses)
    deadline = time.time() + timeout
    task = None
    while time.time() < deadline:
        task = engine.get(task_id)
        if task.status in statuses:
            return task
        time.sleep(0.05)
    raise AssertionError(
        f"statut attendu {statuses}, obtenu {task.status if task else '?'} "
        f"(erreur: {task.error if task else ''})"
    )


def file_md5(path: str) -> str:
    h = hashlib.md5()
    with open(path, "rb") as fh:
        for block in iter(lambda: fh.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def content_md5(size: int) -> str:
    return hashlib.md5(make_content(size)).hexdigest()
