'use strict';

const path = require('path');
const fs = require('fs');

const BAD_CHARS = /[<>:"/\\|?*\x00-\x1f]/g;

/** Extensions de fichiers téléchargeables (détection navigateur / presse-papiers). */
const DOWNLOADABLE_EXTS = new Set([
  // vidéos
  'mp4', 'mkv', 'webm', 'avi', 'mov', 'wmv', 'flv', 'mpg', 'mpeg', 'm4v', 'ts', '3gp',
  // audio
  'mp3', 'flac', 'wav', 'ogg', 'oga', 'm4a', 'aac', 'wma', 'opus',
  // archives
  'zip', 'rar', '7z', 'tar', 'gz', 'bz2', 'xz', 'zst', 'iso', 'cab',
  // programmes
  'exe', 'msi', 'msix', 'appx', 'apk', 'dmg', 'deb', 'rpm', 'appimage', 'bin', 'run',
  // documents / images
  'pdf', 'epub', 'mobi', 'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx', 'csv', 'txt', 'rtf',
  'jpg', 'jpeg', 'png', 'gif', 'webp', 'svg', 'bmp', 'tif', 'tiff', 'heic',
  // divers
  'torrent', 'part', 'crdownload', 'download', 'tmp'
]);

const MIME_EXT = {
  'video/mp4': 'mp4', 'video/x-matroska': 'mkv', 'video/webm': 'webm', 'video/mpeg': 'mpg',
  'audio/mpeg': 'mp3', 'audio/mp3': 'mp3', 'audio/flac': 'flac', 'audio/wav': 'wav',
  'audio/ogg': 'ogg', 'audio/mp4': 'm4a', 'audio/aac': 'aac',
  'application/zip': 'zip', 'application/x-rar-compressed': 'rar',
  'application/vnd.rar': 'rar', 'application/x-7z-compressed': '7z',
  'application/gzip': 'gz', 'application/x-tar': 'tar', 'application/x-bzip2': 'bz2',
  'application/pdf': 'pdf', 'application/epub+zip': 'epub',
  'application/msword': 'doc', 'application/vnd.openxmlformats-officedocument.wordprocessingml.document': 'docx',
  'application/vnd.ms-excel': 'xls', 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet': 'xlsx',
  'application/octet-stream': null, 'image/jpeg': 'jpg', 'image/png': 'png',
  'application/x-msdownload': 'exe', 'application/x-msdos-program': 'exe',
  'application/vnd.android.package-archive': 'apk', 'application/x-iso9660-image': 'iso'
};

function clamp(n, min, max) {
  n = Number(n);
  if (!Number.isFinite(n)) return min;
  return Math.max(min, Math.min(max, n));
}

/** Nettoie un nom de fichier : retire les caractères interdits et les traversées de chemin. */
function sanitizeFilename(name, fallback = 'fichier') {
  if (!name) return fallback;
  let n = String(name)
    .replace(BAD_CHARS, '_')
    .replace(/[\u202a-\u202e\u2066-\u2069]/g, '')
    .replace(/^\.+/, '')
    .replace(/\s+/g, ' ')
    .trim();
  if (!n || n === '.' || n === '..') n = fallback;
  if (n.length > 180) {
    const ext = path.extname(n).slice(0, 12);
    n = n.slice(0, Math.max(1, 180 - ext.length)) + ext;
  }
  return n;
}

/** Extrait le nom de fichier d'un en-tête Content-Disposition (RFC 5987 inclus). */
function filenameFromDisposition(header) {
  if (!header) return null;
  let m = /filename\*\s*=\s*(?:[A-Za-z0-9!#$%&+^_`{}~-]+)''([^;]+)/i.exec(header);
  if (m) {
    try { return decodeURIComponent(m[1].trim().replace(/^"|"$/g, '')); } catch (_) { /* ignore */ }
  }
  m = /filename\s*=\s*"([^"]+)"/i.exec(header);
  if (m) return m[1];
  m = /filename\s*=\s*([^;]+)/i.exec(header);
  if (m) return m[1].trim().replace(/^"|"$/g, '');
  return null;
}

/** Nom de fichier depuis l'URL (uniquement s'il semble avoir une extension). */
function filenameFromUrl(urlStr) {
  try {
    const u = new URL(urlStr);
    const base = path.posix.basename(u.pathname);
    if (!base) return null;
    let name;
    try { name = decodeURIComponent(base); } catch (_) { name = base; }
    if (!/\.[A-Za-z0-9]{1,8}$/.test(name)) return null;
    return name;
  } catch (_) {
    return null;
  }
}

function filenameFromMime(contentType) {
  if (!contentType) return null;
  const type = String(contentType).split(';')[0].trim().toLowerCase();
  const ext = MIME_EXT[type];
  if (ext) return `fichier.${ext}`;
  if (type.startsWith('image/')) return `fichier.${type.slice(6)}`;
  if (type.startsWith('video/')) return `fichier.${type.slice(6)}`;
  if (type.startsWith('audio/')) return `fichier.${type.slice(6)}`;
  return null;
}

/** Analyse un en-tête Content-Range : { start, end, total } */
function parseContentRange(header) {
  if (!header) return null;
  const m = /^bytes\s+(\d+)-(\d+)\/(\d+|\*)$/i.exec(String(header).trim());
  if (!m) return null;
  return {
    start: Number(m[1]),
    end: Number(m[2]),
    total: m[3] === '*' ? null : Number(m[3])
  };
}

function looksLikeUrl(text) {
  if (!text || typeof text !== 'string') return false;
  const t = text.trim();
  if (!t || /\s/.test(t)) return false;
  try {
    const u = new URL(t);
    return u.protocol === 'http:' || u.protocol === 'https:';
  } catch (_) {
    return false;
  }
}

/** Complète « example.com/f.zip » en https://example.com/f.zip */
function normalizeUrl(text) {
  const t = String(text || '').trim();
  if (!t) return null;
  if (/^https?:\/\//i.test(t)) return t;
  if (/^[a-z][a-z0-9+.-]*:\/\//i.test(t)) return null; // autre protocole
  if (/^[\w.-]+\.[a-z]{2,}(\/|$)/i.test(t)) return 'https://' + t;
  return null;
}

function hasDownloadableExt(urlStr) {
  try {
    const u = new URL(urlStr);
    const base = path.posix.basename(u.pathname).toLowerCase();
    const dot = base.lastIndexOf('.');
    if (dot <= 0) return false;
    return DOWNLOADABLE_EXTS.has(base.slice(dot + 1));
  } catch (_) {
    return false;
  }
}

/** Sépare « archive.tar.gz » en { base: 'archive.tar', ext: '.gz' } */
function splitExt(name) {
  const ext = path.extname(name);
  const base = name.slice(0, name.length - ext.length);
  return { base, ext };
}

/** Chemin libre : fichier existant → « nom (1).ext », « nom (2).ext »… */
function nextFreePath(dir, name, reserved) {
  const { base, ext } = splitExt(name);
  let candidate = path.join(dir, name);
  let i = 0;
  while (fs.existsSync(candidate) || (reserved && reserved.has(candidate))) {
    i += 1;
    if (i > 9999) break;
    candidate = path.join(dir, `${base} (${i})${ext}`);
  }
  return candidate;
}

module.exports = {
  BAD_CHARS,
  DOWNLOADABLE_EXTS,
  clamp,
  sanitizeFilename,
  filenameFromDisposition,
  filenameFromUrl,
  filenameFromMime,
  parseContentRange,
  looksLikeUrl,
  normalizeUrl,
  hasDownloadableExt,
  splitExt,
  nextFreePath
};
