"""Tests de l'API Flask."""

from __future__ import annotations

import time

import pytest

from downloader_win.app import create_app, extract_urls
from downloader_win.store import Store


@pytest.fixture
def client(tmp_path):
    store = Store(state_path=str(tmp_path / "state.json"))
    store.load()
    app = create_app(store)
    app.config["TESTING"] = True
    with app.test_client() as c:
        yield c
    app.extensions["download_engine"].shutdown()


def test_index_served(client):
    res = client.get("/")
    assert res.status_code == 200
    assert b"1DM Win" in res.data


def test_state_initial(client):
    res = client.get("/api/state")
    assert res.status_code == 200
    data = res.get_json()
    assert data["downloads"] == []
    assert "max_concurrent" in data["settings"]


def test_add_invalid_url(client):
    res = client.post("/api/downloads", json={"urls": "pas-une-url"})
    assert res.status_code == 400
    assert "error" in res.get_json()


def test_add_and_remove(client, http_server):
    res = client.post(
        "/api/downloads",
        json={"urls": f"{http_server}/small.bin"},
    )
    assert res.status_code == 201
    created = res.get_json()["created"]
    assert len(created) == 1
    task_id = created[0]["id"]

    # Laisse le téléchargement se terminer.
    deadline = time.time() + 40
    status = None
    while time.time() < deadline:
        data = client.get("/api/state").get_json()
        task = next(t for t in data["downloads"] if t["id"] == task_id)
        status = task["status"]
        if status == "completed":
            break
        time.sleep(0.1)
    assert status == "completed"

    res = client.post(f"/api/downloads/{task_id}/remove", json={})
    assert res.status_code == 200
    data = client.get("/api/state").get_json()
    assert data["downloads"] == []


def test_batch_urls(client, http_server):
    text = (
        f"{http_server}/big.bin\n"
        f"{http_server}/small.bin  ;  https://example.com/x.zip\n"
        "url-invalide"
    )
    res = client.post("/api/downloads", json={"urls": text})
    assert res.status_code == 201
    assert len(res.get_json()["created"]) == 3


def test_action_unknown_task(client):
    res = client.post("/api/downloads/zzz/pause")
    assert res.status_code == 404


def test_settings_clamping(client):
    res = client.post("/api/settings", json={
        "max_concurrent": 99,
        "connections_per_download": -3,
        "speed_limit_kbps": 1500,
    })
    assert res.status_code == 200
    s = res.get_json()
    assert s["max_concurrent"] == 10
    assert s["connections_per_download"] == 1
    assert s["speed_limit_kbps"] == 1500


def test_settings_bad_value(client):
    res = client.post("/api/settings", json={"max_concurrent": "abc"})
    assert res.status_code == 400


def test_extract_urls():
    text = """
    https://a.com/f.zip, http://b.com/g.mp4;
    https://a.com/f.zip
    https://c.com/  "https://d.com/x"
    """
    urls = extract_urls(text)
    assert urls == [
        "https://a.com/f.zip",
        "http://b.com/g.mp4",
        "https://c.com/",
        "https://d.com/x",
    ]
    assert extract_urls("hello world") == []
    assert extract_urls("") == []
    assert extract_urls("ftp://nope.com/x") == []
