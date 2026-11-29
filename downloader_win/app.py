"""API web Flask + service de l'interface (HTML/CSS/JS)."""

from __future__ import annotations

import os
import re
import subprocess
import sys
from pathlib import Path

from flask import Flask, jsonify, request, send_from_directory

from . import APP_NAME, __version__
from .engine import DownloadEngine
from .store import Store
from .utils import is_valid_url

STATIC_DIR = Path(__file__).parent / "static"

_URL_SPLIT = re.compile(r"[\s,;]+")
_URL_FINDER = re.compile(r"https?://[^\s<>\"']+")


def extract_urls(text: str) -> list[str]:
    """Extrait et valide les URLs d'un texte (une ou plusieurs, séparées)."""
    urls: list[str] = []
    for token in _URL_SPLIT.split((text or "").strip()):
        token = token.strip().strip("[](){}<>.,;\"'")
        if not token:
            continue
        if is_valid_url(token):
            urls.append(token)
            continue
        for match in _URL_FINDER.findall(token):
            if is_valid_url(match):
                urls.append(match)
    # Dédoublonne en gardant l'ordre.
    seen: set[str] = set()
    ordered: list[str] = []
    for url in urls:
        if url not in seen:
            seen.add(url)
            ordered.append(url)
    return ordered


def create_app(store: Store | None = None) -> Flask:
    store = store or Store()
    store.load()

    app = Flask(__name__, static_folder=None)
    app.config["JSON_AS_ASCII"] = False

    engine = DownloadEngine(store)
    app.extensions["download_engine"] = engine

    # -------------------------------------------------------------- #
    # Interface
    # -------------------------------------------------------------- #
    @app.get("/")
    def index():
        return send_from_directory(STATIC_DIR, "index.html")

    @app.get("/static/<path:filename>")
    def static_files(filename: str):
        return send_from_directory(STATIC_DIR, filename)

    # -------------------------------------------------------------- #
    # État
    # -------------------------------------------------------------- #
    @app.get("/api/state")
    def api_state():
        state = engine.state()
        state["app"] = {"name": APP_NAME, "version": __version__}
        return jsonify(state)

    # -------------------------------------------------------------- #
    # Téléchargements
    # -------------------------------------------------------------- #
    @app.post("/api/downloads")
    def api_add():
        data = request.get_json(silent=True) or {}
        raw = data.get("urls") or data.get("url") or ""
        if isinstance(raw, str):
            urls = extract_urls(raw)
        elif isinstance(raw, list):
            urls = [u for u in raw if is_valid_url(u)]
        else:
            urls = []
        if not urls:
            return jsonify({"error": "Aucune URL valide détectée"}), 400

        directory = (data.get("directory") or "").strip()
        created = []
        errors = []
        for url in urls:
            try:
                task = engine.add(url, directory=directory)
                created.append(task.to_dict())
            except ValueError as exc:
                errors.append({"url": url, "error": str(exc)})
        return jsonify({"created": created, "errors": errors}), (
            201 if created else 400
        )

    @app.post("/api/downloads/<task_id>/<action>")
    def api_action(task_id: str, action: str):
        try:
            if action == "pause":
                task = engine.pause(task_id)
            elif action == "resume":
                task = engine.resume(task_id)
            elif action == "cancel":
                task = engine.cancel(task_id)
            elif action == "retry":
                task = engine.retry(task_id)
            else:
                return jsonify({"error": "Action inconnue"}), 404
        except KeyError:
            return jsonify({"error": "Téléchargement introuvable"}), 404
        return jsonify(task.to_dict())

    @app.post("/api/downloads/<task_id>/remove")
    def api_remove(task_id: str):
        data = request.get_json(silent=True) or {}
        try:
            engine.remove(task_id, delete_file=bool(data.get("delete_file")))
        except KeyError:
            return jsonify({"error": "Téléchargement introuvable"}), 404
        return jsonify({"ok": True})

    @app.post("/api/queue/<action>")
    def api_queue(action: str):
        if action == "pause_all":
            engine.pause_all()
        elif action == "resume_all":
            engine.resume_all()
        else:
            return jsonify({"error": "Action inconnue"}), 404
        return jsonify(engine.state())

    # -------------------------------------------------------------- #
    # Dossier de téléchargement
    # -------------------------------------------------------------- #
    @app.post("/api/open-folder")
    def api_open_folder():
        data = request.get_json(silent=True) or {}
        path = (data.get("path") or "").strip() or store.effective_download_dir()
        path = os.path.abspath(path)
        if not os.path.isdir(path):
            os.makedirs(path, exist_ok=True)
        try:
            if sys.platform == "win32":
                os.startfile(path)  # noqa: S606
            elif sys.platform == "darwin":
                subprocess.Popen(["open", path])
            else:
                subprocess.Popen(["xdg-open", path])
        except Exception as exc:  # noqa: BLE001
            return jsonify({"ok": False, "error": str(exc)}), 500
        return jsonify({"ok": True, "path": path})

    # -------------------------------------------------------------- #
    # Paramètres
    # -------------------------------------------------------------- #
    @app.post("/api/settings")
    def api_settings():
        data = request.get_json(silent=True) or {}
        allowed = {
            "download_dir": str,
            "max_concurrent": int,
            "connections_per_download": int,
            "speed_limit_kbps": int,
            "auto_resume_on_start": bool,
            "notifications": bool,
            "max_retries": int,
        }
        patch: dict = {}
        for key, caster in allowed.items():
            if key not in data:
                continue
            value = data[key]
            try:
                if caster is bool:
                    patch[key] = bool(value)
                elif caster is int:
                    patch[key] = max(0, int(value))
                else:
                    patch[key] = str(value)
            except (TypeError, ValueError):
                return jsonify({"error": f"Valeur invalide pour {key}"}), 400

        # Contraintes raisonnables.
        if "max_concurrent" in patch:
            patch["max_concurrent"] = min(10, max(1, patch["max_concurrent"]))
        if "connections_per_download" in patch:
            patch["connections_per_download"] = min(
                16, max(1, patch["connections_per_download"])
            )
        if "max_retries" in patch:
            patch["max_retries"] = min(10, max(0, patch["max_retries"]))

        settings = store.update_settings(patch)
        if "speed_limit_kbps" in patch:
            engine.limiter.set_rate_kbps(patch["speed_limit_kbps"])
        if "download_dir" in patch:
            try:
                store.effective_download_dir()
            except OSError as exc:
                return jsonify({"error": f"Dossier inaccessible : {exc}"}), 400
        return jsonify(settings)

    return app


def run_server(host: str = "127.0.0.1", port: int = 0) -> None:
    from werkzeug.serving import make_server

    app = create_app()
    server = make_server(host, port, app, threaded=True)
    print(f"{APP_NAME} — http://{host}:{server.server_port}/", flush=True)
    server.serve_forever()
