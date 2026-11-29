"""Fonctions utilitaires : noms de fichiers, catégories, formats."""

from __future__ import annotations

import mimetypes
import os
import re
from urllib.parse import unquote, urlparse

# Caractères interdits dans un nom de fichier Windows.
_ILLEGAL = re.compile(r'[<>:"/\\|?*\x00-\x1f]')
_WINDOWS_RESERVED = {
    "con", "prn", "aux", "nul",
    *(f"com{i}" for i in range(1, 10)),
    *(f"lpt{i}" for i in range(1, 10)),
}

CATEGORY_BY_EXT: dict[str, str] = {
    # Vidéo
    "mp4": "video", "mkv": "video", "avi": "video", "mov": "video",
    "wmv": "video", "flv": "video", "webm": "video", "m4v": "video",
    "mpg": "video", "mpeg": "video", "ts": "video", "3gp": "video",
    # Audio
    "mp3": "audio", "flac": "audio", "wav": "audio", "m4a": "audio",
    "aac": "audio", "ogg": "audio", "wma": "audio", "opus": "audio",
    "ape": "audio", "alac": "audio",
    # Images
    "jpg": "image", "jpeg": "image", "png": "image", "gif": "image",
    "webp": "image", "bmp": "image", "svg": "image", "ico": "image",
    "tif": "image", "tiff": "image", "heic": "image",
    # Archives
    "zip": "archive", "rar": "archive", "7z": "archive", "tar": "archive",
    "gz": "archive", "bz2": "archive", "xz": "archive", "tgz": "archive",
    "iso": "archive", "cab": "archive",
    # Documents
    "pdf": "document", "doc": "document", "docx": "document",
    "xls": "document", "xlsx": "document", "ppt": "document",
    "pptx": "document", "txt": "document", "epub": "document",
    "csv": "document", "rtf": "document",
    # Programmes / paquets
    "exe": "program", "msi": "program", "apk": "program",
    "deb": "program", "rpm": "program", "msix": "program",
    "appx": "program", "bat": "program", "cmd": "program",
}

CATEGORY_LABELS = {
    "video": "Vidéo",
    "audio": "Audio",
    "image": "Image",
    "archive": "Archive",
    "document": "Document",
    "program": "Programme",
    "other": "Autre",
}

CATEGORY_ICONS = {
    "video": "🎬",
    "audio": "🎵",
    "image": "🖼️",
    "archive": "📦",
    "document": "📄",
    "program": "🖥️",
    "other": "📁",
}


def category_for(filename: str) -> str:
    ext = filename.rsplit(".", 1)[-1].lower() if "." in filename else ""
    return CATEGORY_BY_EXT.get(ext, "other")


def sanitize_filename(name: str, fallback: str = "telechargement") -> str:
    """Nettoie un nom de fichier pour qu'il soit valide sous Windows."""
    name = unquote(name or "").strip().replace("\n", " ").replace("\r", "")
    name = _ILLEGAL.sub("_", name).strip(" .")
    if not name:
        name = fallback
    # Évite les noms réservés de Windows (CON, PRN, …).
    stem, dot, ext = name.rpartition(".")
    if (stem or name).lower() in _WINDOWS_RESERVED:
        name = f"_{name}"
    # Longueur raisonnable (sous la limite NTFS de 255).
    if len(name) > 200:
        stem, dot, ext = name.rpartition(".")
        if dot and len(ext) < 12:
            name = stem[: 200 - len(ext) - 1] + "." + ext
        else:
            name = name[:200]
    return name


def filename_from_url(url: str) -> str:
    """Extrait un nom de fichier plausible depuis l'URL."""
    path = unquote(urlparse(url).path)
    base = os.path.basename(path)
    if base:
        return sanitize_filename(base)
    return "telechargement"


def parse_content_disposition(header: str | None) -> str | None:
    """Extrait le nom de fichier d'un en-tête Content-Disposition."""
    if not header:
        return None
    # filename*=UTF-8''… (RFC 5987)
    m = re.search(r"filename\*\s*=\s*[^']*''([^;]+)", header, flags=re.I)
    if m:
        return sanitize_filename(unquote(m.group(1).strip().strip('"')))
    # filename="…" ou filename=…
    m = re.search(r'filename\s*=\s*"([^"]+)"', header, flags=re.I)
    if m:
        return sanitize_filename(m.group(1))
    m = re.search(r"filename\s*=\s*([^;]+)", header, flags=re.I)
    if m:
        return sanitize_filename(m.group(1).strip().strip('"'))
    return None


def unique_path(directory: str, filename: str) -> str:
    """Retourne un chemin libre : « fichier (1).ext » si déjà présent."""
    path = os.path.join(directory, filename)
    if not os.path.exists(path) and not os.path.exists(path + ".part"):
        return path
    stem, dot, ext = filename.rpartition(".")
    if not dot:
        stem, ext = filename, ""
    for i in range(1, 10_000):
        candidate = os.path.join(
            directory, f"{stem} ({i}){dot}{ext}" if dot else f"{stem} ({i})"
        )
        if not os.path.exists(candidate) and not os.path.exists(candidate + ".part"):
            return candidate
    return path


def human_size(num: float | None) -> str:
    if num is None:
        return "—"
    num = float(num)
    for unit in ("o", "Ko", "Mo", "Go", "To"):
        if abs(num) < 1024.0:
            if unit == "o":
                return f"{int(num)} {unit}"
            return f"{num:.1f} {unit}"
        num /= 1024.0
    return f"{num:.1f} Po"


def human_speed(num: float | None) -> str:
    if not num:
        return "—"
    return f"{human_size(num)}/s"


def human_eta(seconds: float | None) -> str:
    if seconds is None or seconds < 0 or seconds == float("inf"):
        return "—"
    seconds = int(seconds)
    if seconds < 60:
        return f"{seconds} s"
    if seconds < 3600:
        return f"{seconds // 60} min"
    h, rem = divmod(seconds, 3600)
    if h < 24:
        return f"{h} h {rem // 60:02d} min"
    d, rem = divmod(h, 24)
    return f"{d} j {rem} h"


def guess_mime(filename: str) -> str:
    return mimetypes.guess_type(filename)[0] or "application/octet-stream"


def is_valid_url(url: str) -> bool:
    try:
        parsed = urlparse((url or "").strip())
        return parsed.scheme in ("http", "https") and bool(parsed.netloc)
    except Exception:
        return False
