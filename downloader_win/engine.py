"""Moteur de téléchargement.

Caractéristiques (inspiré de 1DM+ — SANS torrents) :
- Téléchargement multi-connexions (segments HTTP Range) ;
- Pause / Reprendre / Annuler / Réessayer ;
- Reprise des téléchargements interrompus (même après redémarrage) ;
- File d'attente avec nombre maximum de téléchargements simultanés ;
- Limiteur de vitesse global ;
- Détection automatique du nom de fichier (Content-Disposition) ;
- Catégorisation automatique (vidéo, audio, archive…) ;
- Nouvel essai automatique sur erreur transitoire.
"""

from __future__ import annotations

import os
import re
import threading
import time
import uuid
from dataclasses import dataclass, field, asdict
from typing import Any, Callable

import requests

from .store import Store
from .utils import (
    category_for,
    filename_from_url,
    is_valid_url,
    parse_content_disposition,
)

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/124.0.0.0 Safari/537.36 1DMWin/1.0"
)

STATUS_QUEUED = "queued"
STATUS_DOWNLOADING = "downloading"
STATUS_PAUSED = "paused"
STATUS_COMPLETED = "completed"
STATUS_ERROR = "error"

TRANSIENT = (
    requests.exceptions.ConnectionError,
    requests.exceptions.Timeout,
    requests.exceptions.ChunkedEncodingError,
)


class Cancelled(Exception):
    """Signale l'annulation ou la pause demandée par l'utilisateur."""


