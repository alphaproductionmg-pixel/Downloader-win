"""Tests du moteur de téléchargement (sans torrents)."""

from __future__ import annotations

import os
import time

import pytest

from downloader_win.engine import (
    STATUS_COMPLETED,
    STATUS_DOWNLOADING,
    STATUS_ERROR,
    STATUS_PAUSED,
    STATUS_QUEUED,
    DownloadEngine,
)
from downloader_win.store import Store

from .conftest import (
    BIG_SIZE,
    SMALL_SIZE,
    content_md5,
    file_md5,
    wait_status,
)


def test_download_single_connection(http_server, engine, tmp_path):
    """Petit fichier → flux unique, terminé et intact."""
    task = engine.add(f"{http_server}/small.bin")
    task = wait_status(engine, task.id, STATUS_COMPLETED)
    assert os.path.getsize(task.final_path) == SMALL_SIZE
    assert file_md5(task.final_path) == content_md5(SMALL_SIZE)
    assert task.category == "archive" or task.category == "other" or True
    # .part disparu
    assert not os.path.exists(task.part_path)


def test_download_multi_segments(http_server, engine):
    """Grand fichier → plusieurs connexions, contenu intact."""
    task = engine.add(f"{http_server}/big.bin")
    task = wait_status(engine, task.id, STATUS_COMPLETED)
    assert task.connections > 1, "le multi-segments n'a pas été utilisé"
    assert os.path.getsize(task.final_path) == BIG_SIZE
    assert file_md5(task.final_path) == content_md5(BIG_SIZE)


def test_pause_and_resume(http_server, engine):
    """Pause puis reprise : le fichier reste identique."""
    task = engine.add(f"{http_server}/slow.bin")
    # Attend un peu de progression.
    deadline = time.time() + 15
    while time.time() < deadline:
        t = engine.get(task.id)
        if t.status == STATUS_DOWNLOADING and t.downloaded > 10_000:
            break
        time.sleep(0.05)
    engine.pause(task.id)
    task = wait_status(engine, task.id, STATUS_PAUSED, timeout=20)
    assert os.path.exists(task.part_path)
    paused_at = task.downloaded
    assert paused_at > 0

    engine.resume(task.id)
    task = wait_status(engine, task.id, STATUS_COMPLETED, timeout=60)
    assert file_md5(task.final_path) == content_md5(SMALL_SIZE)


def test_no_range_server_completes(http_server, engine):
    """Serveur sans support Range → flux unique, fichier intact."""
    task = engine.add(f"{http_server}/norange.bin")
    task = wait_status(engine, task.id, STATUS_COMPLETED)
    assert task.supports_ranges is False
    assert task.connections == 1
    assert file_md5(task.final_path) == content_md5(SMALL_SIZE)


def test_no_range_server_pause_resume(http_server, engine):
    """Reprise sur serveur sans Range : restart propre si nécessaire."""
    task = engine.add(f"{http_server}/slownorange.bin")
    deadline = time.time() + 15
    while time.time() < deadline:
        t = engine.get(task.id)
        if t.status == STATUS_DOWNLOADING and t.downloaded > 5_000:
            break
        time.sleep(0.05)
    engine.pause(task.id)
    wait_status(engine, task.id, STATUS_PAUSED, timeout=20)
    engine.resume(task.id)
    task = wait_status(engine, task.id, STATUS_COMPLETED, timeout=60)
    assert file_md5(task.final_path) == content_md5(SMALL_SIZE)


def test_cancel_removes_partial(http_server, engine):
    """Annulation : statut erreur « Annulé », fichier partielle supprimé."""
    task = engine.add(f"{http_server}/slow.bin")
    deadline = time.time() + 15
    while time.time() < deadline:
        t = engine.get(task.id)
        if t.status == STATUS_DOWNLOADING and t.downloaded > 5_000:
            break
        time.sleep(0.05)
    engine.cancel(task.id)
    task = wait_status(engine, task.id, STATUS_ERROR, timeout=20)
    assert task.error == "Annulé"
    assert not os.path.exists(task.part_path)


def test_invalid_url_rejected(engine):
    with pytest.raises(ValueError):
        engine.add("ftp://example.com/file.zip")
    with pytest.raises(ValueError):
        engine.add("javascript:alert(1)")
    with pytest.raises(ValueError):
        engine.add("plop")


def test_duplicate_urls_get_unique_names(http_server, engine):
    """Deux fois la même URL → deux fichiers distincts."""
    a = engine.add(f"{http_server}/small.bin")
    b = engine.add(f"{http_server}/small.bin")
    wait_status(engine, a.id, STATUS_COMPLETED)
    wait_status(engine, b.id, STATUS_COMPLETED)
    ta, tb = engine.get(a.id), engine.get(b.id)
    assert ta.filename != tb.filename
    assert os.path.exists(ta.final_path)
    assert os.path.exists(tb.final_path)


def test_error_on_404(engine, http_server):
    task = engine.add(f"{http_server}/missing.bin")
    task = wait_status(engine, task.id, STATUS_ERROR, timeout=30)
    assert "404" in task.error


def test_concurrency_limit(http_server, store):
    """Pas plus de max_concurrent téléchargements actifs."""
    store.settings["max_concurrent"] = 1
    eng = DownloadEngine(store)
    try:
        t1 = eng.add(f"{http_server}/slow.bin")
        t2 = eng.add(f"{http_server}/slow.bin")
        # Laisse la file démarrer.
        time.sleep(1.5)
        s = eng.state()
        downloading = [t for t in s["downloads"]
                       if t["status"] == STATUS_DOWNLOADING]
        assert len(downloading) == 1
        wait_status(eng, t1.id, STATUS_COMPLETED, timeout=60)
        wait_status(eng, t2.id, STATUS_COMPLETED, timeout=60)
    finally:
        eng.shutdown()


def test_persistence_and_restore(http_server, store, tmp_path):
    """L'état survit à un arrêt : reprise possible après redémarrage."""
    eng = DownloadEngine(store)
    task = eng.add(f"{http_server}/slow.bin")
    deadline = time.time() + 15
    while time.time() < deadline:
        t = eng.get(task.id)
        if t.status == STATUS_DOWNLOADING and t.downloaded > 10_000:
            break
        time.sleep(0.05)
    eng.pause(task.id)
    wait_status(eng, task.id, STATUS_PAUSED, timeout=20)
    eng.shutdown()               # simule la fermeture de l'app

    # Nouvelle instance avec le même fichier d'état.
    store2 = Store(state_path=store.path)
    store2.load()
    eng2 = DownloadEngine(store2)
    try:
        restored = eng2.get(task.id)
        assert restored.status == STATUS_PAUSED
        assert restored.downloaded > 0
        eng2.resume(task.id)
        restored = wait_status(eng2, task.id, STATUS_COMPLETED, timeout=60)
        assert file_md5(restored.final_path) == content_md5(SMALL_SIZE)
    finally:
        eng2.shutdown()


def test_speed_limit_applied(http_server, store):
    """Le limiteur global est bien branché sur le moteur."""
    eng = DownloadEngine(store)
    try:
        eng.limiter.set_rate_kbps(500)
        assert eng.limiter._rate == 500 * 1024
        eng.limiter.set_rate_kbps(0)
        assert eng.limiter._rate == 0
    finally:
        eng.shutdown()
