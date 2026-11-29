"""Persistance : paramètres + état de la file de téléchargements (JSON)."""

from __future__ import annotations

import json
import os
import threading
import time
from pathlib import Path
from typing import Any

DEFAULT_SETTINGS: dict[str, Any] = {
    # Dossier de téléchargement ("" = ~/Downloads/1DMWin)
    "download_dir": "",
    "max_concurrent": 3,
    "connections_per_download": 8,
    "speed_limit_kbps": 0,          # 0 = illimité
    "auto_resume_on_start": True,
    "notifications": True,
    "max_retries": 2,
    "part_size_kb": 64,             # taille des blocs lus par les segments
    "probe_timeout": 15,
    "read_timeout": 30,
}


def default_download_dir() -> str:
    return os.path.join(str(Path.home()), "Downloads", "1DMWin")


class Store:
    """Stocke les réglages et les tâches dans un fichier JSON unique."""

    def __init__(self, state_path: str | None = None) -> None:
        if state_path is None:
            base = os.environ.get("DLW_STATE_DIR") or os.path.join(
                str(Path.home()), ".downloader-win"
            )
            state_path = os.path.join(base, "state.json")
        self.path = state_path
        self._lock = threading.RLock()
        self.settings: dict[str, Any] = dict(DEFAULT_SETTINGS)
        self.downloads: list[dict[str, Any]] = []
        self._dirty = False

    # ------------------------------------------------------------------ #
    def load(self) -> None:
        with self._lock:
            if not os.path.exists(self.path):
                return
            try:
                with open(self.path, "r", encoding="utf-8") as fh:
                    data = json.load(fh)
            except (OSError, json.JSONDecodeError):
                return
            settings = data.get("settings") or {}
            self.settings.update(
                {k: v for k, v in settings.items() if k in DEFAULT_SETTINGS}
            )
            self.downloads = data.get("downloads") or []

    def save(self) -> None:
        with self._lock:
            os.makedirs(os.path.dirname(self.path), exist_ok=True)
            tmp = self.path + ".tmp"
            payload = {"version": 1, "settings": self.settings,
                       "downloads": self.downloads, "saved_at": time.time()}
            with open(tmp, "w", encoding="utf-8") as fh:
                json.dump(payload, fh, ensure_ascii=False, indent=1)
            os.replace(tmp, self.path)
            self._dirty = False

    def save_soon(self, delay: float = 0.5) -> None:
        """Sauvegarde débouncée (appelée après chaque mutation)."""
        with self._lock:
            if self._dirty:
                return
            self._dirty = True
        timer = threading.Timer(delay, self._save_if_dirty)
        timer.daemon = True
        timer.start()

    def _save_if_dirty(self) -> None:
        with self._lock:
            self._dirty = False
        self.save()

    # ------------------------------------------------------------------ #
    def update_settings(self, patch: dict[str, Any]) -> dict[str, Any]:
        with self._lock:
            for key, value in patch.items():
                if key in DEFAULT_SETTINGS:
                    self.settings[key] = value
        self.save_soon()
        return dict(self.settings)

    def effective_download_dir(self) -> str:
        configured = (self.settings.get("download_dir") or "").strip()
        path = configured or default_download_dir()
        os.makedirs(path, exist_ok=True)
        return path