class SpeedLimiter:
    """Limiteur de vitesse global par jeton (octets/seconde)."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._rate = 0            # 0 = illimité (octets/s)
        self._tokens = 0.0
        self._last = time.monotonic()

    def set_rate_kbps(self, kbps: int) -> None:
        with self._lock:
            self._rate = max(0, int(kbps)) * 1024
            self._tokens = 0.0
            self._last = time.monotonic()

    def acquire(self, n: int, stop: threading.Event | None = None) -> None:
        with self._lock:
            rate = self._rate
            if rate <= 0:
                return
            now = time.monotonic()
            self._tokens = min(float(rate),
                               self._tokens + (now - self._last) * rate)
            self._last = now
            self._tokens -= n
            deficit = -self._tokens
        if deficit > 0:
            end = time.monotonic() + deficit / rate
            while True:
                remaining = end - time.monotonic()
                if remaining <= 0:
                    break
                if stop is not None and stop.is_set():
                    break
                time.sleep(min(0.1, remaining))


@dataclass
class Segment:
    index: int
    start: int
    end: int            # inclusif ; -1 = flux unique sans fin connue
    done: int = 0       # octets déjà téléchargés dans ce segment

    @property
    def total(self) -> int:
        return self.end - self.start + 1


@dataclass
class Task:
    id: str
    url: str
    filename: str = ""
    directory: str = ""
    size: int | None = None
    downloaded: int = 0
    status: str = STATUS_QUEUED
    speed: float = 0.0
    error: str = ""
    category: str = "other"
    supports_ranges: bool | None = None
    connections: int = 1
    segments: list[Segment] = field(default_factory=list)
    created_at: float = field(default_factory=time.time)
    finished_at: float | None = None
    retries: int = 0
    finalizing: bool = False

    # ---------------------------------------------------------------- #
    @property
    def part_path(self) -> str:
        return os.path.join(self.directory, self.filename + ".part")

    @property
    def final_path(self) -> str:
        return os.path.join(self.directory, self.filename)

    @property
    def progress(self) -> float:
        if not self.size:
            return 0.0
        return min(100.0, 100.0 * self.downloaded / self.size)

    def eta_seconds(self) -> float | None:
        if not self.size or self.speed <= 0:
            return None
        remaining = max(0, self.size - self.downloaded)
        return remaining / self.speed

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "url": self.url,
            "filename": self.filename or filename_from_url(self.url),
            "directory": self.directory,
            "size": self.size,
            "downloaded": self.downloaded,
            "progress": round(self.progress, 2),
            "status": self.status,
            "speed": round(self.speed, 1),
            "eta": self.eta_seconds(),
            "error": self.error,
            "category": self.category,
            "supports_ranges": self.supports_ranges,
            "connections": self.connections,
            "created_at": self.created_at,
            "finished_at": self.finished_at,
            "retries": self.retries,
        }


class DownloadWorker:
    """Un téléchargement : probe → segments → finalisation."""

    def __init__(self, engine: "DownloadEngine", task: Task) -> None:
        self.engine = engine
        self.task = task
        self.stop = threading.Event()      # pause ou annulation
        self.abort = False                 # True = annulation (supprime le .part)
        self.range_broken = threading.Event()  # serveur ignore Range
        self._thread: threading.Thread | None = None
        self._lock = threading.Lock()
        self._done_snapshot = 0

    # ---------------------------------------------------------------- #
    @property
    def active(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    def start(self) -> None:
        self.stop.clear()
        self.abort = False
        self.range_broken.clear()
        self._thread = threading.Thread(
            target=self._run_safe,
            name=f"dl-{self.task.filename or self.task.id[:8]}",
            daemon=True,
        )
        self._thread.start()

    def request_pause(self) -> None:
        self.abort = False
        self.stop.set()

    def request_cancel(self) -> None:
        self.abort = True
        self.stop.set()

    def join(self, timeout: float | None = None) -> None:
        if self._thread:
            self._thread.join(timeout)

    # ---------------------------------------------------------------- #
    def _run_safe(self) -> None:
        task = self.task
        try:
            self._run()
        except Cancelled:
            task.speed = 0.0
            if self.abort:
                self._cleanup_partial()
                task.status = STATUS_ERROR
                task.error = "Annulé"
            else:
                task.status = STATUS_PAUSED
                task.error = ""
            self.engine._on_worker_done(self)
        except Exception as exc:  # noqa: BLE001 — toute erreur → statut
            task.speed = 0.0
            message = str(exc) or exc.__class__.__name__
            max_retries = int(self.engine.store.settings.get("max_retries", 2))
            if not self.abort and task.retries < max_retries:
                task.retries += 1
                task.status = STATUS_QUEUED
                task.error = f"{message} (nouvel essai {task.retries}/{max_retries})"
            else:
                task.status = STATUS_ERROR
                task.error = message
            self.engine._on_worker_done(self)

    def _cleanup_partial(self) -> None:
        task = self.task
        try:
            if task.filename and os.path.exists(task.part_path):
                os.remove(task.part_path)
        except OSError:
            pass
        task.downloaded = 0
        task.segments = []
        task.size = None

    # ---------------------------------------------------------------- #
    def _run(self) -> None:
        task = self.task

        # 1) Sonde (HEAD, repli GET) si l'URL n'est pas encore résolue.
        if task.size is None or not task.filename:
            info = self.engine.probe(task.url)
            with self.engine._tasks_lock:
                if not task.filename:
                    task.filename = info["filename"]
                if not task.directory:
                    task.directory = self.engine.store.effective_download_dir()
                task.size = info["size"]
                task.supports_ranges = info["supports_ranges"]
                task.category = category_for(task.filename)

        if self.stop.is_set():
            raise Cancelled()

        # Évite d'écraser un fichier déjà présent et complet.
        if os.path.exists(task.final_path) and task.size:
            if os.path.getsize(task.final_path) == task.size:
                task.downloaded = task.size
                task.status = STATUS_COMPLETED
                task.finished_at = time.time()
                return

        os.makedirs(task.directory, exist_ok=True)

        # 2) Réserve un nom de fichier libre (« fichier (1).ext »).
        self.engine.reserve_paths(task)

        # 3) Prépare le fichier .part et les segments.
        fresh = not task.segments
        if fresh:
            self._init_segments()
        else:
            task.downloaded = sum(s.done for s in task.segments)

        if os.path.exists(task.part_path):
            current = os.path.getsize(task.part_path)
            if task.supports_ranges:
                # Un fichier pré-alloué a déjà la taille totale : seule la
                # reprise (compteurs sauvegardés) doit être resynchronisée.
                if not fresh:
                    self._resync_segments(current)
            else:
                # Flux non segmenté : le fichier grandit, sa taille fait foi.
                task.downloaded = current
                if task.segments:
                    task.segments[0].done = current
        elif fresh:
            pass  # _init_segments vient de créer le fichier
        else:
            # .part perdu : on repart de zéro proprement.
            for seg in task.segments:
                seg.done = 0
            task.downloaded = 0
            if task.supports_ranges and task.size:
                with open(task.part_path, "wb") as fh:
                    fh.truncate(task.size)

        task.connections = self._pick_connections()
        self._spawn_segments()

    def _pick_connections(self) -> int:
        task = self.task
        wanted = int(self.engine.store.settings.get("connections_per_download", 8))
        size = task.size
        if not task.supports_ranges or not size or size < 1024 * 1024:
            return 1                      # flux unique (petit fichier)
        if len(task.segments) > 1:
            return len(task.segments)     # reprise : garde la découpe
        max_by_size = max(1, size // (1024 * 1024))  # ≥ 1 Mo par segment
        return max(1, min(wanted, max_by_size))

    def _init_segments(self) -> None:
        task = self.task
        part = task.part_path
        size = task.size

        if task.supports_ranges and size and self._pick_connections() > 1:
            n = self._pick_connections()
            base, rem = divmod(size, n)
            segments: list[Segment] = []
            offset = 0
            for i in range(n):
                length = base + (1 if i < rem else 0)
                if length <= 0:
                    continue
                segments.append(Segment(index=i, start=offset,
                                        end=offset + length - 1))
                offset += length
            task.segments = segments or [Segment(0, 0, size - 1)]
            task.connections = len(task.segments)
            with open(part, "wb") as fh:        # pré-alloue
                fh.truncate(size)
        elif task.supports_ranges and size:
            task.segments = [Segment(index=0, start=0, end=size - 1)]
            task.connections = 1
            if not os.path.exists(part):
                with open(part, "wb") as fh:
                    fh.truncate(size)
        else:
            task.segments = [Segment(index=0, start=0, end=-1)]
            task.connections = 1
            if not os.path.exists(part):
                with open(part, "wb"):
                    pass

    def _resync_segments(self, current_size: int) -> None:
        """Réconcilie les compteurs de segments avec le fichier sur le disque."""
        task = self.task
        size = task.size or 0
        if not task.segments:
            return

        if len(task.segments) > 1:
            # Fichier pré-alloué : les compteurs viennent de l'état sauvegardé.
            if current_size < size:
                # Fichier tronqué/corrompu : on repart de zéro.
                for seg in task.segments:
                    seg.done = 0
            else:
                for seg in task.segments:
                    seg.done = max(0, min(seg.done, seg.total))
                if sum(s.done for s in task.segments) > size:
                    for seg in task.segments:
                        seg.done = 0
        else:
            seg = task.segments[0]
            if seg.end < 0:
                # Flux unique non pré-alloué : la taille réelle fait foi.
                seg.done = current_size
            else:
                # Fichier pré-alloué à la taille totale : le compteur
                # sauvegardé fait foi (les données sont flushées avant).
                seg.done = max(0, min(seg.done, seg.total))
        task.downloaded = sum(s.done for s in task.segments)

    # ---------------------------------------------------------------- #
    def _spawn_segments(self) -> None:
        threads: list[threading.Thread] = []
        for seg in self.task.segments:
            if seg.end >= 0 and seg.done >= seg.total:
                continue
            t = threading.Thread(
                target=self._segment_loop, args=(seg,),
                name=f"seg{seg.index}-{self.task.id[:6]}", daemon=True,
            )
            t.start()
            threads.append(t)
        for t in threads:
            t.join()

        # Serveur qui ignore malgré tout les plages Range → flux unique.
        if self.range_broken.is_set() and not self.stop.is_set():
            self.range_broken.clear()
            self._reinit_as_single_flux()
            self._spawn_segments()
            return

        if self.stop.is_set():
            raise Cancelled()
        self._finalize()

    def _reinit_as_single_flux(self) -> None:
        task = self.task
        task.supports_ranges = False
        task.connections = 1
        task.segments = [Segment(index=0, start=0, end=-1)]
        task.size = None
        task.downloaded = 0
        try:
            if os.path.exists(task.part_path):
                os.remove(task.part_path)
        except OSError:
            pass
        with open(task.part_path, "wb"):
            pass

    # ---------------------------------------------------------------- #
    def _segment_loop(self, seg: Segment) -> None:
        task = self.task
        settings = self.engine.store.settings
        part_size = max(16, int(settings.get("part_size_kb", 64))) * 1024
        timeout = (10, int(settings.get("read_timeout", 30)))
        headers = {"User-Agent": USER_AGENT, "Accept-Encoding": "identity"}
        ranged = seg.end >= 0
        attempts = 0
        mode = "r+b"

        if ranged:
            byte_start = seg.start + seg.done
            if byte_start > seg.end:
                return
        else:
            byte_start = seg.done
            if byte_start > 0:
                headers["Range"] = f"bytes={byte_start}-"

        while True:
            if self.stop.is_set() or self.range_broken.is_set():
                return
            try:
                if ranged:
                    byte_start = seg.start + seg.done
                    if byte_start > seg.end:
                        return
                    headers["Range"] = f"bytes={byte_start}-{seg.end}"

                with requests.get(
                    task.url, headers=headers, stream=True, timeout=timeout,
                    allow_redirects=True,
                ) as resp:
                    if resp.status_code >= 400:
                        raise requests.exceptions.HTTPError(
                            f"HTTP {resp.status_code}", response=resp
                        )

                    got_range = resp.status_code == 206
                    if "Range" in headers and not got_range:
                        # Le serveur a ignoré le Range → on repart de zéro.
                        if seg.done > 0 or ranged:
                            self.range_broken.set()
                            return
                    if ranged and got_range:
                        # Vérifie que le serveur renvoie bien notre plage.
                        cr = resp.headers.get("Content-Range", "")
                        m = re.match(r"bytes\s+(\d+)-", cr)
                        if m and int(m.group(1)) != byte_start:
                            if int(m.group(1)) < byte_start:
                                self.range_broken.set()
                                return

                    with open(task.part_path, mode) as fh:
                        fh.seek(byte_start)
                        if not ranged:
                            fh.truncate(byte_start)
                        for chunk in resp.iter_content(chunk_size=part_size):
                            if not chunk:
                                continue
                            if self.stop.is_set():
                                self._commit(seg, fh)
                                return
                            if self.range_broken.is_set():
                                return
                            fh.write(chunk)
                            fh.flush()
                            self._commit(seg, fh)
                            self.engine.limiter.acquire(len(chunk), self.stop)
                            if self.stop.is_set():
                                self._commit(seg, fh)
                                return

                    if ranged and seg.done < seg.total:
                        # Réponse trop courte : on continue (avec tentatives).
                        attempts += 1
                        if attempts > 5:
                            raise IOError("Segment incomplet après plusieurs essais")
                        time.sleep(0.3)
                        continue
                    if not ranged:
                        # Fin du flux : downloaded = taille réelle du fichier.
                        pass
                    return
            except Cancelled:
                raise
            except TRANSIENT as exc:
                attempts += 1
                if self.stop.is_set() or self.range_broken.is_set():
                    return
                if attempts > 5:
                    raise IOError(f"Connexion interrompue : {exc}") from exc
                time.sleep(min(8.0, 0.8 * attempts))
            except requests.exceptions.HTTPError as exc:
                code = exc.response.status_code if exc.response is not None else 0
                if code in (408, 429, 500, 502, 503, 504):
                    attempts += 1
                    if attempts > 5 or self.stop.is_set():
                        raise IOError(f"HTTP {code}") from exc
                    time.sleep(min(8.0, 0.8 * attempts))
                    continue
                raise

    def _commit(self, seg: Segment, fh: Any) -> None:
        pos = fh.tell()
        if seg.end < 0:
            seg.done = max(seg.done, pos)
        else:
            seg.done = max(seg.done, min(seg.total, pos - seg.start))
        with self._lock:
            self.task.downloaded = sum(s.done for s in self.task.segments)

    # ---------------------------------------------------------------- #
    def _finalize(self) -> None:
        task = self.task
        task.finalizing = True
        try:
            if task.supports_ranges is False or task.size is None:
                task.size = os.path.getsize(task.part_path)
            if task.size and task.downloaded < task.size:
                raise IOError(
                    f"Volume incomplet ({task.downloaded}/{task.size} octets)"
                )
            task.downloaded = task.size or os.path.getsize(task.part_path)
            os.replace(task.part_path, task.final_path)
            task.status = STATUS_COMPLETED
            task.error = ""
            task.finished_at = time.time()
            task.speed = 0.0
            self.engine._notify(task)
        finally:
            task.finalizing = False


class DownloadEngine:
    """Orchestre la file : concurrence, vitesse, persistance."""

    def __init__(self, store: Store,
                 on_update: Callable[[Task], None] | None = None) -> None:
        self.store = store
        self.limiter = SpeedLimiter()
        self._tasks_lock = threading.RLock()
        self._workers: dict[str, DownloadWorker] = {}
        self._tasks: dict[str, Task] = {}
        self._order: list[str] = []
        self._on_update = on_update
        self._stop = threading.Event()
        self._notified: set[str] = set()
        self._probe_session = requests.Session()
        self._probe_session.headers.update({"User-Agent": USER_AGENT})
        self.limiter.set_rate_kbps(int(store.settings.get("speed_limit_kbps", 0)))
        # Noms de fichiers réservés (chemin → id de tâche propriétaire).
        self._reserved: dict[str, str] = {}
        self._reserve_lock = threading.Lock()

        # Restaure l'état précédent.
        for raw in store.downloads:
            try:
                fields = {k: v for k, v in raw.items()
                          if k in Task.__dataclass_fields__ and k != "segments"}
                task = Task(**fields)
                task.segments = [Segment(**s) for s in raw.get("segments", [])]
                if task.status == STATUS_DOWNLOADING:
                    task.status = (
                        STATUS_QUEUED
                        if store.settings.get("auto_resume_on_start", True)
                        else STATUS_PAUSED
                    )
                task.speed = 0.0
                self._tasks[task.id] = task
                self._order.append(task.id)
                if task.filename and task.directory:
                    # En restauration, on réclame les fichiers connus (le .part
                    # existant appartient à cette tâche).
                    with self._reserve_lock:
                        for path in (task.final_path, task.part_path):
                            if path not in self._reserved:
                                self._reserved[path] = task.id
            except (TypeError, ValueError):
                continue

        self._scheduler = threading.Thread(
            target=self._schedule_loop, name="scheduler", daemon=True
        )
        self._scheduler.start()

    # -------------------------------------------------------------- #
    # Sonde serveur
    # -------------------------------------------------------------- #
    def probe(self, url: str, timeout: int | None = None) -> dict[str, Any]:
        timeout = timeout or int(self.store.settings.get("probe_timeout", 15))
        headers = {"User-Agent": USER_AGENT}
        filename: str | None = None
        size: int | None = None
        supports_ranges = False
        final_url = url

        try:
            resp = self._probe_session.head(
                url, headers=headers, timeout=timeout, allow_redirects=True
            )
            final_url = str(resp.url)
            if resp.status_code < 400:
                size, supports_ranges, filename = self._info_from_headers(
                    resp.headers
                )
            else:
                raise requests.HTTPError(f"HTTP {resp.status_code}")
        except requests.RequestException:
            # Certains serveurs refusent HEAD → GET avec plage 0-0.
            get_headers = {**headers, "Range": "bytes=0-0"}
            resp = self._probe_session.get(
                url, headers=get_headers, timeout=timeout, stream=True,
                allow_redirects=True,
            )
            with resp:
                if resp.status_code >= 400:
                    raise IOError(
                        f"Le serveur a répondu HTTP {resp.status_code}"
                    )
                final_url = str(resp.url)
                ranged = resp.status_code == 206
                size, supports_ranges, filename = self._info_from_headers(
                    resp.headers, ranged=ranged
                )
                if ranged and size is None:
                    cr = resp.headers.get("Content-Range", "")
                    m = re.search(r"/(\d+)\s*$", cr)
                    if m:
                        size = int(m.group(1))

        if not filename:
            filename = filename_from_url(final_url)
        if size == 0:
            size = None
            supports_ranges = False

        return {
            "size": size,
            "supports_ranges": supports_ranges,
            "filename": filename,
        }

    @staticmethod
    def _info_from_headers(
        headers: Any, ranged: bool = False
    ) -> tuple[int | None, bool, str | None]:
        filename = parse_content_disposition(headers.get("Content-Disposition"))
        accept = (headers.get("Accept-Ranges") or "").lower()
        supports = "bytes" in accept or ranged
        size: int | None = None
        if not ranged:
            length = headers.get("Content-Length")
            try:
                if length:
                    size = int(length)
            except ValueError:
                size = None
        if size is not None and size <= 0:
            size = None
            supports = False
        return size, supports, filename

    # -------------------------------------------------------------- #
    # Actions
    # -------------------------------------------------------------- #
    def reserve_paths(self, task: Task) -> None:
        """Réserve le nom de fichier de la tâche (anti-collision)."""
        if not task.filename or not task.directory:
            return
        with self._reserve_lock:
            self._reserve_locked(task, rename_on_conflict=True)

    def _reserve_locked(self, task: Task, rename_on_conflict: bool) -> None:
        def path_free(path: str) -> bool:
            owner = self._reserved.get(path)
            if owner is not None and owner != task.id:
                return False                    # appartenant à une autre tâche
            if path.endswith(".part"):
                # Notre propre .part est libre pour nous ; un .part étranger
                # (non réservé) impose un autre nom.
                return owner == task.id or not os.path.exists(path)
            # Fichier final : jamais d'écrasement (l'identique complet a été
            # traité plus tôt).
            return not os.path.exists(path)

        old_final = os.path.join(task.directory, task.filename)
        stem, dot, ext = task.filename.rpartition(".")
        if not dot:
            stem, ext = task.filename, ""
        names = [task.filename]
        if rename_on_conflict:
            names += [
                (f"{stem} ({i}){dot}{ext}" if dot else f"{stem} ({i})")
                for i in range(1, 1000)
            ]
        for name in names:
            final = os.path.join(task.directory, name)
            part = final + ".part"
            if path_free(final) and path_free(part):
                if name != task.filename:
                    # Renommage : libère l'ancienne réservation.
                    for path in (old_final, old_final + ".part"):
                        if self._reserved.get(path) == task.id:
                            self._reserved.pop(path, None)
                    task.filename = name
                self._reserved[final] = task.id
                self._reserved[part] = task.id
                return
        if rename_on_conflict:
            raise IOError("Impossible de réserver un nom de fichier libre")

    def release_paths(self, task: Task) -> None:
        if not task.filename or not task.directory:
            return
        final = os.path.join(task.directory, task.filename)
        with self._reserve_lock:
            for path in (final, final + ".part"):
                if self._reserved.get(path) == task.id:
                    self._reserved.pop(path, None)

    def add(self, url: str, directory: str = "") -> Task:
        url = (url or "").strip()
        if not is_valid_url(url):
            raise ValueError("URL invalide (http/https uniquement)")
        task = Task(
            id=uuid.uuid4().hex[:12],
            url=url,
            filename="",
            directory=directory or self.store.effective_download_dir(),
            category=category_for(filename_from_url(url)),
        )
        with self._tasks_lock:
            self._tasks[task.id] = task
            self._order.append(task.id)
        self._persist()
        return task

    def get(self, task_id: str) -> Task:
        with self._tasks_lock:
            task = self._tasks.get(task_id)
        if task is None:
            raise KeyError(task_id)
        return task

    def pause(self, task_id: str) -> Task:
        task = self.get(task_id)
        with self._tasks_lock:
            if task.status == STATUS_DOWNLOADING:
                worker = self._workers.get(task.id)
                if worker:
                    worker.request_pause()
                else:
                    task.status = STATUS_PAUSED
            elif task.status == STATUS_QUEUED:
                task.status = STATUS_PAUSED
        self._persist()
        return task

    def resume(self, task_id: str) -> Task:
        task = self.get(task_id)
        with self._tasks_lock:
            if task.status in (STATUS_PAUSED, STATUS_ERROR):
                task.status = STATUS_QUEUED
                task.error = ""
                task.retries = 0
        self._persist()
        return task

    def cancel(self, task_id: str) -> Task:
        task = self.get(task_id)
        with self._tasks_lock:
            worker = self._workers.get(task_id)
            if task.status == STATUS_DOWNLOADING and worker:
                worker.request_cancel()
            elif task.status in (STATUS_QUEUED, STATUS_PAUSED):
                try:
                    if task.filename and os.path.exists(task.part_path):
                        os.remove(task.part_path)
                except OSError:
                    pass
                task.downloaded = 0
                task.segments = []
                task.size = None
                task.status = STATUS_ERROR
                task.error = "Annulé"
        self._persist()
        return task

    def retry(self, task_id: str) -> Task:
        task = self.get(task_id)
        with self._tasks_lock:
            task.retries = 0
            task.error = ""
            task.status = STATUS_QUEUED
        self._persist()
        return task

    def remove(self, task_id: str, delete_file: bool = False) -> None:
        task = self.get(task_id)
        with self._tasks_lock:
            worker = self._workers.get(task_id)
        if worker:
            worker.request_cancel()
            worker.join(timeout=15)
        if delete_file:
            for path in (getattr(task, "final_path", ""), task.part_path):
                try:
                    if path and os.path.exists(path):
                        os.remove(path)
                except OSError:
                    pass
        with self._tasks_lock:
            self._tasks.pop(task_id, None)
            self._workers.pop(task_id, None)
            if task_id in self._order:
                self._order.remove(task_id)
        self.release_paths(task)
        self._persist()

    def pause_all(self) -> None:
        with self._tasks_lock:
            ids = list(self._tasks)
        for tid in ids:
            self.pause(tid)

    def resume_all(self) -> None:
        with self._tasks_lock:
            for task in self._tasks.values():
                if task.status in (STATUS_PAUSED, STATUS_ERROR):
                    task.status = STATUS_QUEUED
                    task.error = ""
                    task.retries = 0
        self._persist()

    # -------------------------------------------------------------- #
    # Boucle de planification
    # -------------------------------------------------------------- #
    def _schedule_loop(self) -> None:
        last_sample = time.monotonic()
        while not self._stop.is_set():
            try:
                self._tick()
            except Exception:  # noqa: BLE001 — la boucle ne doit jamais mourir
                pass
            now = time.monotonic()
            if now - last_sample >= 1.0:
                self._sample_speeds(now - last_sample)
                last_sample = now
            self._stop.wait(0.4)

    def _tick(self) -> None:
        max_concurrent = max(1, int(self.store.settings.get("max_concurrent", 3)))
        with self._tasks_lock:
            active = [w for w in self._workers.values()
                      if w.active and not w.stop.is_set()]
            slots = max_concurrent - len(active)
            if slots <= 0:
                return
            for task_id in self._order:
                if slots <= 0:
                    break
                task = self._tasks.get(task_id)
                if task is None or task.status != STATUS_QUEUED:
                    continue
                worker = self._workers.get(task_id)
                if worker and worker.active:
                    continue
                worker = DownloadWorker(self, task)
                self._workers[task_id] = worker
                task.status = STATUS_DOWNLOADING
                task.error = ""
                worker.start()
                slots -= 1

    def _sample_speeds(self, elapsed: float) -> None:
        with self._tasks_lock:
            workers = dict(self._workers)
            for task_id, task in self._tasks.items():
                worker = workers.get(task_id)
                if (worker and worker.active
                        and task.status == STATUS_DOWNLOADING
                        and not worker.stop.is_set()):
                    current = task.downloaded
                    delta = max(0, current - worker._done_snapshot)
                    worker._done_snapshot = current
                    inst = delta / max(elapsed, 0.001)
                    task.speed = task.speed * 0.55 + inst * 0.45
                else:
                    task.speed = 0.0

    def _on_worker_done(self, worker: DownloadWorker) -> None:
        task = worker.task
        task.speed = 0.0
        with self._tasks_lock:
            self._workers.pop(task.id, None)
        self._persist()

    def _notify(self, task: Task) -> None:
        if self._on_update and task.id not in self._notified:
            self._notified.add(task.id)
            try:
                self._on_update(task)
            except Exception:  # noqa: BLE001
                pass

    # -------------------------------------------------------------- #
    # État / persistance
    # -------------------------------------------------------------- #
    def state(self) -> dict[str, Any]:
        with self._tasks_lock:
            tasks = [self._tasks[tid].to_dict() for tid in self._order
                     if tid in self._tasks]
            total_speed = sum(t["speed"] for t in tasks
                              if t["status"] == STATUS_DOWNLOADING)
            counts: dict[str, int] = {}
            for t in tasks:
                counts[t["status"]] = counts.get(t["status"], 0) + 1
        return {
            "downloads": tasks,
            "total_speed": round(total_speed, 1),
            "counts": counts,
            "settings": dict(self.store.settings),
            "download_dir": self.store.effective_download_dir(),
        }

    def _persist(self) -> None:
        with self._tasks_lock:
            payload = []
            for tid in self._order:
                task = self._tasks.get(tid)
                if task is None:
                    continue
                d = asdict(task)
                d.pop("finalizing", None)
                payload.append(d)
        self.store.downloads = payload
        self.store.save_soon()

    def shutdown(self) -> None:
        self._stop.set()
        with self._tasks_lock:
            workers = list(self._workers.values())
        for worker in workers:
            worker.request_pause()
        for worker in workers:
            worker.join(timeout=8)
        if self._scheduler.is_alive():
            self._scheduler.join(timeout=3)
        with self._tasks_lock:
            for task in self._tasks.values():
                if task.status == STATUS_DOWNLOADING:
                    task.status = STATUS_QUEUED
        self._persist()
        self.store.save()
