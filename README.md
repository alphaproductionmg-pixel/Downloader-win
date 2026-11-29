# 1DM Win — Gestionnaire de téléchargements pour Windows

**Identique dans l'esprit à 1DM+ (1DM Plus), mais nativement pour Windows.**
Application de téléchargement multi-connexions avec file d'attente, reprise
automatique et interface sombre — **sans aucun support des torrents**
(téléchargements HTTP/HTTPS uniquement).

---

## ✨ Fonctionnalités

| Fonction | Détail |
|---|---|
| ⬇️ **Multi-connexions** | Jusqu'à 16 segments HTTP parallèles par fichier (accélération) |
| ⏸️ **Pause / Reprise** | Interrompu ? Reprendre exactement où cela s'était arrêté, même après redémarrage |
| 📋 **File d'attente** | Nombre configurable de téléchargements simultanés |
| 🚀 **Limiteur de vitesse** | Limitation globale en Kio/s |
| 📂 **Catégories auto** | Vidéo 🎬 · Audio 🎵 · Image 🖼️ · Archive 📦 · Document 📄 · Programme 🖥️ |
| 🔁 **Nouveaux essais** | Réessai automatique sur erreur réseau transitoire |
| 📊 **Temps réel** | Vitesse, progression, ETA, vitesse totale |
| 🔔 **Notifications** | Prévient quand un téléchargement se termine |
| 🕘 **Historique** | Fichiers terminés consultables, recherche intégrée |
| 📁 **Dossier dédié** | `~/Downloads/1DMWin` par défaut, modifiable |
| 🚫 **Pas de torrents** | Aucun protocole P2P/BitTorrent — HTTP(S) uniquement |

## 📦 Installation (Windows)

### Option 1 — Installateur (recommandé)

1. Ouvrez l'onglet **Actions** → *Build Windows Installer* (ou *Run workflow*)
   du dépôt GitHub, puis téléchargez l'artefact **`1DMWin-Setup.exe`**.
2. Ou récupérez-le depuis une **Release** (tag `v*`) si une version est publiée.
3. Lancez `1DMWin-Setup.exe` → suivant → terminé.

### Option 2 — Version portable

Téléchargez `1DMWin-portable.zip` (même workflow), décompressez, et lancez
`1DMWin\1DMWin.exe`.

### Option 3 — Construire soi-même

Sous Windows, avec [Python 3.11+](https://python.org) et
[Inno Setup 6](https://jrsoftware.org/isdl.php) installés :

```bat
build\windows\build.bat
```

L'installateur apparaît dans `dist\1DMWin-Setup.exe`.

## 🚀 Utilisation

1. Lancez **1DM Win** — l'interface s'ouvre dans votre navigateur.
2. Collez une ou plusieurs URLs (`http://` ou `https://`) dans la barre du haut.
3. Cliquez **⬇ Télécharger** — l'entrée `Coller` lit le presse-papiers.

Raccourcis clavier : `Entrée` = ajouter, `Maj+Entrée` = nouvelle ligne
(pour coller plusieurs URLs à la fois).

Dans **Paramètres** : dossier de destination, téléchargements simultanés,
connexions par fichier, limite de vitesse, essais automatiques,
reprise au démarrage, notifications.

## 🛠️ Développement

```bash
# Lancer en développement (Linux/macOS/Windows)
python -m venv .venv && source .venv/bin/activate   # .venv\Scripts\activate sur Windows
pip install -r requirements.txt
python run.py            # interface sur http://127.0.0.1:<port>/

# Tests (28 tests : moteur, API, utilitaires)
pip install pytest
python -m pytest tests/ -q
```

Variables d'environnement : `DLW_HOST`, `DLW_PORT`, `DLW_NO_BROWSER=1`,
`DLW_STATE_DIR` (dossier de l'état JSON).
Derrière un proxy à CA personnalisé (entreprise) : `REQUESTS_CA_BUNDLE`
(chemin vers le fichier PEM des certificats de confiance).

## 🏗️ Architecture

```
run.py                     Point d'entrée (serveur + ouverture navigateur)
downloader_win/
├── app.py                 API Flask (REST JSON)
├── engine.py              Moteur : segments Range, file, pause/reprise, limiteur
├── store.py               Persistance JSON (paramètres + état)
├── utils.py               Noms de fichiers, catégories, formats
└── static/                Interface (HTML/CSS/JS, thème sombre)
tests/                     Serveur HTTP de test avec support Range
build/windows/             PyInstaller + Inno Setup + icône
.github/workflows/         CI : tests + build de l'installateur Windows
```

**État** : `~/.downloader-win/state.json` (paramètres, file, progressions).
Les fichiers en cours portent l'extension `.part` et sont renommés à la
fin (`os.replace` atomique).

## ❓ FAQ

**Pourquoi pas de torrents ?**
Par choix — l'application ne gère que le protocole HTTP(S), comme demandé.
Aucune bibliothèque BitTorrent n'est incluse.

**L'application est-elle identique à 1DM+ ?**
Elle en reprend le concept (gestionnaire de téléchargements accélérés, file,
reprise, catégories, notifications) avec une interface web sombre en français,
mais c'est un projet indépendant, écrit de zéro pour Windows.

## ⚠️ Avertissement

Téléchargez uniquement des contenus dont vous avez le droit.
Respectez les conditions d'utilisation des sites que vous utilisez.

## 📄 Licence

Projet personnel — voir le dépôt pour la licence.
