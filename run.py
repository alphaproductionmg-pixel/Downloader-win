#!/usr/bin/env python3
"""
1DM Win — Point d'entrée de l'application.

- Sur Windows (application empaquetée) : démarre le serveur sur 127.0.0.1
  et ouvre automatiquement l'interface dans le navigateur par défaut.
- En développement / preview : variables d'environnement
  DLW_HOST, DLW_PORT, DLW_NO_BROWSER.
"""

from __future__ import annotations

import os
import sys
import threading
import webbrowser

from werkzeug.serving import make_server

from downloader_win.app import create_app
from downloader_win.store import Store


def main() -> int:
    host = os.environ.get("DLW_HOST", "127.0.0.1")
    port = int(os.environ.get("DLW_PORT", "0") or "0")
    open_browser = os.environ.get("DLW_NO_BROWSER", "0") != "1"

    store = Store()
    store.load()
    app = create_app(store)

    # Port 0 = choix automatique d'un port libre.
    server = make_server(host, port, app, threaded=True)
    actual_port = server.server_port
    url = f"http://{host if host != '0.0.0.0' else '127.0.0.1'}:{actual_port}/"

    print(f"1DM Win — serveur démarré sur {url}", flush=True)

    if open_browser:
        threading.Timer(0.8, lambda: webbrowser.open(url)).start()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nArrêt de 1DM Win…", flush=True)
    finally:
        app.extensions["download_engine"].shutdown()
        store.save()
    return 0


if __name__ == "__main__":
    sys.exit(main())
